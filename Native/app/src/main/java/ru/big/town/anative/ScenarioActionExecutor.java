package ru.big.town.anative;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;

import ru.big.town.common.ScenarioProtocol;
import ru.big.town.common.WallpaperProtocol;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Выполнение действий сценария.
 *
 * <p>Где семантика совпадает с кнопками руля, действие делегируется существующему диспетчеру {@link
 * SetModesReceiverDynamic#handleSteerAction} (режимы, toggle-команды, своя CAN, сплиты, звонки,
 * навигация). Остальное — отдельные on/off, свет, мойка, сиденья/окна, лючки, заряд, Power Hold и
 * сервисные действия — выполняется теми же контроллерами, что и голосовой путь.
 *
 * <p>Работающий голосовой помощник намеренно не изменён: его сессионная обвязка (токен, дедлайн,
 * ответ) остаётся в {@code VoiceCommandController}.
 */
final class ScenarioActionExecutor {
    private static final long DEADLINE_MS = 7000L;

    /** Результат попытки; для последовательностей вызывается ровно один раз. */
    interface Completion {
        void onFinished(boolean accepted, String error);
    }

    private final SetModesService service;

    ScenarioActionExecutor(SetModesService service) {
        this.service = service;
    }

    void executeTriggered(String action, long trip, Completion completion) {
        if (action != null && action.startsWith(ScenarioProtocol.ACTION_RUN_PREFIX)) {
            boolean started =
                    service.runTriggeredScenario(
                            action.substring(ScenarioProtocol.ACTION_RUN_PREFIX.length()),
                            (nested, result) -> executeTriggered(nested, trip, result));
            completion.onFinished(started, started ? null : "Сценарий недоступен");
            return;
        }
        if (action == null
                || (!HeadlightCommandController.handles(action)
                        && !action.startsWith("rear_fog:")
                        && !action.startsWith("auto_light:"))) {
            execute(action, completion);
            return;
        }
        HeadlightWakePolicy wake = HeadlightSelectionController.WAKE;
        if (!wake.allowsTrip(trip)) {
            completion.onFinished(false, "Свет пропущен до начала поездки");
            return;
        }
        if (action.startsWith("auto_light:")) {
            ApplyEngine.postWakeAction(
                    "scenario " + action,
                    () -> {
                        if (!wake.allowsTrip(trip)) return false;
                        AutoLightSettings.set(service, action.endsWith(":on"));
                        return true;
                    },
                    result -> completeLightAction(result, completion));
            return;
        }
        ManualAutoGate.Ticket ticket = LightSensorService.reserveHeadlightCommand();
        ApplyEngine.postWakeAction(
                "scenario " + action,
                () ->
                        CanSender.runGuardedSend(
                                () -> wake.allowsTrip(trip),
                                () ->
                                        action.startsWith("rear_fog:")
                                                ? RearFogController.execute(service, action)
                                                        .isEmpty()
                                                : HeadlightCommandController.execute(
                                                                service, action)
                                                        .accepted),
                result -> {
                    ticket.close();
                    completeLightAction(result, completion);
                });
    }

    private static void completeLightAction(
            ApplyEngine.WakeActionResult result, Completion completion) {
        boolean accepted = result == ApplyEngine.WakeActionResult.SUCCESS;
        completion.onFinished(accepted, accepted ? null : "Команда света не выполнена");
    }

