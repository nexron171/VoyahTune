package ru.big.town.restoremode.integration.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.content.SharedPreferences;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import ru.big.town.common.GpsTimeSettings;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, application = Application.class)
public class GpsTimeSyncTest {
    @Test
    public void defaultAndRestoredChoiceReachNativeExplicitly() {
        Application app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("gps-test", 0);
        verifyBroadcast(app, prefs, false);
        prefs.edit().putBoolean(GpsTimeSettings.DISABLED, true).apply();
        verifyBroadcast(app, prefs, true);
    }

    private void verifyBroadcast(Application app, SharedPreferences prefs, boolean disabled) {
        shadowOf(app).clearBroadcastIntents();
        SplitConfigSync.pushAll(app, prefs);
        Intent sent = shadowOf(app).getBroadcastIntents().stream()
                .filter(intent -> GpsTimeSettings.ACTION_CONFIG.equals(intent.getAction()))
                .findFirst().orElseThrow(AssertionError::new);
        assertEquals("ru.big.town.anative.SetModesConfigReceiver", sent.getComponent().getClassName());
        assertEquals(GpsTimeSettings.ACTION_CONFIG, sent.getAction());
        assertTrue(sent.hasExtra(GpsTimeSettings.DISABLED));
        assertEquals(disabled, sent.getBooleanExtra(GpsTimeSettings.DISABLED, !disabled));
    }
}
