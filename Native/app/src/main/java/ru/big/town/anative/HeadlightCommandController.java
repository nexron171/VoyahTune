package ru.big.town.anative;

import android.content.Context;
import android.util.Log;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class HeadlightCommandController {
    private static final String TAG = "HeadlightCommandController";
    private static final String SEND_FAILED = "Не удалось отправить команду света";
    static final String PARKING_AUTO_ACTION = "toggle_headlights_parking_auto";
    static final OemVehicleStateTransport.StateKey SWITCH_POSITION =
            new OemVehicleStateTransport.StateKey("LAMP_SWITCH_POSITION_FB", 1114);

    private HeadlightCommandController() {}

    static void select(Context context, String action, Consumer<Boolean> completion) {
        HeadlightCanPolicy.Command command = HeadlightCanPolicy.commandForAction(action);
        if (command == null) {
            completion.accept(false);
            return;
        }

        Context application = context.getApplicationContext();
        AtomicBoolean sent = new AtomicBoolean();
        postManualCommand(
                action,
                () -> sent.set(apply(application, command)),
                () -> completion.accept(sent.get()));
    }

    static void toggleParkingAuto(Context context, Consumer<ActionResult> completion) {
        Context application = context.getApplicationContext();
        ActionResult[] result = {ActionResult.failed(PARKING_AUTO_ACTION, SEND_FAILED)};
        postManualCommand(
                PARKING_AUTO_ACTION,
                () -> {
                    ActionResult selected = OemVehicleStateTransport.withSession(
                            application,
                            Arrays.asList(
                                    SWITCH_POSITION,
                                    HeadlightCanPolicy.Command.POSITION_LAMP_SWITCH.stateKey(),
                                    HeadlightCanPolicy.Command.AUTO_LAMP_SWITCH.stateKey()),
                            session -> toggleParkingAuto(application, session));
                    if (selected != null) {
                        result[0] = selected;
                    }
                },
                () -> completion.accept(result[0]));
    }

    private static ActionResult toggleParkingAuto(
            Context context, OemVehicleStateTransport.Session session) {
        HeadlightCanPolicy.Command target =
                HeadlightCanPolicy.commandForParkingAuto(session.readVehicleState(SWITCH_POSITION));
        if (target == null) {
            return ActionResult.failed(PARKING_AUTO_ACTION, "Положение переключателя фар недоступно");
        }

        OemVehicleStateTransport.StateValue request =
                new OemVehicleStateTransport.StateValue(
                        target.stateKey(), HeadlightCanPolicy.ACTIVATE);
        boolean accepted = apply(
                context, target,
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