    void execute(String action, Completion completion) {
        if (action == null || action.isEmpty()) {
            completion.onFinished(false, "Пустое действие");
            return;
        }
        if (WallpaperProtocol.handles(action)) {
            setWallpaper(action, completion);
            return;
        }
        // Разовые OEM-записи сидений и окон: после отправки их нельзя откатить или отменить.
        if (SeatCommand.handles(action) || WindowCommand.handles(action)) {
            executeIndependentWrite(action, completion);
            return;
        }
        if (VehicleClimateAction.handles(action)) {
            VehicleClimateActionController.execute(
                    service,
                    action,
                    () -> true,
                    error -> completion.onFinished(error == null, error));
            return;
        }
        if (ru.big.town.common.QuickControlProtocol.handles(action)) {
            QuickControlController.execute(
                    service, action, error -> completion.onFinished(error.isEmpty(), error));
            return;
        }
        if (action.startsWith("app:")) {
            launchApp(action.substring(4), completion);
            return;
        }
        if (action.startsWith("port_cap:")) {
            openPortCap(action, completion);
            return;
        }
        if (action.startsWith("fuel_charge:")) {
            applyFuelCharge(action, completion);
            return;
        }
        if ("power_hold".equals(action)) {
            service.activateVoicePowerHold(
                    () -> true,
                    result ->
                            completion.onFinished(result.isAccepted(), describePowerHold(result)));
            return;
        }
        if (service.isVoiceServiceAction(action)) {
            runServiceAction(action, completion);
            return;
        }
        if (action.startsWith("suspension_maintenance:")
                || action.startsWith("forced_ev:")
                || action.startsWith("pedestrian:")) {
            setToggle(action, completion);
            return;
        }
        if ("wash".equals(action)) {
            WashModePolicy.Outcome result = service.activateVoiceWash();
            completion.onFinished(
                    result == WashModePolicy.Outcome.ACCEPTED,
                    result == WashModePolicy.Outcome.NOT_IN_PARK
                            ? "Для режима мойки переведите селектор в P"
                            : null);
            return;
        }
        // Режимы, toggle-команды, своя CAN и системная навигация: семантика совпадает с рулём.
        SetModesReceiverDynamic.executeSteerAction(
                service, action, result -> completion.onFinished(result.accepted, result.error));
    }

    private void executeIndependentWrite(String action, Completion completion) {
        String[] error = {null};
        ApplyEngine.postIndependentUserCommand(
                "scenario " + action,
                () ->
                        error[0] =
                                OemCommandSender.send(
                                        action,
                                        SystemClock.elapsedRealtime() + DEADLINE_MS,
                                        service.voiceTransport()),
                () ->
                        completion.onFinished(
                                error[0] == null,
                                error[0] == null
                                        ? null
                                        : "Не удалось отправить команду автомобилю"));
    }

    private void setWallpaper(String action, Completion completion) {
        String[] error = {"Не удалось сменить обои"};
        ApplyEngine.postIndependentUserCommand(
                "scenario wallpaper",
                () -> {
                    try {
                        Bundle result =
                                service.getContentResolver()
                                        .call(
                                                android.net.Uri.parse(
                                                        "content://" + WallpaperProtocol.AUTHORITY),
                                                WallpaperProtocol.METHOD_SET,
                                                WallpaperProtocol.wallpaperId(action),
                                                null);
                        if (result != null && result.getBoolean(WallpaperProtocol.RESULT_APPLIED)) {
                            error[0] = null;
                        }
                    } catch (RuntimeException exception) {
                        android.util.Log.w(
                                "ScenarioWallpaper", "Wallpaper change failed", exception);
                    }
                },
                () -> completion.onFinished(error[0] == null, error[0]));
    }

    /** Открытие приложения через сплит-хост на физическом экране (как в Full-ветке голоса). */
    private void launchApp(String pkg, Completion completion) {
        // The launcher reports the start request independently of later window rendering.
        final AtomicBoolean settled = new AtomicBoolean();
        Handler handler = new Handler(Looper.getMainLooper());
        Runnable timeout = () -> settleFailure(settled, completion);
        handler.postDelayed(timeout, DEADLINE_MS);
        try {
            ClusterMediaHostActivity.closeForPackage(pkg);
            boolean fullscreen =
                    FullscreenPackagePolicy.contains(
                            android.provider.Settings.Global.getString(
                                    service.getContentResolver(), "voyahtune_fullscreen_apps"),
                            pkg);
            AppDisplayLauncher.launch(
                    service,
                    pkg,
                    0,
                    fullscreen,
                    () -> true,
                    () -> {
                        handler.removeCallbacks(timeout);
                        settleFailure(settled, completion);
                    },
                    () -> {
                        handler.removeCallbacks(timeout);
                        if (settled.compareAndSet(false, true)) completion.onFinished(true, null);
                    });
        } catch (RuntimeException e) {
            handler.removeCallbacks(timeout);
            settleFailure(settled, completion);
        }
    }

