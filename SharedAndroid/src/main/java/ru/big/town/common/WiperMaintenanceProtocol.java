package ru.big.town.common;

public final class WiperMaintenanceProtocol {
    public static final String TOGGLE_ACTION = "wiper_maintenance:toggle";

    public static final int WATCH = 230;
    public static final int UNWATCH = 231;
    public static final int TOGGLE = 232;
    public static final int STATE = 233;

    public static final int UNKNOWN = -1;
    public static final int OFF = 0;
    public static final int ON = 1;
    public static final String POSITION = "position";
    public static final String PENDING = "pending";
    public static final String ERROR = "error";

    private WiperMaintenanceProtocol() {}
}
