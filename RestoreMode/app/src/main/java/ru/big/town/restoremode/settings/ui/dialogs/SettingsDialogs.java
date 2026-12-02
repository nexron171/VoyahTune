package ru.big.town.restoremode.settings.ui.dialogs;

import android.app.Dialog;
import android.content.Context;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import ru.big.town.restoremode.settings.ui.style.SettingsContrast;

public final class SettingsDialogs {
    private SettingsDialogs() {}

    public static MaterialAlertDialogBuilder material(Context context, int theme) {
        return new MaterialAlertDialogBuilder(context, theme) {
            @Override
            public AlertDialog create() {
                return watch(super.create());
            }
        };
    }

    public static android.app.AlertDialog.Builder platform(Context context) {
        return new android.app.AlertDialog.Builder(context) {
            @Override
            public android.app.AlertDialog create() {
                return watch(super.create());
            }
        };
    }

    private static <T extends Dialog> T watch(T dialog) {
        if (SettingsContrast.isEnabled(dialog.getContext()) && dialog.getWindow() != null) {
            SettingsContrast.watch(dialog.getWindow().getDecorView());
        }
        return dialog;
    }
}
