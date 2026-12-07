package ru.voyahtune.agent;

import java.util.ArrayList;
import java.util.List;
import ru.voyahtune.agent.policy.QuickActionsKeys;
import ru.voyahtune.agent.runtime.ModuleScope;

public final class QuickActionsTest {
    public static void main(String[] arguments) throws Exception {
        closedMenuKeepsNativeRouting();
        volumeKeysMoveAndRepeatsAreSwallowed();
        tracksEnterAndGoBack();
        triggersCloseTheMenu();
        playStaysWithMedia();
        idleTimeoutClosesAndCloseRestoresRouting();
        orphanReleaseAfterCloseIsSwallowed();
        schedulerFailureDoesNotBreakNavigation();
        System.out.println("QuickActionsTest passed");
    }

    private static final class Timers implements ModuleScope.Scheduler {
        final List<Runnable> tasks = new ArrayList<>();
        boolean fail;

        @Override
        public AutoCloseable schedule(long delayMillis, Runnable task) throws Exception {
            if (fail) {
                throw new IllegalStateException("no scheduler");
            }
            tasks.add(task);
            return () -> {};
        }
    }

    private static void closedMenuKeepsNativeRouting() {
        Timers timers = new Timers();
        List<String> steps = new ArrayList<>();
        QuickActionsKeys keys = new QuickActionsKeys(timers, steps::add);

        require(!keys.consume(1, 0, 0), "Volume keeps native routing while the menu is closed");
        require(!keys.consume(6, 0, 0), "Play keeps native routing while the menu is closed");
        require(steps.isEmpty(), "Closed menu must not navigate");
    }

    private static void volumeKeysMoveAndRepeatsAreSwallowed() {
        Timers timers = new Timers();
        List<String> steps = new ArrayList<>();
        QuickActionsKeys keys = new QuickActionsKeys(timers, steps::add);
        keys.open();

        require(keys.consume(2, 0, 0) && keys.consume(2, 0, 3), "Held volume is swallowed");
        require(steps.equals(List.of("previous")), "Upper volume key moves up once per press");
        require(keys.consume(2, 1, 0), "Volume release is swallowed");
        require(keys.consume(1, 0, 0), "Lower volume key is consumed");
        require(steps.equals(List.of("previous", "next")), "Lower volume key moves down");
        keys.close();
    }

    private static void tracksEnterAndGoBack() {
        Timers timers = new Timers();
        List<String> steps = new ArrayList<>();
        QuickActionsKeys keys = new QuickActionsKeys(timers, steps::add);
        keys.open();

        require(keys.consume(3, 0, 0) && keys.consume(4, 0, 0), "Tracks are consumed");
        require(steps.equals(List.of("enter", "back")), "Tracks enter and go back");
        keys.close();
    }

    private static void triggersCloseTheMenu() {
        Timers timers = new Timers();
        List<String> steps = new ArrayList<>();
        QuickActionsKeys keys = new QuickActionsKeys(timers, steps::add);
        keys.open();

        require(keys.consume(3090, 0, 0), "Wheel trigger is consumed while the menu is open");
        require(steps.equals(List.of("close")), "Wheel trigger closes the menu");
        keys.close();
    }

    private static void playStaysWithMedia() {
        Timers timers = new Timers();
        List<String> steps = new ArrayList<>();
        QuickActionsKeys keys = new QuickActionsKeys(timers, steps::add);
        keys.open();

        require(!keys.consume(6, 0, 0), "Play is not part of the menu");
        require(!keys.consume(6, 1, 0), "Play release is not part of the menu");
        require(steps.isEmpty(), "Play must not navigate the menu");
        keys.close();
    }

    private static void idleTimeoutClosesAndCloseRestoresRouting() {
        Timers timers = new Timers();
        List<String> steps = new ArrayList<>();
        QuickActionsKeys keys = new QuickActionsKeys(timers, steps::add);
        keys.open();
        timers.tasks.get(0).run();
        require(steps.equals(List.of("close")), "Idle timeout asks the overlay to close");
        require(!keys.consume(3, 0, 0), "Idle timeout returns the wheel to media by itself");
        keys.close();
    }

    private static void orphanReleaseAfterCloseIsSwallowed() {
        Timers timers = new Timers();
        List<String> steps = new ArrayList<>();
        QuickActionsKeys keys = new QuickActionsKeys(timers, steps::add);
        keys.open();
        require(keys.consume(3090, 0, 0), "Trigger press is consumed");
        keys.close();
        require(keys.consume(3090, 1, 0), "Release of the trigger must not replay its action");
        require(!keys.consume(3090, 1, 0), "Only one release is swallowed");
    }

    private static void schedulerFailureDoesNotBreakNavigation() {
        Timers timers = new Timers();
        timers.fail = true;
        List<String> steps = new ArrayList<>();
        QuickActionsKeys keys = new QuickActionsKeys(timers, steps::add);
        keys.open();
        require(keys.consume(1, 0, 0), "Missing timer still routes the key");
        require(steps.equals(List.of("next")), "Navigation works without a scheduled timeout");
        keys.close();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
