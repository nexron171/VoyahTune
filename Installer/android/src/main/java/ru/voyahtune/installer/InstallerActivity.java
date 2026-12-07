package ru.voyahtune.installer;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import androidx.core.util.Consumer;
import androidx.core.content.FileProvider;
import androidx.core.view.OneShotPreDrawListener;
import androidx.window.java.layout.WindowInfoTrackerCallbackAdapter;
import androidx.window.layout.FoldingFeature;
import androidx.window.layout.WindowInfoTracker;
import androidx.window.layout.WindowLayoutInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

import static ru.voyahtune.installer.NativeInstaller.object;

public final class InstallerActivity extends Activity {
    private static final String USB_PERMISSION = "ru.voyahtune.installer.INSTALLER_USB_PERMISSION";
    private static final String DEFAULT_CATALOG = BuildConfig.DEFAULT_CATALOG_URL;
    private static final DateTimeFormatter ENGINEERING_DATE = DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.ROOT);
    private static final int PICK_ZIP = 1;
    private static final int EXPORT_REPORT = 2;
    private static final long ARCHIVE_LIMIT = 2L * 1024 * 1024 * 1024;
    private static final int BACKGROUND = Color.rgb(11, 19, 26);
    private static final int SURFACE = Color.rgb(20, 33, 43);
    private static final int CONTROL = Color.rgb(29, 46, 58);
    private static final int PROGRESS_FILL = Color.rgb(36, 74, 73);
    private static final int OUTLINE = Color.rgb(53, 71, 84);
    private static final int FOREGROUND = Color.rgb(237, 247, 249);
    private static final int SECONDARY = Color.rgb(171, 190, 201);
    private static final int ACCENT = Color.rgb(123, 231, 207);
    private static final int ACCENT_INK = Color.rgb(7, 42, 38);
    private static final int WARNING = Color.rgb(255, 186, 152);

    private enum Page { RELEASE, USB, OPTIONS, OPERATION }

    private enum ButtonStyle { PRIMARY, SECONDARY, QUIET, WARNING }

    private enum StepState {
        WAITING("Ожидает", SECONDARY), RUNNING("Выполняется", ACCENT), DONE("Готово", ACCENT),
        PAUSED("Требует внимания", WARNING), STOPPED("Остановлен", WARNING);

        final String label;
        final int color;

        StepState(String label, int color) {
            this.label = label;
            this.color = color;
        }
    }

    private record StepIndicator(View row, TextView label, ProgressBar spinner) {}

    private record ArchiveProgress(String label, int percent) {
        String status() {
            return percent < 0 ? label : label + " · " + percent + "%";
        }
    }

    private interface Work {
        Object perform() throws Exception;
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Consumer<WindowLayoutInfo> foldListener = this::onFold;
    private final Map<String, StepState> steps = new LinkedHashMap<>();
    private final Map<String, StepIndicator> stepIndicators = new LinkedHashMap<>();
    private final BroadcastReceiver permissions = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (pendingPermission == null || intent.getIntExtra("requestId", -1) != permissionId) {
                return;
            }
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            clearPermission();
            if (!granted) {
                message = "Доступ к USB не выдан. Подключите ГУ и повторите проверку.";
                render();
            } else if (device == null || !usbManager.hasPermission(device)) {
                message = "USB-подключение изменилось. Подключите исходное ГУ и повторите проверку.";
                render();
            } else if (waitingForUsb) {
                resumeConnection();
            } else if (page == Page.USB) {
                loadDevicePlan(device);
            }
        }
    };

    private UsbManager usbManager;
    private AndroidAdbTransport adb;
    private NativeInstaller core;
    private WindowInfoTrackerCallbackAdapter windowTracker;
    private PendingIntent pendingPermission;
    private InstallerSplashView launchSplash;
    private FrameLayout pageHost;
    private FrameLayout content;
    private FrameLayout outgoingPage;
    private ImageButton backButton;
    private TextView navigationTitle;
    private Runnable unregisterBack;
    private LinearLayout mainRegion;
    private LinearLayout operationOverview;
    private LinearLayout mainFooter;
    private ScrollView mainPane;
    private ScrollView detailsPane;
    private LinearLayout mainColumn;
    private LinearLayout detailsColumn;
    private TextView liveMessage;
    private ProgressBar archiveProgressBar;
    private LinearLayout operationSteps;
    private ProgressBar operationProgress;
    private TextView activeCommand;
    private Button catalogShortcut;
    private FoldingFeature fold;
    private Page page = Page.RELEASE;
    private JSONObject catalog;
    private JSONObject selected;
    private JSONObject plan;
    private JSONObject choices;
    private String action = "install";
    private String dns = "keep";
    private boolean restoreSound;
    private boolean fakeAccount;
    private boolean disableNavigation;
    private boolean restoreCunba;
    private boolean busy;
    private boolean operationActive;
    private boolean stoppingOperation;
    private boolean waitingForUsb;
    private boolean canUploadLog;
    private boolean operationCompleted;
    private volatile int generation;
    private volatile int workerGeneration;
    private volatile boolean stopped;
    private int permissionId;
    private String reportPath;
    private String logPath;
    private String logReportPath;
    private String exportPath;
    private String failureCode;
    private String latestStepId;
    private String commandStatus = "";
    private String message = "";
    private ArchiveProgress archiveProgress;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        usbManager = getSystemService(UsbManager.class);
        adb = new AndroidAdbTransport(this, this::onConnectionLost);
        core = new NativeInstaller(this, adb, this::onCoreEvent);
        var filter = new IntentFilter(USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(permissions, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(permissions, filter);
        }

        restoreSelection();
        reportPath = getPreferences(MODE_PRIVATE).getString("lastReport", null);
        logPath = getPreferences(MODE_PRIVATE).getString("lastLog", null);
        logReportPath = getPreferences(MODE_PRIVATE).getString("lastLogReport", null);
        var root = stack();
        root.setBackgroundColor(BACKGROUND);
        root.addView(navigationBar(), new LinearLayout.LayoutParams(-1, -2));
        pageHost = new FrameLayout(this) {
            @Override
            public boolean onInterceptTouchEvent(MotionEvent event) {
                return outgoingPage != null || super.onInterceptTouchEvent(event);
            }
        };
        root.addView(pageHost, new LinearLayout.LayoutParams(-1, 0, 1));
        createPageContent();
        setInstallerContent(root, saved == null && !core.usesMockAdb());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            OnBackInvokedCallback callback = this::navigateBack;
            var dispatcher = getOnBackInvokedDispatcher();
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            unregisterBack = () -> dispatcher.unregisterOnBackInvokedCallback(callback);
        }
        windowTracker = new WindowInfoTrackerCallbackAdapter(WindowInfoTracker.getOrCreate(this));
        render();
        if (!core.usesMockAdb()) {
            loadCatalog();
        }
    }

    private void setInstallerContent(View root, boolean launching) {
        if (!launching || !ValueAnimator.areAnimatorsEnabled()) {
            setContentView(root);
            return;
        }

        var layers = new FrameLayout(this);
        var splash = new InstallerSplashView(this);
        launchSplash = splash;
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        layers.addView(root, new FrameLayout.LayoutParams(-1, -1));
        layers.addView(splash, new FrameLayout.LayoutParams(-1, -1));
        setContentView(layers);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSplashScreen().setOnExitAnimationListener(view -> view.remove());
        }
        OneShotPreDrawListener.add(splash, () -> {
            if (launchSplash == splash) {
                splash.start(this::dismissLaunchSplash);
            }
        });
    }

    private void dismissLaunchSplash() {
        InstallerSplashView splash = launchSplash;
        launchSplash = null;
        if (splash != null && splash.getParent() instanceof FrameLayout layers) {
            layers.removeView(splash);
            layers.getChildAt(0).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        }
    }

    private void createPageContent() {
        content = new FrameLayout(this);
        content.setBackgroundColor(BACKGROUND);
        content.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (view == content && (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)) {
                view.post(this::arrangePanes);
            }
        });
        mainPane = new ScrollView(this);
        detailsPane = new ScrollView(this);
        mainPane.setVerticalScrollBarEnabled(false);
        detailsPane.setVerticalScrollBarEnabled(false);
        mainPane.setFillViewport(true);
        detailsPane.setFillViewport(true);
        mainColumn = column();
        detailsColumn = column();
        mainPane.addView(mainColumn);
        detailsPane.addView(detailsColumn);
        mainRegion = stack();
        operationOverview = stack();
        operationOverview.setPadding(dp(22), dp(12), dp(22), dp(4));
        mainRegion.addView(operationOverview, new LinearLayout.LayoutParams(-1, -2));
        mainFooter = new LinearLayout(this);
        mainFooter.setGravity(Gravity.CENTER_VERTICAL);
        mainFooter.setPadding(dp(22), dp(9), dp(22), dp(12));
        mainFooter.setBackgroundColor(BACKGROUND);
        mainRegion.addView(mainPane, new LinearLayout.LayoutParams(-1, 0, 1));
        mainRegion.addView(mainFooter, new LinearLayout.LayoutParams(-1, -2));
        content.addView(mainRegion);
        content.addView(detailsPane);
        pageHost.addView(content, new FrameLayout.LayoutParams(-1, -1));
    }

    @Override
    protected void onStart() {
        super.onStart();
        windowTracker.addWindowLayoutInfoListener(this, this::runOnUiThread, foldListener);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (page == Page.USB) {
            render();
        }
    }

    @Override
    protected void onStop() {
        dismissLaunchSplash();
        windowTracker.removeWindowLayoutInfoListener(foldListener);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        generation++;
        stopped = true;
        if (unregisterBack != null) {
            unregisterBack.run();
        }
        finishPageTransition();
        unregisterReceiver(permissions);
        clearPermission();
        NativeInstaller.cancel();
        adb.close();
        worker.shutdownNow();
        super.onDestroy();
    }

    private void runWork(String description, Work operation, java.util.function.Consumer<Object> completed) {
        runWork(description, operation, completed, false);
    }

    private void runWork(String description, Work operation, java.util.function.Consumer<Object> completed,
                         boolean showArchiveProgress) {
        if (busy) {
            return;
        }
        busy = true;
        stopped = false;
        int started = ++generation;
        message = description;
        archiveProgress = showArchiveProgress ? new ArchiveProgress(description, -1) : null;
        failureCode = null;
        render();
        if (archiveProgressBar != null) {
            View status = (View) archiveProgressBar.getParent();
            OneShotPreDrawListener.add(status, () -> status.requestRectangleOnScreen(
                    new Rect(0, 0, status.getWidth(), status.getHeight()), false));
        }
        worker.execute(() -> {
            Object result = null;
            String error = null;
            String code = null;
            try {
                adb.begin();
                if (generation == started && !stopped) {
                    workerGeneration = started;
                    result = operation.perform();
                }
            } catch (Exception failure) {
                android.util.Log.w("VoyahTuneInstaller", description, failure);
                error = failure.getMessage() == null ? "Не удалось завершить действие." : failure.getMessage();
                if (failure instanceof NativeInstaller.Failure nativeFailure) {
                    code = nativeFailure.code;
                }
            }
            Object value = result;
            String failure = error;
            String resultCode = code;
            runOnUiThread(() -> {
                if (started != generation || isDestroyed()) {
                    return;
                }
                if (stoppingOperation) {
                    resetToRelease();
                    return;
                }
                busy = false;
                operationActive = false;
                waitingForUsb = false;
                archiveProgress = null;
                message = failure == null ? "" : failure;
                failureCode = resultCode;
                FrameLayout renderedPage = content;
                if (failure == null) {
                    completed.accept(value);
                }
                if (content == renderedPage) {
                    render();
                }
            });
        });
    }

    private void call(String description, String operation, JSONObject arguments,
                      java.util.function.Consumer<Object> completed) {
        runWork(description, () -> core.call(operation, arguments), completed);
    }

    private void callOperation(String description, String operation, JSONObject arguments,
                               java.util.function.Consumer<Object> completed) {
        if (!busy) {
            operationActive = true;
            call(description, operation, arguments, completed);
        }
    }

    private void loadCatalog() {
        call("Загружаем каталог…", "catalog", object("refresh", true), value -> catalog = (JSONObject) value);
    }

    private void chooseOnline(String version, boolean refresh) {
        prepareArchive("Загружаем VoyahTune " + version + "…",
                () -> core.call("download", object("version", version, "refresh", refresh)));
    }

    private void prepareArchive(String description, Work operation) {
        runWork(description, operation, value -> {
            select((JSONObject) value);
            readCachedCatalog();
        }, true);
    }

    private void openReleaseLink(String link) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (android.content.ActivityNotFoundException failure) {
            message = "На телефоне нет приложения для открытия ссылки.";
            render();
        }
    }

    private void showReleases() {
        if (detailsColumn.getParent() == mainColumn) {
            mainPane.smoothScrollTo(0, detailsColumn.getTop());
        } else {
            detailsPane.smoothScrollTo(0, 0);
        }
    }

    private void readCachedCatalog() {
        call("Читаем список сохранённых релизов…", "catalog", object("refresh", false), value -> catalog = (JSONObject) value);
    }

    private void select(JSONObject payload) {
        selected = payload;
        getPreferences(MODE_PRIVATE).edit().putString("selection", payload.toString()).apply();
        mainPane.post(() -> mainPane.smoothScrollTo(0, 0));
    }

    private void restoreSelection() {
        String selection = getPreferences(MODE_PRIVATE).getString("selection", null);
        if (selection != null) {
            try {
                JSONObject payload = new JSONObject(selection);
                if (new File(payload.getString("path")).isDirectory()) {
                    selected = payload;
                }
            } catch (org.json.JSONException error) {
                getPreferences(MODE_PRIVATE).edit().remove("selection").apply();
            }
        }
    }

    private void clearSelection() {
        selected = null;
        getPreferences(MODE_PRIVATE).edit().remove("selection").apply();
    }

    private void chooseZip() {
        var intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"});
        startActivityForResult(intent, PICK_ZIP);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        var uri = data.getData();
        if (requestCode == PICK_ZIP) {
            prepareArchive("Проверяем локальный ZIP…", () -> {
                File staging = File.createTempFile("voyahtune-", ".zip", getCacheDir());
                try {
                    try (InputStream input = getContentResolver().openInputStream(uri);
                         var output = new FileOutputStream(staging)) {
                        copy(input, output, ARCHIVE_LIMIT);
                    }
                    return core.call("import", object("path", staging.getPath()));
                } finally {
                    Files.deleteIfExists(staging.toPath());
                }
            });
        } else if (requestCode == EXPORT_REPORT && exportPath != null) {
            String source = exportPath;
            runWork("Сохраняем отчёт…", () -> {
                try (var input = new FileInputStream(source); var output = getContentResolver().openOutputStream(uri)) {
                    copy(input, output, ARCHIVE_LIMIT);
                }
                return null;
            }, value -> message = "Отчёт сохранён.");
        }
    }

    private void copy(InputStream input, OutputStream output, long limit) throws IOException {
        if (input == null || output == null) {
            throw new IOException("Не удалось открыть выбранный файл.");
        }
        byte[] buffer = new byte[65536];
        long length = 0;
        int size;
        while ((size = input.read(buffer)) != -1) {
            if (stopped || workerGeneration != generation) {
                throw new IOException("Операция остановлена.");
            }
            length += size;
            if (length > limit) {
                throw new IOException("Файл превышает допустимый размер.");
            }
            output.write(buffer, 0, size);
        }
    }

    private void catalogSettings() {
        String current = catalog == null ? DEFAULT_CATALOG : catalog.optString("catalogUrl", DEFAULT_CATALOG);
        var address = new EditText(this);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setText(current);
        new AlertDialog.Builder(this).setTitle("Адрес каталога релизов").setView(address)
                .setPositiveButton("Сохранить", (dialog, button) -> setCatalogAddress(address.getText().toString().trim()))
                .setNeutralButton("По умолчанию", (dialog, button) -> setCatalogAddress(DEFAULT_CATALOG))
                .setNegativeButton("Отмена", null).show();
    }

    private void setCatalogAddress(String address) {
        call("Сохраняем адрес…", "set-address", object("address", address), value -> {
            clearSelection();
            catalog = null;
            loadCatalog();
        });
    }

    private JSONObject engineeringCode(LocalDate date) throws IOException {
        return (JSONObject) core.call("engineering-code", object("date", date == null ? null : date.toString()));
    }

    private void chooseEngineeringDate(LocalDate today) {
        new DatePickerDialog(this, (picker, year, month, day) ->
                showEngineeringCode(LocalDate.of(year, month + 1, day)),
                today.getYear(), today.getMonthValue() - 1, today.getDayOfMonth()).show();
    }

    private void showEngineeringCode(LocalDate date) {
        var dialog = new AlertDialog.Builder(this).setTitle("Код инженерного меню");
        try {
            String code = engineeringCode(date).optString("code");
            dialog.setMessage(code + "\n" + ENGINEERING_DATE.format(date) + " · Пекин (UTC+8)");
        } catch (IOException error) {
            dialog.setMessage(error.getMessage());
        }
        dialog.setPositiveButton("Готово", null).show();
    }

    private void diagnose() {
        if (busy || pendingPermission != null) {
            return;
        }
        if (core.usesMockAdb()) {
            call("Проверяем моковый ADB…", "devices", object(), value -> {
                JSONArray devices = (JSONArray) value;
                JSONObject device = devices.length() == 1 ? devices.optJSONObject(0) : null;
                if (device != null) {
                    loadPlan(device.optString("serial"));
                }
            });
            return;
        }
        var devices = adb.devices();
        if (devices.size() != 1) {
            message = devices.isEmpty() ? "ГУ не найдено. Проверьте OTG-кабель и отладку по USB."
                    : "Оставьте подключённым одно головное устройство.";
            render();
            return;
        }
        UsbDevice device = devices.get(0);
        if (!usbManager.hasPermission(device)) {
            requestPermission(device);
            return;
        }

        loadDevicePlan(device);
    }

    private void loadDevicePlan(UsbDevice device) {
        String serial;
        try {
            serial = device.getSerialNumber();
        } catch (SecurityException unavailable) {
            message = "Доступ к USB потерян. Проверьте подключение ГУ.";
            render();
            return;
        }
        if (serial == null || serial.isEmpty()) {
            message = "ГУ не сообщило USB-серийный номер.";
            render();
            return;
        }
        loadPlan(serial);
    }

    private void loadPlan(String serial) {
        call("Проверяем ГУ и готовим план…", "plan",
                object("serial", serial, "action", action, "payloadPath", payloadPath()), value -> {
                    plan = (JSONObject) value;
                    changePage(Page.OPTIONS);
                });
    }

    private void onConnectionLost(String details) {
        int started = workerGeneration;
        runOnUiThread(() -> {
            if (started == generation && !stopped && !isDestroyed()) {
                waitingForUsb = true;
                message = details;
                var devices = adb.devices();
                if (devices.size() == 1 && !usbManager.hasPermission(devices.get(0))) {
                    requestPermission(devices.get(0));
                    return;
                }
                render();
            }
        });
    }

    private void retryUsbStep() {
        var devices = adb.devices();
        if (devices.size() != 1) {
            message = "Подключите исходное ГУ и повторите шаг.";
            render();
            return;
        }
        UsbDevice device = devices.get(0);
        if (usbManager.hasPermission(device)) {
            resumeConnection();
        } else {
            requestPermission(device);
        }
    }

    private void resumeConnection() {
        waitingForUsb = false;
        message = "Восстанавливаем соединение…";
        render();
        adb.retry();
    }

    private void requestPermission(UsbDevice device) {
        int flags = PendingIntent.FLAG_CANCEL_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        var intent = new Intent(USB_PERMISSION).setPackage(getPackageName()).putExtra("requestId", ++permissionId);
        pendingPermission = PendingIntent.getBroadcast(this, 0, intent, flags);
        try {
            usbManager.requestPermission(device, pendingPermission);
            message = "Подтвердите доступ к USB на телефоне.";
        } catch (RuntimeException error) {
            clearPermission();
            message = "Не удалось запросить доступ к USB. Проверьте кабель.";
        }
        render();
    }

    private void clearPermission() {
        if (pendingPermission != null) {
            pendingPermission.cancel();
            pendingPermission = null;
        }
    }

    private String payloadPath() {
        return selected == null ? "" : selected.optString("path");
    }

    private void beginOperation() {
        JSONObject request = plan.optJSONObject("request");
        if (request == null) {
            message = "Сначала проверьте ГУ.";
            render();
            return;
        }
        choices = object("action", action, "serial", request.optString("serial"), "inventoryToken", request.optString("inventoryToken"),
                "dns", dns, "restoreTurnSound", restoreSound, "confirmed", true,
                "options", object("fakeAccount", fakeAccount, "disableChineseNavigation", disableNavigation));
        steps.clear();
        latestStepId = null;
        commandStatus = "";
        reportPath = null;
        changePage(Page.OPERATION);
        executeOperation("apply");
    }

    private void executeOperation(String method) {
        operationCompleted = false;
        callOperation(method.equals("verify") ? "Проверяем готовность VoyahTune…" : "Выполняем операцию…", method,
                object("plan", plan, "choices", choices, "payloadPath", payloadPath(), "restoreCunba", restoreCunba), value -> {
                    rememberReport(((JSONObject) value).optString("reportPath"));
                    operationCompleted = true;
                    message = "Операция завершена.";
                });
    }

    private void resolveConflict(String name, String operation) {
        new AlertDialog.Builder(this).setTitle("Отключить " + name + "?")
                .setMessage("Установщик выполнит штатную процедуру подготовки и может перезагрузить ГУ.")
                .setPositiveButton("Подтвердить", (dialog, button) ->
                        callOperation("Выполняем восстановление…", operation,
                                object("serial", choices.optString("serial"), "payloadPath", payloadPath(), "confirmed", true), value -> {
                                    rememberReport(((JSONObject) value).optString("reportPath"));
                                    plan = null;
                                    changePage(Page.USB, "Готово. Повторите проверку подключения перед установкой.");
                                }))
                .setNegativeButton("Отмена", null).show();
    }

    private void rememberReport(String path) {
        if (!path.isEmpty()) {
            reportPath = path;
            getPreferences(MODE_PRIVATE).edit().putString("lastReport", path).apply();
        }
    }

    private void exportReport(boolean journal) {
        exportPath = journal ? logPath : reportPath;
        var intent = new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_TITLE, journal ? "voyahtune-logs.jsonl" : "voyahtune-report.json");
        startActivityForResult(intent, EXPORT_REPORT);
    }

    private void uploadLog() {
        new AlertDialog.Builder(this).setTitle("Отправить журнал VoyahTune?")
                .setMessage("На сервер VoyahTune будут отправлены журнал операции и относящиеся к ней записи logcat с ГУ.")
                .setPositiveButton("Отправить", (dialog, button) ->
                        call("Отправляем журнал…", "upload-logs", object(), value -> message = "Журнал отправлен."))
                .setNegativeButton("Отмена", null).show();
    }

    private File currentJournal() {
        if (logPath == null || !Objects.equals(reportPath, logReportPath)) {
            return null;
        }
        File journal = new File(logPath);
        return journal.isFile() ? journal : null;
    }

    private void shareLogs() {
        File report = reportPath == null ? null : new File(reportPath);
        File journal = currentJournal();
        runWork("Упаковываем логи установки…", () -> InstallationArchive.create(getCacheDir(), report, journal),
                archive -> {
                    Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".installation-logs", (File) archive);
                    Intent share = new Intent(Intent.ACTION_SEND).setType("application/zip")
                            .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_SUBJECT, "Логи установки VoyahTune")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    share.setClipData(ClipData.newRawUri("Логи установки VoyahTune", uri));
                    startActivity(Intent.createChooser(share, "Поделиться логами установки"));
                });
    }

    private void stopAndReset() {
        if (stoppingOperation) {
            return;
        }
        cancelWork();
        if (operationActive) {
            stoppingOperation = true;
            message = "Останавливаем операцию…";
            commandStatus = "";
            render();
        } else {
            resetToRelease();
        }
    }

    private void cancelWork() {
        stopped = true;
        NativeInstaller.cancel();
        adb.stop();
        clearPermission();
        waitingForUsb = false;
    }

    private void resetToRelease() {
        generation++;
        busy = false;
        operationActive = false;
        stoppingOperation = false;
        archiveProgress = null;
        plan = null;
        choices = null;
        dns = "keep";
        restoreSound = false;
        fakeAccount = false;
        disableNavigation = false;
        restoreCunba = false;
        operationCompleted = false;
        steps.clear();
        latestStepId = null;
        commandStatus = "";
        changePage(Page.RELEASE);
    }

    private void onCoreEvent(JSONObject event) {
        String kind = event.optString("kind", event.optString("type"));
        if (kind.equals("log-available")) {
            JSONObject data = event.optJSONObject("data");
            if (data != null) {
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        return;
                    }
                    logPath = data.optString("logPath");
                    logReportPath = data.isNull("reportPath") ? null : data.optString("reportPath");
                    canUploadLog = true;
                    var preferences = getPreferences(MODE_PRIVATE).edit().putString("lastLog", logPath)
                            .putString("lastLogReport", logReportPath).putString("lastReport", logReportPath);
                    preferences.apply();
                    reportPath = logReportPath;
                    if (!busy) {
                        render();
                    }
                });
            }
            return;
        }
        if (stopped) {
            return;
        }
        int started = workerGeneration;
        if (kind.equals("command-output")) {
            return;
        }
        runOnUiThread(() -> {
            if (generation != started || isDestroyed() || stopped) {
                return;
            }
            String step = event.optString("stepId");
            if (kind.startsWith("step-") && !step.isEmpty() && !step.equals("null")) {
                StepState state = switch (kind) {
                    case "step-started" -> StepState.RUNNING;
                    case "step-completed" -> StepState.DONE;
                    case "step-failed", "step-paused" -> StepState.PAUSED;
                    case "step-cancelled" -> StepState.STOPPED;
                    default -> null;
                };
                if (state != null) {
                    steps.put(step, state);
                    applyStepState(stepIndicators.get(step), state);
                    updateProgress();
                    latestStepId = step;
                    followLatestStep();
                }
            }
            JSONObject data = event.optJSONObject("data");
            if (kind.startsWith("command-") && page == Page.OPERATION) {
                commandStatus = switch (kind) {
                    case "command-started" -> "Команда ADB выполняется";
                    case "command-finished" -> data != null && data.optInt("exitCode") == 0
                            ? "Команда ADB завершена" : "Команда ADB завершилась с ошибкой";
                    case "command-failed" -> "Связь или выполнение команды ADB прерваны";
                    default -> commandStatus;
                };
                if (activeCommand != null) {
                    activeCommand.setText(commandStatus);
                    activeCommand.setVisibility(View.VISIBLE);
                }
                return;
            }
            if (data != null && kind.equals("plan-confirmed")) {
                plan = data.optJSONObject("plan");
                if (operationSteps != null) {
                    populateSteps(operationSteps);
                    updateProgress();
                    followLatestStep();
                }
            }
            if (data != null && data.has("reportPath")) {
                rememberReport(data.optString("reportPath"));
            }
            if (liveMessage != null && kind.equals("log-upload") && data != null) {
                setStatus("Отправка журнала · " + data.optInt("uploadedChunks") + " из " + data.optInt("totalChunks"));
            } else if (kind.equals("payload-progress") && data != null && archiveProgress != null) {
                updateArchiveProgress(data);
            } else if (liveMessage != null && event.has("message")) {
                setStatus(event.optString("message"));
            }
        });
    }

    private void updateArchiveProgress(JSONObject data) {
        long total = data.optLong("total");
        long bytes = data.optLong("bytes");
        int percent = total > 0 ? (int) (Math.max(0, Math.min(bytes, total)) * 100.0 / total) : -1;
        ArchiveProgress progress = switch (data.optString("stage")) {
            case "download" -> new ArchiveProgress("Скачивание релиза", percent);
            case "retry" -> new ArchiveProgress("Повторяем скачивание", percent);
            case "extract" -> new ArchiveProgress("Распаковка релиза", percent);
            case "verify" -> new ArchiveProgress("Проверяем релиз…", -1);
            case "ready" -> new ArchiveProgress("Релиз готов", 100);
            default -> archiveProgress;
        };
        if (!progress.equals(archiveProgress)) {
            archiveProgress = progress;
            showArchiveProgress();
        }
    }

    private void populateSteps(LinearLayout list) {
        list.removeAllViews();
        stepIndicators.clear();
        JSONArray planSteps = plan == null ? null : plan.optJSONArray("steps");
        if (planSteps == null) {
            return;
        }
        for (int index = 0; index < planSteps.length(); index++) {
            JSONObject step = planSteps.optJSONObject(index);
            if (step == null) {
                continue;
            }
            String id = step.optString("id");
            var item = new LinearLayout(this);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(13), dp(12), dp(13), dp(12));
            item.setBackground(shape(SURFACE, 12, 0));
            var title = text(step.optString("title"), 14, FOREGROUND, true);
            var titleLayout = new LinearLayout.LayoutParams(0, -2, 1);
            titleLayout.rightMargin = dp(8);
            item.addView(title, titleLayout);
            var label = text("", 12, SECONDARY, true);
            label.setMaxWidth(dp(108));
            label.setMinWidth(dp(24));
            label.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
            var spinner = progressSpinner();
            spinner.setContentDescription(StepState.RUNNING.label);
            var indicator = new StepIndicator(item, label, spinner);
            applyStepState(indicator, steps.getOrDefault(id, StepState.WAITING));
            item.addView(label, new LinearLayout.LayoutParams(-2, -2));
            item.addView(spinner, new LinearLayout.LayoutParams(dp(24), dp(24)));
            stepIndicators.put(id, indicator);
            add(list, item);
        }
    }

    private void applyStepState(StepIndicator indicator, StepState state) {
        if (indicator == null) {
            return;
        }
        boolean running = state == StepState.RUNNING;
        boolean completed = state == StepState.DONE;
        indicator.spinner().setVisibility(running ? View.VISIBLE : View.GONE);
        TextView label = indicator.label();
        label.setVisibility(running ? View.GONE : View.VISIBLE);
        label.setText(completed ? "✓" : state.label);
        label.setTextSize(completed ? 20 : 12);
        label.setTextColor(state.color);
        label.setContentDescription(completed ? state.label : null);
    }

    private void updateProgress() {
        if (operationProgress == null) {
            return;
        }
        long finished = stepIndicators.keySet().stream().filter(key -> steps.get(key) == StepState.DONE).count();
        operationProgress.setMax(Math.max(stepIndicators.size(), 1));
        operationProgress.setProgress(operationCompleted ? operationProgress.getMax() : (int) finished);
    }

    private void followLatestStep() {
        StepIndicator indicator = stepIndicators.get(latestStepId);
        if (page != Page.OPERATION || indicator == null) {
            return;
        }
        View row = indicator.row();
        OneShotPreDrawListener.add(row, () -> {
            if (page == Page.OPERATION && stepIndicators.get(latestStepId) == indicator && row.isShown()) {
                row.requestRectangleOnScreen(new Rect(0, 0, row.getWidth(), row.getHeight()), false);
            }
        });
    }

    private void render() {
        mainColumn.removeAllViews();
        detailsColumn.removeAllViews();
        operationOverview.removeAllViews();
        operationOverview.setVisibility(page == Page.OPERATION ? View.VISIBLE : View.GONE);
        mainFooter.removeAllViews();
        mainFooter.setVisibility(View.GONE);
        operationSteps = null;
        operationProgress = null;
        archiveProgressBar = null;
        activeCommand = null;
        catalogShortcut = null;
        stepIndicators.clear();
        updateNavigationBar();
        if (page != Page.OPERATION) {
            renderStages();
        }
        switch (page) {
            case RELEASE -> renderReleases();
            case USB -> renderUsb();
            case OPTIONS -> renderOptions();
            case OPERATION -> renderOperation();
        }
        if (page == Page.RELEASE || page == Page.OPTIONS) {
            addStatus(mainColumn);
        }
        content.post(this::arrangePanes);
    }

    private void renderReleases() {
        add(mainColumn, sectionTitle("Релиз и операция"));
        LinearLayout sourceCard = panel();
        add(sourceCard, text(selected == null ? "Выберите релиз или откройте ZIP."
                : "Выбран VoyahTune " + selected.optString("catalogVersion", selected.optString("version")), 16,
                selected == null ? SECONDARY : ACCENT, true));
        catalogShortcut = button("Выбрать из каталога", !busy && catalog != null, this::showReleases);
        add(sourceCard, catalogShortcut);
        add(sourceCard, button("Открыть локальный ZIP", !busy, this::chooseZip));
        add(mainColumn, sourceCard);

        var actions = radioGroup(new String[]{"Установка", "Удаление"}, action.equals("remove") ? 1 : 0, true,
                index -> {
                    action = index == 0 ? "install" : "remove";
                    render();
                });
        add(mainColumn, actions);
        add(mainColumn, button("Далее", !busy && (selected != null || action.equals("remove")),
                ButtonStyle.PRIMARY, () -> changePage(Page.USB)));
        add(mainColumn, actionsRow(button("Адрес каталога", !busy, ButtonStyle.QUIET, this::catalogSettings),
                button("Обновить список", !busy, ButtonStyle.QUIET, this::loadCatalog)));
        addExportActions();
        if (busy) {
            add(mainColumn, button("Остановить", true, ButtonStyle.WARNING, this::stopAndReset));
        }

        add(detailsColumn, sectionTitle("Релизы"));
        if (catalog != null) {
            JSONObject source = catalog.optJSONObject("catalog");
            JSONArray releases = source == null ? null : source.optJSONArray("releases");
            if (releases != null) {
                String selectedVersion = findSelectedCatalogVersion(releases);
                for (int index = 0; index < releases.length(); index++) {
                    JSONObject release = releases.optJSONObject(index);
                    if (release != null) {
                        add(detailsColumn, releaseCard(release, release.optString("version").equals(selectedVersion)));
                    }
                }
            }
            JSONArray cached = catalog.optJSONArray("cached");
            if (cached != null && cached.length() > 0) {
                add(detailsColumn, text("Сохранённые релизы", 18, FOREGROUND, true));
                for (int index = 0; index < cached.length(); index++) {
                    JSONObject item = cached.optJSONObject(index);
                    if (item != null) {
                        String version = item.optString("version");
                        String path = item.optString("path");
                        LinearLayout cachedCard = panel();
                        boolean matchesSelection = new File(path).getName().equals(selectedArchiveHash());
                        addReleaseHeading(cachedCard, version, 18, matchesSelection);
                        if (!matchesSelection) {
                            add(cachedCard, button("Открыть сохранённый " + version, !busy, () ->
                                    call("Проверяем сохранённый релиз…", "select-cached", object("path", path),
                                            value -> select((JSONObject) value))));
                        }
                        add(cachedCard, button("Удалить из кэша " + version, !busy, ButtonStyle.QUIET, () ->
                                call("Удаляем релиз из кэша…", "delete-cached", object("path", path), value -> {
                                    if (matchesSelection) {
                                        clearSelection();
                                    }
                                    readCachedCatalog();
                                })));
                        add(detailsColumn, cachedCard);
                    }
                }
            }
            String warning = catalog.optString("warning", "");
            if (!warning.isEmpty() && !warning.equals("null")) {
                add(detailsColumn, text(warning, 15, SECONDARY, false));
            }
        }
    }

    private String selectedArchiveHash() {
        // Cached payload directories are named by the SHA-256 of the original ZIP.
        return new File(payloadPath()).getName();
    }

    private String findSelectedCatalogVersion(JSONArray releases) {
        if (selected == null) {
            return null;
        }
        String archiveHash = selectedArchiveHash();
        String catalogVersion = selected.optString("catalogVersion");
        String preferredVersion = selected.optString("catalogVersion", selected.optString("version"));
        String matchingVersion = null;
        int matchingArchives = 0;
        for (int index = 0; index < releases.length(); index++) {
            JSONObject release = releases.optJSONObject(index);
            JSONObject archive = release == null ? null : release.optJSONObject("payload");
            if (archive == null || !archiveHash.equals(archive.optString("sha256"))) {
                continue;
            }
            String version = release.optString("version");
            if (version.equals(preferredVersion)) {
                return version;
            }
            matchingVersion = version;
            matchingArchives++;
        }
        return catalogVersion.isEmpty() && matchingArchives == 1 ? matchingVersion : null;
    }

    private void addReleaseHeading(LinearLayout card, String version, int titleSize, boolean matchesSelection) {
        var title = text(version, titleSize, matchesSelection ? ACCENT : FOREGROUND, true);
        if (!matchesSelection) {
            add(card, title);
            return;
        }

        card.setBackground(shape(SURFACE, 20, ACCENT));
        var heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        var marker = text("✓ Выбран", 14, ACCENT, true);
        marker.setBackground(shape(PROGRESS_FILL, 12, 0));
        marker.setPadding(dp(9), dp(3), dp(9), dp(3));
        var markerLayout = new LinearLayout.LayoutParams(-2, -2);
        markerLayout.setMarginStart(dp(8));
        heading.addView(marker, markerLayout);
        add(card, heading);
    }

    private LinearLayout releaseCard(JSONObject release, boolean matchesSelection) {
        String version = release.optString("version");
        String incompatibility = release.optString("incompatibility");
        String notes = release.optString("notesUrl");
        var card = panel();
        addReleaseHeading(card, version, 22, matchesSelection);
        var payload = release.optJSONObject("payload");
        String published = release.optString("publishedAt");
        if (published.length() >= 10) {
            published = published.substring(0, 10);
        }
        if (payload != null && payload.optLong("size") > 0) {
            String size = String.format(Locale.getDefault(), "%.1f МБ", payload.optLong("size") / 1048576.0);
            published = published.isEmpty() ? size : published + "  ·  " + size;
        }
        if (!published.isEmpty()) {
            add(card, text(published, 13, SECONDARY, false));
        }
        if (!incompatibility.isEmpty()) {
            add(card, text(incompatibility, 14, WARNING, false));
            JSONArray updates = release.optJSONArray("installerUpdates");
            if (updates != null) {
                for (int index = 0; index < updates.length(); index++) {
                    JSONObject update = updates.optJSONObject(index);
                    if (update != null) {
                        add(card, button("Установщик " + update.optString("version"), !busy, ButtonStyle.QUIET,
                                () -> openReleaseLink(update.optString("url"))));
                    }
                }
            }
        } else if (!matchesSelection) {
            add(card, button("Выбрать " + version, !busy, ButtonStyle.SECONDARY, () -> chooseOnline(version, false)));
        }
        var quickActions = new java.util.ArrayList<Button>();
        if (!notes.isEmpty()) {
            var notesButton = button("Что нового", !busy, ButtonStyle.QUIET, () -> openReleaseLink(notes));
            notesButton.setContentDescription("Что нового в " + version);
            quickActions.add(notesButton);
        }
        if (incompatibility.isEmpty()) {
            var refresh = button("Скачать заново", !busy, ButtonStyle.QUIET, () -> chooseOnline(version, true));
            refresh.setContentDescription("Скачать заново " + version);
            quickActions.add(refresh);
        }
        if (!quickActions.isEmpty()) {
            add(card, actionsRow(quickActions.toArray(new Button[0])));
        }
        return card;
    }

    private void renderUsb() {
        var connection = panel();
        add(connection, text("Включите отладку по USB на ГУ и подключите его через OTG-переходник.", 16, SECONDARY, false));
        add(connection, button("Проверить подключение", !busy && pendingPermission == null, ButtonStyle.PRIMARY, this::diagnose));
        addStatus(connection);
        add(mainColumn, connection);
        add(mainColumn, engineeringMenuCard());
        if (busy || pendingPermission != null) {
            add(mainColumn, button("Остановить и вернуться к началу", true, ButtonStyle.WARNING, this::stopAndReset));
        }
        add(detailsColumn, sectionTitle("USB"));
        var usbStatus = panel();
        var devices = adb.devices();
        boolean hasAccess = devices.size() == 1 && usbManager.hasPermission(devices.get(0));
        String status = switch (devices.size()) {
            case 0 -> "Подключите ГУ по USB.";
            case 1 -> hasAccess ? "Доступ к USB-устройству разрешён." : "Устройство обнаружено. Требуется доступ к USB.";
            default -> "Обнаружено несколько USB-устройств. Оставьте подключённым только ГУ.";
        };
        add(usbStatus, text(status, 16, hasAccess ? ACCENT : SECONDARY, true));
        add(detailsColumn, usbStatus);
    }

    private LinearLayout engineeringMenuCard() {
        var card = panel();
        add(card, text("Код инженерного меню", 18, FOREGROUND, true));
        LocalDate today;
        try {
            JSONObject result = engineeringCode(null);
            today = LocalDate.parse(result.optString("date"));
            var code = text(result.optString("code"), 32, ACCENT, true);
            code.setTypeface(Typeface.MONOSPACE);
            code.setTextIsSelectable(true);
            add(card, code);
            add(card, text("Сегодня в Пекине · " + ENGINEERING_DATE.format(today), 14, SECONDARY, false));
        } catch (IOException error) {
            today = LocalDate.now(ZoneOffset.ofHours(8));
            add(card, text("Не удалось рассчитать текущий код.", 14, WARNING, false));
        }
        LocalDate initialDate = today;
        add(card, button("Выбрать другую дату", true, ButtonStyle.QUIET, () -> chooseEngineeringDate(initialDate)));
        return card;
    }

    private void renderOptions() {
        if (plan == null) {
            return;
        }
        if (action.equals("install")) {
            var network = panel();
            add(network, text("Яндекс DNS", 18, FOREGROUND, true));
            add(network, radioGroup(new String[]{"Оставить как есть", "Включить", "Выключить"},
                    dns.equals("on") ? 1 : dns.equals("off") ? 2 : 0, false,
                    index -> dns = new String[]{"keep", "on", "off"}[index]));
            add(mainColumn, network);
            var vehicle = panel();
            add(vehicle, text("Настройки ГУ", 18, FOREGROUND, true));
            add(vehicle, checkBox("Восстановить оригинальный звук поворотников", restoreSound, value -> restoreSound = value));
            if (plan.optBoolean("oemOptionsAvailable")) {
                add(vehicle, checkBox("Включить Fake аккаунт", fakeAccount, value -> fakeAccount = value));
                add(vehicle, text("При наличии мастер-аккаунта или расширенного гостевого аккаунта оставьте этот пункт выключенным.",
                        14, SECONDARY, false));
                add(vehicle, checkBox("Отключить китайскую навигацию", disableNavigation, value -> disableNavigation = value));
            }
            add(mainColumn, vehicle);
        } else if (plan.optBoolean("cunbaRestorationAvailable")) {
            var removal = panel();
            add(removal, checkBox("Восстановить Cunba после удаления", restoreCunba, value -> restoreCunba = value));
            add(mainColumn, removal);
        }
        addOptionsFooter();
        add(detailsColumn, sectionTitle("План операции"));
        JSONArray warnings = plan.optJSONArray("warnings");
        if (warnings != null) {
            for (int index = 0; index < warnings.length(); index++) {
                add(detailsColumn, text(warnings.optString(index), 15, WARNING, false));
            }
        }
        var planList = stack();
        populateSteps(planList);
        add(detailsColumn, planList);
    }

    private void addOptionsFooter() {
        boolean removing = action.equals("remove");
        mainFooter.addView(button(removing ? "Удалить VoyahTune" : "Установить VoyahTune", !busy,
                removing ? ButtonStyle.WARNING : ButtonStyle.PRIMARY, () ->
                        new AlertDialog.Builder(this).setTitle(removing ? "Подтвердите удаление" : "Подтвердите установку")
                                .setMessage("Операция изменит файлы на подключённом головном устройстве.")
                                .setPositiveButton("Продолжить", (dialog, selectedButton) -> beginOperation())
                                .setNegativeButton("Отмена", null).show()), new LinearLayout.LayoutParams(-1, -2));
        mainFooter.setVisibility(View.VISIBLE);
    }

    private void renderOperation() {
        addStatus(operationOverview);
        activeCommand = text(commandStatus, 13, SECONDARY, false);
        activeCommand.setMaxLines(2);
        activeCommand.setEllipsize(TextUtils.TruncateAt.END);
        activeCommand.setVisibility(busy && !commandStatus.isEmpty() ? View.VISIBLE : View.GONE);
        add(operationOverview, activeCommand);
        operationProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        operationProgress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        operationProgress.setProgressBackgroundTintList(ColorStateList.valueOf(CONTROL));
        operationProgress.setContentDescription("Ход операции");
        var progressLayout = new LinearLayout.LayoutParams(-1, dp(9));
        progressLayout.bottomMargin = dp(12);
        operationOverview.addView(operationProgress, progressLayout);

        String stopLabel = stoppingOperation ? "Остановка…" : busy ? "Остановить и вернуться к началу" : "К началу";
        Button stop = button(stopLabel, !stoppingOperation,
                busy ? ButtonStyle.WARNING : ButtonStyle.QUIET, this::stopAndReset);
        if (!busy && (hasReport() || currentJournal() != null)) {
            add(operationOverview, actionsRow(stop,
                    button("Поделиться логами", true, ButtonStyle.PRIMARY, this::shareLogs)));
        } else {
            add(operationOverview, stop);
        }

        if (!busy && ("CUNBA_DETECTED".equals(failureCode) || "CUNBA_ROLLBACK_REQUIRED".equals(failureCode))) {
            add(mainColumn, button("Отключить Cunba", true, () -> resolveConflict("Cunba", "disable-cunba")));
        }
        if (!busy && ("VOYAHTWEAKS_DETECTED".equals(failureCode) || "VOYAHTWEAKS_ROLLBACK_REQUIRED".equals(failureCode))) {
            add(mainColumn, button("Отключить VoyahTweaks", true, () -> resolveConflict("VoyahTweaks", "disable-voyahtweaks")));
        }
        if (!busy && choices != null && action.equals("install") && "READINESS_UNCONFIRMED".equals(failureCode)) {
            add(mainColumn, button("Повторить проверку запуска", true, () -> executeOperation("verify")));
        }
        addExportActions();
        add(detailsColumn, sectionTitle("Шаги операции"));
        operationSteps = stack();
        populateSteps(operationSteps);
        updateProgress();
        add(detailsColumn, operationSteps);
    }

    private boolean hasReport() {
        return reportPath != null && new File(reportPath).isFile();
    }

    private void addExportActions() {
        boolean hasReport = hasReport();
        File journal = currentJournal();
        if (busy || (!hasReport && journal == null)) {
            return;
        }
        var logs = panel();
        add(logs, text(page == Page.RELEASE ? "Логи последней операции" : "Логи операции", 17, FOREGROUND, true));
        if (page == Page.RELEASE) {
            add(logs, button("Поделиться логами", true, this::shareLogs));
        }
        if (hasReport && journal != null) {
            add(logs, actionsRow(button("Сохранить отчёт", true, ButtonStyle.QUIET, () -> exportReport(false)),
                    button("Сохранить журнал", true, ButtonStyle.QUIET, () -> exportReport(true))));
        } else {
            add(logs, button(hasReport ? "Сохранить отчёт" : "Сохранить журнал", true, ButtonStyle.QUIET,
                    () -> exportReport(!hasReport)));
        }
        if (journal != null) {
            if (canUploadLog && !core.usesMockAdb()) {
                add(logs, button("Отправить журнал", true, ButtonStyle.QUIET, this::uploadLog));
            }
        }
        add(mainColumn, logs);
    }

    private void changePage(Page next) {
        changePage(next, "");
    }

    private void changePage(Page next, String status) {
        message = status;
        if (next == page) {
            render();
            return;
        }
        finishPageTransition();
        FrameLayout previous = content;
        int direction = next.ordinal() > page.ordinal() ? 1 : -1;
        if (pageHost.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) {
            direction = -direction;
        }
        page = next;
        createPageContent();
        render();
        if (!ValueAnimator.areAnimatorsEnabled() || pageHost.getWidth() == 0) {
            pageHost.removeView(previous);
            return;
        }
        outgoingPage = previous;
        previous.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        previous.setDescendantFocusability(FrameLayout.FOCUS_BLOCK_DESCENDANTS);
        previous.clearFocus();
        float distance = direction * pageHost.getWidth();
        content.setTranslationX(distance);
        var interpolation = new AccelerateDecelerateInterpolator();
        content.animate().translationX(0).setDuration(220).setInterpolator(interpolation).start();
        previous.animate().translationX(-distance).setDuration(220).setInterpolator(interpolation)
                .withEndAction(() -> {
                    if (outgoingPage == previous) {
                        pageHost.removeView(previous);
                        outgoingPage = null;
                    }
                }).start();
    }

    private void finishPageTransition() {
        if (outgoingPage != null) {
            outgoingPage.animate().cancel();
            pageHost.removeView(outgoingPage);
            outgoingPage = null;
        }
        if (content != null) {
            content.animate().cancel();
            content.setTranslationX(0);
        }
    }

    @Override
    public void onBackPressed() {
        navigateBack();
    }

    private void navigateBack() {
        dismissLaunchSplash();
        if (operationActive) {
            return;
        }
        if (page == Page.RELEASE) {
            moveTaskToBack(false);
            return;
        }
        if (busy || pendingPermission != null) {
            generation++;
            cancelWork();
            busy = false;
        }
        if (page == Page.OPERATION) {
            steps.clear();
            latestStepId = null;
            operationCompleted = false;
            commandStatus = "";
        }
        Page previous = switch (page) {
            case RELEASE, USB -> Page.RELEASE;
            case OPTIONS -> Page.USB;
            case OPERATION -> Page.OPTIONS;
        };
        changePage(previous);
    }

    private LinearLayout navigationBar() {
        var header = stack();
        header.setBackgroundColor(BACKGROUND);
        var row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPaddingRelative(dp(8), dp(4), dp(22), dp(4));
        backButton = new ImageButton(this);
        backButton.setImageResource(R.drawable.installer_back);
        backButton.setImageTintList(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{OUTLINE, FOREGROUND}));
        backButton.setBackground(new RippleDrawable(ColorStateList.valueOf(0x337CE7CF), null,
                shape(Color.WHITE, 24, 0)));
        backButton.setContentDescription("Назад");
        backButton.setOnClickListener(view -> navigateBack());
        row.addView(backButton, new LinearLayout.LayoutParams(dp(48), dp(48)));
        navigationTitle = text("", 21, FOREGROUND, true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            navigationTitle.setAccessibilityHeading(true);
        }
        row.addView(navigationTitle, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(row, new LinearLayout.LayoutParams(-1, -2));
        var divider = new View(this);
        divider.setBackgroundColor(OUTLINE);
        header.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        return header;
    }

    private void updateNavigationBar() {
        boolean atStart = page == Page.RELEASE;
        backButton.setVisibility(atStart ? View.GONE : View.VISIBLE);
        backButton.setEnabled(!operationActive);
        navigationTitle.setPaddingRelative(dp(atStart ? 14 : 6), 0, 0, 0);
        navigationTitle.setText(switch (page) {
            case RELEASE -> getString(R.string.app_name);
            case USB -> "Подключение и диагностика";
            case OPTIONS -> action.equals("remove") ? "Параметры удаления" : "Параметры установки";
            case OPERATION -> action.equals("remove") ? "Удаление VoyahTune" : "Установка VoyahTune";
        });
    }

    private void renderStages() {
        var navigation = new LinearLayout(this);
        String[] stages = {"Релиз", "Подключение", "Параметры", "Операция"};
        for (int index = 0; index < stages.length; index++) {
            var segment = stack();
            var rule = new View(this);
            rule.setBackground(shape(index <= page.ordinal() ? ACCENT : OUTLINE, 2, 0));
            var ruleLayout = new LinearLayout.LayoutParams(-1, dp(3));
            ruleLayout.bottomMargin = dp(6);
            segment.addView(rule, ruleLayout);
            var title = text(stages[index], 11, index == page.ordinal() ? ACCENT : SECONDARY, index == page.ordinal());
            title.setMaxLines(2);
            segment.addView(title);
            var segmentLayout = new LinearLayout.LayoutParams(0, -2, index == 1 ? 1.18f : 1f);
            segmentLayout.rightMargin = index < stages.length - 1 ? dp(7) : 0;
            navigation.addView(segment, segmentLayout);
        }
        add(mainColumn, navigation);
    }

    private void addStatus(LinearLayout target) {
        boolean caution = waitingForUsb || failureCode != null;
        liveMessage = text("", 15, caution ? WARNING : operationCompleted ? ACCENT : SECONDARY, true);
        liveMessage.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        liveMessage.setPadding(dp(14), dp(12), dp(14), dp(12));
        if (page == Page.OPERATION) {
            liveMessage.setMaxLines(3);
            liveMessage.setEllipsize(TextUtils.TruncateAt.END);
            if (failureCode != null) {
                liveMessage.setOnClickListener(view -> new AlertDialog.Builder(this).setTitle("Ошибка операции")
                        .setMessage(liveMessage.getText()).setPositiveButton("Закрыть", null).show());
            }
        }
        if (archiveProgress != null) {
            addArchiveStatus(target);
        } else {
            setStatus(message);
            int stroke = caution ? WARNING : 0;
            if (page == Page.USB && (pendingPermission != null || (busy && !waitingForUsb))) {
                addHeadUnitCheckStatus(target, stroke);
            } else {
                liveMessage.setBackground(shape(SURFACE, 12, stroke));
                add(target, liveMessage);
            }
        }
        if (waitingForUsb) {
            add(target, button("Повторить шаг", pendingPermission == null, ButtonStyle.PRIMARY, this::retryUsbStep));
        }
    }

    private ProgressBar progressSpinner() {
        var spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        spinner.setIndeterminateDrawable(getDrawable(R.drawable.installer_progress_ring_animated));
        spinner.setIndeterminate(true);
        return spinner;
    }

    private void addHeadUnitCheckStatus(LinearLayout target, int stroke) {
        var status = new LinearLayout(this);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setBackground(shape(CONTROL, 12, stroke));
        var spinner = progressSpinner();
        spinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        var spinnerLayout = new LinearLayout.LayoutParams(dp(24), dp(24));
        spinnerLayout.setMarginStart(dp(14));
        status.addView(spinner, spinnerLayout);
        status.addView(liveMessage, new LinearLayout.LayoutParams(0, -2, 1));
        add(target, status);
    }

    private void addArchiveStatus(LinearLayout target) {
        var status = new FrameLayout(this);
        status.setBackground(shape(SURFACE, 12, 0));
        status.setClipToOutline(true);
        archiveProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        archiveProgressBar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        archiveProgressBar.setPadding(0, 0, 0, 0);
        archiveProgressBar.setMax(100);
        archiveProgressBar.setProgressDrawable(new ClipDrawable(new ColorDrawable(PROGRESS_FILL),
                Gravity.START, ClipDrawable.HORIZONTAL));
        archiveProgressBar.setIndeterminateDrawable(getDrawable(R.drawable.installer_archive_progress_animated));
        archiveProgressBar.setIndeterminateTintList(ColorStateList.valueOf(PROGRESS_FILL));
        status.addView(archiveProgressBar, new FrameLayout.LayoutParams(-1, -1));
        status.addView(liveMessage, new FrameLayout.LayoutParams(-1, -2));
        showArchiveProgress();
        add(target, status);
    }

    private void showArchiveProgress() {
        setStatus(archiveProgress.status());
        int percent = archiveProgress.percent();
        archiveProgressBar.setIndeterminate(percent < 0);
        if (percent >= 0) {
            archiveProgressBar.setProgress(percent);
        }
    }

    private void setStatus(String status) {
        liveMessage.setText(status);
        liveMessage.setVisibility(status.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private Button button(String name, boolean enabled, Runnable action) {
        return button(name, enabled, ButtonStyle.SECONDARY, action);
    }

    private Button button(String name, boolean enabled, ButtonStyle style, Runnable action) {
        var button = new Button(this);
        button.setText(name);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setStateListAnimator(null);
        button.setMinimumHeight(dp(48));
        button.setMinHeight(dp(48));
        button.setMinWidth(0);
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        int fill = switch (style) {
            case PRIMARY -> ACCENT;
            case SECONDARY -> CONTROL;
            case QUIET -> Color.TRANSPARENT;
            case WARNING -> Color.rgb(61, 40, 37);
        };
        int ink = switch (style) {
            case PRIMARY -> ACCENT_INK;
            case SECONDARY -> FOREGROUND;
            case QUIET -> ACCENT;
            case WARNING -> WARNING;
        };
        var background = new StateListDrawable();
        background.addState(new int[]{-android.R.attr.state_enabled}, shape(SURFACE, 12, 0));
        background.addState(new int[]{}, shape(fill, 12, style == ButtonStyle.SECONDARY ? OUTLINE : 0));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x337CE7CF), background, shape(Color.WHITE, 12, 0)));
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{SECONDARY, ink}));
        button.setEnabled(enabled);
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private CheckBox checkBox(String label, boolean checked, java.util.function.Consumer<Boolean> action) {
        var box = new CheckBox(this);
        box.setText(label);
        styleChoice(box);
        box.setChecked(checked);
        box.setEnabled(!busy);
        box.setOnCheckedChangeListener((button, checkedNow) -> action.accept(checkedNow));
        return box;
    }

    private RadioGroup radioGroup(String[] values, int selectedValue, boolean horizontal,
                                  java.util.function.IntConsumer listener) {
        var group = new RadioGroup(this);
        group.setOrientation(horizontal ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        int[] ids = new int[values.length];
        for (int index = 0; index < values.length; index++) {
            var button = new RadioButton(this);
            ids[index] = View.generateViewId();
            button.setId(ids[index]);
            button.setText(values[index]);
            styleChoice(button);
            var background = new StateListDrawable();
            background.addState(new int[]{android.R.attr.state_checked}, shape(CONTROL, 12, ACCENT));
            background.addState(new int[]{}, shape(horizontal ? SURFACE : Color.TRANSPARENT, 12, horizontal ? OUTLINE : 0));
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x227CE7CF), background, shape(Color.WHITE, 12, 0)));
            button.setPadding(dp(8), dp(3), dp(8), dp(3));
            button.setEnabled(!busy);
            var dimensions = horizontal ? new RadioGroup.LayoutParams(0, -2, 1) : new RadioGroup.LayoutParams(-1, -2);
            dimensions.rightMargin = horizontal && index < values.length - 1 ? dp(8) : 0;
            dimensions.bottomMargin = horizontal || index == values.length - 1 ? 0 : dp(3);
            group.addView(button, dimensions);
        }
        group.check(ids[selectedValue]);
        group.setOnCheckedChangeListener((view, checked) -> {
            for (int index = 0; index < ids.length; index++) {
                if (ids[index] == checked) {
                    listener.accept(index);
                    return;
                }
            }
        });
        return group;
    }

    private void styleChoice(CompoundButton control) {
        control.setTextSize(15);
        control.setMinHeight(dp(43));
        control.setTextColor(FOREGROUND);
        control.setButtonTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{ACCENT, SECONDARY}));
    }

    private TextView text(String value, int size, int color, boolean bold) {
        var text = new TextView(this);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        if (bold) {
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }
        return text;
    }

    private TextView sectionTitle(String value) {
        var heading = text(value, 24, FOREGROUND, true);
        heading.setPadding(0, dp(7), 0, dp(4));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            heading.setAccessibilityHeading(true);
        }
        return heading;
    }

    private GradientDrawable shape(int color, int radius, int stroke) {
        var background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        if (stroke != 0) {
            background.setStroke(dp(1), stroke);
        }
        return background;
    }

    private LinearLayout panel() {
        var panel = stack();
        panel.setBackground(shape(SURFACE, 20, OUTLINE));
        panel.setPadding(dp(14), dp(13), dp(14), dp(7));
        return panel;
    }

    private LinearLayout actionsRow(View... actions) {
        var row = new LinearLayout(this);
        for (int index = 0; index < actions.length; index++) {
            var dimensions = new LinearLayout.LayoutParams(0, -2, 1);
            dimensions.rightMargin = index < actions.length - 1 ? dp(6) : 0;
            row.addView(actions[index], dimensions);
        }
        return row;
    }

    private LinearLayout stack() {
        var column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout column() {
        var column = stack();
        column.setPadding(dp(22), dp(20), dp(22), dp(24));
        return column;
    }

    private void add(LinearLayout target, View child) {
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(8);
        target.addView(child, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void onFold(WindowLayoutInfo information) {
        fold = null;
        for (var feature : information.getDisplayFeatures()) {
            if (feature instanceof FoldingFeature hinge && hinge.isSeparating()) {
                fold = hinge;
                break;
            }
        }
        arrangePanes();
    }

    private void arrangePanes() {
        int width = content.getWidth();
        int height = content.getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        var first = new Rect(0, 0, width, height);
        var second = new Rect();
        if (fold != null) {
            int[] location = new int[2];
            pageHost.getLocationInWindow(location);
            var hinge = new Rect(fold.getBounds());
            hinge.offset(-location[0], -location[1]);
            if (fold.getOrientation() == FoldingFeature.Orientation.VERTICAL && hinge.left > 0 && hinge.right < width) {
                first.right = hinge.left;
                second.set(hinge.right, 0, width, height);
            } else if (fold.getOrientation() == FoldingFeature.Orientation.HORIZONTAL && hinge.top > 0 && hinge.bottom < height) {
                first.bottom = hinge.top;
                second.set(0, hinge.bottom, width, height);
            }
        }
        if (second.isEmpty() && width >= dp(600)) {
            first.right = width / 2;
            second.set(width / 2, 0, width, height);
        }
        if (second.isEmpty()) {
            detailsColumn.setPadding(0, dp(12), 0, 0);
            if (detailsColumn.getParent() != mainColumn) {
                detailsPane.removeView(detailsColumn);
                add(mainColumn, detailsColumn);
            }
            detailsPane.setVisibility(View.GONE);
        } else {
            detailsColumn.setPadding(dp(14), dp(20), dp(22), dp(24));
            if (detailsColumn.getParent() != detailsPane) {
                mainColumn.removeView(detailsColumn);
                detailsPane.addView(detailsColumn);
            }
            detailsPane.setVisibility(View.VISIBLE);
            place(detailsPane, second);
        }
        if (catalogShortcut != null) {
            catalogShortcut.setVisibility(second.isEmpty() ? View.VISIBLE : View.GONE);
        }
        place(mainRegion, first);
        followLatestStep();
    }

    private static void place(View pane, Rect region) {
        var current = (FrameLayout.LayoutParams) pane.getLayoutParams();
        if (current.width != region.width() || current.height != region.height()
                || current.leftMargin != region.left || current.topMargin != region.top) {
            var next = new FrameLayout.LayoutParams(region.width(), region.height(), Gravity.TOP | Gravity.LEFT);
            next.leftMargin = region.left;
            next.topMargin = region.top;
            pane.setLayoutParams(next);
        }
    }
}
