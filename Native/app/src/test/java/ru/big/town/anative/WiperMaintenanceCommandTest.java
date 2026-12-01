package ru.big.town.anative;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Map;

public class WiperMaintenanceCommandTest {
    @Test
    public void togglesBothObservedPositionsWithTheSameOemPulse() {
        Vehicle vehicle = new Vehicle();
        assertEquals("wiper_maintenance:on", toggle(vehicle).action);

        vehicle.state = 1;
        vehicle.gear = 3;
        assertEquals("wiper_maintenance:off", toggle(vehicle).action);
        assertEquals(2, vehicle.pulses);
    }

    @Test
    public void rejectsUnknownPositionAndActivationOutsidePark() {
        Vehicle vehicle = new Vehicle();
        vehicle.state = null;
        assertFalse(toggle(vehicle).accepted);

        vehicle.state = 2;
        assertFalse(toggle(vehicle).accepted);

        vehicle.state = 0;
        vehicle.gear = 3;
        assertFalse(toggle(vehicle).accepted);
        assertEquals(0, vehicle.pulses);
    }

    @Test
    public void suppressesAnUnconfirmedRepeatAndReportsFailedWrites() {
        Vehicle vehicle = new Vehicle();
        assertFalse(WiperMaintenanceCommand.toggle(vehicle, active -> false).accepted);
        assertEquals(0, vehicle.pulses);

        vehicle.accepted = false;
        assertFalse(toggle(vehicle).accepted);
        assertEquals(1, vehicle.pulses);

        vehicle.accepted = true;
        assertTrue(toggle(vehicle).accepted);
        assertEquals(2, vehicle.pulses);
    }

    private static ActionResult toggle(Vehicle vehicle) {
        return WiperMaintenanceCommand.toggle(vehicle, active -> true);
    }

    private static final class Vehicle implements OemVehicleStateTransport.Session {
        Integer state = 0;
        int gear;
        int pulses;
        boolean accepted = true;

        @Override
        public Integer readVehicleState(OemVehicleStateTransport.StateKey key) {
            assertEquals(894, key.stableId);
            return state;
        }

        @Override
        public OemVehicleStateTransport.GearStatus readGearStatus() {
            return new OemVehicleStateTransport.GearStatus(gear, gear);
        }

        @Override
        public OemVehicleStateTransport.Result sendVehicleState(
                OemVehicleStateTransport.StateValue request, String label) {
            assertEquals(894, request.key.stableId);
            assertEquals(1, request.value);
            pulses++;
            return accepted
                    ? OemVehicleStateTransport.Result.ACCEPTED_UNCONFIRMED
                    : OemVehicleStateTransport.Result.TRANSIENT_FAILURE;
        }

        @Override
        public OemVehicleStateTransport.Result sendBundle(
                Map<OemVehicleStateTransport.StateKey, Integer> values, String label) {
            throw new AssertionError("Unexpected OEM bundle");
        }
    }
}
