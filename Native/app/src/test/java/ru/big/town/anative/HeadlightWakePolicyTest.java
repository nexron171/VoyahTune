package ru.big.town.anative;

import static org.junit.Assert.*;

import org.junit.Test;

import ru.big.town.common.HeadlightWidgetProtocol;

public class HeadlightWakePolicyTest {
    @Test
    public void onlySavedOffIsRestoredBeforeDrivingAndOnlyOnce() {
        for (int mode = HeadlightWidgetProtocol.UNKNOWN;
                mode <= HeadlightWidgetProtocol.AUTO;
                mode++) {
            HeadlightWakePolicy policy = new HeadlightWakePolicy();
            long wake = policy.beginWake(100);
            assertEquals(mode == HeadlightWidgetProtocol.OFF, policy.claimRestore(wake, mode));
            assertFalse(policy.claimRestore(wake, mode));
            assertFalse(policy.allowsTrip(wake));
        }
    }

    @Test
    public void onlyFreshReverseOrDriveFromThisWakeReleasesDeferredWork() {
        for (int gear : new int[] {1, 3}) {
            HeadlightWakePolicy policy = new HeadlightWakePolicy();
            long wake = policy.beginWake(100);
            assertFalse(policy.claimRestore(wake, HeadlightWidgetProtocol.PARKING));
            for (int parked : new int[] {-1, 0, 2, 4}) {
                assertEquals(0, policy.observeGear(event(CanBusEvent.Origin.LIVE, 101, parked)));
            }
            assertEquals(0, policy.observeGear(event(CanBusEvent.Origin.REPLAY, 101, gear)));
            assertEquals(0, policy.observeGear(event(CanBusEvent.Origin.SEED, 99, gear)));
            assertEquals(wake, policy.observeGear(event(CanBusEvent.Origin.SEED, 101, gear)));
            assertEquals(0, policy.observeGear(event(CanBusEvent.Origin.LIVE, 102, gear)));
            assertTrue(policy.claimRestore(wake, HeadlightWidgetProtocol.PARKING));
            assertTrue(policy.allowsTrip(wake));
            policy.sleep();
            assertFalse(policy.allowsTrip(wake));
            long next = policy.beginWake(200);
            assertEquals(next, policy.observeGear(event(CanBusEvent.Origin.LIVE, 201, gear)));
            assertFalse(policy.allowsTrip(wake));
            assertFalse(policy.mayRestore(wake));
        }
    }

    @Test
    public void manualChoiceCancelsPendingOffAndDeferredRestoreForThisWake() {
        HeadlightWakePolicy policy = new HeadlightWakePolicy();
        long wake = policy.beginWake(1);
        assertTrue(policy.claimRestore(wake, HeadlightWidgetProtocol.OFF));
        policy.manualChoice();
        assertFalse(policy.mayRestore(wake));
        assertEquals(0, policy.beginWake(2));
        assertEquals(wake, policy.observeGear(event(CanBusEvent.Origin.LIVE, 3, 3)));
        assertFalse(policy.claimRestore(wake, HeadlightWidgetProtocol.LOW_BEAM));
        policy.sleep();
        assertTrue(policy.claimRestore(policy.beginWake(4), HeadlightWidgetProtocol.OFF));
    }

    @Test
    public void explicitCommandBeforePowerCallbackAlsoWinsOverSavedOff() {
        HeadlightWakePolicy policy = new HeadlightWakePolicy();
        policy.manualChoice();
        long wake = policy.beginWake(100);
        assertFalse(policy.claimRestore(wake, HeadlightWidgetProtocol.OFF));
        policy.sleep();
        assertTrue(policy.claimRestore(policy.beginWake(200), HeadlightWidgetProtocol.OFF));
    }

    private static CanBusEvent event(CanBusEvent.Origin origin, long time, int gear) {
        return CanBusEvent.gear(origin, 1, 1, time, gear);
    }
}
