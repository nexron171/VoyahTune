package ru.big.town.restoremode.settings.ui.controls;

import android.content.Context;
import android.util.AttributeSet;

import androidx.appcompat.widget.AppCompatTextView;

import ru.big.town.restoremode.settings.ui.style.SettingsContrast;

public final class SettingsDropdownText extends AppCompatTextView {
    public SettingsDropdownText(Context context, AttributeSet attributes) {
        super(context, attributes);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        SettingsContrast.applyTo(this);
    }
}
