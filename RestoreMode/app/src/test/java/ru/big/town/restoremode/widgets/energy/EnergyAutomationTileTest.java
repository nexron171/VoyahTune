package ru.big.town.restoremode.widgets.energy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import ru.big.town.common.SmartSaveSettings.Automation;
import ru.big.town.restoremode.R;
import ru.big.town.restoremode.vehicle.DriveSelectionPreferences;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, application = Application.class)
public class EnergyAutomationTileTest {
    @Test
    public void tilesToggleIndependentVehicleSettingsAndReflectExternalChanges() {
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class)) {
            Activity activity = controller.setup().get();
            SharedPreferences settings =
                    activity.getSharedPreferences("DrivePreferences", Context.MODE_PRIVATE);
            LinearLayout parent = new LinearLayout(activity);
            activity.setContentView(parent);

            View save = EnergyAutomationTile.create(parent, settings, Automation.SMART_SAVE);
            View hybrid = EnergyAutomationTile.create(parent, settings, Automation.HYBRID);
            parent.addView(save);
            parent.addView(hybrid);
            assertStatus(activity, save, false);
            assertStatus(activity, hybrid, false);

            save.performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(settings.getBoolean(Automation.SMART_SAVE.option, false));
            assertFalse(settings.getBoolean(Automation.HYBRID.option, false));
            assertStatus(activity, save, true);
            assertStatus(activity, hybrid, false);

            DriveSelectionPreferences.setAutomationEnabled(settings, Automation.HYBRID, true);
            shadowOf(Looper.getMainLooper()).idle();
            assertStatus(activity, hybrid, true);

            hybrid.performClick();
            DriveSelectionPreferences.setAutomationEnabled(settings, Automation.SMART_SAVE, false);
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse(settings.getBoolean(Automation.HYBRID.option, false));
            assertStatus(activity, save, false);
            assertStatus(activity, hybrid, false);
        }
    }

    private static void assertStatus(Activity activity, View tile, boolean enabled) {
        TextView badge = tile.findViewById(R.id.energyAutomationBadge);
        int text = enabled ? R.string.energy_automation_active : R.string.energy_automation_inactive;
        assertEquals(activity.getString(text), badge.getText().toString());
        assertEquals(enabled ? R.drawable.pill_active : R.drawable.pill_inactive,
                shadowOf(badge.getBackground()).getCreatedFromResId());
    }
}
