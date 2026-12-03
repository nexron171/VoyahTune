package ru.big.town.anative;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import ru.big.town.common.HeadlightWidgetProtocol;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Durable widget intent; wake retries cannot overwrite a newer explicit selection. */
final class HeadlightSelectionController {
    static final String SAVED_MODE = "headlightWidgetMode";
    static final HeadlightWakePolicy WAKE = new HeadlightWakePolicy();

    private HeadlightSelectionController() {}

    static int selected(Context context) {
        return preferences(context).getInt(SAVED_MODE, HeadlightWidgetProtocol.UNKNOWN);
    }

    static boolean suspendsAutomatic(int mode) {
        return HeadlightWidgetProtocol.validMode(mode) && mode != HeadlightWidgetProtocol.AUTO;
    }

    static boolean automaticActive(Context context) {
        return selected(context) == HeadlightWidgetProtocol.AUTO
                && preferences(context).getBoolean("autoLight", false);
    }

    static void select(Context context, int mode, Consumer<Boolean> completion) {
        String action = HeadlightWidgetProtocol.action(mode);
        if (action == null) {
            completion.accept(false);
            return;
        }
        Context application = context.getApplicationContext();
        AtomicBoolean sent = new AtomicBoolean();
        ManualAutoGate.Ticket ticket = LightSensorService.reserveManualHeadlightCommand();
        ApplyEngine.postUserCommand(
                "headlight widget " + action,
                () -> {
                    if (HeadlightCommandController.apply(
                            application, HeadlightCanPolicy.commandForAction(action))) {
                        preferences(application).edit().putInt(SAVED_MODE, mode).apply();
                        sent.set(true);
                        AutoLightSettings.refreshObservation(application);
                    }
                },
                () -> {
                    ticket.close();
                    try {
                        if (sent.get() && automaticActive(application)) {
                            LightSensorService.resumeAutomaticControl(application);
                        }
                    } finally {
                        completion.accept(sent.get());
                    }
                });
    }

    static void beginWake(Context context) {
        long wake = WAKE.beginWake(SystemClock.elapsedRealtime());
        if (wake == 0) return;
        ApplyEngine.postWakeAction(
                "restore parked headlights",
                () -> {
                    if (selected(context) == HeadlightWidgetProtocol.OFF) restore(context, wake);
                    return true;
                },
                null);
        try {
            VehicleStateControllers.get(context).requestGearSnapshot();
        } catch (RuntimeException unavailable) {
            Log.w("HeadlightSelection", "Cannot refresh gear at wake", unavailable);
        }
    }

    static void onGear(Context context, CanBusEvent event) {
        long wake = WAKE.observeGear(event);
        if (wake == 0) return;
        ApplyEngine.postWakeAction(
                "restore trip headlights",
                () -> {
                    if (!WAKE.allowsTrip(wake)) return false;
                    AutoLightSettings.restore(context);
                    restore(context, wake);
                    return true;
                },
                null);
    }

    private static void restore(Context context, long wake) {
        int mode = selected(context);
        if (!WAKE.claimRestore(wake, mode)) return;
        if (!suspendsAutomatic(mode) && preferences(context).getBoolean("autoLight", false)) {
            LightSensorService.resumeAutomaticControl(context);
            return;
        }
        if (!HeadlightWidgetProtocol.validMode(mode)) {
            return;
        }
        Context application = context.getApplicationContext();
        HeadlightCanTransport.whenReadyForRestore(
                application, () -> restore(application, mode, wake, 0));
    }

    private static void restore(Context context, int mode, long wake, int attempt) {
        if (!current(context, mode, wake)) {
            return;
        }
        ManualAutoGate.Ticket ticket = LightSensorService.reserveHeadlightCommand();
        ApplyEngine.postWakeAction(
                "restore headlight widget selection",
                () ->
                        CanSender.runGuardedSend(
                                () -> current(context, mode, wake),
                                () ->
                                        HeadlightCommandController.apply(
                                                context,
                                                HeadlightCanPolicy.commandForAction(
                                                        HeadlightWidgetProtocol.action(mode)))),
                result -> {
                    ticket.close();
                    if (result == ApplyEngine.WakeActionResult.FAILED
                            && current(context, mode, wake)) {
                        if (attempt < 9) {
                            new Handler(Looper.getMainLooper())
                                    .postDelayed(
                                            () -> restore(context, mode, wake, attempt + 1), 1000);
                        } else {
                            Log.w(
                                    "HeadlightSelection",
                                    "Saved headlight command unavailable after wake");
                        }
                    }
                });
    }

    private static boolean current(Context context, int mode, long wake) {
        return WAKE.mayRestore(wake) && mode == selected(context) && !automaticActive(context);
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("NativePrefs", Context.MODE_PRIVATE);
    }
}
