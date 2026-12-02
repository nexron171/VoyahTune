package ru.voyahtune.installer;

import android.content.SharedPreferences;

import java.io.IOException;
import java.util.UUID;

import ru.voyahtune.installer.UsbWorkflow.Progress;
import ru.voyahtune.installer.UsbWorkflow.Status;
import ru.voyahtune.installer.UsbWorkflow.Step;

record ProgressStore(SharedPreferences preferences) implements UsbWorkflow.Journal {
    Progress restore() {
        String stepName = preferences.getString("step", null);
        String bootId = preferences.getString("bootId", null);
        if (stepName == null && bootId == null) {
            return Progress.initial();
        }

        String model = preferences.getString("model", "");
        String androidVersion = preferences.getString("android", "");
        String serial = preferences.getString("serial", "");
        BootSnapshot boot = bootId == null ? null : new BootSnapshot(serial, UUID.fromString(bootId), true);

        if (stepName == null) {
            return new Progress(Step.VERIFY_REBOOT, Status.WAITING, boot, model, androidVersion,
                    "Восстановлен шаг ожидания перезагрузки.");
        }

        Step step = Step.valueOf(stepName);
        Status status = Status.valueOf(preferences.getString("status", Status.PENDING.name()));
        String message = preferences.getString("message", "Восстановлен сохранённый шаг.");
        return new Progress(step, status, boot, model, androidVersion, message).restoreInterrupted();
    }

    @Override
    public void save(Progress progress) throws IOException {
        var editor = preferences.edit().clear();
        editor.putString("step", progress.step().name())
                .putString("status", progress.status().name())
                .putString("model", progress.model())
                .putString("android", progress.androidVersion())
                .putString("message", progress.message());

        BootSnapshot boot = progress.beforeReboot();
        if (boot != null) {
            editor.putString("serial", boot.serial()).putString("bootId", boot.bootId().toString());
        }

        if (!editor.commit()) {
            throw new IOException("Не удалось сохранить этап на телефоне. Повторите шаг.");
        }
    }
}
