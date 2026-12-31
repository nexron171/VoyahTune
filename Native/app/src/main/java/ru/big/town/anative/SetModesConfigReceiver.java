package ru.big.town.anative;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.util.Log;

import ru.big.town.common.ClusterNavigationSettings;
import ru.big.town.common.DockIconStyle;
import ru.big.town.common.GpsTimeSettings;
import ru.big.town.common.NavigationAudioSettings;
import ru.big.town.common.SteeringMediaSettings;

import java.lang.reflect.Method;

/**
 * Защищённый signature-permission вход для конфигурации из RestoreMode. Launcher/steering hooks
 * используют отдельный публичный SetModesReceiverDynamic, который больше не принимает конфиг.
 */
public class SetModesConfigReceiver extends BroadcastReceiver {
    private static final String TAG = "$$$ SetModesConfig $$$";

    @Override
    public void onReceive(Context context, Intent intent) {

        String action = intent.getAction();
        if ("ru.big.town.anative.STEER_CONFIG".equals(action)) {
            if (intent.hasExtra(SteeringMediaSettings.PLAYER_PACKAGE)) {
                SharedPreferences preferences =
                        context.getSharedPreferences("NativePrefs", Context.MODE_PRIVATE);
                String playerPackage = intent.getStringExtra(SteeringMediaSettings.PLAYER_PACKAGE);
                if (!SteeringMediaPlayback.selectedPackage(context).equals(playerPackage)) {
                    preferences.edit().putString(SteeringMediaSettings.PLAYER_PACKAGE, playerPackage).apply();
                    SteeringMediaPlayback.cancelPendingUnlessPackage(playerPackage);
                }
            }
            String notificationKey = ru.big.town.common.ActionNotificationSettings.ENABLED;
            if (intent.hasExtra(notificationKey)) {
                context.getSharedPreferences("NativePrefs", Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(
                                notificationKey,
                                intent.getBooleanExtra(
                                        notificationKey,
                                        ru.big.town.common.ActionNotificationSettings
                                                .DEFAULT_ENABLED))
                        .apply();
            }
            String contactNamesKey = ru.big.town.common.ActionNotificationSettings.CONTACT_NAMES;
            if (intent.hasExtra(contactNamesKey)) {
                context.getSharedPreferences("NativePrefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString(contactNamesKey, intent.getStringExtra(contactNamesKey))
                        .apply();
            }
            String[] buttons = {"Star", "Dvr", "Voice", "Phone"};
            boolean needsBackService = false;
            for (String button : buttons) {
                String shortKey = "steer" + button + "Short";
                String longKey = "steer" + button + "Long";
                SetModesReceiverDynamic.mirrorSteer(context, intent, shortKey);
                SetModesReceiverDynamic.mirrorSteer(context, intent, longKey);
                needsBackService |=
                        SteeringActionSequence.contains(
                                intent.getStringExtra(shortKey), "system_back");
                needsBackService |=
                        SteeringActionSequence.contains(
                                intent.getStringExtra(longKey), "system_back");
            }
            needsBackService |=
                    SteeringActionSequence.contains(
                            intent.getStringExtra("steerVoiceLong"), "voice_assistant");
            needsBackService |=
                    SteeringActionSequence.contains(
                            intent.getStringExtra("steerVoiceShort"), "voice_assistant");
            BackButtonService.setSteeringBackEnabled(context, needsBackService);
            Log.i(TAG, "STEER_CONFIG зеркалирован");
        } else if ("ru.big.town.anative.DOCK_CONFIG".equals(action)) {
            if (!intent.getBooleanExtra(ru.big.town.common.CarPlayTarget.ENABLED, true)
                    && !ru.big.town.common.CarPlayTarget.isEnabled(context)) {
                SetModesService.stopCarPlayHosts(context);
            }
            SetModesReceiverDynamic.mirrorDock(context, intent, 1);
            SetModesReceiverDynamic.mirrorDock(context, intent, 2);
            SetModesReceiverDynamic.clearLegacyPassengerDock(context);
            for (int slot = 1; slot <= 2; slot++) {
                String passengerKey = "passengerDockSlot" + slot;
                String passengerApp = intent.getStringExtra(passengerKey);
                if (passengerApp != null) {
                    Settings.Global.putString(
                            context.getContentResolver(),
                            "voyahtune_" + passengerKey,
                            passengerApp.isEmpty() ? "none" : passengerApp);
                }
                // A config push from an older RestoreMode carries no style; keep the stored choice.
                String passengerIconKey = DockIconStyle.passengerKey(slot);
                if (intent.hasExtra(passengerIconKey)) {
                    Settings.Global.putString(
                            context.getContentResolver(),
                            "voyahtune_" + passengerIconKey,
                            DockIconStyle.fromValue(intent.getStringExtra(passengerIconKey)).value);
                }
                String key = DockIconStyle.configKey(slot);
                DockIconStyle style = DockIconStyle.fromValue(intent.getStringExtra(key));
                Settings.Global.putString(
                        context.getContentResolver(), "voyahtune_" + key, style.value);
            }

            boolean carPlayPresentationChanged = false;
            if (intent.hasExtra(ru.big.town.common.CarPlayTarget.FULLSCREEN)) {
                int fullscreen =
                        intent.getBooleanExtra(ru.big.town.common.CarPlayTarget.FULLSCREEN, false)
                                ? 1
                                : 0;
                int previousFullscreen =
                        Settings.Global.getInt(
                                context.getContentResolver(),
                                ru.big.town.common.CarPlayTarget.FULLSCREEN_SETTING,
                                0);
                Settings.Global.putInt(
                        context.getContentResolver(),
                        ru.big.town.common.CarPlayTarget.FULLSCREEN_SETTING,
                        fullscreen);
                carPlayPresentationChanged = previousFullscreen != fullscreen;
            }
            carPlayPresentationChanged |=
                    mirrorCarPlayOption(
                            context,
                            intent,
                            ru.big.town.common.CarPlayTarget.HIDE_SYSTEM_BARS,
                            ru.big.town.common.CarPlayTarget.HIDE_SYSTEM_BARS_SETTING);
            carPlayPresentationChanged |=
                    mirrorCarPlayOption(
                            context,
                            intent,
                            ru.big.town.common.CarPlayTarget.ASTON_MARTIN,
                            ru.big.town.common.CarPlayTarget.ASTON_MARTIN_SETTING);
            if (carPlayPresentationChanged) SplitHostActivity.refreshCarPlayWindowMode();
            for (String key :
                    new String[] {"dockHomeShortVoyahTune", "dockAllAppsShortVoyahTune"}) {
                Settings.Global.putString(
                        context.getContentResolver(),
                        "voyahtune_" + key,
                        intent.getBooleanExtra(key, false) ? "1" : "0");
            }

            BackButtonService.refreshCarPlayNavigation(context);
            Intent reload = new Intent("ru.big.town.anative.DOCK_RELOAD");
            reload.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            context.sendBroadcast(reload);
            SetModesReceiverDynamic.sendWinReload(context);
            Log.i(TAG, "DOCK_CONFIG зеркалирован + reload");
        } else if ("ru.big.town.anative.FREEFORM_CONFIG".equals(action)) {
            SetModesReceiverDynamic.mirrorFreeform(context, intent);
            SetModesReceiverDynamic.sendWinReload(context);
            Log.i(TAG, "FREEFORM_CONFIG зеркалирован + reload");
        } else if ("ru.big.town.anative.FULLSCREEN_APPS_CONFIG".equals(action)) {
            SetModesReceiverDynamic.mirrorFullscreenApps(context, intent);
            Intent reload = new Intent("ru.big.town.anative.DOCK_RELOAD");
            reload.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            context.sendBroadcast(reload);
            SetModesReceiverDynamic.sendWinReload(context);
            Log.i(TAG, "FULLSCREEN_APPS_CONFIG зеркалирован + dock/window reload");
        } else if (NavigationAudioSettings.ACTION_CONFIG.equals(action)) {
            String packages =
                    NavigationAudioSettings.normalizeCsv(
                            intent.getStringExtra(NavigationAudioSettings.EXTRA_PACKAGES));
            if (!Settings.Global.putString(
                    context.getContentResolver(),
                    NavigationAudioSettings.GLOBAL_PACKAGES,
                    packages)) {
                Log.e(TAG, "Navigation audio configuration was not saved");
            }
        } else if ("ru.big.town.anative.APP_DPI_CONFIG".equals(action)) {
            SetModesReceiverDynamic.mirrorAppDpi(context, intent);
            SetModesReceiverDynamic.sendWinReload(context);
            Log.i(TAG, "APP_DPI_CONFIG зеркалирован + reload");
        } else if ("ru.big.town.anative.KEYBOARD_CONFIG".equals(action)) {
            applyKeyboardMode(context, intent.getStringExtra("keyboardMode"));
        } else if ("ru.big.town.anative.THEME_CONFIG".equals(action)) {
            if (intent.hasExtra("themeOverride")) {
                SystemThemeSettings.apply(context, intent.getIntExtra("themeOverride", 0));
            }
        } else if (GpsTimeSettings.ACTION_CONFIG.equals(action)) {
            boolean disabled = intent.getBooleanExtra(GpsTimeSettings.DISABLED, false);
            if (!Settings.Global.putInt(
                    context.getContentResolver(), GpsTimeSettings.GLOBAL_DISABLED, disabled ? 1 : 0)) {
                Log.e(TAG, "GPS time setting was not saved");
            }
        } else if (ClusterNavigationSettings.ACTION_CONFIG.equals(action)) {
            boolean enabled =
                    intent.getBooleanExtra(
                            ClusterNavigationSettings.ENABLED,
                            ClusterNavigationSettings.DEFAULT_ENABLED);
            if (!Settings.Global.putInt(
                    context.getContentResolver(),
                    ClusterNavigationSettings.GLOBAL_ENABLED,
                    enabled ? 1 : 0)) {
                Log.e(TAG, "Cluster navigation setting was not saved");
            }
            if (intent.hasExtra(ClusterNavigationSettings.SHOW_STREET)) {
                boolean showStreet =
                        intent.getBooleanExtra(
                                ClusterNavigationSettings.SHOW_STREET,
                                ClusterNavigationSettings.DEFAULT_SHOW_STREET);
                if (!Settings.Global.putInt(
                        context.getContentResolver(),
                        ClusterNavigationSettings.GLOBAL_SHOW_STREET,
                        showStreet ? 1 : 0)) {
                    Log.e(TAG, "Cluster navigation street visibility was not saved");
                }
            }
            if (intent.hasExtra(ClusterNavigationSettings.TRANSLITERATION)) {
                boolean transliteration =
                        intent.getBooleanExtra(
                                ClusterNavigationSettings.TRANSLITERATION,
                                ClusterNavigationSettings.DEFAULT_TRANSLITERATION);
                if (!Settings.Global.putInt(
                        context.getContentResolver(),
                        ClusterNavigationSettings.GLOBAL_TRANSLITERATION,
                        transliteration ? 1 : 0)) {
                    Log.e(TAG, "Cluster navigation transliteration was not saved");
                }
            }
        }
    }

    private static boolean mirrorCarPlayOption(
            Context context, Intent intent, String extra, String setting) {
        if (!intent.hasExtra(extra)) return false;
        int value =
                intent.getBooleanExtra(extra, false)
                                && Settings.Global.getInt(
                                                context.getContentResolver(),
                                                ru.big.town.common.CarPlayTarget.FULLSCREEN_SETTING,
                                                0)
                                        == 1
                        ? 1
                        : 0;
        int previous = Settings.Global.getInt(context.getContentResolver(), setting, 0);
        Settings.Global.putInt(context.getContentResolver(), setting, value);
        return previous != value;
    }

    private static void applyKeyboardMode(Context context, String requestedMode) {
        String mode = normalizeKeyboardMode(requestedMode);
        String previous =
                Settings.Global.getString(context.getContentResolver(), "voyahtune_keyboard_mode");
        String normalizedPrevious = normalizeKeyboardMode(previous);
        if (!Settings.Global.putString(
                context.getContentResolver(), "voyahtune_keyboard_mode", mode)) {
            Log.e(TAG, "KEYBOARD_CONFIG: Settings.Global write failed");
            return;
        }
        if (mode.equals(normalizedPrevious)) {
            Log.i(TAG, "KEYBOARD_CONFIG unchanged: " + mode);
            return;
        }
        // Hooks are eternalized inside qgime. An exact process restart is the only safe way to
        // remove or replace them; load.bin injects at most once into the new Android 11 process.
        try {
            ActivityManager am =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            Method forceStopPackage =
                    ActivityManager.class.getMethod("forceStopPackage", String.class);
            forceStopPackage.invoke(am, "com.qinggan.app.qgime");
            Log.i(TAG, "KEYBOARD_CONFIG=" + mode + "; Qinggan IME restarted");
        } catch (Exception e) {
            Log.e(TAG, "KEYBOARD_CONFIG saved, but Qinggan IME restart failed", e);
        }
    }

    private static String normalizeKeyboardMode(String mode) {
        return "en".equals(mode) || "ru".equals(mode) ? mode : "off";
    }
}
