package ru.voyahtune.installer;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import androidx.core.util.Consumer;
import androidx.window.java.layout.WindowInfoTrackerCallbackAdapter;
import androidx.window.layout.FoldingFeature;
import androidx.window.layout.WindowInfoTracker;
import androidx.window.layout.WindowLayoutInfo;

import com.flyfishxu.kadb.usb.KadbUsb;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import ru.voyahtune.installer.UsbWorkflow.Progress;
import ru.voyahtune.installer.UsbWorkflow.Status;
import ru.voyahtune.installer.UsbWorkflow.Step;

public final class MainActivity extends Activity {
    private static final String USB_PERMISSION = "ru.voyahtune.installer.USB_PERMISSION";
    private static final String USB_REQUEST_ID = "requestId";
    private static final String TAG = "VoyahTuneUsb";

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final Object journalLock = new Object();
    private final Consumer<WindowLayoutInfo> foldListener = this::updateFold;
    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (USB_PERMISSION.equals(intent.getAction())) {
                onUsbPermission(intent);
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
                if (progress.step() == Step.VERIFY_REBOOT && progress.status() == Status.WAITING) {
                    connect(false);
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                onUsbDetached(usbDeviceExtra(intent));
            }
        }
    };

    private AdaptiveScreen screen;
    private UsbManager usbManager;
    private WindowInfoTrackerCallbackAdapter windowTracker;
    private ProgressStore store;
    private ReleaseCatalog catalog;
    private PendingIntent pendingPermission;
    private String pendingDeviceName;
    private int permissionRequestId;
    private HeadUnitConnection activeConnection;
    private Progress progress;
    private String connectionStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usbManager = getSystemService(UsbManager.class);
        store = new ProgressStore(getSharedPreferences("reboot-checkpoint", MODE_PRIVATE));
        try {
            progress = store.restore();
        } catch (IllegalArgumentException error) {
            Log.w(TAG, "Could not restore the progress journal", error);
            progress = Progress.initial().failed("Не удалось прочитать сохранённый шаг.");
        }

        var application = (InstallerApplication) getApplication();
        catalog = new ReleaseCatalog(this, application.catalogLoader);
        screen = new AdaptiveScreen(this, this::onPrimaryAction, this::stopSession, catalog::show,
                application.testConnections != null);
        setContentView(screen);
        windowTracker = new WindowInfoTrackerCallbackAdapter(WindowInfoTracker.getOrCreate(this));

        var filter = new IntentFilter(USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filter);
        }
        render();
    }

    @Override
    protected void onStart() {
        super.onStart();
        windowTracker.addWindowLayoutInfoListener(this, this::runOnUiThread, foldListener);
    }

    @Override
    protected void onStop() {
        windowTracker.removeWindowLayoutInfoListener(foldListener);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(usbReceiver);
        stopConnection();
        catalog.close();
        worker.shutdownNow();
        timer.shutdown();
        super.onDestroy();
    }

    private void updateFold(WindowLayoutInfo layout) {
        for (var feature : layout.getDisplayFeatures()) {
            if (feature instanceof FoldingFeature foldingFeature) {
                screen.setFold(foldingFeature);
                return;
            }
        }
        screen.setFold(null);
    }

    private void onPrimaryAction() {
        switch (progress.step()) {
            case PREPARE_REBOOT -> saveProgress(progress.awaitReboot());
            case COMPLETE -> saveProgress(Progress.initial());
            default -> connect(true);
        }
    }

    private void connect(boolean allowPermissionRequest) {
        if (isBusy()) {
            return;
        }

        var application = (InstallerApplication) getApplication();
        if (application.testConnections != null) {
            try {
                startConnection(application.testConnections.open());
            } catch (IOException error) {
                fail(error.getMessage());
            }
            return;
        }

        if (usbManager == null) {
            fail("Телефон не предоставил доступ к USB Host.");
            return;
        }

        List<UsbDevice> devices = KadbUsb.INSTANCE.devices(usbManager);
        if (devices.isEmpty()) {
            if (allowPermissionRequest) {
                fail("ADB-устройство не найдено. Проверьте OTG, кабель и отладку на ГУ.");
            }
            return;
        }
        if (devices.size() != 1) {
            if (allowPermissionRequest) {
                fail("Обнаружено несколько ADB-устройств. Оставьте подключённым только ГУ.");
            }
            return;
        }

        UsbDevice device = devices.get(0);
        if (usbManager.hasPermission(device)) {
            try {
                startConnection(new UsbProbe(this, device, timer));
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not open USB connection", error);
                fail("Не удалось открыть интерфейс ADB. Проверьте подключение и повторите шаг.");
            }
        } else if (allowPermissionRequest) {
            requestPermission(device);
        } else {
            connectionStatus = "ГУ появилось на USB. Нажмите кнопку продолжения, чтобы дать доступ.";
            render();
        }
    }

    private void requestPermission(UsbDevice device) {
        var intent = new Intent(USB_PERMISSION).setPackage(getPackageName())
                .putExtra(USB_REQUEST_ID, ++permissionRequestId);
        int flags = PendingIntent.FLAG_CANCEL_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }

        pendingPermission = PendingIntent.getBroadcast(this, 0, intent, flags);
        pendingDeviceName = device.getDeviceName();
        connectionStatus = "Подтвердите доступ к USB на телефоне.";
        render();
        try {
            usbManager.requestPermission(device, pendingPermission);
        } catch (RuntimeException error) {
            clearPendingPermission();
            Log.w(TAG, "USB permission request failed", error);
            fail("Не удалось запросить доступ к USB. Проверьте кабель и повторите шаг.");
        }
    }

    private void onUsbPermission(Intent result) {
        if (pendingPermission == null || result.getIntExtra(USB_REQUEST_ID, -1) != permissionRequestId) {
            return;
        }
        UsbDevice grantedDevice = usbDeviceExtra(result);
        String deviceName = pendingDeviceName;
        if (grantedDevice != null && !deviceName.equals(grantedDevice.getDeviceName())) {
            return;
        }

        clearPendingPermission();
        UsbDevice currentDevice = usbManager.getDeviceList().get(deviceName);
        if (currentDevice == null) {
            fail("ГУ отсоединилось. Дождитесь его появления и повторите шаг.");
        } else if (result.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && usbManager.hasPermission(currentDevice)) {
            connect(true);
        } else {
            fail("Доступ к USB не выдан. Можно запросить его снова.");
        }
    }

    private void onUsbDetached(UsbDevice device) {
        if (device == null) {
            return;
        }
        if (device.getDeviceName().equals(pendingDeviceName)) {
            clearPendingPermission();
            fail("ГУ отсоединилось. Дождитесь его появления и повторите шаг.");
        } else if (activeConnection != null && activeConnection.matches(device)) {
            activeConnection.onDetach();
        }
    }

    @SuppressWarnings("deprecation")
    private UsbDevice usbDeviceExtra(Intent intent) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)
                : intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    private void clearPendingPermission() {
        if (pendingPermission != null) {
            pendingPermission.cancel();
            pendingPermission = null;
            pendingDeviceName = null;
        }
    }

    private void startConnection(HeadUnitConnection connection) {
        synchronized (journalLock) {
            activeConnection = connection;
        }
        connectionStatus = "Проверяем ADB. Подтвердите запрос отладки на ГУ, если он появится.";
        render();

        Progress start = progress;
        worker.execute(() -> {
            String failure = null;
            try (connection) {
                UsbWorkflow.run(start, connection, next -> saveFromWorker(connection, next));
            } catch (InterruptedIOException stopped) {
                // The old worker no longer owns the session journal.
            } catch (Exception error) {
                Log.w(TAG, "ADB session interrupted", error);
                failure = error instanceof IOException ? error.getMessage() : "Не удалось выполнить шаг ADB.";
            }
            String sessionFailure = failure;
            runOnUiThread(() -> finishConnection(connection, sessionFailure));
        });
    }

    private void saveFromWorker(HeadUnitConnection connection, Progress next) throws IOException {
        synchronized (journalLock) {
            if (activeConnection != connection) {
                throw new InterruptedIOException("Session stopped");
            }
            store.save(next);
        }
        runOnUiThread(() -> {
            if (activeConnection == connection) {
                progress = next;
                connectionStatus = null;
                render();
            }
        });
    }

    private void finishConnection(HeadUnitConnection connection, String failure) {
        if (activeConnection != connection) {
            return;
        }
        synchronized (journalLock) {
            activeConnection = null;
        }
        connectionStatus = null;
        if (failure != null) {
            fail(failure);
        } else {
            render();
        }
    }

    private void stopConnection() {
        clearPendingPermission();
        synchronized (journalLock) {
            if (activeConnection != null) {
                activeConnection.requestStop();
                activeConnection = null;
            }
        }
    }

    private void stopSession() {
        stopConnection();
        saveProgress(Progress.initial());
        if (progress.status() != Status.FAILED) {
            connectionStatus = "Проверка остановлена. Можно начать заново.";
            render();
        }
    }

    private void fail(String message) {
        saveProgress(progress.failed(message));
    }

    private void saveProgress(Progress next) {
        connectionStatus = null;
        try {
            store.save(next);
            progress = next;
        } catch (IOException error) {
            progress = progress.failed(error.getMessage());
        }
        render();
    }

    private boolean isBusy() {
        return activeConnection != null || pendingPermission != null;
    }

    private void render() {
        boolean busy = isBusy();
        Step step = progress.step();
        boolean failed = progress.status() == Status.FAILED && !busy;
        boolean canStop = busy || (step != Step.COMPLETE && (step != Step.IDENTIFY || failed));
        String title = failed ? "Шаг приостановлен" : step.label;
        String message = connectionStatus == null ? progress.message() : connectionStatus;
        String action = "Продолжить";

        if (!failed) {
            switch (step) {
                case IDENTIFY -> {
                    title = "Подключение по USB";
                    if (!busy) {
                        message = "Включите USB-отладку на ГУ и подключите его к телефону через OTG-переходник.";
                    }
                    action = "Проверить подключение";
                }
                case PREPARE_REBOOT -> action = "Проверить переподключение";
                case VERIFY_REBOOT -> {
                    title = "Ожидание перезагрузки ГУ";
                    if (!busy) {
                        message = "Перезагрузите ГУ штатным способом и нажмите кнопку после загрузки Android.";
                    }
                    action = "ГУ загрузилось — продолжить";
                }
                case COMPLETE -> action = "К началу";
                default -> { }
            }
        }

        screen.showStep(title, message, failed ? "Повторить шаг" : action, busy, canStop);
        screen.showProgress(progress, connectionStatus, step == Step.IDENTIFY && !busy && !failed);
    }
}
