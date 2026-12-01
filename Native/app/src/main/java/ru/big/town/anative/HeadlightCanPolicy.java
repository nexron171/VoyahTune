package ru.big.town.anative;

import ru.big.town.common.HeadlightWidgetProtocol;

/** Maps exterior-light targets to verified OEM VehicleState commands. */
final class HeadlightCanPolicy {
    static final int ACTIVATE = 1;

    enum Command {
        LOW_BEAM("LOW_BEAM", 215),
        POSITION_LAMP_SWITCH("POSITION_LAMP_SWITCH", 1095),
        OUT_LAMP_OFF("OUT_LAMP_OFF", 1096),
        AUTO_LAMP_SWITCH("AUTO_LAMP_SWITCH", 1097);

        final String vehicleStateName;
        final int stableId;

        Command(String vehicleStateName, int stableId) {
            this.vehicleStateName = vehicleStateName;
            this.stableId = stableId;
        }

        OemVehicleStateTransport.StateKey stateKey() {
            return new OemVehicleStateTransport.StateKey(vehicleStateName, stableId);
        }
    }

    private HeadlightCanPolicy() {}

    /**
     * true keeps the historical meaning "manual low beam"; false means explicit exterior-light off.
     */
    static Command commandFor(boolean headlightsOn) {
        return headlightsOn ? Command.LOW_BEAM : Command.OUT_LAMP_OFF;
    }

    /** Separate steering-wheel pair: true = manual low beam, false = OEM automatic light. */
    static Command commandForAutoPair(boolean lowBeam) {
        return lowBeam ? Command.LOW_BEAM : Command.AUTO_LAMP_SWITCH;
    }

    static int modeFromFeedback(int value) {
        // OEM LAMP_SWITCH_POSITION_FB: Auto=0, low beam=1, parking=2, Off=3.
        return value >= 0 && value <= 3 ? 3 - value : HeadlightWidgetProtocol.UNKNOWN;
    }

    static Command commandForParkingAuto(Integer feedback) {
        int mode = feedback == null ? HeadlightWidgetProtocol.UNKNOWN : modeFromFeedback(feedback);
        if (mode == HeadlightWidgetProtocol.UNKNOWN) {
            return null;
        }
        return mode == HeadlightWidgetProtocol.PARKING
                ? Command.AUTO_LAMP_SWITCH
                : Command.POSITION_LAMP_SWITCH;
    }

    static Command commandForAction(String action) {
        if (action == null) {
            return null;
        }
        switch (action) {
            case "headlights:on":
                return Command.LOW_BEAM;
            case "headlights:off":
                return Command.OUT_LAMP_OFF;
            case "headlights:auto":
                return Command.AUTO_LAMP_SWITCH;
            case "headlights:parking":
                return Command.POSITION_LAMP_SWITCH;
            default:
                return null;
        }
    }
}
