package ru.big.town.anative;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import ru.big.town.common.ScreenBrightnessSettings;

/** Receives a signature-protected, complete configuration snapshot. */
public final class ScreenBrightnessConfigReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        if (ScreenBrightnessSettings.MANUAL.equals(intent.getAction())) {
            context.startForegroundService(
                    new Intent(context, ScreenBrightnessService.class)
                            .putExtra("manualPercent", intent.getIntExtra("percent", -1))
                            .putExtra("manualScreen", intent.getIntExtra("screen", -1))
                            .putExtra("manualSensor", LightSensorService.lastKnownLevel()));
            return;
        }
        if (!ScreenBrightnessSettings.ACTION_CONFIG.equals(intent.getAction())) return;
        String rules = intent.getStringExtra(ScreenBrightnessSettings.RULES);
        int threshold;
        try {
            threshold = intent.getIntExtra(
                    ScreenBrightnessSettings.NIGHT_THRESHOLD,
                    ScreenBrightnessSettings.nightThreshold(rules));
            if (threshold < 0 || threshold > ScreenBrightnessSettings.MAX_SENSOR_LEVEL) {
                throw new IllegalArgumentException("Invalid night threshold");
            }
        } catch (IllegalArgumentException error) {
            Log.w("ScreenBrightness", "Rejected invalid configuration", error);
            return;
        }
        SharedPreferences preferences =
                context.getSharedPreferences("NativePrefs", Context.MODE_PRIVATE);
        boolean enabled = intent.getBooleanExtra(ScreenBrightnessSettings.ENABLED, false);
        SharedPreferences.Editor editor = preferences.edit();
        if (preferences.getBoolean(ScreenBrightnessSettings.ENABLED, false)
                && !enabled) {
            editor.putBoolean(ScreenBrightnessModeController.RESTORE_PENDING, true);
        }
        editor.putBoolean(ScreenBrightnessSettings.ENABLED, enabled)
                .putString(ScreenBrightnessSettings.RULES, rules)
                .putBoolean(
                        ScreenBrightnessSettings.ADAPTIVE,
                        intent.getBooleanExtra(ScreenBrightnessSettings.ADAPTIVE, true))
                .putInt(ScreenBrightnessSettings.NIGHT_THRESHOLD, threshold)
                .apply();
        Context application = context.getApplicationContext();
        // Restore can hold the observation lock while querying a remote settings provider.
        ApplyEngine.postIndependentUserCommand(
                "screen brightness settings",
                () -> AutoLightSettings.refreshObservation(application));
    }
}