    private static void settleFailure(AtomicBoolean settled, Completion completion) {
        if (settled.compareAndSet(false, true)) {
            completion.onFinished(false, "Не удалось открыть приложение");
        }
    }

    private void openPortCap(String action, Completion completion) {
        PortCapController.OpenResult opened = PortCapController.open(service, action);
        String error =
                opened.outcome == PortCapController.Outcome.NOT_IN_PARK
                        ? "Для открытия лючка переведите селектор в P"
                        : opened.outcome == PortCapController.Outcome.STATE_UNAVAILABLE
                                ? "Не удалось проверить положение селектора"
                                : opened.outcome == PortCapController.Outcome.TRANSPORT_FAILURE
                                        ? "Не удалось отправить команду открытия лючка"
                                        : null;
        completion.onFinished(opened.outcome == PortCapController.Outcome.ACCEPTED, error);
    }

    private void applyFuelCharge(String action, Completion completion) {
        final int percent;
        try {
            percent = Integer.parseInt(action.substring("fuel_charge:".length()));
            VehicleRestorePolicy.requireSaveChargeLevel(percent);
        } catch (IllegalArgumentException e) {
            completion.onFinished(false, "Некорректный уровень поддержания заряда");
            return;
        }
        SaveChargeSequence.Result result = SaveChargeController.apply(service, percent, () -> true);
        boolean confirmed = result.outcome == SaveChargeSequence.Outcome.CONFIRMED;
        completion.onFinished(
                confirmed, confirmed ? null : SaveChargeController.error(result, percent));
    }

    private void runServiceAction(String action, Completion completion) {
        try {
            service.executeVoiceServiceAction(action, replyReceiver(completion));
        } catch (RuntimeException e) {
            completion.onFinished(false, "Не удалось выполнить команду");
        }
    }

    private void setToggle(String action, Completion completion) {
        final String key;
        final boolean value;
        if (action.startsWith("suspension_maintenance:")) {
            key = "suspensionMaintenance";
            value = action.endsWith(":on");
        } else if (action.startsWith("forced_ev:")) {
            key = "forcedEv";
            value = action.endsWith(":on");
        } else {
            // В prefs инвертированная семантика: true = звук пешеходов выключен.
            key = "disablePedestrianSound";
            value = action.endsWith(":off");
        }
        final AtomicBoolean accepted = new AtomicBoolean();
        ApplyEngine.postUserCommand(
                "scenario " + action,
                () -> {
                    boolean sent =
                            "forcedEv".equals(key)
                                    ? MainActivity.sendForcedEvCommand(value)
                                    : "suspensionMaintenance".equals(key)
                                            ? MainActivity.sendSuspensionMaintenanceCommand(
                                                    service, value)
                                            : MainActivity.sendPedestrianSoundCommand(value);
                    if (sent) {
                        MainActivity.persistSavedToggle(service, key, value);
                        accepted.set(true);
                    }
                },
                () ->
                        completion.onFinished(
                                accepted.get(),
                                accepted.get() ? null : "Автомобиль не принял команду"));
    }

    private static String describePowerHold(PowerHoldPolicy.Outcome result) {
        if (result.isAccepted()) return null;
        if (result == PowerHoldPolicy.Outcome.NOT_IN_PARK)
            return "Для Power Hold переведите селектор в P";
        if (result == PowerHoldPolicy.Outcome.LOW_BATTERY)
            return "Для Power Hold нужен заряд не ниже 15%";
        if (result == PowerHoldPolicy.Outcome.RESULT_UNKNOWN)
            return "Результат команды Power Hold неизвестен";
        if (result == PowerHoldPolicy.Outcome.STATE_UNAVAILABLE)
            return "Не удалось проверить состояние автомобиля для Power Hold";
        return "Автомобиль не принял команду Power Hold";
    }

    private static ResultReceiver replyReceiver(Completion completion) {
        return new ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                completion.onFinished(
                        resultCode == 1, resultData == null ? null : resultData.getString("error"));
            }
        };
    }
}
