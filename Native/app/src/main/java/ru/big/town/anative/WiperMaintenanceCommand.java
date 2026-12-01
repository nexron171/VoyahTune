package ru.big.town.anative;

import ru.big.town.common.WiperMaintenanceProtocol;

import java.util.function.Predicate;

/** OEM feedback and the shared service-position pulse for H97C/X/Y. */
final class WiperMaintenanceCommand {
    static final OemVehicleStateTransport.StateKey KEY =
            new OemVehicleStateTransport.StateKey("WIPPER_MAINTAIN_SWITCH", 894);
    static final int PULSE = 1;
    static final String SEND_FAILED = "Не удалось переключить сервисный режим дворников";

    private WiperMaintenanceCommand() {}

    static int position(Integer observed) {
        return observed != null
                        && (observed == WiperMaintenanceProtocol.OFF
                                || observed == WiperMaintenanceProtocol.ON)
                ? observed
                : WiperMaintenanceProtocol.UNKNOWN;
    }

    static ActionResult toggle(
            OemVehicleStateTransport.Session session, Predicate<Boolean> feedbackReady) {
        int observed = position(session.readVehicleState(KEY));
        if (observed == WiperMaintenanceProtocol.UNKNOWN) {
            return failure("Положение дворников недоступно");
        }

        boolean active = observed == WiperMaintenanceProtocol.ON;
        if (!feedbackReady.test(active)) {
            return failure("Ожидается переключение дворников");
        }
        if (!active) {
            OemVehicleStateTransport.GearStatus gear = session.readGearStatus();
            if (gear == null || !WashModePolicy.isParking(gear.ordinal, gear.value)) {
                return failure("Для сервисного режима дворников переведите селектор в P");
            }
        }

        boolean accepted =
                session.sendVehicleState(
                                new OemVehicleStateTransport.StateValue(KEY, PULSE),
                                "manual wiper service")
                        .accepted();
        return accepted
                ? ActionResult.sent(active ? "wiper_maintenance:off" : "wiper_maintenance:on")
                : failure(SEND_FAILED);
    }

    static ActionResult failure(String error) {
        return ActionResult.failed(WiperMaintenanceProtocol.TOGGLE_ACTION, error);
    }
}
