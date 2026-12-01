package ru.big.town.restoremode.widgets.energy;

import android.content.SharedPreferences;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import ru.big.town.common.SmartSaveSettings.Automation;
import ru.big.town.restoremode.R;
import ru.big.town.restoremode.vehicle.DriveSelectionPreferences;

public final class EnergyAutomationTile
        implements View.OnAttachStateChangeListener, SharedPreferences.OnSharedPreferenceChangeListener {
    public static final String SAVE_ID = "cardSaveEngineStop";
    public static final String HYBRID_ID = "cardHybridEngineHold";
    public static final String SAVE_VISIBLE = "showSaveEngineStop";
    public static final String HYBRID_VISIBLE = "showHybridEngineHold";

    private final SharedPreferences settings;
    private final Automation automation;
    private final TextView badge;

    public static View create(ViewGroup parent, SharedPreferences settings, Automation automation) {
        View tile =
                LayoutInflater.from(parent.getContext())
                        .inflate(R.layout.tile_energy_automation, parent, false);
        EnergyAutomationTile binding = new EnergyAutomationTile(tile, settings, automation);
        tile.addOnAttachStateChangeListener(binding);
        return tile;
    }

    private EnergyAutomationTile(View tile, SharedPreferences settings, Automation automation) {
        this.settings = settings;
        this.automation = automation;
        badge = tile.findViewById(R.id.energyAutomationBadge);
        TextView title = tile.findViewById(R.id.energyAutomationTitle);
        title.setText(
                automation == Automation.SMART_SAVE
                        ? R.string.smart_save_title
                        : R.string.hybrid_engine_hold_title);
        tile.setOnClickListener(
                clicked -> DriveSelectionPreferences.setAutomationEnabled(
                        settings, automation, !settings.getBoolean(automation.option, false)));
        updateBadge();
    }

    @Override
    public void onViewAttachedToWindow(View view) {
        settings.registerOnSharedPreferenceChangeListener(this);
        updateBadge();
    }

    @Override
    public void onViewDetachedFromWindow(View view) {
        settings.unregisterOnSharedPreferenceChangeListener(this);
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences preferences, String key) {
        if (key == null || automation.option.equals(key)) {
            updateBadge();
        }
    }

    private void updateBadge() {
        boolean enabled = settings.getBoolean(automation.option, false);
        badge.setText(
                enabled ? R.string.energy_automation_active : R.string.energy_automation_inactive);
        badge.setBackgroundResource(enabled ? R.drawable.pill_active : R.drawable.pill_inactive);
    }
}
