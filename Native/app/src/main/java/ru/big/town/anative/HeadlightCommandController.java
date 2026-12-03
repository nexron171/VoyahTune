package ru.big.town.anative;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.Arrays;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class HeadlightCommandController {
    private static final String TAG = "HeadlightCommandController";
    private static final String SEND_FAILED = "Не удалось отправить команду света";
    static final String PARKING_AUTO_ACTION = "toggle_headlights_parking_auto";
    static final OemVehicleStateTransport.StateKey SWITCH_POSITION =
            new OemVehicleStateTransport.StateKey("LAMP_SWITCH_POSITION_FB", 1114);

    private HeadlightCommandController() {}

    static boolean handles(String action) {
        return action.startsWith("headlights:")
                || "toggle_headlights".equals(action)
                || "toggle_headlights_auto".equals(action)
                || PARKING_AUTO_ACTION.equals(action);
    }

    static void select(Context context, String action, Consumer<ActionResult> completion) {
        Context application = context.getApplicationContext();
        ActionResult[] result = {ActionResult.failed(action, SEND_FAILED)};
        postManualCommand(
                action,
                () -> result[0] = execute(application, action),
                () -> completion.accept(result[0]));
    }

    static ActionResult execute(Context context, String action) {
        if (PARKING_AUTO_ACTION.equals(action)) {
            ActionResult result =
                    OemVehicleStateTransport.withSession(
                            context,
                            Arrays.asList(
                                    SWITCH_POSITION,
                                    HeadlightCanPolicy.Command.POSITION_LAMP_SWITCH.stateKey(),
                                    HeadlightCanPolicy.Command.AUTO_LAMP_SWITCH.stateKey()),
                            session -> toggleParkingAuto(context, session));
            return result == null ? ActionResult.failed(action, SEND_FAILED) : result;
        }
        if ("toggle_headlights".equals(action) || "toggle_headlights_auto".equals(action)) {
            return toggleLowBeam(context, action);
        }
        HeadlightCanPolicy.Command command = HeadlightCanPolicy.commandForAction(action);
        return command != null && apply(context, command)
                ? ActionResult.sent(action)
                : ActionResult.failed(action, SEND_FAILED);
    }

    private static ActionResult toggleLowBeam(Context context, String action) {
        boolean autoPair = "toggle_headlights_auto".equals(action);
        String key = autoPair ? "steerHeadlightsAutoLowBeam" : "steerHeadlightsOn";
        SharedPreferences preferences =
                context.getSharedPreferences("NativePrefs", Context.MODE_PRIVATE);
        boolean lowBeam = !preferences.getBoolean(key, false);
        boolean previousAuto = LightSensorService.setManualAutoOverride(autoPair && !lowBeam);
        boolean accepted =
                autoPair
                        ? MainActivity.setHeadlightsAutoLow(context, lowBeam)
                        : MainActivity.setHeadlights(context, lowBeam);
        if (!accepted) {
            LightSensorService.setManualAutoOverride(previousAuto);
            return ActionResult.failed(action, SEND_FAILED);
        }
        preferences.edit().putBoolean(key, lowBeam).apply();
        return ActionResult.sent(
                lowBeam ? "headlights:low" : autoPair ? "headlights:auto" : "headlights:off");
    }

    private static ActionResult toggleParkingAuto(
            Context context, OemVehicleStateTransport.Session session) {
        HeadlightCanPolicy.Command target =
                HeadlightCanPolicy.commandForParkingAuto(session.readVehicleState(SWITCH_POSITION));
        if (target == null) {
            return ActionResult.failed(
                    PARKING_AUTO_ACTION, "Положение переключателя фар недоступно");
        }

        OemVehicleStateTransport.StateValue request =
                new OemVehicleStateTransport.StateValue(
                        target.stateKey(), HeadlightCanPolicy.ACTIVATE);
        boolean accepted =
                apply(
                        context,
                        target,
                        () -> session.sendVehicleState(request, PARKING_AUTO_ACTION).accepted());
        if (!accepted) {
            return ActionResult.failed(PARKING_AUTO_ACTION, SEND_FAILED);
        }
        return ActionResult.sent(
                target == HeadlightCanPolicy.Command.AUTO_LAMP_SWITCH
                        ? "headlights:auto"
                        : "headlights:parking");
    }

    private static void postManualCommand(String action, Runnable command, Runnable completion) {
        ManualAutoGate.Ticket manualTicket = LightSensorService.reserveManualHeadlightCommand();
        ApplyEngine.postUserCommand(
                action,
                command,
                () -> {
                    manualTicket.close();
                    completion.run();
                });
    }

    /** The caller must serialize this write and hold a manual-headlight ticket. */
    static boolean apply(Context context, HeadlightCanPolicy.Command command) {
        return apply(context, command, () -> HeadlightCanTransport.send(context, command));
    }

    private static boolean apply(
            Context context, HeadlightCanPolicy.Command command, BooleanSupplier send) {
        boolean previousManualAuto =
                LightSensorService.setManualAutoOverride(
                        command == HeadlightCanPolicy.Command.AUTO_LAMP_SWITCH);
        boolean accepted = false;
        try {
            accepted = send.getAsBoolean();
        } finally {
            if (!accepted) {
                LightSensorService.setManualAutoOverride(previousManualAuto);
            }
        }
        if (!accepted) {
            Log.w(TAG, "Failed to send " + command.vehicleStateName);
            return false;
        }

        boolean lowBeam = command == HeadlightCanPolicy.Command.LOW_BEAM;
        context.getSharedPreferences("NativePrefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("steerHeadlightsOn", lowBeam)
                .putBoolean("steerHeadlightsAutoLowBeam", lowBeam)
                .apply();
        return true;
    }
}
