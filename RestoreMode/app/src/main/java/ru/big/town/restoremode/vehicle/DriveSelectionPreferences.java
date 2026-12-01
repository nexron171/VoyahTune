package ru.big.town.restoremode.vehicle;

import android.content.SharedPreferences;
import android.os.Bundle;

import ru.big.town.common.DoorMediaSettings;
import ru.big.town.common.DriveSelectionPolicy;
import ru.big.town.common.SmartSaveSettings;
import ru.big.town.common.SmartSaveSettings.Automation;

/** Serializes durable target changes and hook bootstrap claims across provider Binder threads. */
public final class DriveSelectionPreferences {
    private static final String REV = "driveRevision", CYCLE = "driveCycle", ACC = "driveAcc";
    private static final String BOOT = "driveBoot", START = "driveStartup";
    private static final String SETTINGS_START = "settingsStartup";

    public static synchronized DriveSelectionPolicy read(SharedPreferences prefs) {
        return new DriveSelectionPolicy(
                prefs.getString("driveMode", "INDIVIDUAL"),
                prefs.getString(DriveSelectionPolicy.OVERRIDE, ""),
                prefs.getString(DriveSelectionPolicy.MEDIUM, null),
                prefs.getString(DriveSelectionPolicy.CURRENT, ""));
    }

    /** Monotonic ACC cycle used by session-scoped UI state. */
    public static long cycle(SharedPreferences prefs) {
        return prefs.getLong(CYCLE, 0L);
    }

    public static synchronized boolean select(SharedPreferences prefs, String mode, String source) {
        DriveSelectionPolicy before = read(prefs);
        DriveSelectionPolicy after =
                before.select(mode, source, prefs.getBoolean("driveRememberLast", true));
        if (after == before) {
            return false;
        }
        return prefs.edit()
                .putString("driveMode", after.configured)
                .putString(DriveSelectionPolicy.OVERRIDE, after.override)
                .putString(DriveSelectionPolicy.MEDIUM, after.medium)
                .putString(DriveSelectionPolicy.CURRENT, after.current)
                // A recorded user choice supersedes pending/claimed startup restore in this trip.
                .putString(START, "selected")
                .putLong(REV, prefs.getLong(REV, 0) + 1)
                .commit();
    }

    public static synchronized boolean selectEnergy(
            SharedPreferences prefs, String mode, boolean settings) {
        if (!validEnergy(mode)) {
            return false;
        }
        SharedPreferences.Editor e =
                prefs.edit()
                        .putString("currentTripEnergy", mode)
                        .putLong(
                                "energySelectionRevision",
                                prefs.getLong("energySelectionRevision", 0) + 1)
                        .putBoolean("forcedEv", "FORCE_EV".equals(mode))
                        .putString(START, "selected")
                        .putLong(REV, prefs.getLong(REV, 0) + 1);
        if (!"FORCE_EV".equals(mode)
                && (settings || prefs.getBoolean("energyRememberLast", true))) {
            e.putString("energy", mode);
        }
        return e.commit();
    }

    public static synchronized void setAutomationEnabled(
            SharedPreferences preferences, Automation automation, boolean enabled) {
        if (preferences.getBoolean(automation.option, false) == enabled) return;
        SharedPreferences.Editor change = preferences.edit().putBoolean(automation.option, enabled);
        Automation selected =
                Automation.selected(energy(preferences), preferences.getBoolean("forcedEv", false));
        if (selected == automation) change.putLong(REV, preferences.getLong(REV, 0) + 1);
        change.apply();
    }

    public static synchronized boolean selectEnergyFromFeedback(
            SharedPreferences prefs, String mode) {
        Automation automation = Automation.selected(energy(prefs), prefs.getBoolean("forcedEv", false));
        return (automation == null || !prefs.getBoolean(automation.option, false))
                && prefs.getBoolean("energyRememberLast", true)
                && selectEnergy(prefs, mode, false);
    }

    public static boolean applySettingsOnDrive(SharedPreferences prefs, boolean accRestore) {
        return prefs.getBoolean("applySettingsOnDrive", !accRestore);
    }

    public static synchronized boolean selectRecycle(SharedPreferences prefs, String mode) {
        if (!"LOW".equals(mode) && !"MEDIUM".equals(mode) && !"HIGH".equals(mode)) {
            return false;
        }
        SharedPreferences.Editor e =
                prefs.edit()
                        .putString("currentTripRecycle", mode)
                        .putLong(REV, prefs.getLong(REV, 0) + 1);
        if (prefs.getBoolean("recycleRememberLast", true)) {
            e.putString("recycle", mode);
        }
        return e.commit();
    }

    public static synchronized String recycle(SharedPreferences prefs) {
        return recycle(prefs, true);
    }

    public static synchronized String recycle(SharedPreferences prefs, boolean accRestore) {
        String configured = prefs.getString("recycle", "LOW");
        return accRestore ? prefs.getString("currentTripRecycle", configured) : configured;
    }

