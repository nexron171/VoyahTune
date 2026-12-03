package ru.big.town.anative;

import ru.big.town.common.HeadlightWidgetProtocol;

/** A physical wake can be a parked charging session until fresh gear proves otherwise. */
final class HeadlightWakePolicy {
    private static final int REVERSE = 1;
    private static final int DRIVE = 3;
    private long generation;
    private long wakeTime;
    private boolean awake;
    private boolean driving;
    private boolean restoreClaimed;
    private boolean manualChoice;

    synchronized long beginWake(long time) {
        if (awake) return 0;
        awake = true;
        driving = false;
        restoreClaimed = false;
        wakeTime = time;
        return ++generation;
    }

    synchronized void sleep() {
        if (awake) manualChoice = false;
        awake = false;
    }

    synchronized long observeGear(CanBusEvent event) {
        if (!awake
                || driving
                || event.origin == CanBusEvent.Origin.REPLAY
                || event.elapsedRealtime < wakeTime
                || (event.first != REVERSE && event.first != DRIVE)) {
            return 0;
        }
        driving = true;
        return generation;
    }

    synchronized long trip() {
        return awake && driving ? generation : 0;
    }

    synchronized boolean allowsTrip(long token) {
        return token != 0 && token == trip();
    }

    synchronized void manualChoice() {
        manualChoice = true;
    }

    synchronized boolean mayRestore(long token) {
        return awake && token == generation && !manualChoice;
    }

    synchronized boolean claimRestore(long token, int mode) {
        if (!mayRestore(token)
                || restoreClaimed
                || (!driving && mode != HeadlightWidgetProtocol.OFF)) return false;
        restoreClaimed = true;
        return true;
    }
}
