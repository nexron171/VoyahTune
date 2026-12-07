package ru.big.town.restoremode.quickactions;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import ru.big.town.restoremode.R;
import ru.big.town.restoremode.integration.config.SplitConfigSync;
import ru.big.town.restoremode.settings.ui.style.SettingsDesign;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Chooses quick-actions menu items and their order. */
public final class QuickActionsSettingsActivity extends AppCompatActivity {
    private static final String PREF_SELECTED_GROUP = "quickActionsSettingsGroup";
    /** The OEM launcher dock overlays content without reporting window insets. */
    private static final float NATIVE_DOCK_DP = 145f;

    private SharedPreferences preferences;
    private QuickActionTree tree;
    private List<QuickActionCatalog.Entry> catalog = new ArrayList<>();
    private String selectedGroup;

    private LinearLayout groupsView;
    private LinearLayout rowsView;
    private TextView groupTitle;
    private TextView count;

    private final ExecutorService catalogLoader =
            Executors.newSingleThreadExecutor(
                    runnable -> {
                        Thread thread = new Thread(runnable, "quick-actions-catalog");
                        thread.setDaemon(true);
                        return thread;
                    });

    @Override
    protected void onCreate(@Nullable Bundle state) {
        super.onCreate(state);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_quick_actions_settings);

        preferences = getSharedPreferences("DrivePreferences", MODE_PRIVATE);
        tree = QuickActionStore.load(preferences);
        groupsView = findViewById(R.id.quickActionsSettingsGroups);
        rowsView = findViewById(R.id.quickActionsSettingsRows);
        groupTitle = findViewById(R.id.quickActionsSettingsGroupTitle);
        count = findViewById(R.id.quickActionsSettingsCount);
        SettingsDesign.styleTree(findViewById(R.id.quickActionsSettingsRoot));

        findViewById(R.id.quickActionsSettingsBack).setOnClickListener(view -> finish());
        applyWindowInsets();

