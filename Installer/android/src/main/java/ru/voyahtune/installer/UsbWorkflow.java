package ru.voyahtune.installer;

import java.io.IOException;

final class UsbWorkflow {
    enum Step {
        IDENTIFY("Определение ГУ"),
        MODEL("Чтение модели"),
        ANDROID_VERSION("Чтение версии Android"),
        TEST_PACKAGE("Установка тестового пакета"),
        PREPARE_REBOOT("Подготовка к перезагрузке"),
        VERIFY_REBOOT("Проверка новой загрузки"),
        PACKAGE_MANAGER("Проверка службы пакетов"),
        COMPLETE("Проверка завершена");

        final String label;

        Step(String label) {
            this.label = label;
        }
    }

    enum Status {
        PENDING("Ожидает"),
        RUNNING("Выполняется"),
        WAITING("Ожидает действия"),
        FAILED("Ошибка"),
        DONE("Готово");

        final String label;

        Status(String label) {
            this.label = label;
        }
    }

    record Progress(Step step, Status status, BootSnapshot beforeReboot,
                    String model, String androidVersion, String message) {
        static Progress initial() {
            return new Progress(Step.IDENTIFY, Status.PENDING, null, "", "", "Ожидаем USB-подключение.");
        }

        Progress awaitReboot() {
            return moveTo(Step.VERIFY_REBOOT, Status.WAITING, "Сохранено состояние ГУ до перезагрузки.");
        }

        Progress failed(String message) {
            return moveTo(step, Status.FAILED, message);
        }

        Progress restoreInterrupted() {
            return status == Status.RUNNING ? failed("Шаг прерван. Подключите ГУ и повторите его.") : this;
        }

        Status statusOf(Step row) {
            if (row == step) {
                return status;
            }
            return row.ordinal() < step.ordinal() ? Status.DONE : Status.PENDING;
        }

        private Progress moveTo(Step nextStep, Status nextStatus, String message) {
            return new Progress(nextStep, nextStatus, beforeReboot, model, androidVersion, message);
        }
    }

    interface Commands {
        BootSnapshot readBoot() throws IOException;
        String readModel() throws IOException;
        String readAndroidVersion() throws IOException;
        void checkPackageManager() throws IOException;

        default boolean rehearsesInstallation() {
            return false;
        }

        default boolean testPackageInstalled() throws IOException {
            throw new IOException("Тестовый пакет доступен только на моковом ADB.");
        }

        default void installTestPackage() throws IOException {
            throw new IOException("Тестовый пакет доступен только на моковом ADB.");
        }
    }

    interface Journal {
        void save(Progress progress) throws IOException;
    }

    private static void ensureReady(BootSnapshot observed) throws IOException {
        if (!observed.bootComplete()) {
            throw new IOException("Android на ГУ ещё загружается. Подождите и повторите шаг.");
        }
    }

    static Progress run(Progress start, Commands commands, Journal journal) throws IOException {
        if (start.step() == Step.PREPARE_REBOOT || start.step() == Step.COMPLETE) {
            return start;
        }

        Progress current = start;
        BootSnapshot connection = null;
        do {
            Progress running = current.moveTo(current.step(), Status.RUNNING, current.step().label + "…");
            journal.save(running);

            try {
                if (connection == null) {
                    connection = commands.readBoot();
                    if (current.beforeReboot() != null && !connection.serial().equals(current.beforeReboot().serial())) {
                        throw new IOException("Подключено другое устройство. Подключите исходное ГУ.");
                    }
                }
                current = execute(current, connection, commands);
            } catch (IOException | IllegalArgumentException error) {
                current = running.failed(error.getMessage());
            }

            journal.save(current);
        } while (current.status() == Status.PENDING);

        return current;
    }

    private static Progress execute(Progress progress, BootSnapshot boot, Commands commands) throws IOException {
        if (progress.step() == Step.VERIFY_REBOOT) {
            return verifyReboot(progress, boot);
        }

        ensureReady(boot);
        return switch (progress.step()) {
            case IDENTIFY -> new Progress(Step.MODEL, Status.PENDING, boot, "", "", "ГУ определено.");
            case MODEL -> new Progress(Step.ANDROID_VERSION, Status.PENDING, progress.beforeReboot(),
                    commands.readModel(), "", "Модель прочитана.");
            case ANDROID_VERSION -> new Progress(
                    commands.rehearsesInstallation() ? Step.TEST_PACKAGE : Step.PREPARE_REBOOT,
                    commands.rehearsesInstallation() ? Status.PENDING : Status.WAITING,
                    boot, progress.model(), commands.readAndroidVersion(), "Начальная проверка ГУ завершена.");
            case TEST_PACKAGE -> {
                if (!commands.testPackageInstalled()) {
                    commands.installTestPackage();
                }
                if (!commands.testPackageInstalled()) {
                    throw new IOException("Установка тестового пакета не подтверждена.");
                }
                yield progress.moveTo(Step.PREPARE_REBOOT, Status.WAITING, "Тестовый пакет установлен.");
            }
            case PACKAGE_MANAGER -> {
                if (boot.bootId().equals(progress.beforeReboot().bootId())) {
                    throw new IOException("На ГУ не подтверждается новая загрузка. Проверьте подключение.");
                }
                commands.checkPackageManager();
                yield progress.moveTo(Step.COMPLETE, Status.DONE, "После перезагрузки ADB и служба пакетов отвечают.");
            }
            default -> throw new IllegalStateException("Step does not execute an ADB command: " + progress.step());
        };
    }

    private static Progress verifyReboot(Progress progress, BootSnapshot boot) {
        return switch (boot.resumeFrom(progress.beforeReboot())) {
            case WRONG_DEVICE -> progress.failed("Подключено другое устройство. Подключите исходное ГУ.");
            case SAME_BOOT -> progress.moveTo(Step.VERIFY_REBOOT, Status.WAITING, "Новая загрузка ГУ ещё не обнаружена.");
            case BOOTING -> progress.moveTo(Step.VERIFY_REBOOT, Status.WAITING, "ГУ перезагрузилось. Дождитесь загрузки Android.");
            case READY -> progress.moveTo(Step.PACKAGE_MANAGER, Status.PENDING, "Новая загрузка исходного ГУ подтверждена.");
        };
    }
}
