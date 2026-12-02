package ru.big.town.restoremode.settings.ui.layout;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.TypedArray;
import android.graphics.drawable.GradientDrawable;
import android.util.AttributeSet;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.Switch;

import ru.big.town.restoremode.R;
import ru.big.town.restoremode.settings.ui.style.SettingsDesign;

/** Card state follows its existing native switch without replacing its listener. */
public final class SettingsWidgetCard extends LinearLayout
        implements SharedPreferences.OnSharedPreferenceChangeListener {
    private final int toggleId;
    private SharedPreferences prefs;
    private final Runnable refresh = this::refresh;

    public SettingsWidgetCard(Context context, AttributeSet attrs) {
        super(context, attrs);
        TypedArray a = context.obtainStyledAttributes(attrs, R.styleable.SettingsWidgetCard);
        toggleId = a.getResourceId(R.styleable.SettingsWidgetCard_settingsToggleRef, 0);
        a.recycle();
        prefs = context.getSharedPreferences("DrivePreferences", Context.MODE_PRIVATE);
        setClipToOutline(true);
    }

    /** Settings pages for another dashboard profile pass their own preferences. */
    public void usePreferences(SharedPreferences next) {
        if (next == null || next == prefs) {
            return;
        }
        if (isAttachedToWindow()) {
            prefs.unregisterOnSharedPreferenceChangeListener(this);
        }
        prefs = next;
        if (isAttachedToWindow()) {
            prefs.registerOnSharedPreferenceChangeListener(this);
        }
        post(refresh);
    }

    private void refresh() {
        Switch toggle = findViewById(toggleId);
        if (toggle == null) {
            return;
        }
        boolean on = toggle.isChecked();
        if (toggleId == R.id.switchShowTripTimer && getContext() instanceof android.app.Activity) {
            SettingsDesign.refreshOverview((android.app.Activity) getContext());
        }
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SettingsDesign.dp(this, 22));
        bg.setColor(on
                ? SettingsDesign.themeColor(getContext(), R.attr.settingsCardColor, R.color.settings_surface)
                : SettingsDesign.shadeSurface(this, 0xff1c2430));
        bg.setStroke(SettingsDesign.dp(this, 1), on ? 0xff384457 : 0xff2d3746);
        setBackground(bg);
        View preview = findViewWithTag("settings.widget-preview");
        if (preview != null) {
            preview.setAlpha(on ? 1f : .45f);
        }
        View note = findViewWithTag("settings.off-note");
        if (note != null) {
            note.setVisibility(on ? GONE : VISIBLE);
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        prefs.registerOnSharedPreferenceChangeListener(this);
        post(refresh);
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(refresh);
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        super.onDetachedFromWindow();
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        removeCallbacks(refresh);
        post(refresh);
    }
}
