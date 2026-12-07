package ru.big.town.common;

/**
 * Contract between the quick-actions overlay in RestoreMode, Native and the keymanager hook.
 *
 * <p>Native owns the modal state: the overlay reports open/closed, Native mirrors it to the hook and
 * forwards navigation steps back to the overlay.
 */
public final class QuickActionsProtocol {
    /** Steering action that opens the overlay. */
    public static final String ACTION = "quick_actions";

    public static final String ACTIVITY_PACKAGE = "ru.big.town.restoremode";
    public static final String ACTIVITY = "ru.big.town.restoremode.quickactions.QuickActionsActivity";

    /** Overlay -> Native (Messenger). */
    public static final int MODE = 194;
    public static final int EXECUTE = 195;

    /** Native -> overlay (Messenger). */
    public static final int NAVIGATE = 196;

    public static final String OPEN = "open";
    public static final String EXECUTE_ACTION = "action";
    public static final String ERROR = "error";
    public static final String STEP = "step";

    public static final String STEP_PREVIOUS = "previous";
    public static final String STEP_NEXT = "next";
    public static final String STEP_ENTER = "enter";
    public static final String STEP_BACK = "back";
    public static final String STEP_CLOSE = "close";

    /** Native -> keymanager hook. */
    public static final String MODE_BROADCAST = "ru.big.town.anative.QUICK_ACTIONS_MODE";

    /** Keymanager hook -> Native (explicit receiver component below). */
    public static final String NAVIGATION_BROADCAST = "ru.big.town.anative.QUICK_ACTIONS_NAV";
    public static final String NAVIGATION_RECEIVER = "ru.big.town.anative.SetModesReceiverDynamic";
    public static final String NATIVE_PACKAGE = "ru.big.town.anative";

    private QuickActionsProtocol() {}

    public static boolean isStep(String step) {
        return STEP_PREVIOUS.equals(step)
                || STEP_NEXT.equals(step)
                || STEP_ENTER.equals(step)
                || STEP_BACK.equals(step)
                || STEP_CLOSE.equals(step);
    }
}
