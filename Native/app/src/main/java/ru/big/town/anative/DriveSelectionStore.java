package ru.big.town.anative;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import ru.big.town.common.DriveSelectionPolicy;
import ru.big.town.common.SmartSaveSettings.Automation;

/** One persistent restore target shared by the widget, Native and the ACC hook. */
final class DriveSelectionStore {
    private static final Uri URI =
            Uri.parse("content://ru.big.town.restoremode.restoremodecontentprovider/");

    static void applyConfigured(Context context) {
        try {
            context.getContentResolver().call(URI, "driveHookV2", "manual", null);
        } catch (RuntimeException e) {
            Log.w("DriveSelection", "Configured selection unavailable", e);
        }
    }

    /** Returns whether automation owns energy in the observed ACC cycle. */
    static boolean beginNativeRestore(Context context) {
        try {
            Bundle state =
                    context.getContentResolver().call(URI, "driveHookV2", "nativeRestore", null);
            if (state == null || state.getInt("acc", -1) != 2) return false;
            Automation automation =
                    Automation.selected(
                            state.getString("energy"), state.getBoolean("forcedEv", false));
            return automation != null && state.getBoolean(automation.option, false);
        } catch (RuntimeException e) {
            Log.w("DriveSelection", "Native restore state unavailable", e);
            return false;
        }
    }

    static DriveSelectionPolicy read(Context context) {
        return read(context, URI);
    }

    static DriveSelectionPolicy read(Context context, Uri endpoint) {
        try (Cursor c = context.getContentResolver().query(endpoint, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int configured = c.getColumnIndex(DriveSelectionPolicy.CONFIGURED);
                int override = c.getColumnIndex(DriveSelectionPolicy.OVERRIDE);
                int medium = c.getColumnIndex(DriveSelectionPolicy.MEDIUM);
                int current = c.getColumnIndex(DriveSelectionPolicy.CURRENT);
                if (configured < 0 || override < 0 || medium < 0) return null;
                return new DriveSelectionPolicy(
                        c.getString(configured),
                        c.getString(override),
                        c.getString(medium),
                        current < 0 ? "" : c.getString(current));
            }
        } catch (RuntimeException e) {
            Log.w("DriveSelection", "Read failed", e);
        }
        return null;
    }

    static boolean record(Context context, String mode, String source) {
        return record(context, URI, mode, source);
    }

    static boolean record(Context context, Uri endpoint, String mode, String source) {
        if (context == null || !DriveSelectionPolicy.valid(mode)) return false;
        try {
            // Older providers do not support overrides: don't silently send a widget command
            // that will be undone at Drive. Both APKs must support this contract.
            if (read(context, endpoint) == null) return false;
            ContentValues values = new ContentValues();
            values.put(DriveSelectionPolicy.SOURCE, source);
            values.put(DriveSelectionPolicy.MODE, mode);
            int changed = context.getContentResolver().update(endpoint, values, null, null);
            if (changed == 0 && !DriveSelectionPolicy.FEEDBACK.equals(source)) return false;
            DriveSelectionPolicy state = read(context, endpoint);
            if (state == null) return false;
            MainActivity.driveMode = state.effective();
            ApplyEngine.noteSavedMode("driveMode", state.effective());
            context.getSharedPreferences("NativePrefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("cacheDriveMode", state.effective())
                    .apply();
            if (DriveSelectionPolicy.WIDGET.equals(source)
                    || DriveSelectionPolicy.EXPLICIT.equals(source)) {
                ApplyEngine.driveSelectionSaved();
            }
            Intent update = new Intent("ru.big.town.anative.MODE_SYNCED");
            update.setPackage("ru.big.town.restoremode");
            update.putExtra("modeKey", "driveMode");
            update.putExtra("mode", state.configured);
            context.sendBroadcast(update);
            Log.i(
                    "DriveSelection",
                    source
                            + " mode="
                            + mode
                            + " restore="
                            + state.effective()
                            + " widget="
                            + state.override
                            + " medium="
                            + state.medium);
            return true;
        } catch (RuntimeException e) {
            Log.w("DriveSelection", "Save failed", e);
            return false;
        }
    }
}