    static boolean validEnergy(String mode) {
        return "SMART".equals(mode)
                || "EV".equals(mode)
                || "REV".equals(mode)
                || "SREV".equals(mode)
                || "FORCE_EV".equals(mode);
    }

    /** A Native restore boundary retains saved and widget targets without an ACC-agent claim. */
    static synchronized boolean beginNativeRestore(SharedPreferences prefs, int boot) {
        SharedPreferences.Editor change =
                prefs.edit()
                        .putString(DriveSelectionPolicy.CURRENT, "")
                        .putLong(REV, prefs.getLong(REV, 0) + 1);
        if (observedAcc(prefs, boot) != 2
                || (!prefs.getBoolean(SmartSaveSettings.ENABLED, false)
                        && !prefs.getBoolean(SmartSaveSettings.HYBRID_ENGINE_HOLD, false))) {
            change.putString("currentTripEnergy", "");
        }
        return change.commit();
    }

    public static synchronized String energy(SharedPreferences prefs) {
        String current = prefs.getString("currentTripEnergy", "");
        return validEnergy(current) ? current : prefs.getString("energy", "SREV");
    }

    public static synchronized Bundle hook(
            SharedPreferences prefs, String action, Bundle args, int boot) {
        return hook(prefs, action, args, boot, true);
    }

    public static synchronized Bundle hook(
            SharedPreferences prefs, String action, Bundle args, int boot, boolean accRestore) {
        if (args == null) {
            args = new Bundle();
        }
        // Only CAN's actual ACC observation changes the trip boundary. A Native restart does not.
        if ("acc".equals(action)) {
            int acc = args.getInt("acc", -1);
            if (acc == 0 || acc == 2) {
                int previous = prefs.getInt(ACC, -1);
                boolean newBoot = prefs.getInt(BOOT, -1) != boot;
                boolean next = (newBoot || previous == 0) && acc == 2;
                SharedPreferences.Editor e = prefs.edit().putInt(BOOT, boot).putInt(ACC, acc);
                if (newBoot || next) {
                    // A first observation in an already-running trip must retain recorded intent.
                    boolean preserve = prefs.getInt(BOOT, -1) == -1 && previous == -1;
                    e.putLong(CYCLE, prefs.getLong(CYCLE, 0) + 1)
                            .putLong(REV, prefs.getLong(REV, 0) + 1);
                    e.putString(SETTINGS_START, "pending");
                    e.putBoolean(DoorMediaSettings.PLAY_PENDING, acc == 2);
                    if (!preserve) {
                        e.putString(DriveSelectionPolicy.CURRENT, "")
                                .putString("currentTripEnergy", "")
                                .putString(START, "pending");
                        if (accRestore) {
                            e.remove("currentTripRecycle");
                        }
                    }
                }
                if (!e.commit()) {
                    throw new IllegalStateException("ACC state not persisted");
                }
            }
        } else if (DoorMediaSettings.CLAIM_PLAY.equals(action)) {
            boolean claim =
                    prefs.getInt(BOOT, -1) == boot
                            && prefs.getInt(ACC, -1) == 2
                            && prefs.getBoolean(DoorMediaSettings.PLAY_ON_DOOR, false)
                            && prefs.getBoolean(DoorMediaSettings.PLAY_PENDING, false);
            // Consume before sending Play; process restarts and failed delivery must not replay it.
            if (claim && !prefs.edit().putBoolean(DoorMediaSettings.PLAY_PENDING, false).commit()) {
                throw new IllegalStateException("Door media claim not persisted");
            }
            Bundle result = snapshot(prefs, accRestore, boot);
            result.putBoolean("claimed", claim);
            return result;
        } else if ("nativeRestore".equals(action)) {
            if (!beginNativeRestore(prefs, boot)) {
                throw new IllegalStateException("Native restore state not persisted");
            }
        } else if ("claimSettings".equals(action)) {
            boolean claim =
                    "pending".equals(prefs.getString(SETTINGS_START, "idle"))
                            && prefs.getInt(ACC, -1) == 2;
            if (claim && !prefs.edit().putString(SETTINGS_START, "claimed").commit()) {
                throw new IllegalStateException("Settings claim not persisted");
            }
            Bundle result = snapshot(prefs, accRestore, boot);
            result.putBoolean("claimed", claim);
            return result;
        } else if ("completeSettings".equals(action)) {
            if (args.getLong("cycle", -1) == prefs.getLong(CYCLE, 0)
                    && "claimed".equals(prefs.getString(SETTINGS_START, "idle"))) {
                if (!prefs.edit()
                        .putString(
                                SETTINGS_START,
                                args.getBoolean("accepted") ? "submitted" : "uncertain")
                        .commit()) {
                    throw new IllegalStateException("Settings result not persisted");
                }
            }
        } else if ("manual".equals(action)) {
            if (prefs.getBoolean("driveEnabled", false)) {
                select(
                        prefs,
                        prefs.getString("driveMode", "INDIVIDUAL"),
                        DriveSelectionPolicy.SETTINGS);
            }
            if (prefs.getBoolean("energyEnabled", false) || prefs.getBoolean("forcedEv", false)) {
                selectEnergy(
                        prefs,
                        prefs.getBoolean("forcedEv", false)
                                ? "FORCE_EV"
                                : prefs.getString("energy", "SREV"),
                        true);
            }
            if (accRestore && prefs.getBoolean("recycleEnabled", false)) {
                if (!prefs.edit().remove("currentTripRecycle").commit()) {
                    throw new IllegalStateException("Recuperation target not persisted");
                }
            }
        } else if (SmartSaveSettings.TAKE_OVER_DISPLAYED_ENERGY.equals(action)) {
            String chosen = args.getString("energy");
            Automation selected =
                    Automation.selected(energy(prefs), prefs.getBoolean("forcedEv", false));
            boolean accepted =
                    prefs.getInt(BOOT, -1) == boot
                            && prefs.getInt(ACC, -1) == 2
                            && selected != null
                            && prefs.getBoolean(selected.option, false)
                            && (selected == Automation.SMART_SAVE
                                    ? "REV".equals(chosen)
                                    : "EV".equals(chosen) || "SREV".equals(chosen))
                            && selectEnergy(prefs, chosen, false);
            Bundle result = snapshot(prefs, accRestore, boot);
            result.putBoolean("accepted", accepted);
            return result;
        } else if ("user".equals(action)) {
            if (accRestore
                    && args.containsKey("recycle")
                    && !selectRecycle(prefs, args.getString("recycle"))) {
                throw new IllegalArgumentException("Invalid user recuperation");
            }
            if (args.containsKey("mode")
                    && !select(prefs, args.getString("mode"), DriveSelectionPolicy.EXPLICIT)) {
                throw new IllegalArgumentException("Invalid user drive mode");
            }
            if (args.containsKey("energy")
                    && !selectEnergy(prefs, args.getString("energy"), false)) {
                throw new IllegalArgumentException("Invalid user energy mode");
            }
        } else if ("claim".equals(action)) {
            String state = prefs.getString(START, "pending");
            boolean claim =
                    "pending".equals(state)
                            && prefs.getInt(ACC, -1) == 2
                            && args.getLong("revision", -1) == prefs.getLong(REV, 0)
                            && (prefs.getBoolean("driveEnabled", false)
                                    || prefs.getBoolean("energyEnabled", false)
                                    || prefs.getBoolean("forcedEv", false)
                                    || (accRestore && prefs.getBoolean("recycleEnabled", false)));
            if (claim && !prefs.edit().putString(START, "claimed").commit()) {
                throw new IllegalStateException("Startup claim not persisted");
            }
            Bundle result = snapshot(prefs, accRestore, boot);
            result.putBoolean("claimed", claim);
            return result;
        } else if ("complete".equals(action)) {
            if (args.getLong("revision", -1) == prefs.getLong(REV, 0)
                    && "claimed".equals(prefs.getString(START, "pending"))) {
                if (!prefs.edit()
                        .putString(START, args.getBoolean("accepted") ? "submitted" : "uncertain")
                        .commit()) {
                    throw new IllegalStateException("Startup result not persisted");
                }
            }
        } else if (!"snapshot".equals(action)) {
            throw new IllegalArgumentException("Unknown drive hook operation");
        }
        return snapshot(prefs, accRestore, boot);
    }

