package ru.voyahtune.installer;

import android.content.Context;
import android.hardware.usb.UsbDevice;

import com.flyfishxu.kadb.Kadb;
import com.flyfishxu.kadb.KadbOptions;
import com.flyfishxu.kadb.shell.AdbShellResponse;
import com.flyfishxu.kadb.usb.KadbUsb;

import java.io.IOException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

final class UsbProbe implements HeadUnitConnection {
    private static final String READ_BOOT = """
            serial=$(getprop ro.serialno)
            if [ -z "$serial" ]; then serial=$(getprop ro.boot.serialno); fi
            boot_id=$(cat /proc/sys/kernel/random/boot_id) || exit 1
            printf '%s\\n' "$serial" "$boot_id" "$(getprop sys.boot_completed)"
            """;

    private final String deviceName;
    private final Kadb client;
    private final ScheduledExecutorService timer;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean detached;
    private volatile boolean stopped;

    UsbProbe(Context context, UsbDevice device, ScheduledExecutorService timer) {
        deviceName = device.getDeviceName();
        client = KadbUsb.INSTANCE.create(context.getApplicationContext(), device, new KadbOptions());
        this.timer = timer;
    }

    @Override
    public boolean matches(UsbDevice device) {
        return deviceName.equals(device.getDeviceName());
    }

    @Override
    public void onDetach() {
        detached = true;
        timer.execute(this::close);
    }

    @Override
    public void requestStop() {
        stopped = true;
        timer.execute(this::close);
    }

    @Override
    public BootSnapshot readBoot() throws IOException {
        return BootSnapshot.parse(shell(READ_BOOT));
    }

    @Override
    public String readModel() throws IOException {
        return readProperty("ro.product.model", "модель");
    }

    @Override
    public String readAndroidVersion() throws IOException {
        return readProperty("ro.build.version.release", "версию Android");
    }

    @Override
    public void checkPackageManager() throws IOException {
        if (!shell("service check package").trim().equals("Service package: found")) {
            throw new IOException("Служба пакетов на ГУ ещё не готова. Подождите и повторите шаг.");
        }
    }

    private String readProperty(String key, String label) throws IOException {
        String value = shell("getprop " + key).trim();
        if (value.isEmpty()) {
            throw new IOException("ГУ не вернуло " + label + ".");
        }
        return value;
    }

    private String shell(String command) throws IOException {
        if (stopped) {
            throw new IOException("Сеанс остановлен.");
        }
        if (closed.get() || detached) {
            throw new IOException("USB-соединение потеряно. Подключите ГУ снова.");
        }

        var timedOut = new AtomicBoolean();
        var deadline = timer.schedule(() -> {
            timedOut.set(true);
            close();
        }, 45, TimeUnit.SECONDS);

        AdbShellResponse response;
        try {
            response = client.shell(command);
        } catch (Exception error) {
            if (detached) {
                throw new IOException("USB-соединение потеряно. Подключите ГУ снова.", error);
            }
            if (timedOut.get()) {
                throw new IOException("Истекло время ожидания ADB. Проверьте запрос отладки на ГУ и повторите.", error);
            }
            throw new IOException("Нет ответа по ADB. Проверьте USB-подключение и повторите шаг.", error);
        } finally {
            deadline.cancel(false);
        }

        if (response.getExitCode() != 0) {
            throw new IOException("Команда ADB завершилась с кодом " + response.getExitCode() + ".");
        }
        return response.getOutput();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            client.close();
        }
    }
}
