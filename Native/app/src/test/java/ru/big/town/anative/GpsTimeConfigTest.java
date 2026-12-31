package ru.big.town.anative;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.content.Intent;
import android.provider.Settings;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import ru.big.town.common.GpsTimeSettings;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE)
public class GpsTimeConfigTest {
    @Test
    public void mirrorsOptInWithoutChangingAutomaticTime() {
        Context context = RuntimeEnvironment.getApplication();
        SetModesConfigReceiver receiver = new SetModesConfigReceiver();
        Settings.Global.putInt(context.getContentResolver(), Settings.Global.AUTO_TIME, 1);
        for (boolean disabled : new boolean[] {true, false}) {
            receiver.onReceive(context, new Intent(GpsTimeSettings.ACTION_CONFIG)
                    .putExtra(GpsTimeSettings.DISABLED, disabled));
            assertEquals(disabled ? 1 : 0, Settings.Global.getInt(
                    context.getContentResolver(), GpsTimeSettings.GLOBAL_DISABLED, -1));
            assertEquals(1, Settings.Global.getInt(
                    context.getContentResolver(), Settings.Global.AUTO_TIME, -1));
        }
    }
}