    private static int observedAcc(SharedPreferences prefs, int boot) {
        return prefs.getInt(BOOT, -1) == boot ? prefs.getInt(ACC, -1) : -1;
    }

    private static Bundle snapshot(SharedPreferences prefs, boolean accRestore, int boot) {
        Bundle result = new Bundle();
        result.putInt("protocol", 2);
        result.putString("mode", read(prefs).effective());
        result.putString("energy", energy(prefs));
        if (accRestore) {
            result.putString("recycle", recycle(prefs));
        }
        result.putBoolean("applySettingsOnDrive", applySettingsOnDrive(prefs, accRestore));
        result.putLong("energySelectionRevision", prefs.getLong("energySelectionRevision", 0));
        for (Automation automation : Automation.values()) {
            result.putBoolean(automation.option, prefs.getBoolean(automation.option, false));
        }
        result.putBoolean("forcedEv", prefs.getBoolean("forcedEv", false));
        result.putString("configuredEnergy", prefs.getString("energy", "SREV"));
        result.putLong("revision", prefs.getLong(REV, 0));
        result.putLong("cycle", prefs.getLong(CYCLE, 0));
        result.putInt("acc", observedAcc(prefs, boot));
        result.putString("startup", prefs.getString(START, "pending"));
        result.putString("settingsStartup", prefs.getString(SETTINGS_START, "idle"));
        result.putBoolean("enabled", prefs.getBoolean("driveEnabled", false));
        return result;
    }
}