        selectedGroup = preferences.getString(PREF_SELECTED_GROUP, null);
        render();
        loadCatalog();
    }

    private void applyWindowInsets() {
        final int dock = Math.round(getResources().getDisplayMetrics().density * NATIVE_DOCK_DP);
        final int padding =
                Math.round(getResources().getDisplayMetrics().density * 20f);
        ViewCompat.setOnApplyWindowInsetsListener(
                findViewById(R.id.quickActionsSettingsContent),
                (view, insets) -> {
                    Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
                    int top = bars.top;
                    if (top == 0) {
                        int resource =
                                getResources()
                                        .getIdentifier("status_bar_height", "dimen", "android");
                        if (resource > 0) {
                            top = getResources().getDimensionPixelSize(resource);
                        }
                    }
                    view.setPadding(
                            dock + bars.left + padding,
                            top + padding,
                            bars.right + padding,
                            bars.bottom + padding);
                    return insets;
                });
    }

    private void loadCatalog() {
        catalogLoader.execute(
                () -> {
                    List<QuickActionCatalog.Entry> entries =
                            QuickActionCatalog.entries(getApplicationContext());
                    runOnUiThread(
                            () -> {
                                if (isFinishing() || isDestroyed()) {
                                    return;
                                }
                                catalog = entries;
                                render();
                            });
                });
    }

    private void render() {
        if (selectedGroup == null || !groups().contains(selectedGroup)) {
            List<String> known = tree.groupNames();
            selectedGroup = known.isEmpty() ? firstCatalogGroup() : known.get(0);
        }
        renderRootList();
        groupTitle.setText(selectedGroup == null ? "Нет доступных действий" : selectedGroup);
        renderRows();
        count.setText(tree.total() + " / " + QuickActionTree.MAX_ITEMS);
    }

    private String firstCatalogGroup() {
        List<String> groups = QuickActionCatalog.groupsOf(catalog);
        return groups.isEmpty() ? null : groups.get(0);
    }

    private List<String> groups() {
        LinkedHashSet<String> names = new LinkedHashSet<>(QuickActionCatalog.groupsOf(catalog));
        names.addAll(tree.groupNames());
        return new ArrayList<>(names);
    }

    private void renderRootList() {
        groupsView.removeAllViews();
        groupsView.addView(section("Первый уровень · порядок"));
        for (QuickActionTree.RootEntry root : tree.rootEntries()) {
            groupsView.addView(rootRow(root));
        }
        List<String> availableGroups = new ArrayList<>();
        for (String name : groups()) {
            // Fully pinned groups vanish from the first level; keep them reachable for unpinning.
            if (!tree.groupNames().contains(name) || !tree.hasUnpinned(name)) {
                availableGroups.add(name);
            }
        }
        if (!availableGroups.isEmpty()) {
            groupsView.addView(section("Доступные группы"));
            for (String name : availableGroups) {
                groupsView.addView(plainGroupRow(name));
            }
        }
        TextView reset = new TextView(this);
        reset.setText("Сбросить к пресету");
        reset.setTextSize(18f);
        reset.setTextColor(getColor(R.color.settings_accent));
        reset.setGravity(Gravity.CENTER);
        reset.setPadding(0, SettingsDesign.dp(groupsView, 22), 0, SettingsDesign.dp(groupsView, 10));
        reset.setOnClickListener(
                view -> {
                    tree = QuickActionTree.presets();
                    save();
                });
        groupsView.addView(reset);
    }

    private View rootRow(QuickActionTree.RootEntry root) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        boolean selected = root.group.equals(selectedGroup);
        if (selected) {
            row.setBackgroundResource(R.drawable.settings_card);
        }
        int padding = SettingsDesign.dp(groupsView, 12);
        row.setPadding(padding, padding, padding, padding);

        TextView label = new TextView(this);
        label.setText(
                root.isGroup()
                        ? root.label + "  ·  " + tree.items(root.group).size()
                        : "\u21B3 " + root.label);
        label.setTextSize(root.isGroup() ? 19f : 18f);
        label.setMaxLines(2);
        label.setTextColor(
                getColor(selected ? R.color.settings_accent : R.color.settings_text));
        label.setTag("quickActions.root:" + root.key());
        label.setOnClickListener(view -> selectGroup(root.group));
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));

        if (!root.isGroup()) {
            row.addView(
                    compactButton(
                            "\u2715",
                            view -> {
                                if (tree.setPinned(root.group, root.action, false)) {
                                    save();
                                }
                            }));
        }
        row.addView(compactButton("\u2191", view -> moveRoot(root, -1)));
        row.addView(compactButton("\u2193", view -> moveRoot(root, 1)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = SettingsDesign.dp(groupsView, 6);
        row.setLayoutParams(params);
        return row;
    }

    private View plainGroupRow(String group) {
        TextView row = new TextView(this);
        boolean selected = group.equals(selectedGroup);
        row.setText(group);
        row.setTextSize(19f);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setTextColor(
                getColor(selected ? R.color.settings_accent : R.color.settings_text));
        if (selected) {
            row.setBackgroundResource(R.drawable.settings_card);
        }
        int padding = SettingsDesign.dp(groupsView, 12);
        row.setPadding(padding, padding, padding, padding);
        row.setTag("quickActions.group:" + group);
        row.setOnClickListener(view -> selectGroup(group));
        return row;
    }

    private void moveRoot(QuickActionTree.RootEntry root, int delta) {
        if (tree.moveRoot(root.key(), delta)) {
            save();
        }
    }

    private void selectGroup(String group) {
        selectedGroup = group;
        preferences.edit().putString(PREF_SELECTED_GROUP, group).apply();
        render();
    }

    private TextView compactButton(String text, View.OnClickListener listener) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(20f);
        view.setTextColor(getColor(R.color.settings_accent));
        view.setGravity(Gravity.CENTER);
        view.setMinWidth(SettingsDesign.dp(groupsView, 34));
        view.setOnClickListener(listener);
        return view;
    }

    private void renderRows() {
        rowsView.removeAllViews();
        if (selectedGroup == null) {
            return;
        }
        List<QuickActionTree.Item> selected = tree.items(selectedGroup);
        rowsView.addView(section("В меню · " + selected.size()));
        for (QuickActionTree.Item item : selected) {
            rowsView.addView(selectedRow(item));
        }
        List<QuickActionCatalog.Entry> available = new ArrayList<>();
        for (QuickActionCatalog.Entry entry : catalog) {
            if (entry.group.equals(selectedGroup) && !tree.contains(selectedGroup, entry.action)) {
                available.add(entry);
            }
        }
        rowsView.addView(section("Доступные действия"));
        if (available.isEmpty() && selected.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(
                    catalog.isEmpty()
                            ? "Загрузка списка действий…"
                            : "В этой группе больше нет действий");
            empty.setTextSize(18f);
            empty.setTextColor(getColor(R.color.settings_muted));
            empty.setPadding(0, SettingsDesign.dp(rowsView, 14), 0, 0);
            rowsView.addView(empty);
            return;
        }
        for (QuickActionCatalog.Entry entry : available) {
            rowsView.addView(availableRow(entry));
        }
    }

    private TextView section(String title) {
        TextView view = new TextView(this);
        view.setText(title);
        view.setTextSize(17f);
        view.setTextColor(getColor(R.color.settings_muted));
        view.setPadding(0, SettingsDesign.dp(rowsView, 18), 0, SettingsDesign.dp(rowsView, 8));
        return view;
    }

    private View selectedRow(QuickActionTree.Item item) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.settings_card);
        int padding = SettingsDesign.dp(rowsView, 14);
        row.setPadding(padding, padding, padding, padding);

        TextView label = new TextView(this);
        label.setText(item.label);
        label.setTextSize(20f);
        label.setTextColor(getColor(R.color.settings_text));
        label.setMaxLines(2);
        label.setTag("quickActions.selected:" + item.action);
        label.setOnClickListener(view -> editLabel(item));
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));

        row.addView(
                actionButton(
                        item.pinned ? "\u2605" : "\u2606",
                        view -> {
                            if (tree.setPinned(selectedGroup, item.action, !item.pinned)) {
                                save();
                            }
                        }));
        row.addView(actionButton("\u2191", view -> move(item, -1)));
        row.addView(actionButton("\u2193", view -> move(item, 1)));
        row.addView(
                actionButton(
                        "\u2715",
                        view -> {
                            if (tree.remove(selectedGroup, item.action)) {
                                save();
                            }
                        }));

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = SettingsDesign.dp(rowsView, 8);
        row.setLayoutParams(params);
        return row;
    }

    private void editLabel(QuickActionTree.Item item) {
        android.widget.EditText input = new android.widget.EditText(this);
        input.setText(item.label);
        input.setTextSize(20f);
        int padding = SettingsDesign.dp(rowsView, 20);
        input.setPadding(padding, padding, padding, padding);
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this, R.style.DarkDialog)
                .setTitle("Подпись в меню")
                .setView(input)
                .setPositiveButton(
                        "Сохранить",
                        (dialog, which) -> {
                            if (tree.rename(selectedGroup, item.action, input.getText().toString())) {
                                save();
                            }
                        })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private View availableRow(QuickActionCatalog.Entry entry) {
        CheckBox box = new CheckBox(this);
        box.setText(entry.title);
        box.setTextSize(20f);
        box.setTextColor(getColor(R.color.settings_text));
        box.setPadding(0, SettingsDesign.dp(rowsView, 10), 0, SettingsDesign.dp(rowsView, 10));
        box.setTag("quickActions.action:" + entry.action);
        box.setOnCheckedChangeListener(
                (button, checked) -> {
                    if (checked) {
                        tree.add(selectedGroup, entry.action, entry.title);
                    } else {
                        tree.remove(selectedGroup, entry.action);
                    }
                    save();
                });
        return box;
    }

    private TextView actionButton(String text, View.OnClickListener listener) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(22f);
        view.setTextColor(getColor(R.color.settings_accent));
        view.setGravity(Gravity.CENTER);
        view.setPadding(
                SettingsDesign.dp(rowsView, 14),
                0,
                SettingsDesign.dp(rowsView, 14),
                0);
        view.setMinWidth(SettingsDesign.dp(rowsView, 44));
        view.setOnClickListener(listener);
        return view;
    }

    private void move(QuickActionTree.Item item, int delta) {
        if (tree.move(selectedGroup, item.action, delta)) {
            save();
        }
    }

    private void save() {
        int rowsScroll = scrollPosition(R.id.quickActionsSettingsRowsScroll);
        int groupsScroll = scrollPosition(R.id.quickActionsSettingsGroupsScroll);
        QuickActionStore.save(preferences, tree);
        render();
        restoreScroll(R.id.quickActionsSettingsRowsScroll, rowsScroll);
        restoreScroll(R.id.quickActionsSettingsGroupsScroll, groupsScroll);
        push();
    }

    private int scrollPosition(int viewId) {
        android.widget.ScrollView scroll = findViewById(viewId);
        return scroll == null ? 0 : scroll.getScrollY();
    }

    private void restoreScroll(int viewId, int position) {
        android.widget.ScrollView scroll = findViewById(viewId);
        if (scroll != null) {
            scroll.post(() -> scroll.scrollTo(0, position));
        }
    }

    private void push() {
        SplitConfigSync.pushSteering(this, preferences);
    }

    @Override
    protected void onDestroy() {
        catalogLoader.shutdownNow();
        super.onDestroy();
    }
}
