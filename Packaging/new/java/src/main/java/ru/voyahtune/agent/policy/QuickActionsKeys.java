package ru.voyahtune.agent.policy;

import java.util.HashMap;
import java.util.Map;
import ru.voyahtune.agent.runtime.ModuleScope;

/**
 * Key routing while the quick-actions overlay is open: the wheel leaves media control and drives the
 * menu instead. Outside the menu every code keeps its native meaning.
 */
public final class QuickActionsKeys implements AutoCloseable {
    public interface Transport {
        void navigate(String step);
    }

    public static final String STEP_PREVIOUS = "previous";
    public static final String STEP_NEXT = "next";
    public static final String STEP_ENTER = "enter";
    public static final String STEP_BACK = "back";
    public static final String STEP_CLOSE = "close";

    private static final long IDLE_TIMEOUT_MS = 10_000L;
    private static final int[] TRIGGER_CODES = {3090, 173, 130, 128};

    private final ModuleScope.Scheduler scheduler;
    private final Transport transport;
    private final Map<Integer, String> pressed = new HashMap<>();
    private boolean open;
    private AutoCloseable idleTimer;

    public QuickActionsKeys(ModuleScope.Scheduler scheduler, Transport transport) {
        this.scheduler = scheduler;
        this.transport = transport;
    }

    public synchronized boolean isOpen() {
        return open;
    }

    public synchronized void open() {
        open = true;
        pressed.clear();
        armIdleTimer();
    }

    public synchronized void close() {
        open = false;
        cancelIdleTimer();
    }

    /**
     * Consumes a key event while the menu is open. Returns false so the caller keeps the native
     * handling when the key is not part of the menu.
     */
    public synchronized boolean consume(int code, int action, int repeatCount) {
        if (!open) {
            // A wheel press that opened or closed the menu must not replay its action on release.
            return action == 1 && pressed.remove(code) != null;
        }
        String step = stepFor(code);
        if (step == null) {
            return false;
        }
        if (action == 0 && repeatCount == 0) {
            pressed.put(code, step);
            armIdleTimer();
            navigate(step);
        } else if (action == 1) {
            pressed.remove(code);
        }
        return true;
    }

    private String stepFor(int code) {
        for (int trigger : TRIGGER_CODES) {
            if (code == trigger) {
                return STEP_CLOSE;
            }
        }
        switch (code) {
            // Volume codes observed on the car: 2 is the upper key, 1 is the lower one.
            case 2:
                return STEP_PREVIOUS;
            case 1:
                return STEP_NEXT;
            case 3:
                return STEP_ENTER;
            case 4:
                return STEP_BACK;
            default:
                return null;
        }
    }

    private void navigate(String step) {
        try {
            transport.navigate(step);
        } catch (RuntimeException ignored) {
            // The overlay is optional: a failed broadcast must not affect the wheel.
        }
    }

    private void armIdleTimer() {
        cancelIdleTimer();
        try {
            idleTimer =
                    scheduler.schedule(
                            IDLE_TIMEOUT_MS,
                            () -> {
                                synchronized (QuickActionsKeys.this) {
                                    if (!open) {
                                        return;
                                    }
                                    // The overlay may be gone: return the wheel to media even if it
                                    // never reports the close.
                                    open = false;
                                }
                                navigate(STEP_CLOSE);
                            });
        } catch (Exception unavailable) {
            idleTimer = null;
        }
    }

    private void cancelIdleTimer() {
        AutoCloseable timer = idleTimer;
        idleTimer = null;
        if (timer != null) {
            try {
                timer.close();
            } catch (Exception ignored) {
            }
        }
    }
}
