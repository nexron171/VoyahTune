package ru.voyahtune.installer;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;

import com.flyfishxu.kadb.Kadb;
import com.flyfishxu.kadb.KadbOptions;
import com.flyfishxu.kadb.exception.AdbAuthException;
import com.flyfishxu.kadb.exception.AdbStreamClosed;
import com.flyfishxu.kadb.shell.AdbShellResponse;
import com.flyfishxu.kadb.usb.KadbUsb;

import org.json.JSONObject;

import java.io.File;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class AndroidAdbTransport implements AutoCloseable {
    private static final long INITIAL_CONNECTION_WAIT_MILLIS = TimeUnit.SECONDS.toMillis(10);
    private static final long MAX_DEVICE_WAIT_MILLIS = TimeUnit.MINUTES.toMillis(3);

    private final Context context;
    private final UsbManager manager;
    private final Consumer<String> reconnect;
    private final Object retryLock = new Object();
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private Kadb connection;
    private volatile String deviceName;
    private volatile boolean cancelled;
    private boolean unconfirmed;
    private boolean retryRequested;

    AndroidAdbTransport(Context context, Consumer<String> reconnect) {
        this.context = context.getApplicationContext();
        this.reconnect = reconnect;
        manager = context.getSystemService(UsbManager.class);
    }

    List<UsbDevice> devices() {
        return manager == null ? Collections.emptyList() : KadbUsb.INSTANCE.devices(manager);
    }

    void begin() {
        cancelled = false;
        unconfirmed = false;
    }

    void stop() {
        cancelled = true;
        retry();
        deadlines.execute(this::disconnect);
    }

    void retry() {
        synchronized (retryLock) {
            retryRequested = true;
            retryLock.notifyAll();
        }
    }

    private void awaitRetry(String message) throws IOException {
        synchronized (retryLock) {
            checkCancelled();
            retryRequested = false;
            reconnect.accept(message);
            try {
                while (!retryRequested && !cancelled) {
                    retryLock.wait();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Операция прервана.", interrupted);
            }
        }
        checkCancelled();
    }

    private synchronized void disconnect() {
        if (connection != null) {
            connection.close();
            connection = null;
        }
        deviceName = null;
    }

    private synchronized Kadb client(UsbDevice device) throws IOException {
        checkCancelled();
        if (!device.getDeviceName().equals(deviceName)) {
            disconnect();
            connection = KadbUsb.INSTANCE.create(context, device, new KadbOptions());
            deviceName = device.getDeviceName();
        }
        return connection;
    }

    void checkCancelled() throws IOException {
        if (cancelled) {
            throw new IOException("Операция остановлена.");
        }
    }

    private static final class UsbActionRequired extends IOException {
        UsbActionRequired(String message) {
            super(message);
        }
    }

    static final class UnconfirmedCommand extends IOException {
        UnconfirmedCommand() {
            super("USB-связь прервалась после отправки команды. Проверьте состояние ГУ перед следующей операцией.");
        }
    }

    private UsbDevice requireDevice(String serial) throws IOException {
        checkCancelled();
        List<UsbDevice> detected = devices();
        if (detected.isEmpty()) {
            throw new IOException("Автомобиль не найден. Проверьте USB.");
        }
        if (detected.size() > 1) {
            throw new UsbActionRequired("Оставьте подключённым только головное устройство.");
        }
        UsbDevice device = detected.get(0);
        if (!manager.hasPermission(device)) {
            throw new UsbActionRequired("Подтвердите доступ к USB на телефоне.");
        }
        if (!serial.isEmpty() && !serial.equals(serialOf(device))) {
            throw new UsbActionRequired("Подключён другой автомобиль.");
        }
        return device;
    }

    private Kadb connect(String serial) throws IOException {
        Kadb adb = client(requireDevice(serial));
        // A connected USB interface can appear before adbd accepts commands.
        adb.supportsFeature("shell_v2");
        return adb;
    }

    private Kadb waitForAdb(String serial, long automaticWaitMillis) throws IOException {
        long started = SystemClock.elapsedRealtime();
        while (true) {
            checkCancelled();
            try {
                return connect(serial);
            } catch (AdbAuthException authorization) {
                disconnect();
                awaitRetry("Разрешите отладку по USB на экране ГУ и повторите шаг.");
            } catch (UsbActionRequired action) {
                disconnect();
                awaitRetry(action.getMessage());
            } catch (IOException missing) {
                disconnect();
                if (SystemClock.elapsedRealtime() - started < automaticWaitMillis) {
                    SystemClock.sleep(200);
                    continue;
                }
                awaitRetry("ГУ недоступно по ADB. Проверьте USB-подключение и повторите шаг.");
            }
            started = SystemClock.elapsedRealtime();
        }
    }

    private boolean stillConnected(Kadb adb, String serial) {
        try {
            return adb.connectionCheck() && requireDevice(serial).getDeviceName().equals(deviceName);
        } catch (IOException missing) {
            return false;
        }
    }

    private String serialOf(UsbDevice device) throws IOException {
        String serial = device.getSerialNumber();
        if (serial == null || serial.trim().isEmpty()) {
            throw new IOException("ГУ не сообщило USB-серийный номер.");
        }
        return serial;
    }

    String readLogcat(String serial, String command) throws IOException {
        Kadb adb = client(requireDevice(serial));
        try (var stream = adb.openShell(command)) {
            var deadline = deadlines.schedule(stream::close, 2500, TimeUnit.MILLISECONDS);
            try {
                AdbShellResponse result = stream.readAll();
                if (result.getExitCode() != 0) {
                    throw new IOException("Команда чтения logcat завершилась ошибкой.");
                }
                return result.getOutput();
            } finally {
                deadline.cancel(false);
            }
        }
    }

    JSONObject run(JSONObject request, byte[] input, long timeout) throws Exception {
        if (unconfirmed) {
            throw new UnconfirmedCommand();
        }
        var args = request.getJSONArray("args");
        String command = args.getString(0);
        String serial = request.optString("serial", "");
        if (request.isNull("serial")) {
            serial = "";
        }

        if (command.equals("devices")) {
            var output = new StringBuilder("List of devices attached\n");
            for (UsbDevice device : devices()) {
                boolean allowed = manager.hasPermission(device);
                output.append(allowed ? serialOf(device) : "usb-" + device.getDeviceId())
                        .append(allowed ? "\tdevice" : "\tunauthorized").append('\n');
            }
            return output(0, output.toString(), "");
        }
        if (command.equals("wait-for-device")) {
            waitForAdb(serial, Math.min(timeout, MAX_DEVICE_WAIT_MILLIS));
            return output(0, "", "");
        }

        boolean repeatable = request.optBoolean("retrySafe") || command.equals("root") || command.equals("pull");
        while (true) {
            Kadb adb = waitForAdb(serial, Math.min(timeout, INITIAL_CONNECTION_WAIT_MILLIS));
            var deadline = timeout == Long.MAX_VALUE ? null : deadlines.schedule(adb::resetConnection, timeout, TimeUnit.MILLISECONDS);
            try {
                return runConnected(adb, request, input);
            } catch (IOException failure) {
                checkCancelled();
                if (!(failure instanceof AdbStreamClosed || failure instanceof EOFException) && stillConnected(adb, serial)) {
                    throw failure;
                }
                disconnect();
                if (!repeatable) {
                    unconfirmed = true;
                    throw new UnconfirmedCommand();
                }
            } finally {
                if (deadline != null) {
                    deadline.cancel(false);
                }
            }
            awaitRetry("Связь с ГУ прервалась. Подключите тот же автомобиль и повторите шаг.");
        }
    }

    private JSONObject runConnected(Kadb adb, JSONObject request, byte[] input) throws Exception {
        var args = request.getJSONArray("args");
        String command = args.getString(0);
        switch (command) {
            case "shell" -> {
                AdbShellResponse result;
                if (input == null) {
                    var shell = new ArrayList<String>();
                    for (int index = 1; index < args.length(); index++) {
                        shell.add(args.getString(index));
                    }
                    result = adb.shell(String.join(" ", shell));
                } else {
                    try (var stream = adb.openShell("sh -s")) {
                        stream.write(input);
                        stream.closeStdin();
                        result = stream.readAll();
                    }
                }
                return output(result.getExitCode(), result.getOutput(), result.getErrorOutput());
            }
            case "root" -> {
                String result = adb.root();
                disconnect();
                return serviceResult(result);
            }
            case "disable-verity", "remount" -> {
                try (var stream = adb.open(command + ":")) {
                    return serviceResult(stream.getSource().readUtf8());
                }
            }
            case "reboot" -> {
                // OPEN waits for ADB's acknowledgement. Closing the stream would write CLSE
                // to a device that may already be rebooting. Disconnect closes the whole session.
                adb.open("reboot:");
                disconnect();
                return output(0, "", "");
            }
            case "push" -> adb.push(new File(args.getString(1)), args.getString(2), 0644,
                    new File(args.getString(1)).lastModified() / 1000);
            case "pull" -> pull(adb, args.getString(1), new File(args.getString(2)));
            case "install" -> {
                var flags = new ArrayList<String>();
                for (int index = 1; index < args.length() - 1; index++) {
                    flags.add(args.getString(index));
                }
                adb.install(new File(args.getString(args.length() - 1)), flags.toArray(new String[0]));
                return output(0, "Success\n", "");
            }
            case "uninstall" -> {
                adb.uninstall(args.getString(1));
                return output(0, "Success\n", "");
            }
            case "open-qnx" -> {
                return openQnx(adb);
            }
            default -> throw new IOException("Команда ADB не поддерживается Android-адаптером: " + command);
        }
        return output(0, "", "");
    }

    private static void pull(Kadb adb, String remote, File local) throws IOException {
        if (adb.shell("test -d " + quote(remote)).getExitCode() != 0) {
            adb.pull(local, remote);
            return;
        }
        AdbShellResponse listing = adb.shell("find " + quote(remote) + " -type f -print");
        if (listing.getExitCode() != 0) {
            throw new IOException("Не удалось прочитать каталог ГУ.");
        }
        File parent = local.getCanonicalFile();
        String prefix = remote + "/";
        for (String file : listing.getOutput().split("\n")) {
            if (file.isEmpty()) {
                continue;
            }
            if (!file.startsWith(prefix)) {
                throw new IOException("В ответе ГУ получен неожиданный путь.");
            }
            File target = new File(parent, file.substring(prefix.length())).getCanonicalFile();
            if (!target.toPath().startsWith(parent.toPath()) || target.equals(parent)) {
                throw new IOException("В ответе ГУ получен небезопасный путь.");
            }
            if (!target.getParentFile().isDirectory() && !target.getParentFile().mkdirs()) {
                throw new IOException("Не удалось создать каталог копии.");
            }
            adb.pull(target, file);
        }
    }

    private static String quote(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }

    private static JSONObject output(int code, String stdout, String stderr) {
        return NativeInstaller.object("code", code, "stdout", stdout, "stderr", stderr);
    }

    private static JSONObject serviceResult(String text) {
        String normalized = text.toLowerCase(Locale.ROOT);
        int code = normalized.contains("failed") || normalized.contains("cannot") ? 1 : 0;
        return output(code, text, "");
    }

    private static JSONObject openQnx(Kadb adb) throws IOException {
        var listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        listener.setSoTimeout(8000);
        String token = UUID.randomUUID().toString();
        var relay = new Thread(() -> {
            try (listener; Socket socket = listener.accept()) {
                socket.setSoTimeout(5000);
                byte[] expected = token.getBytes(StandardCharsets.US_ASCII);
                byte[] received = new byte[expected.length];
                new java.io.DataInputStream(socket.getInputStream()).readFully(received);
                if (!MessageDigest.isEqual(expected, received)) {
                    return;
                }
                socket.setSoTimeout(0);
                try (var stream = adb.open("shell:toybox nc -w 5 172.16.104.41 8000")) {
                    var uplink = new Thread(() -> copy(socket, stream.getSink().outputStream()), "qnx-input");
                    uplink.start();
                    copy(stream.getSource().inputStream(), socket.getOutputStream());
                }
            } catch (IOException | RuntimeException error) {
                android.util.Log.w("VoyahTuneInstaller", "QNX relay ended", error);
            }
        }, "qnx-relay");
        relay.start();
        return NativeInstaller.object("port", listener.getLocalPort(), "token", token);
    }

    private static void copy(Socket socket, OutputStream output) {
        try (InputStream input = socket.getInputStream()) {
            copy(input, output);
        } catch (IOException error) {
            android.util.Log.d("VoyahTuneInstaller", "QNX input ended", error);
        }
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
            output.flush();
        }
    }

    @Override
    public void close() {
        stop();
        deadlines.shutdown();
    }
}
