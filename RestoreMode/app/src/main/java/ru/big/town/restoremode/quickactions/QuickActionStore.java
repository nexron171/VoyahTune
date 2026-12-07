package ru.big.town.restoremode.quickactions;

import android.content.SharedPreferences;

/** Preferences of the quick-actions menu. */
public final class QuickActionStore {
    static final String TREE = "quickActionsTree";

    private QuickActionStore() {}

    public static QuickActionTree load(SharedPreferences preferences) {
        String stored = preferences.getString(TREE, null);
        if (stored == null) {
            return QuickActionTree.presets();
        }
        return QuickActionTree.fromJson(stored);
    }

    public static void save(SharedPreferences preferences, QuickActionTree tree) {
        preferences.edit().putString(TREE, tree.toJson()).apply();
    }
}
