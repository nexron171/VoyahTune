package ru.big.town.anative;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.car.Car;
import android.car.hardware.power.CarPowerManager;
import android.car.hardware.property.CarPropertyManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.Surface;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import ru.big.town.common.CarPlayTarget;
import ru.big.town.common.CarPlayWidgetProtocol;
import ru.big.town.common.QuickActionsProtocol;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class SetModesService extends Service {

    private Messenger clientMessenger;
    private final Map<String, VirtualDisplay> embeddedDisplays = new HashMap<>();
    private final Map<VirtualDisplay, EmbeddedWidgetSurface> embeddedParkedOutputs =
            new HashMap<>();
    private final Map<String, Size> embeddedGridSizes = new HashMap<>();
    private final Map<String, String> embeddedPackages = new HashMap<>();
    private final Map<String, Boolean> embeddedLaunched = new HashMap<>();
    // Время последнего запуска приложения в виджет: задача создаётся не мгновенно, и без этой паузы
    // переподключение Surface сразу после запуска принимало бы живой дисплей за протухший.
    private static final long EMBEDDED_LAUNCH_GRACE_MS = 3_000L;
    private final Map<String, Long> embeddedLaunchAt = new HashMap<>();
    static final int MSG_APPLY_DRIVE_MODES = 1;
    static final int MSG_APPLY_DRIVE_MODES_STAR_BUTTON = 2;
    static final int MSG_RESULT = 4;
    static final int STATE_ON = 6;
    static final int STATE_SHUTDOWN_PREPARE = 7;
    static final int MSG_AUTO_LIGHT_ENABLE =
            10; // включить автосвет (уличный датчик + фолбэк салонный)
    static final int MSG_AUTO_LIGHT_DISABLE = 11; // выключить автосвет
    static final int MSG_LEAVE_CAR = 20; // быстрая активация leave car / power hold
    static final int MSG_APPLY_PEDESTRIAN = 21; // применить звук пешеходов (arg1: 1=заглушить)
    static final int MSG_APPLY_SUSPENSION_MAINTENANCE = 37; // arg1: 1=вкл
    static final int MSG_APPLY_FORCED_EV = 35; // форсированный электрорежим (arg1: 1=вкл)
    static final int MSG_REBOOT = 22; // перезагрузка системы (голова)
    static final int MSG_WASH_MODE = 23; // активация режима мойки
    static final int MSG_FLOATING_BACK = 24; // плавающие Назад/Home (arg1: 1=вкл)
    static final int MSG_FLOATING_BACK_SIDE = 25; // сторона блока (arg1: 0 лево, 1 верх, 2 право)
    static final int MSG_GRANT_INSTALL =
            26; // выдать app-op установки из неизв. источников (data: "pkg")
    static final int MSG_CLOSE_ALL =
            ru.big.town.common.SystemWidgetProtocol
                    .CLEAR; // закрыть все сторонние приложения (forceStopPackage)
    static final int MSG_SET_THEME = 28; // «Выгрузить логи» → share лог-файла
    static final int MSG_SPLIT_LAUNCH_VD = 34; // single → physical WM-clamped task; pair → VD split
    static final int MSG_EMBEDDED_TRANSFER = 38; // перенос/обмен запущенными экземплярами виджетов

    /** Диспетчер задач: forceStopPackage в AMS асинхронный, поэтому список отдаём с задержкой. */
    private static final long TASK_LIST_SETTLE_MS = 600L;

    static final String ACTION_REQUEST_POWER_HOLD_STATUS =
            "ru.big.town.anative.REQUEST_POWER_HOLD_STATUS";
    static final String ACTION_POWER_HOLD_STATUS_UPDATE =
            "ru.big.town.anative.POWER_HOLD_STATUS_UPDATE";
    // Сообщение хосту (RestoreMode), что embedded-виджет теряет задачу приложения: она уезжает
    // на физический экран, и виджет без окна показал бы чёрный квадрат.
    static final String ACTION_EMBEDDED_TASK_LEFT = "ru.big.town.anative.EMBEDDED_TASK_LEFT";
    static final String EXTRA_EMBEDDED_TASK_PKG = "pkg";
    static final String EXTRA_EMBEDDED_TASK_CLOSED = "closed";
    static final String EXTRA_POWER_HOLD_STATUS = "status";
    static final String EXTRA_POWER_HOLD_EXIT_REASON = "exitReason";
    static final String EXTRA_POWER_HOLD_REQUEST_OUTCOME = "requestOutcome";
    private static final String BIND_PERMISSION =
            "ru.big.town.anative.permission.BIND_SET_MODES_SERVICE";
    static final String RESTOREMODE_PKG = "ru.big.town.restoremode";
    static final String RESTOREMODE_MAIN = "ru.big.town.restoremode.MainActivity";
    static final String RESTOREMODE_PASSENGER_MAIN =
            "ru.big.town.restoremode.passenger.PassengerDashboardActivity";
    private static final String RESTOREMODE_CONFIG_SYNC_ACTION =
            "ru.big.town.restoremode.SYNC_SAVED_CONFIG";
    private static final String RESTOREMODE_CONFIG_SYNC_RECEIVER =
            "ru.big.town.restoremode.SavedConfigSyncReceiver";
    static final String TAG = "$$$ SetModesService $$$";
    private static final long CAR_POWER_RECONNECT_DELAY_MS = 5_000L;
    private static final long CAR_POWER_CONNECT_WATCHDOG_MS = 15_000L;
    private static final AtomicBoolean WIFI_STARTUP_IN_PROGRESS = new AtomicBoolean();

    private final VoiceCommandController voiceCommands = new VoiceCommandController(this);
    private ScenarioEngine scenarioEngine;

    /** Живой экземпляр для конфигурационных broadcast-ов; null, когда сервис не запущен. */
    private static volatile SetModesService activeInstance;
    private Messenger quickActionsClient;
    private boolean quickActionsOpen;

    private SuspensionWidgetController suspensionWidget;
    private HeadlightWidgetController headlightWidget;
    private WiperMaintenanceWidgetController wiperMaintenanceWidget;
    private FuelFlapWidgetController fuelFlapWidget;
    private FuelFlapNotifier fuelFlapNotifier;
    private FragranceWidgetController fragranceWidget;
    private RecirculationWidgetController recirculationWidget;
    private BrightnessWidgetController brightnessWidget;
    private EnergyWidgetController energyWidgets;
    private CabinTemperatureController cabinTemperature;
    private CarPlayVehicleController carPlayVehicle;
    private CarPlayAudioController carPlayAudio;
    private ClearAppsController clearApps;

    class IncomingHandler extends Handler {
        @Override
        public void handleMessage(Message msg) {
            switch (msg.what) {
                case ru.big.town.common.QuickActionsProtocol.MODE:
                    handleQuickActionsMode(msg);
                    break;
                case ru.big.town.common.QuickActionsProtocol.EXECUTE:
                    handleQuickActionsExecute(msg);
                    break;
                case ru.big.town.common.QuickControlProtocol.EXECUTE:
                    android.os.Messenger client = msg.replyTo;
                    String action = msg.getData().getString("action", "");
                    QuickControlController.execute(
                            SetModesService.this,
                            action,
                            error -> {
                                if (client == null) return;
                                Message result =
                                        Message.obtain(
                                                null,
                                                ru.big.town.common.QuickControlProtocol.RESULT);
                                result.getData().putString("error", error);
                                try {
                                    client.send(result);
                                } catch (android.os.RemoteException exception) {
                                    Log.w(TAG, "Quick control client disconnected", exception);
                                }
                            });
                    break;
                case ru.big.town.common.CabinTemperatureProtocol.WATCH:
                case ru.big.town.common.CabinTemperatureProtocol.UNWATCH:
                    CabinTemperatureController.get(SetModesService.this).handle(msg);
                    break;
                case ru.big.town.common.BrightnessWidgetProtocol.WATCH:
                case ru.big.town.common.BrightnessWidgetProtocol.UNWATCH:
                case ru.big.town.common.BrightnessWidgetProtocol.SELECT:
                    if (brightnessWidget == null)
                        brightnessWidget = new BrightnessWidgetController(SetModesService.this);
                    brightnessWidget.handle(msg);
                    break;
                case ru.big.town.common.RecirculationWidgetProtocol.WATCH:
                case ru.big.town.common.RecirculationWidgetProtocol.UNWATCH:
                case ru.big.town.common.RecirculationWidgetProtocol.CYCLE:
                    if (recirculationWidget == null) {
                        recirculationWidget =
                                new RecirculationWidgetController(SetModesService.this);
                    }
                    recirculationWidget.handle(msg);
                    break;
                case ru.big.town.common.FragranceWidgetProtocol.WATCH:
                case ru.big.town.common.FragranceWidgetProtocol.UNWATCH:
                case ru.big.town.common.FragranceWidgetProtocol.SCENT:
                case ru.big.town.common.FragranceWidgetProtocol.POWER:
                case ru.big.town.common.FragranceWidgetProtocol.LEVEL:
                case ru.big.town.common.FragranceWidgetProtocol.TIMER:
                    if (fragranceWidget == null) {
                        fragranceWidget = new FragranceWidgetController(SetModesService.this);
                    }
                    fragranceWidget.handle(msg);
                    break;
                case ru.big.town.common.FuelFlapWidgetProtocol.WATCH:
                case ru.big.town.common.FuelFlapWidgetProtocol.UNWATCH:
                case ru.big.town.common.FuelFlapWidgetProtocol.OPEN:
                    if (fuelFlapWidget == null) {
                        fuelFlapWidget = new FuelFlapWidgetController(SetModesService.this);
                    }
                    fuelFlapWidget.handle(msg);
                    break;
                case ru.big.town.common.HeadlightWidgetProtocol.WATCH:
                case ru.big.town.common.HeadlightWidgetProtocol.UNWATCH:
                case ru.big.town.common.HeadlightWidgetProtocol.SELECT:
                    if (headlightWidget == null) {
                        headlightWidget = new HeadlightWidgetController(SetModesService.this);
                    }
                    headlightWidget.handle(msg);
                    break;
                case ru.big.town.common.WiperMaintenanceProtocol.WATCH:
                case ru.big.town.common.WiperMaintenanceProtocol.UNWATCH:
                case ru.big.town.common.WiperMaintenanceProtocol.TOGGLE:
                    if (wiperMaintenanceWidget == null) {
                        wiperMaintenanceWidget =
                                new WiperMaintenanceWidgetController(SetModesService.this);
                    }
                    wiperMaintenanceWidget.handle(msg);
                    break;
                case ru.big.town.common.CarPlayVehicleProtocol.OPEN_PROJECTION:
                    openCarPlayProjection(msg);
                    break;
                case ru.big.town.common.CarPlayVehicleProtocol.CLOSE_PROJECTION:
                    closeCarPlayProjection(msg);
                    break;
                case ru.big.town.common.CarPlayVehicleProtocol.WATCH:
                case ru.big.town.common.CarPlayVehicleProtocol.UNWATCH:
                case ru.big.town.common.CarPlayVehicleProtocol.NAVIGATION:
                case ru.big.town.common.CarPlayAudioProtocol.FOCUS:
                case ru.big.town.common.CarPlayUltraProtocol.SET:
                case ru.big.town.common.CarPlayClimateProtocol.SET:
                    if (carPlayAudio == null)
                        carPlayAudio =
                                new CarPlayAudioController(
                                        SetModesService.this,
                                        ((Anative) getApplication()).navigationMediaDucking());
                    if (carPlayVehicle == null)
                        carPlayVehicle =
                                new CarPlayVehicleController(SetModesService.this, carPlayAudio);
                    carPlayVehicle.handle(msg);
                    break;
                case ru.big.town.common.CarPlayAudioProtocol.QUERY:
                case ru.big.town.common.CarPlayAudioProtocol.SET:
                    if (carPlayAudio == null)
                        carPlayAudio =
                                new CarPlayAudioController(
                                        SetModesService.this,
                                        ((Anative) getApplication()).navigationMediaDucking());
                    carPlayAudio.volumes(msg);
                    break;
                case ru.big.town.common.EnergyWidgetProtocol.WATCH:
                case ru.big.town.common.EnergyWidgetProtocol.UNWATCH:
                case ru.big.town.common.EnergyWidgetProtocol.CONFIGURE:
                    handleEnergyRequest(msg);
                    break;
                case ru.big.town.common.SuspensionWidgetProtocol.WATCH:
                case ru.big.town.common.SuspensionWidgetProtocol.UNWATCH:
                case ru.big.town.common.SuspensionWidgetProtocol.SELECT:
                    handleSuspensionRequest(msg);
                    break;
                case 36: // Signature-protected voice session protocol.
                    try {
                        handleVoiceRequest(msg.getData());
                    } catch (android.os.BadParcelableException e) {
                        // An older client can include its own ResultReceiver subclass.
                        // Reject the unreadable request without crashing the vehicle service.
                        Log.e(TAG, "Invalid voice command parcel; update VoyahTune UI", e);
                    }
                    break;
                case MSG_APPLY_DRIVE_MODES:
                    clientMessenger = msg.replyTo;
                    // MSG_RESULT отправим по ЗАВЕРШЕНИИ цикла применения, чтобы клиент держал
                    // кнопку «Применить» заблокированной всё время отправки.
                    final Messenger replyTo = msg.replyTo;
                    applyModes(() -> notifyApplyDone(replyTo));
                    Log.i(TAG, "handleMessage() MSG_APPLY_DRIVE_MODES");
                    break;
                case MSG_APPLY_DRIVE_MODES_STAR_BUTTON:
                    clientMessenger = msg.replyTo;
                    applyStar(msg.arg1);
                    Log.i(TAG, "handleMessage() MSG_APPLY_DRIVE_MODES_STAR_BUTTON");
                    notifyApplyDone(msg.replyTo);
                    break;

                case MSG_AUTO_LIGHT_ENABLE:
                    Log.i(TAG, "handleMessage() MSG_AUTO_LIGHT_ENABLE");
                    setAutoLightEnabled(true);
                    break;

                case MSG_AUTO_LIGHT_DISABLE:
                    Log.i(TAG, "handleMessage() MSG_AUTO_LIGHT_DISABLE");
                    setAutoLightEnabled(false);
                    break;

                case MSG_LEAVE_CAR:
                    requestPowerHold(msg.arg1 == 1);
                    break;

                case MSG_WASH_MODE:
                    requestWash();
                    break;

                case MSG_FLOATING_BACK:
                    Log.i(TAG, "handleMessage() MSG_FLOATING_BACK arg1=" + msg.arg1);
                    setFloatingBackEnabled(msg.arg1 == 1);
                    break;

                case MSG_FLOATING_BACK_SIDE:
                    Log.i(TAG, "handleMessage() MSG_FLOATING_BACK_SIDE arg1=" + msg.arg1);
                    setFloatingBackSide(msg.arg1);
                    break;

                case MSG_GRANT_INSTALL:
                    {
                        String pkg =
                                (msg.getData() != null) ? msg.getData().getString("pkg") : null;
                        Log.i(
                                TAG,
                                "handleMessage() MSG_GRANT_INSTALL pkg="
                                        + pkg
                                        + " uid="
                                        + msg.arg1);
                        grantInstallPermission(pkg, msg.arg1);
                        break;
                    }

                case MSG_CLOSE_ALL:
                    Log.i(TAG, "handleMessage() MSG_CLOSE_ALL");
                    handleClearRequest(msg);
                    break;

                case MSG_APPLY_PEDESTRIAN:
                    Log.i(TAG, "handleMessage() MSG_APPLY_PEDESTRIAN arg1=" + msg.arg1);
                    final boolean pedestrianDisabled = msg.arg1 == 1;
                    requestPedestrian(pedestrianDisabled);
                    break;

                case MSG_APPLY_SUSPENSION_MAINTENANCE:
                    final boolean maintenance = msg.arg1 == 1;
                    requestMaintenance(maintenance);
                    break;

                case MSG_APPLY_FORCED_EV:
                    Log.i(TAG, "handleMessage() MSG_APPLY_FORCED_EV arg1=" + msg.arg1);
                    final boolean forcedEvEnabled = msg.arg1 == 1;
                    requestForcedEv(forcedEvEnabled);
                    break;

                case MSG_REBOOT:
                    Log.i(TAG, "handleMessage() MSG_REBOOT");
                    rebootSystem();
                    break;

                case MSG_SET_THEME:
                    Log.i(TAG, "handleMessage() MSG_SET_THEME arg1=" + msg.arg1);
                    applyTheme(msg.arg1);
                    break;

                case MSG_SPLIT_LAUNCH_VD:
                    {
                        android.os.Bundle d = msg.getData();
                        String left = (d != null) ? d.getString("left") : null;
                        String right = (d != null) ? d.getString("right") : null;
                        int lDpi = (d != null) ? d.getInt("leftDpi", 0) : 0;
                        int rDpi = (d != null) ? d.getInt("rightDpi", 0) : 0;
                        boolean singleVd = (d != null) && d.getBoolean("singleVd", false);
                        // Изменяемая пропорция: разрешение тянуть делитель, стартовая доля левого
                        // окна и
                        // индекс пресета (по нему хост вернёт новое значение в RestoreMode).
                        boolean resizable = (d != null) && d.getBoolean("resizable", false);
                        float split = (d != null) ? d.getFloat("split", 0f) : 0f;
                        int presetIdx = (d != null) ? d.getInt("presetIdx", -1) : -1;
                        String presetId = (d != null) ? d.getString("presetId", "") : "";
                        Log.i(
                                TAG,
                                "handleMessage() MSG_SPLIT_LAUNCH_VD left="
                                        + left
                                        + " right="
                                        + right
                                        + " ratio="
                                        + msg.arg1
                                        + " lDpi="
                                        + lDpi
                                        + " rDpi="
                                        + rDpi
                                        + " singleVd="
                                        + singleVd
                                        + " resizable="
                                        + resizable
                                        + " split="
                                        + split
                                        + " preset="
                                        + presetIdx
                                        + " presetId="
                                        + presetId);
                        if (d != null && d.getBoolean(CarPlayWidgetProtocol.QUERY, false)) {
                            replyCarPlayWidgets(msg);
                        } else if (d != null && d.getBoolean(CarPlayWidgetProtocol.DETACH, false)) {
                            detachEmbeddedDisplay(d.getString("widgetId", ""));
                        } else if (d != null && d.getBoolean("embeddedRelease", false)) {
                            releaseEmbeddedDisplay(d.getString("widgetId", ""));
                        } else if (d != null && d.getBoolean("embeddedSurface", false)) {
                            Surface surface = d.getParcelable("surface");
                            startEmbeddedDisplay(
                                    d.getString("widgetId", ""),
                                    left,
                                    surface,
                                    d.getInt("width", 0),
                                    d.getInt("height", 0),
                                    lDpi,
                                    d.getSize(CarPlayWidgetProtocol.GRID_SIZE),
                                    d.getBoolean("embeddedRestart", false));
                        } else if (d != null && d.getBoolean("embeddedTouch", false)) {
                            injectEmbeddedTouch(
                                    d.getString("widgetId", ""), d.getParcelable("event"));
                        } else if (CarPlayTarget.isCarPlay(left)
                                && (right == null || right.isEmpty())) {
                            launchTaskApp(left, d != null ? d.getInt("displayId", 0) : 0);
                        } else if (singleVd) {
                            launchSingleApp(left, lDpi);
                        } else if (right == null || right.isEmpty()) {
                            launchFreeformApp(left, lDpi);
                        } else {
                            launchVirtualSplit(
                                    left, right, msg.arg1, lDpi, rDpi, resizable, split, presetIdx,
                                    presetId);
                        }
                        break;
                    }

                case MSG_EMBEDDED_TRANSFER:
                    {
                        android.os.Bundle t = msg.getData();
                        if (t == null) break;
                        if (t.getBoolean("embeddedMove", false)) {
                            moveEmbeddedDisplay(t);
                        } else if (t.getBoolean("embeddedSwap", false)) {
                            swapEmbeddedDisplays(t);
                        }
                        break;
                    }

                case ru.big.town.common.ScenarioProtocol.MSG_RUN:
                    {
                        android.os.Bundle runData = msg.getData();
                        if (scenarioEngine != null && runData != null) {
                            String scenarioId =
                                    runData.getString(ru.big.town.common.ScenarioProtocol.EXTRA_ID);
                            if (runData.getBoolean(
                                    ru.big.town.common.ScenarioProtocol.EXTRA_TEST, false)) {
                                scenarioEngine.testRun(scenarioId);
                            } else {
                                scenarioEngine.runNow(scenarioId);
                            }
                        }
                        break;
                    }

                // Диспетчер задач (RestoreMode): список запущенных сторонних задач и действия по
                // ним.
                case ru.big.town.common.TaskManagerProtocol.REQUEST:
                    Log.i(TAG, "handleMessage() TASK_LIST request");
                    replyTaskList(msg.replyTo);
                    break;

                case ru.big.town.common.TaskManagerProtocol.CLOSE:
                    {
                        String pkg =
                                (msg.getData() != null)
                                        ? msg.getData()
                                                .getString(
                                                        ru.big.town.common.TaskManagerProtocol
                                                                .PACKAGE)
                                        : null;
                        Log.i(TAG, "handleMessage() TASK_CLOSE pkg=" + pkg);
                        // Приложение могло жить в виджетах: их снимаем, иначе следующая отрисовка
                        // главного экрана запустила бы закрытое приложение заново.
                        releaseWidgetInstances(pkg);
                        stopTaskApp(pkg);
                        // Задачи снимаются асинхронно: без паузы закрытое приложение вернётся в
                        // ответе.
                        final android.os.Messenger taskReplyTo = msg.replyTo;
                        mainHandler.postDelayed(
                                () -> replyTaskList(taskReplyTo), TASK_LIST_SETTLE_MS);
                        break;
                    }

                case ru.big.town.common.TaskManagerProtocol.SWITCH:
                    {
                        String pkg =
                                (msg.getData() != null)
                                        ? msg.getData()
                                                .getString(
                                                        ru.big.town.common.TaskManagerProtocol
                                                                .PACKAGE)
                                        : null;
                        if (isWidgetOnlyTask(pkg)) {
                            // Приложение живёт внутри виджета: moveTaskToFront поднял бы его задачу
                            // на
                            // самом VirtualDisplay, и на экране ничего бы не изменилось. Переносим
                            // запуск
                            // на водительский экран: AppDisplayLauncher снимает задачу с дисплея
                            // виджета и
                            // уведомляет хост, чтобы плитка не осталась с мёртвой поверхностью.
                            Log.i(TAG, "handleMessage() TASK_SWITCH pkg=" + pkg + " widget=1");
                            launchTaskApp(pkg);
                        } else {
                            boolean moved = moveTaskToFront(pkg);
                            Log.i(
                                    TAG,
                                    "handleMessage() TASK_SWITCH pkg=" + pkg + " moved=" + moved);
                        }
                        break;
                    }

                case ru.big.town.common.TaskManagerProtocol.PIN:
                    {
                        android.os.Bundle pinData = msg.getData();
                        String pkg =
                                (pinData != null)
                                        ? pinData.getString(
                                                ru.big.town.common.TaskManagerProtocol.PACKAGE)
                                        : null;
                        boolean pinned =
                                pinData != null
                                        && pinData.getBoolean(
                                                ru.big.town.common.TaskManagerProtocol.PINNED,
                                                false);
                        Log.i(TAG, "handleMessage() TASK_PIN pkg=" + pkg + " pinned=" + pinned);
                        pinTaskApp(pkg, pinned);
                        // Ответ сразу: фиксация не трогает задачи, ждать снятия задач не нужно.
                        replyTaskList(msg.replyTo);
                        break;
                    }

                default:
                    Log.i(TAG, "handleMessage() default");
                    super.handleMessage(msg);
            }
        }
    }

    // The Binder handler owns decoding; these operations own Android/OEM side effects.
    protected void applyModes(Runnable completed) {
        ApplyEngine.applyNow(completed);
    }

    protected void applyStar(int preset) {
        worker(1, 100, MSG_APPLY_DRIVE_MODES_STAR_BUTTON, preset);
    }

    protected void handleEnergyRequest(Message request) {
        if (energyWidgets != null) energyWidgets.handle(request);
    }

    protected void handleSuspensionRequest(Message request) {
        if (suspensionWidget == null) suspensionWidget = new SuspensionWidgetController(this);
        suspensionWidget.handle(request);
    }

    protected OemCommandSender.Transport voiceTransport() {
        return VoiceOemTransport.get(this);
    }

    protected void handleVoiceRequest(android.os.Bundle request) {
        voiceCommands.handle(request);
    }

    protected void handleClearRequest(Message request) {
        if (clearApps != null) clearApps.handle(request);
    }

    protected void requestPedestrian(boolean disabled) {
        ApplyEngine.postUserCommand(
                "pedestrian sound", () -> MainActivity.sendPedestrianSoundCommand(disabled));
    }

    protected void requestForcedEv(boolean enabled) {
        ApplyEngine.postUserCommand("forced EV", () -> MainActivity.sendForcedEvCommand(enabled));
    }

    protected void launchSingleApp(String packageName, int dpi) {
        SplitHostActivity.launchSingle(this, packageName, dpi, 0);
    }

    protected void requestPowerHold(boolean enableEngineExtender) {
        Log.i(TAG, "handleMessage() MSG_LEAVE_CAR");
        PowerHoldStatusTracker tracker = powerHoldStatusTracker;
        if (tracker == null) {
            Log.w(TAG, "Power Hold tracker is unavailable");
            return;
        }
        tracker.beginActivation(
                requestGeneration -> {
                    AtomicReference<PowerHoldPolicy.Outcome> outcome =
                            new AtomicReference<>(PowerHoldPolicy.Outcome.TRANSPORT_FAILURE);
                    ApplyEngine.postUserCommand(
                            "power hold",
                            () -> {
                                PowerHoldController controller = powerHoldController;
                                if (controller != null)
                                    outcome.set(controller.activate(enableEngineExtender));
                                Log.i(TAG, "power hold activation outcome=" + outcome.get());
                            },
                            () -> tracker.finishActivation(requestGeneration, outcome.get()));
                });
    }

    protected void requestWash() {
        Log.i(TAG, "handleMessage() MSG_WASH_MODE");
        ApplyEngine.postUserCommand(
                "wash mode",
                () -> {
                    WashModeController controller = washModeController;
                    WashModePolicy.Outcome outcome =
                            controller == null
                                    ? WashModePolicy.Outcome.TRANSPORT_FAILURE
                                    : controller.activate();
                    Log.i(TAG, "wash mode activation outcome=" + outcome);
                });
    }

    /**
     * Активация режима мойки из действия кнопки руля: тот же разовый путь, что у плитки и голоса,
     * на командном потоке ApplyEngine. Используем контроллер живого сервиса, а не новый экземпляр:
     * одноразовый request-бит и его очистка на SCREEN_OFF/SCREEN_ON живут именно в нём ({@link
     * WashModeRequestLease}).
     */
    static void requestWashAction(
            Context context, java.util.function.Consumer<ActionResult> completion) {
        SetModesService service =
                context instanceof SetModesService ? (SetModesService) context : activeInstance;
        WashModeController controller = service == null ? null : service.washModeController;
        ActionResult[] result = {ActionResult.failed("wash", "Не удалось запустить режим мойки")};
        if (controller == null) {
            completion.accept(result[0]);
            return;
        }
        ApplyEngine.postUserCommand(
                "steer wash mode",
                () -> {
                    WashModePolicy.Outcome outcome = controller.activate();
                    result[0] =
                            outcome == WashModePolicy.Outcome.ACCEPTED
                                    ? ActionResult.sent("wash")
                                    : ActionResult.failed(
                                            "wash",
                                            outcome == WashModePolicy.Outcome.NOT_IN_PARK
                                                    ? "Для режима мойки переведите селектор в P"
                                                    : "Не удалось запустить режим мойки");
                },
                () -> completion.accept(result[0]));
    }

    protected void requestMaintenance(boolean maintenance) {
        ApplyEngine.postUserCommand(
                "suspension maintenance",
                () -> {
                    if (MainActivity.sendSuspensionMaintenanceCommand(
                            SetModesService.this, maintenance)) {
                        MainActivity.persistSavedToggle(
                                SetModesService.this, "suspensionMaintenance", maintenance);
                    }
                });
    }

    protected void launchFreeformApp(String left, int lDpi) {
        boolean dpiReloaded =
                SetModesReceiverDynamic.ensureAppDpi(SetModesService.this, left, lDpi);
        Runnable launch =
                () -> SetModesReceiverDynamic.openFreeformApp(SetModesService.this, left, 0);
        if (dpiReloaded) {
            // WIN_RELOAD is asynchronous in system_server; let it clear the DPI cache
            // and reattach the config hook before ActivityRecord is first configured.
            mainHandler.postDelayed(launch, 300L);
        } else {
            launch.run();
        }
    }

    WashModePolicy.Outcome activateVoiceWash() {
        return washModeController == null
                ? WashModePolicy.Outcome.TRANSPORT_FAILURE
                : washModeController.activate();
    }

    void activateVoicePowerHold(
            java.util.function.BooleanSupplier active,
            java.util.function.Consumer<PowerHoldPolicy.Outcome> completed) {
        PowerHoldStatusTracker tracker = powerHoldStatusTracker;
        if (tracker == null) {
            completed.accept(PowerHoldPolicy.Outcome.TRANSPORT_FAILURE);
            return;
        }
        tracker.beginActivation(
                generation -> {
                    AtomicReference<PowerHoldPolicy.Outcome> outcome =
                            new AtomicReference<>(PowerHoldPolicy.Outcome.TRANSPORT_FAILURE);
                    ApplyEngine.postUserCommand(
                            "voice power hold",
                            () -> {
                                if (active.getAsBoolean() && powerHoldController != null)
                                    outcome.set(powerHoldController.activate());
                            },
                            () -> {
                                tracker.finishActivation(generation, outcome.get());
                                completed.accept(outcome.get());
                            });
                });
    }

    boolean isVoiceServiceAction(String action) {
        return action.equals("apply")
                || action.equals("battery_heat")
                || action.equals("close_all")
                || action.equals("reboot")
                || action.startsWith("auto_light:")
                || action.startsWith(ru.big.town.common.ScenarioProtocol.ACTION_RUN_PREFIX);
    }

    void executeVoiceServiceAction(String action, android.os.ResultReceiver reply) {
        try {
            if (action.equals("apply")) {
                ApplyEngine.applyNow(() -> VoiceCommandController.respond(reply, true, null));
                return;
            } else if (action.equals("battery_heat")) {
                sendBroadcast(
                        new Intent(BatteryHeatService.ACTION_BATTERY_HEAT_ACTIVATE)
                                .setPackage(getPackageName()));
            } else if (action.equals("close_all")) closeAllApps();
            else if (action.equals("reboot")) rebootSystem();
            else if (action.startsWith("auto_light:")) {
                boolean enabled = action.endsWith(":on");
                ApplyEngine.postIndependentUserCommand(
                        "voice auto light",
                        () -> {
                            try {
                                AutoLightSettings.set(this, enabled);
                                VoiceCommandController.respond(reply, true, null);
                            } catch (RuntimeException e) {
                                VoiceCommandController.respond(
                                        reply, false, "Не удалось выполнить команду");
                            }
                        });
                return;
            } else if (action.startsWith(ru.big.town.common.ScenarioProtocol.ACTION_RUN_PREFIX)) {
                // Голосовой запуск сценария идёт через движок, а не отдельной CAN-командой.
                String scenarioId =
                        action.substring(
                                ru.big.town.common.ScenarioProtocol.ACTION_RUN_PREFIX.length());
                boolean started = scenarioEngine != null && scenarioEngine.runNow(scenarioId);
                VoiceCommandController.respond(
                        reply, started, started ? null : "Сценарий недоступен");
                return;
            }
            VoiceCommandController.respond(reply, true, null);
        } catch (RuntimeException e) {
            Log.e(TAG, "Voice command failed", e);
            VoiceCommandController.respond(reply, false, "Не удалось выполнить команду");
        }
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("NativePrefs", Context.MODE_PRIVATE);
    }

    /**
     * Вкл/выкл плавающие кнопки Назад/Home. Сам accessibility-сервис остаётся подключённым без
     * оверлея, если он нужен системному действию, назначенному на кнопку руля.
     */
    protected void setFloatingBackEnabled(boolean enable) {
        BackButtonService.setFloatingButtonEnabled(this, enable);
    }

    /**
     * Сторона кнопки: 0 лево, 1 верх, 2 право. При смене оси (верх↔бок) сбрасываем смещение на
     * центр.
     */
    protected void setFloatingBackSide(int side) {
        int old = prefs().getInt("floatingBackSide", BackButtonService.SIDE_LEFT);
        boolean axisChanged =
                (old == BackButtonService.SIDE_TOP) != (side == BackButtonService.SIDE_TOP);
        SharedPreferences.Editor ed = prefs().edit().putInt("floatingBackSide", side);
        if (axisChanged) ed.putInt("floatingBackOffset", -1);
        ed.apply();
        BackButtonService.updatePosition();
    }

    /** Restore removed windows or rebind accessibility without changing the user's overlay flag. */
    private void reassertFloatingBack() {
        if (!prefs().getBoolean("floatingBack", false)
                && !BackButtonService.carPlayNavigationEnabled(this)) return;
        if (BackButtonService.reshow()) {
            Log.i(TAG, "reassertFloatingBack: сервис жив → оверлей пере-показан");
            return;
        }
        Log.i(TAG, "reassertFloatingBack: сервис не подключён → форс-переустановка a11y");
        BackButtonService.disableForReconnect(this);
        mainHandler.removeCallbacks(navigationAccessibilityRestoreRunnable);
        mainHandler.postDelayed(navigationAccessibilityRestoreRunnable, 800);
    }

    // Автозапуск RestoreMode: дебаунс, чтобы серия wake-состояний подряд не открывала окно
    // повторно.
    // ВАЖНО: инициализация «давно», иначе near-boot (elapsedRealtime мал) первый запуск блокируется
    // дебаунсом.
    private long lastAutoLaunch = Long.MIN_VALUE / 2;
    private long lastPassengerAutoLaunch = Long.MIN_VALUE / 2;
    private long lastMediaAutoLaunch = Long.MIN_VALUE / 2;
    private static final long AUTO_LAUNCH_DEBOUNCE_MS = 60_000L;

    /** На пробуждении: если включён «Автозапуск VoyahTune», открываем RestoreMode поверх. */
    /**
     * Читает «Автозапуск VoyahTune» из ContentProvider RestoreMode (единый источник, колонка 16).
     */
    private boolean readAutoLaunchFromProvider() {
        try {
            android.database.Cursor c =
                    getContentResolver()
                            .query(
                                    android.net.Uri.parse(
                                            "content://ru.big.town.restoremode.restoremodecontentprovider/"),
                                    null,
                                    null,
                                    null,
                                    null);
            if (c != null) {
                try {
                    if (c.moveToFirst() && c.getColumnCount() > 16) return c.getInt(16) == 1;
                } finally {
                    c.close();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "readAutoLaunchFromProvider: " + e.getMessage());
        }
        return false;
    }

    private boolean readPassengerAutoStartFromProvider() {
        try {
            android.database.Cursor c =
                    getContentResolver()
                            .query(
                                    android.net.Uri.parse(
                                            "content://ru.big.town.restoremode.restoremodecontentprovider/"),
                                    null,
                                    null,
                                    null,
                                    null);
            if (c != null) {
                try {
                    if (c.moveToFirst() && c.getColumnCount() > 41) return c.getInt(41) == 1;
                } finally {
                    c.close();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "readPassengerAutoStartFromProvider: " + e.getMessage());
        }
        return false;
    }

    private void maybeAutoLaunchPassengerDashboard() {
        if (!readPassengerAutoStartFromProvider()) {
            Log.i(TAG, "maybeAutoLaunchPassengerDashboard: disabled — пропуск");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastPassengerAutoLaunch < AUTO_LAUNCH_DEBOUNCE_MS) {
            Log.i(TAG, "maybeAutoLaunchPassengerDashboard: пропуск (дебаунс)");
            return;
        }
        lastPassengerAutoLaunch = now;
        SetModesReceiverDynamic.openPassengerDashboard(this);
    }

    private boolean readMediaAutoStartFromProvider() {
        try {
            android.database.Cursor c =
                    getContentResolver()
                            .query(
                                    android.net.Uri.parse(
                                            "content://ru.big.town.restoremode.restoremodecontentprovider/"),
                                    null,
                                    null,
                                    null,
                                    null);
            if (c != null) {
                try {
                    if (c.moveToFirst() && c.getColumnCount() > 42) return c.getInt(42) == 1;
                } finally {
                    c.close();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "readMediaAutoStartFromProvider: " + e.getMessage());
        }
        return false;
    }

    private void maybeAutoLaunchLastMediaPlayer() {
        if (!readMediaAutoStartFromProvider()) {
            Log.i(TAG, "maybeAutoLaunchLastMediaPlayer: disabled — пропуск");
            return;
        }
        long steeringGeneration = mediaAutoLaunchSteeringGeneration;
        long wakeGeneration = mediaAutoLaunchWakeGeneration;
        if (!SteeringMediaPlayback.allowOrDeferWakePlayback(steeringGeneration, () -> {
            if (wakeGeneration == mediaAutoLaunchWakeGeneration) {
                maybeAutoLaunchLastMediaPlayer();
            }
        })) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastMediaAutoLaunch < AUTO_LAUNCH_DEBOUNCE_MS) {
            Log.i(TAG, "maybeAutoLaunchLastMediaPlayer: пропуск (дебаунс)");
            return;
        }
        lastMediaAutoLaunch = now;
        MediaPlayerAutostart.launchLastPlayer(this, mainHandler,
                retry -> wakeGeneration == mediaAutoLaunchWakeGeneration
                        && SteeringMediaPlayback.allowOrDeferWakePlayback(steeringGeneration, () -> {
                            if (wakeGeneration == mediaAutoLaunchWakeGeneration
                                    && readMediaAutoStartFromProvider()) {
                                retry.run();
                            }
                        }));
    }

    private void maybeAutoLaunchRestoreMode() {
        if (!readAutoLaunchFromProvider()) {
            Log.i(TAG, "maybeAutoLaunchRestoreMode: autoLaunch=false — пропуск");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastAutoLaunch < AUTO_LAUNCH_DEBOUNCE_MS) {
            Log.i(TAG, "maybeAutoLaunchRestoreMode: пропуск (дебаунс)");
            return;
        }
        lastAutoLaunch = now;
        try {
            Intent i = new Intent();
            i.setClassName(RESTOREMODE_PKG, RESTOREMODE_MAIN);
            // Direct start + fullScreenIntent — два fallback-пути одной операции. Reuse
            // гарантирует,
            // что второй delivery не создаст ещё один MainActivity/bind поверх уже открытого.
            i.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);

            // Прямой запуск (Native — priv-app с START_ACTIVITIES_FROM_BACKGROUND).
            try {
                startActivity(i, ru.big.town.common.DashboardTarget.options(0));
            } catch (Exception ignored) {
            }

            // + fullScreenIntent: на кастомной мультидисплейной ROM прямой запуск из фона не
            // выводится на передний план (лаунчер держит home). fullScreenIntent система
            // показывает принудительно (как входящий звонок), обходя приоритет home.
            String CH = "autolaunch_channel";
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(
                        new NotificationChannel(
                                CH, "Автозапуск VoyahTune", NotificationManager.IMPORTANCE_HIGH));
                android.app.PendingIntent pendingIntent =
                        android.app.PendingIntent.getActivity(
                                this,
                                0,
                                i,
                                android.app.PendingIntent.FLAG_IMMUTABLE
                                        | android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                                ru.big.town.common.DashboardTarget.options(0));
                Notification n =
                        new NotificationCompat.Builder(this, CH)
                                .setSmallIcon(R.drawable.ic_launcher_foreground)
                                .setContentTitle("VoyahTune")
                                .setContentText("Открытие приложения")
                                .setPriority(NotificationCompat.PRIORITY_HIGH)
                                .setCategory(NotificationCompat.CATEGORY_CALL)
                                .setFullScreenIntent(pendingIntent, true)
                                .setAutoCancel(true)
                                .setOngoing(false)
                                .build();
                nm.notify(4242, n);
                // Через 3с снимаем нотификацию — она нужна только как триггер fullScreenIntent.
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .postDelayed(
                                () -> {
                                    try {
                                        nm.cancel(4242);
                                    } catch (Exception ignored) {
                                    }
                                },
                                3000);
            }
            Log.i(TAG, "maybeAutoLaunchRestoreMode: RestoreMode запущен (+fullScreenIntent)");
        } catch (Exception e) {
            Log.e(TAG, "maybeAutoLaunchRestoreMode failed: " + e.getMessage());
        }
    }

    /**
     * Выдаёт приложению право «установка из неизвестных источников» — app-op
     * REQUEST_INSTALL_PACKAGES (код 66) = MODE_ALLOWED. Требует MANAGE_APP_OPS_MODES
     * (signature|privileged) — есть у Native как priv-app. setMode вызываем рефлексией
     * (метод @SystemApi/@hide; priv-app освобождён от hidden-api ограничений).
     */
    protected void grantInstallPermission(String pkg, int uidHint) {
        if (pkg == null || pkg.isEmpty()) return;
        try {
            int uid = uidHint;
            if (uid <= 0) uid = getPackageManager().getPackageUid(pkg, 0);
            android.app.AppOpsManager aom =
                    (android.app.AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
            java.lang.reflect.Method setMode =
                    android.app.AppOpsManager.class.getMethod(
                            "setMode", int.class, int.class, String.class, int.class);
            // OP_REQUEST_INSTALL_PACKAGES = 66, MODE_ALLOWED = 0
            setMode.invoke(aom, 66, uid, pkg, android.app.AppOpsManager.MODE_ALLOWED);
            Log.i(TAG, "grantInstall: " + pkg + " uid=" + uid + " -> ALLOWED");
        } catch (Exception e) {
            Throwable cause =
                    (e instanceof java.lang.reflect.InvocationTargetException
                                    && e.getCause() != null)
                            ? e.getCause()
                            : e;
            Log.e(TAG, "grantInstall failed for " + pkg + ": " + cause);
        }
    }

    /**
     * Закрывает все сторонние приложения через {@link android.app.ActivityManager#forceStopPackage}
     * (рефлексия; нужен FORCE_STOP_PACKAGES — есть у Native как priv-app). Force-stop сбрасывает
     * сохранённое состояние → приложения стартуют с нуля. Трогаем ТОЛЬКО не-системные пакеты и
     * исключаем свои/лаунчер/вендорские, чтобы не уронить оболочку головы.
     */
    private void closeAllApps() {
        if (clearApps != null)
            clearApps.handle(Message.obtain(null, ru.big.town.common.SystemWidgetProtocol.CLEAR));
    }

    private android.os.Bundle performCloseAllApps() {
        android.os.Bundle result = new android.os.Bundle();
        int count = 0, failed = 0;
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            android.content.pm.PackageManager pm = getPackageManager();

            String home = null;
            android.content.pm.ResolveInfo hr =
                    pm.resolveActivity(
                            new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0);
            if (hr != null && hr.activityInfo != null) home = hr.activityInfo.packageName;

            java.lang.reflect.Method forceStop =
                    android.app.ActivityManager.class.getMethod("forceStopPackage", String.class);

            int pinned = 0;
            for (android.content.pm.ApplicationInfo ai : pm.getInstalledApplications(0)) {
                String pkg = ai.packageName;
                boolean system =
                        (ai.flags
                                        & (android.content.pm.ApplicationInfo.FLAG_SYSTEM
                                                | android.content.pm.ApplicationInfo
                                                        .FLAG_UPDATED_SYSTEM_APP))
                                != 0;
                if (!CloseAppsPolicy.canStop(pkg, system, home)) continue;
                if ((ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0)
                    continue; // только сторонние
                if (pkg.equals("ru.big.town.restoremode") || pkg.equals("ru.big.town.anative"))
                    continue;
                if (pkg.equals(home)) continue;
                if (pkg.startsWith("com.qinggan") || pkg.startsWith("com.android.car")) continue;
                // Зафиксированные в диспетчере задач приложения пользователь просил не закрывать.
                if (WidgetSupport.isPinned(this, pkg)) {
                    pinned++;
                    continue;
                }
                try {
                    forceStop.invoke(am, pkg);
                    releaseWidgetInstances(pkg);
                    count++;
                } catch (Exception e) {
                    Throwable c =
                            (e instanceof java.lang.reflect.InvocationTargetException
                                            && e.getCause() != null)
                                    ? e.getCause()
                                    : e;
                    failed++;
                    Log.e(TAG, "forceStop failed " + pkg + ": " + c);
                }
            }
            Log.i(TAG, "closeAllApps: force-stop accepted=" + count + ", failed=" + failed);
            Log.i(
                    TAG,
                    "closeAllApps: остановлено "
                            + count
                            + " сторонних приложений"
                            + ", пропущено зафиксированных: "
                            + pinned);
        } catch (Exception e) {
            Log.e(TAG, "closeAllApps failed: " + e.getMessage());
            result.putString(
                    ru.big.town.common.SystemWidgetProtocol.ERROR, "Не удалось закрыть приложения");
        }
        result.putInt(ru.big.town.common.SystemWidgetProtocol.SUCCEEDED, count);
        result.putInt(ru.big.town.common.SystemWidgetProtocol.FAILED, failed);
        return result;
    }

    /**
     * Дисплеи активных embedded-виджетов: задача на таком дисплее — приложение внутри виджета, а не
     * копия на физическом экране.
     */
    private java.util.Set<Integer> widgetDisplayIds() {
        java.util.Set<Integer> ids = new java.util.HashSet<>();
        for (VirtualDisplay display : embeddedDisplays.values()) {
            if (display != null && display.getDisplay() != null) {
                ids.add(display.getDisplay().getDisplayId());
            }
        }
        return ids;
    }

    private boolean ownsCarPlayDisplay(int displayId) {
        for (Map.Entry<String, VirtualDisplay> entry : embeddedDisplays.entrySet()) {
            VirtualDisplay vd = entry.getValue();
            android.view.Display display = vd != null ? vd.getDisplay() : null;
            if (display != null
                    && display.isValid()
                    && CarPlayTarget.canProjectOnDisplay(
                            displayId,
                            display.getDisplayId(),
                            embeddedPackages.get(entry.getKey()))) return true;
        }
        return SplitHostActivity.ownsCarPlayDisplay(displayId);
    }

    private void openCarPlayProjection(Message request) {
        int displayId =
                request.getData().getInt(ru.big.town.common.CarPlayVehicleProtocol.DISPLAY_ID, -1);
        boolean launched = false;
        try {
            if (!ownsCarPlayDisplay(displayId)) {
                Log.w(TAG, "Reject CarPlay projection on inactive/unowned display=" + displayId);
            } else {
                Intent intent =
                        new Intent()
                                .setClassName(CarPlayTarget.PACKAGE, CarPlayTarget.PROJECTION)
                                .addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK
                                                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                android.app.ActivityOptions options = android.app.ActivityOptions.makeBasic();
                options.setLaunchDisplayId(displayId);
                startActivity(intent, options.toBundle());
                launched = true;
                Log.i(TAG, "CarPlay projection opened on owned display=" + displayId);
            }
        } catch (RuntimeException denied) {
            Log.e(TAG, "CarPlay projection launch failed display=" + displayId, denied);
        }
        replyCarPlayProjection(request, displayId, launched);
    }

    private void closeCarPlayProjection(Message request) {
        int displayId =
                request.getData().getInt(ru.big.town.common.CarPlayVehicleProtocol.DISPLAY_ID, -1);
        boolean closed = ownsCarPlayDisplay(displayId);
        if (closed) stopCarPlayHosts(this);
        replyCarPlayProjection(request, displayId, closed);
    }

    private void replyCarPlayProjection(Message request, int displayId, boolean launched) {
        if (request.replyTo == null) return;
        Message reply =
                Message.obtain(null, ru.big.town.common.CarPlayVehicleProtocol.PROJECTION_RESULT);
        android.os.Bundle result = new android.os.Bundle();
        result.putInt(ru.big.town.common.CarPlayVehicleProtocol.DISPLAY_ID, displayId);
        result.putBoolean(ru.big.town.common.CarPlayVehicleProtocol.LAUNCHED, launched);
        reply.setData(result);
        try {
            request.replyTo.send(reply);
        } catch (RemoteException gone) {
            Log.w(TAG, "CarPlay projection requester disconnected");
        }
    }

    /**
     * Снять виджеты, в которых показывалось закрываемое приложение, и уведомить хост: плитку без
     * приложения он убирает сам, иначе виджет остался бы с мёртвой поверхностью.
     */
    protected void releaseWidgetInstances(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        if (releaseEmbeddedDisplaysOf(pkg)) notifyEmbeddedTaskLeft(this, pkg, true);
    }

    private boolean releaseEmbeddedDisplaysOf(String pkg) {
        boolean released = false;
        for (String widgetId : new java.util.ArrayList<>(embeddedPackages.keySet())) {
            if (!pkg.equals(embeddedPackages.get(widgetId))) continue;
            releaseEmbeddedDisplay(widgetId);
            released = true;
        }
        return released;
    }

    /**
     * Жив ли процесс пакета. Реестр виджетов помнит о запуске и после закрытия приложения, поэтому
     * без этой проверки закрытый пакет оставался бы в ответе диспетчера задач. Ошибка проверки —
     * «не жив»: показать лишнее приложение хуже, чем пропустить его в редком случае.
     */
    private boolean isProcessAlive(String pkg) {
        android.app.ActivityManager am =
                (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null) return false;
        try {
            java.util.List<android.app.ActivityManager.RunningAppProcessInfo> processes =
                    am.getRunningAppProcesses();
            if (processes == null) return false;
            for (android.app.ActivityManager.RunningAppProcessInfo process : processes) {
                if (process != null && pkg.equals(process.processName)) return true;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "isProcessAlive: " + e.getMessage());
        }
        return false;
    }

    protected java.util.List<WidgetSupport.RunningApp> queryTaskApps() {
        return WidgetSupport.runningApps(this, widgetDisplayIds());
    }

    protected void stopTaskApp(String pkg) {
        WidgetSupport.stopApp(this, pkg);
    }

    protected void pinTaskApp(String pkg, boolean pinned) {
        WidgetSupport.setPinned(this, pkg, pinned);
    }

    protected boolean isTaskPinned(String pkg) {
        return WidgetSupport.isPinned(this, pkg);
    }

    protected boolean isWidgetOnlyTask(String pkg) {
        return WidgetSupport.isWidgetOnly(
                this, pkg, widgetDisplayIds(), embeddedPackages.containsValue(pkg));
    }

    protected boolean moveTaskToFront(String pkg) {
        return WidgetSupport.moveToFront(this, pkg);
    }

    protected void launchTaskApp(String pkg) {
        launchTaskApp(pkg, 0);
    }

    private void launchTaskApp(String pkg, int displayId) {
        if (displayId != 0 && displayId != 1) {
            Log.w(TAG, "Reject non-physical launch display=" + displayId);
            return;
        }
        boolean fullscreen =
                CarPlayTarget.isCarPlay(pkg)
                        || FullscreenPackagePolicy.contains(
                                android.provider.Settings.Global.getString(
                                        getContentResolver(), "voyahtune_fullscreen_apps"),
                                pkg);
        AppDisplayLauncher.launch(
                this,
                pkg,
                displayId,
                fullscreen,
                () -> true,
                () ->
                        android.widget.Toast.makeText(
                                        this,
                                        "Не удалось открыть приложение",
                                        android.widget.Toast.LENGTH_LONG)
                                .show());
    }

    /**
     * Ответ диспетчеру задач: параллельные списки пакетов, подписей, фиксаций и признака
     * «приложение живёт внутри виджета». Пустой список — валидный ответ: UI покажет «нет запущенных
     * приложений».
     */
    private void replyTaskList(android.os.Messenger replyTo) {
        if (replyTo == null) return;
        java.util.List<WidgetSupport.RunningApp> apps = queryTaskApps();
        java.util.ArrayList<String> packages = new java.util.ArrayList<>(apps.size());
        java.util.ArrayList<String> labels = new java.util.ArrayList<>(apps.size());
        java.util.ArrayList<Boolean> widgetFlags = new java.util.ArrayList<>(apps.size());
        for (int i = 0; i < apps.size(); i++) {
            WidgetSupport.RunningApp app = apps.get(i);
            packages.add(app.packageName);
            labels.add(app.label);
            widgetFlags.add(app.widget);
        }
        // Приложение внутри виджета может не попасть в getRunningTasks: его задача живёт на
        // VirtualDisplay виджета. Native знает эти пакеты сам — добавляем их с признаком виджета,
        // если процесс ещё жив: реестр виджетов помнит о запуске и после force-stop.
        for (String pkg : embeddedPackages.values()) {
            if (pkg == null || pkg.isEmpty() || packages.contains(pkg) || !isProcessAlive(pkg))
                continue;
            packages.add(pkg);
            labels.add(WidgetSupport.labelOf(this, pkg));
            widgetFlags.add(Boolean.TRUE);
        }
        boolean[] pinned = new boolean[packages.size()];
        boolean[] widget = new boolean[packages.size()];
        for (int i = 0; i < packages.size(); i++) {
            pinned[i] = isTaskPinned(packages.get(i));
            widget[i] = Boolean.TRUE.equals(widgetFlags.get(i));
        }
        android.os.Message reply =
                android.os.Message.obtain(null, ru.big.town.common.TaskManagerProtocol.LIST);
        android.os.Bundle data = new android.os.Bundle();
        data.putStringArrayList(ru.big.town.common.TaskManagerProtocol.PACKAGES, packages);
        data.putStringArrayList(ru.big.town.common.TaskManagerProtocol.LABELS, labels);
        data.putBooleanArray(ru.big.town.common.TaskManagerProtocol.PINNED, pinned);
        data.putBooleanArray(ru.big.town.common.TaskManagerProtocol.WIDGETS, widget);
        reply.setData(data);
        try {
            replyTo.send(reply);
            Log.i(TAG, "task list -> " + packages.size() + " apps");
        } catch (android.os.RemoteException e) {
            Log.w(TAG, "replyTaskList: " + e.getMessage());
        }
    }

    /**
     * Сплит на VirtualDisplay ({@link SplitHostActivity}): каждое приложение на своём VD с заданным
     * DPI, живой ресайз пропорций, свап по двойному тапу. Единственный движок сплита.
     * freeform-настройки нужны, чтобы приложения на VD были resizable.
     */
    protected void launchVirtualSplit(
            String leftPkg, String rightPkg, int ratio, int leftDpi, int rightDpi) {
        launchVirtualSplit(leftPkg, rightPkg, ratio, leftDpi, rightDpi, false, 0f, -1, "");
    }

    /** Только двухпанельный VD split. Одиночный пакет маршрутизируется в обычную physical task. */
    protected void launchVirtualSplit(
            String leftPkg,
            String rightPkg,
            int ratio,
            int leftDpi,
            int rightDpi,
            boolean resizable,
            float split,
            int presetIdx,
            String presetId) {
        if (leftPkg == null || leftPkg.isEmpty() || rightPkg == null || rightPkg.isEmpty()) {
            Log.w(TAG, "launchVirtualSplit: нужны два пакета");
            return;
        }
        try {
            android.provider.Settings.Global.putInt(
                    getContentResolver(), "enable_freeform_support", 1);
            android.provider.Settings.Global.putInt(
                    getContentResolver(), "force_resizable_activities", 1);
        } catch (Exception e) {
            Log.w(TAG, "freeform settings: " + e.getMessage());
        }
        try {
            Intent i = new Intent(this, SplitHostActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            i.putExtra(SplitHostActivity.EXTRA_LEFT, leftPkg);
            i.putExtra(SplitHostActivity.EXTRA_RIGHT, rightPkg);
            i.putExtra(SplitHostActivity.EXTRA_RATIO, ratio);
            i.putExtra(SplitHostActivity.EXTRA_LEFT_DPI, leftDpi);
            i.putExtra(SplitHostActivity.EXTRA_RIGHT_DPI, rightDpi);
            i.putExtra(SplitHostActivity.EXTRA_RESIZABLE, resizable);
            i.putExtra(SplitHostActivity.EXTRA_SPLIT, split);
            i.putExtra(SplitHostActivity.EXTRA_PRESET_IDX, presetIdx);
            i.putExtra(SplitHostActivity.EXTRA_PRESET_ID, presetId);
            DockLaunchGuard.arm(this, 0, "ru.big.town.anative");
            startActivity(i);
            Log.i(TAG, "launchVirtualSplit host started");
        } catch (Exception e) {
            Log.e(TAG, "launchVirtualSplit failed: " + e.getMessage());
        }
    }

    private boolean hasTaskOnDisplay(String pkg, int displayId, boolean ifUnknown) {
        try {
            android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return ifUnknown;
            List<android.app.ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(100);
            if (tasks == null) return ifUnknown;
            for (android.app.ActivityManager.RunningTaskInfo task : tasks) {
                android.content.ComponentName component =
                        task.baseActivity != null ? task.baseActivity : task.topActivity;
                if (component == null
                        || !CarPlayTarget.matches(
                                pkg, component.getPackageName(), component.getClassName()))
                    continue;
                // RunningTaskInfo.displayId скрыт в этом SDK — читаем полем, как
                // AppDisplayLauncher.
                int taskDisplay = task.getClass().getField("displayId").getInt(task);
                if (taskDisplay == displayId) return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "hasTaskOnDisplay: " + e.getMessage());
            return ifUnknown;
        }
        return false;
    }

    protected void startEmbeddedDisplay(
            String widgetId,
            String packageName,
            Surface surface,
            int width,
            int height,
            int dpi,
            Size gridSize) {
        startEmbeddedDisplay(widgetId, packageName, surface, width, height, dpi, gridSize, false);
    }

    protected void startEmbeddedDisplay(
            String widgetId,
            String packageName,
            Surface surface,
            int width,
            int height,
            int dpi,
            Size gridSize,
            boolean restart) {
        if (CarPlayTarget.isCarPlay(packageName) && !CarPlayTarget.isEnabled(this)) return;
        if (widgetId == null
                || widgetId.isEmpty()
                || packageName == null
                || packageName.isEmpty()
                || surface == null
                || !surface.isValid()
                || width <= 0
                || height <= 0) return;
        try {
            if (restart && packageName.equals(embeddedPackages.get(widgetId))) {
                WidgetSupport.stopApp(this, packageName);
                releaseEmbeddedDisplay(widgetId);
            }
            VirtualDisplay display = retainEmbeddedDisplay(widgetId, packageName, gridSize);
            if (display != null) {
                boolean parked = embeddedParkedOutputs.containsKey(display);
                display.setSurface(surface);
                closeEmbeddedParking(display);
                display.resize(width, height, dpi > 0 ? dpi : 213);
                if (parked)
                    Log.i(
                            TAG,
                            "embedded widget reattached widget="
                                    + widgetId
                                    + " display="
                                    + display.getDisplay().getDisplayId());
            } else {
                DisplayManager manager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
                try {
                    display =
                            OemVirtualDisplay.create(
                                    manager,
                                    "voyah-app-widget-" + widgetId,
                                    width,
                                    height,
                                    dpi > 0 ? dpi : 213,
                                    surface,
                                    true);
                } catch (Exception trustedFailure) {
                    display =
                            OemVirtualDisplay.create(
                                    manager,
                                    "voyah-app-widget-" + widgetId,
                                    width,
                                    height,
                                    dpi > 0 ? dpi : 213,
                                    surface,
                                    false);
                }
                if (display == null) return;
                // Re-attach explicitly after creation. On Android 11 a Surface received through
                // Binder can be accepted by createVirtualDisplay but not become the active sink.
                display.setSurface(surface);
                embeddedDisplays.put(widgetId, display);
                embeddedPackages.put(widgetId, packageName);
                embeddedLaunched.put(widgetId, false);
                Log.i(
                        TAG,
                        "embedded VD created widget="
                                + widgetId
                                + " display="
                                + display.getDisplay().getDisplayId()
                                + " "
                                + width
                                + "x"
                                + height);
            }
            if (gridSize != null) {
                embeddedGridSizes.put(widgetId, gridSize);
            }
            registerEmbeddedWindow(widgetId);
            if (!Boolean.TRUE.equals(embeddedLaunched.get(widgetId))) {
                // Запускаем в дисплей виджета тем же путём, что и любой запуск на конкретный
                // дисплей: AppDisplayLauncher сперва снимает уже существующую задачу приложения
                // (она могла остаться на физическом экране или в другом VirtualDisplay) и только
                // потом стартует его заново на нужном дисплее. Без снятия задача оставалась на
                // прежнем дисплее, а поверхность виджета показывала чёрный квадрат — лечилось
                // только свернуть/открыть сетку.
                final String widget = widgetId;
                final VirtualDisplay targetDisplay = display;
                int vdDisplayId = display.getDisplay().getDisplayId();
                AppDisplayLauncher.launch(
                        getApplicationContext(),
                        packageName,
                        vdDisplayId,
                        false,
                        () -> embeddedDisplays.get(widget) == targetDisplay,
                        () -> {
                            if (embeddedDisplays.get(widget) == targetDisplay) {
                                embeddedLaunched.put(widget, false);
                            }
                        });
                embeddedLaunched.put(widgetId, true);
                embeddedLaunchAt.put(widgetId, SystemClock.elapsedRealtime());
            }
        } catch (Exception e) {
            Log.e(TAG, "embedded VD failed widget=" + widgetId + ": " + e.getMessage());
        }
    }

    private VirtualDisplay retainEmbeddedDisplay(
            String widgetId, String packageName, Size gridSize) {
        VirtualDisplay display = embeddedDisplays.get(widgetId);
        if (display == null) return null;

        int displayId = display.getDisplay().getDisplayId();
        Size previousSize = embeddedGridSizes.get(widgetId);
        if (gridSize != null && previousSize != null && !gridSize.equals(previousSize)) {
            Log.i(
                    TAG,
                    "Resizing embedded widget "
                            + widgetId
                            + " from "
                            + previousSize
                            + " to "
                            + gridSize);
            if (packageName.equals(embeddedPackages.get(widgetId))
                    && hasTaskOnDisplay(packageName, displayId, false)) {
                // System and dashboard-owned targets restart their window without stopping the
                // host.
                WidgetSupport.stopApp(this, packageName);
            }
        } else {
            Long launchedAt = embeddedLaunchAt.get(widgetId);
            boolean launching =
                    launchedAt != null
                            && SystemClock.elapsedRealtime() - launchedAt
                                    <= EMBEDDED_LAUNCH_GRACE_MS;
            if (launching || hasTaskOnDisplay(packageName, displayId, true)) {
                return display;
            }
        }
        releaseEmbeddedDisplay(widgetId);
        return null;
    }

    private void registerEmbeddedWindow(String widgetId) {
        VirtualDisplay display = embeddedDisplays.get(widgetId);
        String packageName = embeddedPackages.get(widgetId);
        if (display == null || packageName == null) return;
        EmbeddedAppWindows.register(
                this,
                widgetId,
                packageName,
                display.getDisplay().getDisplayId(),
                done -> {
                    releaseEmbeddedDisplay(widgetId);
                    Intent update =
                            new Intent(ACTION_EMBEDDED_TASK_LEFT).setPackage(RESTOREMODE_PKG);
                    update.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                    update.putExtra(EXTRA_EMBEDDED_TASK_PKG, packageName);
                    update.putExtra(EXTRA_EMBEDDED_TASK_CLOSED, true);
                    update.putExtra("widgetId", widgetId);
                    sendBroadcast(update, BIND_PERMISSION);
                    done.run();
                });
    }

    protected void releaseEmbeddedDisplay(String widgetId) {
        EmbeddedAppWindows.remove(widgetId);
        VirtualDisplay display = embeddedDisplays.remove(widgetId);
        embeddedPackages.remove(widgetId);
        embeddedGridSizes.remove(widgetId);
        embeddedLaunched.remove(widgetId);
        embeddedLaunchAt.remove(widgetId);
        if (display != null) {
            try {
                display.release();
            } catch (Exception ignored) {
            }
            closeEmbeddedParking(display);
            Log.i(TAG, "embedded VD released widget=" + widgetId);
        }
    }

    /** Navigation detaches the visible surface and keeps the task alive on a draining surface. */
    private void detachEmbeddedDisplay(String widgetId) {
        VirtualDisplay display = embeddedDisplays.get(widgetId);
        if (display == null || embeddedParkedOutputs.containsKey(display)) return;
        EmbeddedWidgetSurface parking = null;
        try {
            android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
            display.getDisplay().getRealMetrics(metrics);
            parking = new EmbeddedWidgetSurface(metrics.widthPixels, metrics.heightPixels);
            display.setSurface(parking.surface());
            embeddedParkedOutputs.put(display, parking);
            Log.i(
                    TAG,
                    "embedded widget parked widget="
                            + widgetId
                            + " display="
                            + display.getDisplay().getDisplayId());
        } catch (RuntimeException error) {
            if (parking != null) parking.close();
            // Keep the VD/task even if parking fails; reattach can recover a transient surface.
            Log.w(TAG, "embedded widget parking failed widget=" + widgetId, error);
        }
    }

    private void closeEmbeddedParking(VirtualDisplay display) {
        EmbeddedWidgetSurface parking = embeddedParkedOutputs.remove(display);
        if (parking != null) parking.close();
    }

    /** Sleep, shutdown and service teardown end the preserved widget tasks of this session. */
    private void releaseAllEmbeddedDisplays() {
        for (String widgetId : new java.util.ArrayList<>(embeddedDisplays.keySet())) {
            releaseEmbeddedDisplay(widgetId);
        }
        for (EmbeddedWidgetSurface parking :
                new java.util.ArrayList<>(embeddedParkedOutputs.values())) {
            parking.close();
        }
        embeddedParkedOutputs.clear();
        embeddedDisplays.clear();
        embeddedPackages.clear();
        embeddedLaunched.clear();
        embeddedLaunchAt.clear();
    }

    private void replyCarPlayWidgets(Message request) {
        if (request.replyTo == null) return;
        android.os.Bundle data = new android.os.Bundle();
        data.putLong(
                CarPlayWidgetProtocol.GENERATION,
                request.getData().getLong(CarPlayWidgetProtocol.GENERATION));
        java.util.ArrayList<String> widgets = new java.util.ArrayList<>();
        android.os.Bundle dpi = new android.os.Bundle();
        for (String id : new java.util.ArrayList<>(embeddedDisplays.keySet())) {
            if (!CarPlayTarget.isCarPlay(embeddedPackages.get(id))) continue;
            VirtualDisplay vd = embeddedDisplays.get(id);
            android.view.Display display = vd != null ? vd.getDisplay() : null;
            if (display == null || !display.isValid()) continue;
            Long launchAt = embeddedLaunchAt.get(id);
            boolean settled =
                    launchAt == null
                            || SystemClock.elapsedRealtime() - launchAt > EMBEDDED_LAUNCH_GRACE_MS;
            if (settled && !hasTaskOnDisplay(CarPlayTarget.ID, display.getDisplayId(), true)) {
                releaseEmbeddedDisplay(
                        id); // An explicit task transfer/close has removed this host.
                continue;
            }
            android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
            display.getRealMetrics(metrics);
            widgets.add(id);
            dpi.putInt(id, metrics.densityDpi);
        }
        data.putStringArrayList(CarPlayWidgetProtocol.WIDGETS, widgets);
        data.putBundle(CarPlayWidgetProtocol.DPI, dpi);
        Message reply = Message.obtain(null, CarPlayWidgetProtocol.MESSAGE);
        reply.setData(data);
        try {
            request.replyTo.send(reply);
        } catch (RemoteException gone) {
            Log.w(TAG, "CarPlay widget requester disconnected");
        }
    }

    /**
     * Перенести уже работающий экземпляр приложения из одного виджета в другой с сохранением
     * состояния: тот же {@link VirtualDisplay} получает новый ключ и поверхность, повторного
     * запуска приложения не происходит.
     */
    protected void moveEmbeddedDisplay(android.os.Bundle d) {
        String fromWidgetId = d.getString("fromWidgetId", "");
        String toWidgetId = d.getString("widgetId", "");
        String packageName = d.getString("package", "");
        Surface surface = d.getParcelable("surface");
        int width = d.getInt("width", 0);
        int height = d.getInt("height", 0);
        int dpi = d.getInt("dpi", 0);
        Size gridSize = d.getSize(CarPlayWidgetProtocol.GRID_SIZE);
        if (toWidgetId == null || toWidgetId.isEmpty()) return;
        try {
            VirtualDisplay display =
                    (fromWidgetId == null || fromWidgetId.isEmpty())
                            ? null
                            : embeddedDisplays.remove(fromWidgetId);
            if (display != null) {
                EmbeddedAppWindows.remove(fromWidgetId);
                embeddedPackages.remove(fromWidgetId);
                embeddedGridSizes.remove(fromWidgetId);
                embeddedLaunched.remove(fromWidgetId);
                embeddedLaunchAt.remove(fromWidgetId);
            }
            if (display == null) {
                // Источник уже освобождён — запускаем заново в целевом виджете: лучше, чем чёрный
                // квадрат.
                Log.i(TAG, "embedded move: нет источника, запуск заново в " + toWidgetId);
                startEmbeddedDisplay(
                        toWidgetId, packageName, surface, width, height, dpi, gridSize);
                return;
            }
            VirtualDisplay stale = embeddedDisplays.get(toWidgetId);
            if (stale != null && stale != display) {
                releaseEmbeddedDisplay(toWidgetId);
            }
            embeddedDisplays.put(toWidgetId, display);
            embeddedGridSizes.put(toWidgetId, gridSize);
            embeddedPackages.put(toWidgetId, packageName);
            embeddedLaunched.put(toWidgetId, true);
            embeddedLaunchAt.put(toWidgetId, SystemClock.elapsedRealtime());
            registerEmbeddedWindow(toWidgetId);
            if (surface != null && surface.isValid()) {
                display.setSurface(surface);
                closeEmbeddedParking(display);
                if (width > 0 && height > 0) display.resize(width, height, dpi > 0 ? dpi : 213);
            }
            Log.i(
                    TAG,
                    "embedded VD moved "
                            + fromWidgetId
                            + " -> "
                            + toWidgetId
                            + " pkg="
                            + packageName);
        } catch (Exception e) {
            Log.e(TAG, "embedded move failed: " + e.getMessage());
        }
    }

    /**
     * Поменять местами два работающих экземпляра: дисплеи обмениваются ключами и поверхностями,
     * приложения продолжают работать и не перезапускаются.
     */
    protected void swapEmbeddedDisplays(android.os.Bundle d) {
        String idA = d.getString("widgetId", "");
        String idB = d.getString("widgetId2", "");
        if (idA == null || idB == null || idA.isEmpty() || idB.isEmpty() || idA.equals(idB)) return;
        Surface surfaceA = d.getParcelable("surface");
        Surface surfaceB = d.getParcelable("surface2");
        int widthA = d.getInt("width", 0);
        int heightA = d.getInt("height", 0);
        int dpiA = d.getInt("dpi", 0);
        int widthB = d.getInt("width2", 0);
        int heightB = d.getInt("height2", 0);
        int dpiB = d.getInt("dpi2", 0);
        try {
            VirtualDisplay displayA = embeddedDisplays.get(idA);
            VirtualDisplay displayB = embeddedDisplays.get(idB);
            if (displayA == null || displayB == null) {
                Log.w(TAG, "embedded swap: нет дисплея для " + idA + " или " + idB);
                return;
            }
            String packageA = embeddedPackages.get(idA);
            String packageB = embeddedPackages.get(idB);
            embeddedDisplays.put(idA, displayB);
            embeddedDisplays.put(idB, displayA);
            embeddedPackages.put(idA, packageB);
            embeddedPackages.put(idB, packageA);
            long now = SystemClock.elapsedRealtime();
            embeddedLaunched.put(idA, true);
            embeddedLaunched.put(idB, true);
            embeddedLaunchAt.put(idA, now);
            embeddedLaunchAt.put(idB, now);
            registerEmbeddedWindow(idA);
            registerEmbeddedWindow(idB);
            // Сначала снимаем обе поверхности, иначе одну и ту же поверхность получили бы два
            // дисплея. Затем виджет A показывает экземпляр из B — дисплей B переключаем на
            // поверхность A, и наоборот.
            try {
                displayA.setSurface(null);
            } catch (Exception ignored) {
            }
            try {
                displayB.setSurface(null);
            } catch (Exception ignored) {
            }
            if (surfaceA != null && surfaceA.isValid()) {
                displayB.setSurface(surfaceA);
                closeEmbeddedParking(displayB);
                if (widthA > 0 && heightA > 0)
                    displayB.resize(widthA, heightA, dpiA > 0 ? dpiA : 213);
            }
            if (surfaceB != null && surfaceB.isValid()) {
                displayA.setSurface(surfaceB);
                closeEmbeddedParking(displayA);
                if (widthB > 0 && heightB > 0)
                    displayA.resize(widthB, heightB, dpiB > 0 ? dpiB : 213);
            }
            Log.i(TAG, "embedded VD swapped " + idA + " <-> " + idB);
        } catch (Exception e) {
            Log.e(TAG, "embedded swap failed: " + e.getMessage());
        }
    }

    protected void injectEmbeddedTouch(String widgetId, MotionEvent event) {
        VirtualDisplay display = embeddedDisplays.get(widgetId);
        if (display == null || event == null) return;
        MotionEvent copy = null;
        try {
            copy = MotionEvent.obtain(event);
            Method setDisplayId = MotionEvent.class.getMethod("setDisplayId", int.class);
            setDisplayId.invoke(copy, display.getDisplay().getDisplayId());
            Object inputManager = getSystemService(Context.INPUT_SERVICE);
            Method inject =
                    inputManager
                            .getClass()
                            .getMethod("injectInputEvent", InputEvent.class, int.class);
            inject.invoke(inputManager, copy, 0);
        } catch (Exception e) {
            Log.w(TAG, "embedded touch failed: " + e.getMessage());
        } finally {
            if (copy != null) copy.recycle();
        }
    }

    // -------------------------------------------------------------------------
    // Логирование в файл (экран «Логирование» в RestoreMode)
    // -------------------------------------------------------------------------

    /** Перезагрузка системы (головы). Требует REBOOT (signature|privileged) — выдаётся priv-app. */
    protected void rebootSystem() {
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                Log.i(TAG, "rebootSystem: PowerManager.reboot()");
                pm.reboot(null);
            } else {
                Log.e(TAG, "rebootSystem: PowerManager == null");
            }
        } catch (Exception e) {
            Log.e(TAG, "rebootSystem failed: " + e.getMessage());
        }
    }

    protected void applyTheme(int mode) {
        SystemThemeSettings.apply(this, mode);
    }

    private void restoreAutoLightState() {
        ApplyEngine.postWakeAction(
                "restore auto light service switch",
                () -> {
                    AutoLightSettings.restore(this);
                    return true;
                },
                null);
    }

    protected void setAutoLightEnabled(boolean enabled) {
        ApplyEngine.postIndependentUserCommand(
                "auto light switch",
                () -> {
                    AutoLightSettings.set(this, enabled);
                });
    }

    /**
     * Единое решение о LightSensorService: автосвет либо наблюдение уровня для сценариев. В режиме
     * наблюдения сервис публикует уровень датчика, но не отправляет команды света.
     */
    void updateLightSensorObservation() {
        AutoLightSettings.refreshObservation(this);
    }

    protected final void initializeScenarios(ScenarioEngine engine) {
        closeScenarios();
        scenarioEngine = engine;
        activeInstance = this;
        engine.reload(ScenarioConfigReceiver.loadPersisted(this));
    }

    protected final void closeScenarios() {
        if (activeInstance == this) activeInstance = null;
        ScenarioEngine engine = scenarioEngine;
        scenarioEngine = null;
        if (engine != null) engine.close();
    }

    boolean runTriggeredScenario(String id, ScenarioRunner.Actions actions) {
        ScenarioEngine engine = scenarioEngine;
        return engine != null && engine.runNow(id, actions);
    }

    /** Живой снимок сценариев из RestoreMode; без запущенного сервиса остаётся в NativePrefs. */
    static void notifyScenarioConfigChanged(Context context) {
        SetModesService service = activeInstance;
        if (service == null || service.scenarioEngine == null) return;
        service.scenarioEngine.reload(ScenarioConfigReceiver.loadPersisted(context));
        service.updateLightSensorObservation();
    }

    /** Wake refreshes the door reactor without releasing its persisted wiper position. */
    private void reconcileWiperColdOnPowerOn() {
        boolean enabled = prefs().getBoolean("wiperCold", false);
        boolean active = prefs().getBoolean("wiperServiceActive", false);
        if (!enabled && !active) return;
        Intent intent = new Intent(this, WiperColdService.class);
        intent.setAction(WiperColdService.ACTION_POWER_ON_RECONCILE);
        startForegroundService(intent);
        Log.i(TAG, "Cold wiper wake reconciliation: enabled=" + enabled + " active=" + active);
    }

    /** Wake keeps the persistent trip collector running; it does not close the trip. */
    private void forwardPowerOnToTripStats() {
        Intent intent = new Intent(this, TripStatsService.class);
        intent.setAction(TripStatsService.ACTION_POWER_ON);
        startForegroundService(intent);
    }

    /** Стартует TripStatsService (учёт поездок работает всегда). */
    private void startTripStatsService() {
        Intent intent = new Intent(this, TripStatsService.class);
        startForegroundService(intent);
    }

    /** Стартует BatteryHeatService (статус ВВБ для виджета + авто-прогрев по температуре). */
    private void startBatteryHeatService() {
        BatteryHeatService.requestStartup(this);
    }

    /**
     * Стартует NowPlayingService (ридер метаданных активной медиа-сессии для наших поверхностей).
     */
    private void startNowPlayingService() {
        Intent intent = new Intent(this, NowPlayingService.class);
        startForegroundService(intent);
    }

    /** Restore the door reactor when any saved door action is enabled. */
    private void restoreWiperColdState() {
        boolean wiper = prefs().getBoolean("wiperCold", false);
        boolean pauseMedia = prefs().getBoolean("pauseMediaOnDoor", false);
        Log.i(TAG, "restoreWiperColdState: wiperCold=" + wiper + " pauseMediaOnDoor=" + pauseMedia);
        boolean playMedia =
                prefs().getBoolean(ru.big.town.common.DoorMediaSettings.PLAY_ON_DOOR, false);
        boolean activeWipers = prefs().getBoolean("wiperServiceActive", false);
        if (wiper || activeWipers || pauseMedia || playMedia) {
            Intent intent = new Intent(this, WiperColdService.class);
            startForegroundService(intent);
        }
    }

    // private boolean isWorking = false;
    private SetModesReceiverDynamic setModesReceiverDynamic;
    private ScreenLiftStateObserver screenLiftStateObserver;
    private boolean receiverRegistered = false;
    private final String CHANNEL_ID = "screen_monitor_channel";
    private volatile Car mCar;
    private volatile CarPowerManager carPowerManager;
    private volatile Handler carPowerHandler;
    private HandlerThread carPowerThread;
    private final CarPowerCallbackGate carPowerCallbackGate = new CarPowerCallbackGate();
    private WashModeController washModeController;
    private PowerHoldController powerHoldController;
    private PowerHoldStatusTracker powerHoldStatusTracker;
    private VehicleStateControllers vehicleStateControllers;
    private boolean powerHoldStatusReceiverRegistered;
    private CarPropertyManager mCarPropertyManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean startupInitialized = false;
    private ApplicationStartupController applicationStartup;
    private final PhysicalWakeActions physicalWakeActions =
            new PhysicalWakeActions(
                    () -> BatteryHeatService.requestPhysicalWake(this),
                    () -> runWakeSideEffects("physical wake"));
    private volatile boolean serviceDestroyed = false;
    private boolean screenOffObserved = false;

    private final Runnable startNowPlayingRunnable =
            () -> {
                try {
                    startNowPlayingService();
                } catch (Exception e) {
                    Log.w(TAG, "startNowPlayingService: " + e.getMessage());
                }
            };
    private final Runnable reassertFloatingBackRunnable = this::reassertFloatingBack;
    private final Runnable autoLaunchRunnable = this::maybeAutoLaunchRestoreMode;
    private final Runnable passengerAutoLaunchRunnable = this::maybeAutoLaunchPassengerDashboard;
    private volatile long mediaAutoLaunchSteeringGeneration;
    private volatile long mediaAutoLaunchWakeGeneration;
    private final Runnable mediaAutoLaunchRunnable = this::maybeAutoLaunchLastMediaPlayer;
    private final Runnable navigationAccessibilityRestoreRunnable =
            () -> BackButtonService.refreshAccessibility(this);
    private final Runnable carPowerReconnectRunnable = this::reconnectCarPowerOnWorker;

    private final BroadcastReceiver powerHoldStatusRequestReceiver =
            new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (!ACTION_REQUEST_POWER_HOLD_STATUS.equals(intent.getAction())) return;
                    PowerHoldStatusTracker tracker = powerHoldStatusTracker;
                    if (tracker != null) tracker.requestCurrentStatus();
                }
            };

    /**
     * Сообщает хосту, что задача ушла с виртуального дисплея плитки: перед полноэкранным запуском
     * или при явном закрытии. В последнем случае хост также удаляет запись сеанса.
     */
    static void notifyEmbeddedTaskLeft(Context context, String pkg) {
        notifyEmbeddedTaskLeft(context, pkg, false);
    }

    static void stopCarPlayHosts(Context context) {
        notifyEmbeddedTaskLeft(context, CarPlayTarget.ID, true);
        SplitHostActivity.refreshCarPlayWindowMode();
    }

    static void notifyEmbeddedTaskLeft(Context context, String pkg, boolean closed) {
        // Task removal has completed. Dashboard may already be paused/unregistered;
        // clear Native's VD registry before starting the physical CarPlay task.
        SetModesService service = activeInstance;
        if (CarPlayTarget.isCarPlay(pkg) && service != null) service.releaseEmbeddedDisplaysOf(pkg);
        Intent update = new Intent(ACTION_EMBEDDED_TASK_LEFT);
        update.setPackage(RESTOREMODE_PKG);
        update.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        update.putExtra(EXTRA_EMBEDDED_TASK_PKG, pkg);
        update.putExtra(EXTRA_EMBEDDED_TASK_CLOSED, closed);
        try {
            context.sendBroadcast(update, BIND_PERMISSION);
        } catch (RuntimeException e) {
            Log.w(TAG, "notifyEmbeddedTaskLeft failed: " + e.getMessage());
        }
    }

    private void publishPowerHoldStatus(
            PowerHoldStatusPolicy.Snapshot snapshot,
            PowerHoldPolicy.Outcome requestOutcome,
            boolean force) {
        Intent update = new Intent(ACTION_POWER_HOLD_STATUS_UPDATE);
        update.setPackage(RESTOREMODE_PKG);
        update.putExtra(EXTRA_POWER_HOLD_STATUS, snapshot.status.ipcCode);
        update.putExtra(EXTRA_POWER_HOLD_EXIT_REASON, snapshot.exitReason.ipcCode);
        update.putExtra(
                EXTRA_POWER_HOLD_REQUEST_OUTCOME,
                requestOutcome == null ? 0 : requestOutcome.ipcCode);
        try {
            sendBroadcast(update, BIND_PERMISSION);
        } catch (RuntimeException e) {
            Log.w(TAG, "publishPowerHoldStatus failed: " + e.getMessage());
        }
    }

    private void scheduleAncillaryWakeTasks() {
        // Повторный startService для уже живого сервиса безвреден, зато поднимет его снова, если
        // система убила NowPlaying между физическими wake. Named runnable гасит дубли внутри wake.
        mainHandler.removeCallbacks(startNowPlayingRunnable);
        mainHandler.postDelayed(startNowPlayingRunnable, 6000);
        mainHandler.removeCallbacks(reassertFloatingBackRunnable);
        mainHandler.postDelayed(reassertFloatingBackRunnable, 3000);
        mainHandler.removeCallbacks(autoLaunchRunnable);
        mainHandler.postDelayed(autoLaunchRunnable, 5000);
        mainHandler.removeCallbacks(passengerAutoLaunchRunnable);
        mainHandler.postDelayed(passengerAutoLaunchRunnable, 5500);
        mainHandler.removeCallbacks(mediaAutoLaunchRunnable);
        mediaAutoLaunchWakeGeneration++;
        mediaAutoLaunchSteeringGeneration = SteeringMediaPlayback.generation();
        mainHandler.postDelayed(mediaAutoLaunchRunnable, 7000);
    }

    private void cancelAncillaryWakeTasks() {
        mediaAutoLaunchWakeGeneration++;
        SteeringMediaPlayback.cancelPending();
        mainHandler.removeCallbacks(startNowPlayingRunnable);
        mainHandler.removeCallbacks(reassertFloatingBackRunnable);
        mainHandler.removeCallbacks(autoLaunchRunnable);
        mainHandler.removeCallbacks(passengerAutoLaunchRunnable);
        mainHandler.removeCallbacks(mediaAutoLaunchRunnable);
        mainHandler.removeCallbacks(navigationAccessibilityRestoreRunnable);
    }

    /**
     * Просит RestoreMode повторно опубликовать сохранённые Dock/steering настройки. Это одно
     * explicit событие на startup/wake, а не polling: receiver читает локальные prefs и отправляет
     * их существующему signature-protected SetModesConfigReceiver.
     */
    private void requestSavedConfigSync(String source) {
        Intent intent = new Intent(RESTOREMODE_CONFIG_SYNC_ACTION);
        intent.setClassName(RESTOREMODE_PKG, RESTOREMODE_CONFIG_SYNC_RECEIVER);
        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        try {
            sendBroadcast(intent);
            Log.i(TAG, "saved config sync requested by " + source);
        } catch (RuntimeException e) {
            Log.w(TAG, "saved config sync request failed: " + e.getMessage());
        }
    }

    private void runWakeSideEffects(String source) {
        if (serviceDestroyed) return;
        requestSavedConfigSync("physical wake");
        ApplyEngine.restoreApolloOnWake(this);
        restoreAutoLightState();
        reconcileWiperColdOnPowerOn();
        forwardPowerOnToTripStats();
        scheduleAncillaryWakeTasks();
        Log.i(TAG, "wake side-effects started by " + source);
    }

    private void requestWashModeCleanup(String source) {
        WashModeController controller = washModeController;
        if (controller == null || !controller.hasArmedRequest()) return;
        ApplyEngine.postIndependentUserCommand(
                "wash mode cleanup: " + source,
                () -> {
                    boolean cleaned = controller.cleanupRequestBit(source);
                    Log.i(
                            TAG,
                            "wash mode request cleanup "
                                    + (cleaned ? "accepted" : "deferred")
                                    + " by "
                                    + source);
                });
    }

    private void handleScreenOffFallback() {
        screenOffObserved = true;
        physicalWakeActions.onSleep();
        cancelAncillaryWakeTasks();
        requestWashModeCleanup("SCREEN_OFF");
    }

    private void handleScreenOnFallback() {
        screenOffObserved = false;
        requestWashModeCleanup("SCREEN_ON");
        physicalWakeActions.onScreenOn();
    }

    private boolean isScreenInteractive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isInteractive();
        } catch (Throwable ignored) {
            return !screenOffObserved;
        }
    }

    @Override
    public void onCreate() {
        Log.i(TAG, "onCreate()");
        super.onCreate();
        EmbeddedAppWindows.initialize(this);
        enableWifiOnStartup();
        StartupBluetooth.enable(this);
        energyWidgets = new EnergyWidgetController(this);
        fuelFlapNotifier = new FuelFlapNotifier(this);
        cabinTemperature = CabinTemperatureController.get(this);
        clearApps = new ClearAppsController(this::performCloseAllApps);
        ApplyEngine.activateWake("service create");
        HeadlightSelectionController.beginWake(getApplicationContext());
        // A stale file from an earlier boot is fail-closed and removed on first service creation.
        ApolloSettingsRuntimeState.isEnabled(this);
        washModeController = WashModeController.create(this);
        powerHoldController = PowerHoldController.create(this);
        powerHoldStatusTracker = PowerHoldStatusTracker.create(this, this::publishPowerHoldStatus);
        try {
            vehicleStateControllers = VehicleStateControllers.get(getApplicationContext());
        } catch (RuntimeException e) {
            Log.w(TAG, "start vehicle state controllers: " + e.getMessage());
        }
        try {
            initializeScenarios(new ScenarioEngine(this));
        } catch (RuntimeException e) {
            Log.w(TAG, "start scenario engine: " + e.getMessage());
        }
        if (activeInstance == null) activeInstance = this;
        try {
            ContextCompat.registerReceiver(
                    this,
                    powerHoldStatusRequestReceiver,
                    new IntentFilter(ACTION_REQUEST_POWER_HOLD_STATUS),
                    BIND_PERMISSION,
                    mainHandler,
                    ContextCompat.RECEIVER_EXPORTED);
            powerHoldStatusReceiverRegistered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "register Power Hold status receiver: " + e.getMessage());
        }
        screenOffObserved = !isScreenInteractive();
        initializeCarPowerManager();
        setModesReceiverDynamic =
                new SetModesReceiverDynamic(
                        this::handleScreenOffFallback, this::handleScreenOnFallback);
        screenLiftStateObserver = new ScreenLiftStateObserver(getApplicationContext());
        screenLiftStateObserver.register();

        Log.i(TAG, "onCreated");
    }

    @SuppressWarnings("deprecation") // System Native can enable Wi-Fi on Android 11.
    private void enableWifiOnStartup() {
        if (!WIFI_STARTUP_IN_PROGRESS.compareAndSet(false, true)) return;
        Context app = getApplicationContext();
        // Keep Wi-Fi Binder calls off main and independent from the CarPower worker.
        // A service recreation cannot add another worker while a request is still running.
        Thread worker =
                new Thread(
                        () -> {
                            try {
                                WifiManager wifi = app.getSystemService(WifiManager.class);
                                if (wifi == null) {
                                    Log.w(TAG, "startup Wi-Fi: manager unavailable");
                                    return;
                                }
                                int state = wifi.getWifiState();
                                if (state == WifiManager.WIFI_STATE_ENABLED
                                        || state == WifiManager.WIFI_STATE_ENABLING) {
                                    Log.i(TAG, "startup Wi-Fi: already enabled or enabling");
                                    return;
                                }
                                if (wifi.setWifiEnabled(true)) {
                                    Log.i(TAG, "startup Wi-Fi: enable request accepted");
                                } else {
                                    Log.w(TAG, "startup Wi-Fi: enable request rejected");
                                }
                            } catch (RuntimeException error) {
                                Log.w(TAG, "startup Wi-Fi: enable request failed", error);
                            } finally {
                                WIFI_STARTUP_IN_PROGRESS.set(false);
                            }
                        },
                        "NativeStartupWifi");
        worker.setDaemon(true);
        worker.start();
    }

    private void handlePowerStateChanged(int state) {
        if (serviceDestroyed) return;
        Log.i(TAG, "Power state changed: " + state + " (" + powerStateName(state) + ")");
        if (isWakeState(state)) {
            ScenarioTriggerPersistence.wake(this, state);
            requestWashModeCleanup("power state " + powerStateName(state));
            ApplyEngine.activateWake("power state " + powerStateName(state));
            HeadlightSelectionController.beginWake(getApplicationContext());
            boolean screenReady =
                    isScreenInteractive()
                            || state == CarPowerManager.CarPowerStateListener.ON
                            || state == CarPowerManager.CarPowerStateListener.SHUTDOWN_CANCELLED;
            if (screenReady) {
                screenOffObserved = false;
            } else {
                Log.i(TAG, "screen-dependent wake actions deferred until SCREEN_ON");
            }
            physicalWakeActions.onWake(screenReady);
            return;
        }
        if (isSleepOrShutdownState(state)) {
            ScenarioTriggerPersistence.sleep(this, state);
            screenOffObserved = true;
            physicalWakeActions.onSleep();
            cancelAncillaryWakeTasks();
            releaseAllEmbeddedDisplays();
            requestWashModeCleanup("power state " + powerStateName(state));
            ApplyEngine.resetRestoreGate("power state " + powerStateName(state));
        }
        Log.i(TAG, "onStateChanged() ignored state: " + state);
    }

    /** Состояния питания, трактуемые как «пробуждение → нужно применить настройки». */
    private static boolean isWakeState(int state) {
        return state == CarPowerManager.CarPowerStateListener.ON // 6
                || state == CarPowerManager.CarPowerStateListener.SUSPEND_EXIT // 3
                || state == CarPowerManager.CarPowerStateListener.WAIT_FOR_VHAL // 1
                || state == CarPowerManager.CarPowerStateListener.SHUTDOWN_CANCELLED; // 8
    }

    /** Состояния «уход в сон / выключение» — момент сбросить req3-гейт внешнего синка режима. */
    private static boolean isSleepOrShutdownState(int state) {
        return state == CarPowerManager.CarPowerStateListener.SUSPEND_ENTER // 2
                || state == CarPowerManager.CarPowerStateListener.SHUTDOWN_ENTER // 5
                || state == CarPowerManager.CarPowerStateListener.SHUTDOWN_PREPARE; // 7
    }

    private static String powerStateName(int state) {
        switch (state) {
            case CarPowerManager.CarPowerStateListener.WAIT_FOR_VHAL:
                return "WAIT_FOR_VHAL";
            case CarPowerManager.CarPowerStateListener.SUSPEND_ENTER:
                return "SUSPEND_ENTER";
            case CarPowerManager.CarPowerStateListener.SUSPEND_EXIT:
                return "SUSPEND_EXIT";
            case CarPowerManager.CarPowerStateListener.SHUTDOWN_ENTER:
                return "SHUTDOWN_ENTER";
            case CarPowerManager.CarPowerStateListener.ON:
                return "ON";
            case CarPowerManager.CarPowerStateListener.SHUTDOWN_PREPARE:
                return "SHUTDOWN_PREPARE";
            case CarPowerManager.CarPowerStateListener.SHUTDOWN_CANCELLED:
                return "SHUTDOWN_CANCELLED";
            default:
                return "STATE_" + state;
        }
    }

    //    private void handleSuspendEnter() {
    //        Log.i(TAG, "SUSPEND_ENTER received - System is entering suspend-to-RAM");
    //
    //        // Perform cleanup operations before suspend
    //        // Note: You have limited time (default 5 seconds) to complete tasks :cite[3]
    //        cleanupBeforeSuspend();
    //
    //        Log.i(TAG, "Ready for suspend");
    //    }
    //    private void cleanupBeforeSuspend() {
    //        // Add your cleanup logic here:
    //        // - Save application state
    //        // - Close network connections
    //        // - Release resources
    //        // - Stop ongoing operations
    //
    //        try {
    //            // Example cleanup operations
    //            Log.i(TAG, "Performing pre-suspend cleanup...");
    //            Thread.sleep(500); // Simulate cleanup work
    //        } catch (InterruptedException e) {
    //            Thread.currentThread().interrupt();
    //        }
    //    }

    private void initializeCarPowerManager() {
        carPowerThread = new HandlerThread("SetModesCarPower");
        carPowerThread.start();
        Handler worker = new Handler(carPowerThread.getLooper());
        carPowerHandler = worker;
        if (!worker.post(() -> createCarPowerConnectionOnWorker(worker))) {
            carPowerHandler = null;
            carPowerThread.quitSafely();
        }
    }

    private void createCarPowerConnectionOnWorker(Handler worker) {
        if (serviceDestroyed || carPowerHandler != worker) return;
        try {
            // Подключаемся к CarService через lifecycle-колбэк: если CarService перезапустится
            // (обычное дело на этом OEM), мы заново получим CarPowerManager и перерегистрируем
            // слушатель питания. DO_NOT_WAIT запускает bind/retry, но не блокирует worker (и тем
            // более main) бесконечным 50-мс polling, когда car_service ещё не опубликован.
            Car created =
                    Car.createCar(
                            getApplicationContext(),
                            worker,
                            Car.CAR_WAIT_TIMEOUT_DO_NOT_WAIT,
                            this::dispatchCarLifecycleToWorker);
            if (created == null) {
                Log.e(TAG, "Car.createCar returned null");
                scheduleCarPowerReconnectOnWorker(
                        "create returned null", CAR_POWER_RECONNECT_DELAY_MS);
                return;
            }
            if (serviceDestroyed || carPowerHandler != worker) {
                created.disconnect();
                return;
            }
            mCar = created;
            scheduleCarPowerReconnectOnWorker("connect watchdog", CAR_POWER_CONNECT_WATCHDOG_MS);
        } catch (Throwable e) {
            Log.e(TAG, "Error initializing CarPowerManager", e);
            scheduleCarPowerReconnectOnWorker("create failed", CAR_POWER_RECONNECT_DELAY_MS);
        }
    }

    /** android.car forces lifecycle delivery through main; keep that callback enqueue-only. */
    private void dispatchCarLifecycleToWorker(Car car, boolean ready) {
        Handler worker = carPowerHandler;
        if (serviceDestroyed || worker == null) return;
        if (!worker.post(() -> handleCarLifecycleOnWorker(car, ready))) {
            Log.w(TAG, "Car lifecycle dropped: worker stopped, ready=" + ready);
        }
    }

    private void handleCarLifecycleOnWorker(Car car, boolean ready) {
        if (serviceDestroyed || car != mCar) return;
        Log.i(TAG, "Car lifecycle: ready=" + ready);
        if (!ready) {
            carPowerCallbackGate.invalidateCurrent();
            clearPublishedCarPowerManager(carPowerManager);
            scheduleCarPowerReconnectOnWorker(
                    "lifecycle disconnected", CAR_POWER_RECONNECT_DELAY_MS);
            return;
        }
        Handler worker = carPowerHandler;
        if (worker != null) worker.removeCallbacks(carPowerReconnectRunnable);
        try {
            CarPowerManager manager = (CarPowerManager) car.getCarManager(Car.POWER_SERVICE);
            if (serviceDestroyed || car != mCar) return;
            if (manager == null) {
                carPowerCallbackGate.invalidateCurrent();
                clearPublishedCarPowerManager(carPowerManager);
                Log.e(TAG, "Failed to get CarPowerManager");
                scheduleCarPowerReconnectOnWorker(
                        "power manager unavailable", CAR_POWER_RECONNECT_DELAY_MS);
                return;
            }
            CarPowerManager previous = carPowerManager;
            if (previous != null && previous != manager) {
                carPowerCallbackGate.invalidateCurrent();
                clearPublishedCarPowerManager(previous);
                try {
                    previous.clearListener();
                } catch (Throwable e) {
                    Log.w(TAG, "clear stale CarPower listener failed: " + e.getMessage());
                }
            }
            carPowerManager = manager;
            GlobalVars.mCarPowerManager = manager;
            registerPowerStateListenerOnWorker(manager);
        } catch (Throwable e) {
            carPowerCallbackGate.invalidateCurrent();
            clearPublishedCarPowerManager(carPowerManager);
            Log.e(TAG, "getCarManager(POWER_SERVICE) failed", e);
            scheduleCarPowerReconnectOnWorker("power manager failed", CAR_POWER_RECONNECT_DELAY_MS);
        }
    }

    private void registerPowerStateListenerOnWorker(CarPowerManager manager) {
        carPowerCallbackGate.invalidateCurrent();
        long generation = CarPowerCallbackGate.REJECTED_GENERATION;
        try {
            // setListener в Android 11 кидает IllegalStateException, если слушатель уже
            // установлен ("Listener must be cleared first") — защищаемся clearListener'ом
            // на случай повторного ready-колбэка без дисконнекта между ними.
            try {
                manager.clearListener();
            } catch (Throwable ignored) {
                // слушатель не был установлен — это нормально
            }
            if (serviceDestroyed || manager != carPowerManager) return;
            generation = carPowerCallbackGate.beginRegistration();
            if (generation == CarPowerCallbackGate.REJECTED_GENERATION) return;
            final long listenerGeneration = generation;
            CarPowerManager.CarPowerStateListener listener =
                    state -> dispatchPowerStateFromBinder(listenerGeneration, state);
            manager.setListener(listener);
            Log.i(TAG, "CarPowerStateListener registered");
        } catch (NoSuchMethodError e) {
            carPowerCallbackGate.invalidate(generation);
            clearPublishedCarPowerManager(manager);
            Log.w(TAG, "setListener(Listener) not available on this platform, skipping");
        } catch (Throwable e) {
            carPowerCallbackGate.invalidate(generation);
            clearPublishedCarPowerManager(manager);
            Log.e(TAG, "setListener failed: " + e.getMessage());
            scheduleCarPowerReconnectOnWorker(
                    "listener registration failed", CAR_POWER_RECONNECT_DELAY_MS);
        }
    }

    private void scheduleCarPowerReconnectOnWorker(String reason, long delayMs) {
        Handler worker = carPowerHandler;
        if (serviceDestroyed || worker == null) return;
        worker.removeCallbacks(carPowerReconnectRunnable);
        if (worker.postDelayed(carPowerReconnectRunnable, delayMs)) {
            Log.i(TAG, "CarPower reconnect scheduled in " + delayMs + "ms: " + reason);
        } else {
            Log.w(TAG, "CarPower reconnect dropped: worker stopped");
        }
    }

    private void reconnectCarPowerOnWorker() {
        Handler worker = carPowerHandler;
        if (serviceDestroyed || worker == null || Looper.myLooper() != worker.getLooper()) return;
        Log.w(TAG, "CarPower connection watchdog fired; recreating connection");
        carPowerCallbackGate.invalidateCurrent();
        releaseCarPowerManagerOnWorker(carPowerManager);
        createCarPowerConnectionOnWorker(worker);
    }

    private void dispatchPowerStateFromBinder(long generation, int state) {
        Handler worker = carPowerHandler;
        if (serviceDestroyed || worker == null) return;
        Runnable forward =
                () -> {
                    if (serviceDestroyed || !carPowerCallbackGate.isCurrent(generation)) return;
                    mainHandler.post(
                            () -> {
                                if (carPowerCallbackGate.isCurrent(generation)) {
                                    handlePowerStateChanged(state);
                                }
                            });
                };
        if (Looper.myLooper() == worker.getLooper()) forward.run();
        else if (!worker.post(forward)) Log.w(TAG, "CarPower state dropped: worker stopped");
    }

    private void clearPublishedCarPowerManager(CarPowerManager expected) {
        if (expected == null) return;
        if (carPowerManager == expected) carPowerManager = null;
        if (GlobalVars.mCarPowerManager == expected) GlobalVars.mCarPowerManager = null;
    }

    private void releaseCarPowerManagerAsync() {
        carPowerCallbackGate.close();
        Handler worker = carPowerHandler;
        HandlerThread thread = carPowerThread;
        carPowerHandler = null;

        CarPowerManager published = carPowerManager;
        clearPublishedCarPowerManager(published);
        if (worker == null || thread == null) {
            mCar = null;
            return;
        }

        boolean queued =
                worker.postAtFrontOfQueue(
                        () -> {
                            try {
                                releaseCarPowerManagerOnWorker(published);
                            } finally {
                                worker.removeCallbacksAndMessages(null);
                                thread.quitSafely();
                            }
                        });
        if (!queued) {
            // The worker looper is already gone. Never move vendor Binder cleanup back to main.
            carPowerManager = null;
            mCar = null;
            thread.quitSafely();
            Log.w(TAG, "CarPower cleanup dropped: worker already stopped");
        }
    }

    private void releaseCarPowerManagerOnWorker(CarPowerManager published) {
        CarPowerManager manager = carPowerManager;
        if (manager == null) manager = published;
        carPowerManager = null;
        if (GlobalVars.mCarPowerManager == manager) GlobalVars.mCarPowerManager = null;
        if (manager != null) {
            try {
                manager.clearListener();
                Log.i(TAG, "CarPowerStateListener unregistered");
            } catch (NoSuchMethodError e) {
                Log.w(TAG, "clearListener() not available on this platform");
            } catch (Throwable e) {
                Log.w(TAG, "clearListener() failed: " + e.getMessage());
            }
        }

        Car car = mCar;
        mCar = null;
        if (car != null) {
            try {
                car.disconnect();
            } catch (Throwable e) {
                Log.w(TAG, "Car disconnect failed: " + e.getMessage());
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // handler.post(checkScreenState);

        // String action = "";
        // if (intent != null && intent.getAction() != null) action = intent.getAction();

        // Log.i(TAG, "onStartCommand() Intent: " + action);
        // if (!isWorking) {
        Notification notification =
                new NotificationCompat.Builder(this, CHANNEL_ID)
                        .setContentTitle("Screen Monitor")
                        .setContentText("Monitoring screen state")
                        .setSmallIcon(R.drawable.ic_launcher_foreground)
                        .build();

        createNotificationChannel();
        startForeground(1, notification);

        // Fallback-подписку на пробуждение через броадкасты держим ВСЕГДА (belt-and-suspenders),
        // а не только когда mCarPowerManager==null: слушатель питания может «протухнуть» при
        // рестарте CarService, и тогда единственным триггером остаётся SCREEN_ON/GARAGE_MODE_OFF.
        // Восстановление настроек запускается отдельно из сохранённого ACC-цикла.
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction("android.intent.action.KEYCODE_SWC_USER_DEFINE");
            filter.addAction("com.android.server.jobscheduler.GARAGE_MODE_OFF");
            filter.addAction("android.intent.action.SCREEN_ON");
            filter.addAction("android.intent.action.SCREEN_OFF");
            ContextCompat.registerReceiver(
                    getApplicationContext(),
                    setModesReceiverDynamic,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED);
            receiverRegistered = true;
        }

        // BOOT_COMPLETED и QINGGAN_BOOT_COMPLETE оба стартуют этот же экземпляр сервиса.
        // Инициализация
        // зависимостей и delayed-задач нужна один раз; повторный onStartCommand не должен плодить
        // bind/UI.
        if (!startupInitialized) {
            startupInitialized = true;
            requestSavedConfigSync("service start");
            ApplyEngine.activateWake("service start");
            restoreAutoLightState();
            restoreWiperColdState();
            startTripStatsService();
            startBatteryHeatService();
            scheduleAncillaryWakeTasks();
            applicationStartup = new ApplicationStartupController(this);
            applicationStartup.start(
                    () -> {
                        mainHandler.removeCallbacks(autoLaunchRunnable);
                        mainHandler.removeCallbacks(mediaAutoLaunchRunnable);
                    },
                    () -> mainHandler.removeCallbacks(passengerAutoLaunchRunnable));
            Log.i(TAG, "onStartCommand(): startup initialized");
        } else {
            Log.i(TAG, "onStartCommand(): already initialized");
        }
        // Both an ACC notification and a normal service restart reconcile the same durable claim.
        ApplyEngine.scheduleAccApply(this);
        if (intent != null && "ru.big.town.anative.APPLY_APOLLO".equals(intent.getAction())) {
            ApplyEngine.applyApolloTargets(this);
        }
        // if(action.equals("ru.big.town.anative.APPLY_DRIVE_MODES")){
        //  Log.i(TAG, "onStartCommand() Intent is ru.big.town.anative.APPLY_DRIVE_MODES!");
        // LocalBroadcastManager.getInstance(this).sendBroadcast(new
        // Intent("ru.big.town.anative.APPLY_DRIVE_MODES"));
        // }
        return START_STICKY;
    }

    private void handleQuickActionsMode(Message msg) {
        Bundle data = msg.getData();
        boolean open = data != null && data.getBoolean(QuickActionsProtocol.OPEN);
        quickActionsOpen = open;
        quickActionsClient = open ? msg.replyTo : null;
        Log.i(TAG, "Quick actions mode=" + open);
        sendQuickActionsMode(open);
    }

    private void handleQuickActionsExecute(Message msg) {
        Bundle data = msg.getData();
        String action = data == null ? null : data.getString(QuickActionsProtocol.EXECUTE_ACTION);
        if (action == null || action.isEmpty()) {
            return;
        }
        new ScenarioActionExecutor(this)
                .execute(
                        action,
                        (accepted, error) -> {
                            Log.i(
                                    TAG,
                                    "Quick action "
                                            + action
                                            + " accepted="
                                            + accepted
                                            + (error == null ? "" : " error=" + error));
                            if (error != null && !error.isEmpty()) {
                                android.widget.Toast.makeText(
                                                getApplicationContext(),
                                                error,
                                                android.widget.Toast.LENGTH_LONG)
                                        .show();
                            }
                        });
    }

    private void sendQuickActionsMode(boolean open) {
        Intent intent = new Intent(QuickActionsProtocol.MODE_BROADCAST);
        intent.putExtra(QuickActionsProtocol.OPEN, open);
        // The keymanager process may not hold WRITE_SECURE_SETTINGS; the hook expires the mode by
        // itself after eight seconds without navigation, so a spoofed broadcast cannot persist.
        sendBroadcast(intent);
    }

    static void forwardQuickActionsNavigation(String step) {
        SetModesService service = activeInstance;
        if (service == null || !service.quickActionsOpen || service.quickActionsClient == null) {
            return;
        }
        if (!QuickActionsProtocol.isStep(step)) {
            return;
        }
        Message message = Message.obtain(null, QuickActionsProtocol.NAVIGATE);
        message.getData().putString(QuickActionsProtocol.STEP, step);
        try {
            service.quickActionsClient.send(message);
        } catch (RemoteException failure) {
            Log.w(TAG, "Quick actions client is gone", failure);
            service.quickActionsOpen = false;
            service.quickActionsClient = null;
            service.sendQuickActionsMode(false);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel =
                    new NotificationChannel(
                            CHANNEL_ID, "Screen Monitor", NotificationManager.IMPORTANCE_LOW);
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) manager.createNotificationChannel(channel);
        }
    }

    final Messenger serviceMessenger = new Messenger(new IncomingHandler());

    @Override
    public IBinder onBind(Intent intent) {
        return serviceMessenger.getBinder();
    }

    @Override
    public void onDestroy() {
        HeadlightSelectionController.WAKE.sleep();
        Log.i(TAG, "onDestroy()");
        if (applicationStartup != null) applicationStartup.close();
        if (suspensionWidget != null) suspensionWidget.close();
        if (brightnessWidget != null) brightnessWidget.close();
        if (recirculationWidget != null) {
            recirculationWidget.close();
        }
        if (fragranceWidget != null) fragranceWidget.close();
        if (fuelFlapNotifier != null) fuelFlapNotifier.close();
        if (fuelFlapWidget != null) {
            fuelFlapWidget.close();
        }
        if (headlightWidget != null) {
            headlightWidget.close();
        }
        if (wiperMaintenanceWidget != null) {
            wiperMaintenanceWidget.close();
        }
        if (energyWidgets != null) energyWidgets.close();
        if (cabinTemperature != null) cabinTemperature.close();
        if (carPlayVehicle != null) carPlayVehicle.destroy();
        if (carPlayAudio != null) carPlayAudio.destroy();
        if (clearApps != null) clearApps.close();
        voiceCommands.close();
        closeScenarios();
        serviceDestroyed = true;
        ApplyEngine.stopEarlyDriveRestore("service destroyed");

        releaseAllEmbeddedDisplays();
        if (powerHoldStatusReceiverRegistered) {
            try {
                unregisterReceiver(powerHoldStatusRequestReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            powerHoldStatusReceiverRegistered = false;
        }
        PowerHoldStatusTracker powerHoldTracker = powerHoldStatusTracker;
        powerHoldStatusTracker = null;
        if (powerHoldTracker != null) powerHoldTracker.close();
        vehicleStateControllers = null;
        powerHoldController = null;
        releaseCarPowerManagerAsync();
        physicalWakeActions.onSleep();
        cancelAncillaryWakeTasks();
        mainHandler.removeCallbacksAndMessages(null);
        ScreenLiftStateObserver liftObserver = screenLiftStateObserver;
        screenLiftStateObserver = null;
        if (liftObserver != null) liftObserver.close();
        if (receiverRegistered) {
            try {
                getApplicationContext().unregisterReceiver(setModesReceiverDynamic);
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "unregisterReceiver: not registered");
            }
            receiverRegistered = false;
        }
        super.onDestroy();
    }

    /** Уведомить клиента о завершении цикла «Применить» (разблокировка кнопки). */
    static void notifyApplyDone(Messenger client) {
        if (client == null) return;
        try {
            client.send(Message.obtain(null, MSG_RESULT));
        } catch (RemoteException e) {
            Log.w(TAG, "notifyApplyDone failed: " + e.getMessage());
        }
    }

    /**
     * Команда «звёздочки» на руле: разовая отправка пресета 1/2. Выполняется на последовательном
     * потоке {@link ApplyEngine}, чтобы не отправлять в CAN одновременно с циклом применения
     * (раньше взаимное исключение обеспечивал флаг GlobalVars.running, общий с worker'ом применения
     * — сохраняем ту же гарантию, но без сырых потоков).
     */
    public static void worker(int repeat, int pause, int mode, int msg_arg1) {
        Log.i(
                TAG,
                " Call worker"
                        + String.format(
                                " repeat: %d, pause: %d, mode %d, msg_arg1: %d",
                                repeat, pause, mode, msg_arg1));
        if (GlobalVars.SAVE_CONTEXT == null || mode != MSG_APPLY_DRIVE_MODES_STAR_BUTTON) return;

        ApplyEngine.postUserCommand(
                "star button " + msg_arg1,
                () -> {
                    MainActivity.loadModes(GlobalVars.SAVE_CONTEXT);
                    Log.i(TAG, " Run customCommandStarButton");
                    if (msg_arg1 == 1)
                        MainActivity.setCanValues(
                                1,
                                MainActivity.getCustomCommandStarButton1(),
                                "star button command 1");
                    if (msg_arg1 == 2)
                        MainActivity.setCanValues(
                                1,
                                MainActivity.getCustomCommandStarButton2(),
                                "star button command 2");
                });
    }
}
