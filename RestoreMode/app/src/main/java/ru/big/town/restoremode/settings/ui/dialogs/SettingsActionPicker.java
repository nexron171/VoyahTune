package ru.big.town.restoremode.settings.ui.dialogs;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import ru.big.town.common.ClusterAppAction;
import ru.big.town.common.VehiclePlatform;
import ru.big.town.restoremode.R;
import ru.big.town.restoremode.apps.split.SplitStore;
import ru.big.town.restoremode.carplay.CarPlayFeature;
import ru.big.town.restoremode.settings.ui.layout.SettingsComponents;
import ru.big.town.restoremode.settings.ui.layout.SettingsGrid;
import ru.big.town.restoremode.vehicle.steering.SteeringActions;
import ru.big.town.restoremode.vehicle.steering.SteeringCanCommandPolicy;
import ru.big.town.restoremode.widgets.dials.DialWidgetStore;

public final class SettingsActionPicker {
    private static final int MAX_DIALOG_WIDTH_DP = 960;
    private static final int WINDOW_MARGIN_DP = 32;

    private enum ActionGroup {
        APPS("Приложения и экраны"),
        COMFORT("Обогрев и комфорт"),
        DRIVE("Режимы езды"),
        ENERGY("Энергорежимы"),
        REGENERATION("Рекуперация"),
        LIGHTS("Освещение"),
        VEHICLE("Режимы и обслуживание автомобиля"),
        CONNECTIONS("Связь"),
        SYSTEM("Системные действия");

        private final String title;

        ActionGroup(String title) {
            this.title = title;
        }

        private static ActionGroup forAction(String id) {
            switch (id.split(":", 2)[0]) {
                case "open_voyahtune":
                case "open_carplay":
                    return APPS;
                case "wheel_heat":
                case "seat":
                    return COMFORT;
                case "drive":
                    return DRIVE;
                case "energy":
                case "toggle_forced_ev":
                    return ENERGY;
                case "recycle":
                    return REGENERATION;
                case "toggle_headlights":
                case "toggle_headlights_auto":
                case "toggle_headlights_parking_auto":
                case "headlights":
                case "rear_fog":
                    return LIGHTS;
                case "toggle_suspension_maintenance":
                case "wiper_maintenance":
                case "toggle_pedestrian_sound":
                case "wash":
                    return VEHICLE;
                case "hotspot":
                    return CONNECTIONS;
                default:
                    return SYSTEM;
            }
        }
    }

    private static final class ActionChoice {
        private final String label;
        private final Runnable select;

        private ActionChoice(String label, Runnable select) {
            this.label = label;
            this.select = select;
        }
    }

    private final Context context;
    private final SharedPreferences preferences;
    private final View anchor;
    private final Consumer<String> onPicked;

    private SettingsActionPicker(
            Context context,
            SharedPreferences preferences,
            View anchor,
            Consumer<String> onPicked) {
        this.context = context;
        this.preferences = preferences;
        this.anchor = anchor;
        this.onPicked = onPicked;
    }

    public static void show(
            Context context,
            SharedPreferences preferences,
            View anchor,
            Consumer<String> onPicked) {
        new SettingsActionPicker(context, preferences, anchor, onPicked).pick();
    }

    private void pick() {
        SettingsComponents components = new SettingsComponents(context);
        LinearLayout content = components.column();
        int inset = components.dp(24);
        content.setPadding(inset, components.dp(12), inset, inset);
        ScrollView scroll = new ScrollView(context);
        scroll.addView(content, new ScrollView.LayoutParams(MATCH_PARENT, WRAP_CONTENT));

        AlertDialog dialog =
                new MaterialAlertDialogBuilder(context, R.style.SettingsDialog)
                        .setTitle("Добавить действие")
                        .setView(scroll)
                        .setNegativeButton("Отмена", null)
                        .create();
        LayoutInflater inflater = LayoutInflater.from(dialog.getContext());
        for (Map.Entry<ActionGroup, List<ActionChoice>> group : actionChoices().entrySet()) {
            if (group.getValue().isEmpty()) {
                continue;
            }
            TextView heading =
                    components.text(group.getKey().title, 22, context.getColor(R.color.settings_accent));
            heading.setTypeface(heading.getTypeface(), Typeface.BOLD);
            heading.setAccessibilityHeading(true);
            LinearLayout.LayoutParams headingLayout =
                    new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
            headingLayout.topMargin = content.getChildCount() == 0 ? 0 : components.dp(24);
            headingLayout.bottomMargin = components.dp(12);
            content.addView(heading, headingLayout);

            SettingsGrid grid =
                    (SettingsGrid) inflater.inflate(R.layout.dialog_action_picker_grid, content, false);
            for (ActionChoice choice : group.getValue()) {
                Button card =
                        (Button) inflater.inflate(R.layout.dialog_action_picker_card, grid, false);
                card.setText(choice.label);
                card.setOnClickListener(
                        view -> {
                            dialog.dismiss();
                            choice.select.run();
                        });
                grid.addView(card);
            }
            content.addView(grid);
        }

        dialog.show();
        Window window = dialog.getWindow();
        int availableWidth =
                context.getResources().getConfiguration().screenWidthDp - WINDOW_MARGIN_DP;
        if (window != null && availableWidth > 0) {
            window.setLayout(
                    components.dp(Math.min(MAX_DIALOG_WIDTH_DP, availableWidth)), WRAP_CONTENT);
        }
    }

    private Map<ActionGroup, List<ActionChoice>> actionChoices() {
        Map<ActionGroup, List<ActionChoice>> groups = new EnumMap<>(ActionGroup.class);
        for (ActionGroup group : ActionGroup.values()) {
            groups.put(group, new ArrayList<>());
        }
        for (SteeringActions.Action action : SteeringActions.ALL) {
            if (isAvailable(action.id)) {
                groups.get(ActionGroup.forAction(action.id))
                        .add(new ActionChoice(action.label, () -> selectAction(action.id)));
            }
        }
        List<ActionChoice> apps = groups.get(ActionGroup.APPS);
        apps.add(new ActionChoice("Открыть сплит…", this::pickSplit));
        apps.add(new ActionChoice("Открыть приложение…", this::pickApp));
        apps.add(new ActionChoice("Открыть приложение на приборной панели…", this::pickClusterApp));
        groups.get(ActionGroup.CONNECTIONS).add(new ActionChoice("Набрать номер…", this::pickDial));
        groups.get(ActionGroup.SYSTEM).add(new ActionChoice("Своя CAN-команда…", this::pickCanCommand));
        return groups;
    }

    private boolean isAvailable(String id) {
        return !"open_carplay".equals(id) || CarPlayFeature.isEnabled(context);
    }

    private void selectAction(String id) {
        if (isAvailable(id)) {
            onPicked.accept(id);
        }
    }

    private void pickClusterApp() {
        SettingsAppPicker.showExternal(
                context,
                "Приложение на приборной панели",
                (packageName, label) ->
                        pickClusterPlacement(
                                context, VehiclePlatform.current(), packageName, onPicked));
    }

    static void pickClusterPlacement(
            Context context,
            VehiclePlatform platform,
            String packageName,
            Consumer<String> onPicked) {
        if (platform.isH97XY()) {
            onPicked.accept(ClusterAppAction.Placement.MEDIA.actionFor(packageName));
            return;
        }
        new MaterialAlertDialogBuilder(
                        context, R.style.SettingsDialog)
                .setTitle("Где открыть приложение?")
                .setItems(
                        new String[] {"В левой медиакарточке", "В центре приборной панели"},
                        (dialog, which) -> {
                            ClusterAppAction.Placement placement =
                                    which == 0
                                            ? ClusterAppAction.Placement.MEDIA
                                            : ClusterAppAction.Placement.CENTER;
                            onPicked.accept(placement.actionFor(packageName));
                        })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void pickDial() {
        List<DialWidgetStore.Entry> entries = DialWidgetStore.load(preferences);
        if (entries.isEmpty()) {
            Toast.makeText(context, "Сначала создайте карточку набора номера", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        CharSequence[] labels = new CharSequence[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            DialWidgetStore.Entry entry = entries.get(i);
            labels[i] = (entry.name.isEmpty() ? "Без имени" : entry.name) + " — " + entry.number;
        }
        new MaterialAlertDialogBuilder(
                        context, R.style.SettingsDialog)
                .setTitle("Выбрать номер")
                .setItems(
                        labels,
                        (dialog, which) -> {
                            String number = entries.get(which).number.replaceAll("[^0-9]", "");
                            if (number.length() >= 4 && number.length() <= 10) {
                                if (number.length() == 10) {
                                    number = "8" + number;
                                }
                                onPicked.accept("call:" + number);
                            }
                        })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void pickSplit() {
        List<SplitStore.Preset> presets = SplitStore.load(preferences);
        List<Integer> readyIndexes = new ArrayList<>();
        List<CharSequence> labels = new ArrayList<>();
        for (int index = 0; index < presets.size(); index++) {
            SplitStore.Preset preset = presets.get(index);
            if (preset.ready()) {
                readyIndexes.add(index);
                labels.add(
                        (preset.ll.isEmpty() ? preset.l : preset.ll)
                                + "  /  "
                                + (preset.rl.isEmpty() ? preset.r : preset.rl));
            }
        }
        if (readyIndexes.isEmpty()) {
            Snackbar.make(
                            anchor,
                            "Нет готовых сплитов — сначала настройте сплит в «Приложения и "
                                    + "разделение экрана»",
                            Snackbar.LENGTH_LONG)
                    .show();
            return;
        }
        new MaterialAlertDialogBuilder(
                        context, R.style.SettingsDialog)
                .setTitle("Открыть сплит")
                .setItems(
                        labels.toArray(new CharSequence[0]),
                        (dialog, which) -> onPicked.accept("split:" + readyIndexes.get(which)))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void pickApp() {
        SettingsAppPicker.show(
                context,
                "Открыть приложение",
                (packageName, label) -> onPicked.accept("app:" + packageName));
    }

    private void pickCanCommand() {
        View content =
                LayoutInflater.from(context)
                        .inflate(R.layout.dialog_steering_can_command, null, false);
        EditText editor = content.findViewById(R.id.steerCanCommandInput);
        TextView error = content.findViewById(R.id.steerCanCommandError);
        AlertDialog dialog =
                new MaterialAlertDialogBuilder(
                                context, R.style.SettingsDialog)
                        .setTitle("Своя CAN-команда")
                        .setView(content)
                        .setPositiveButton("Добавить", null)
                        .setNegativeButton("Отмена", null)
                        .create();
        dialog.setOnShowListener(
                ignored -> {
                    Button add = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
                    TextWatcher watcher =
                            new TextWatcher() {
                                private boolean formatting;

                                @Override
                                public void beforeTextChanged(
                                        CharSequence s, int start, int count, int after) {}

                                @Override
                                public void onTextChanged(
                                        CharSequence s, int start, int before, int count) {
                                    if (formatting) {
                                        return;
                                    }
                                    String formatted =
                                            SteeringCanCommandPolicy.format(s.toString());
                                    if (!formatted.contentEquals(s)) {
                                        formatting = true;
                                        editor.setText(formatted);
                                        editor.setSelection(formatted.length());
                                        formatting = false;
                                    }
                                    updateCustomCanValidation(editor, error, add);
                                }

                                @Override
                                public void afterTextChanged(Editable s) {}
                            };
                    editor.addTextChangedListener(watcher);
                    updateCustomCanValidation(editor, error, add);
                    add.setOnClickListener(
                            v -> {
                                if (!SteeringCanCommandPolicy.isValid(
                                        editor.getText().toString())) {
                                    return;
                                }
                                onPicked.accept(
                                        SteeringCanCommandPolicy.actionId(
                                                editor.getText().toString()));
                                dialog.dismiss();
                            });
                    editor.requestFocus();
                });
        dialog.show();
    }

    private void updateCustomCanValidation(EditText editor, TextView error, Button add) {
        String compact = SteeringCanCommandPolicy.compact(editor.getText().toString());
        boolean valid = compact.length() == SteeringCanCommandPolicy.HEX_LENGTH;
        editor.setBackgroundColor(valid ? Color.WHITE : 0xffffafaf);
        error.setText(
                valid
                        ? "Команда готова"
                        : "Нужно 20 hex-символов (10 байт). Сейчас: " + compact.length());
        error.setTextColor(valid ? 0xff8bc9a3 : 0xffff8a80);
        add.setEnabled(valid);
        add.setAlpha(valid ? 1f : 0.4f);
    }

    public static String label(Context context, SharedPreferences preferences, String id) {
        if (id == null || id.isEmpty() || "none".equals(id)) {
            return "Не менять";
        }
        for (SteeringActions.Action action : SteeringActions.ALL) {
            if (action.id.equals(id)) {
                return action.label;
            }
        }
        if (id.startsWith("split:")) {
            try {
                int index = Integer.parseInt(id.substring("split:".length()));
                List<SplitStore.Preset> presets = SplitStore.load(preferences);
                if (index >= 0 && index < presets.size()) {
                    SplitStore.Preset preset = presets.get(index);
                    return "Сплит: "
                            + (preset.ll.isEmpty() ? preset.l : preset.ll)
                            + " / "
                            + (preset.rl.isEmpty() ? preset.r : preset.rl);
                }
            } catch (Exception ignored) {
            }
            return "Сплит (не найден)";
        }
        ClusterAppAction cluster = ClusterAppAction.parse(id);
        if (cluster != null) {
            String card =
                    cluster.placementFor(VehiclePlatform.current())
                                    == ClusterAppAction.Placement.MEDIA
                            ? "левая медиакарточка"
                            : "центр приборной панели";
            return applicationLabel(context, cluster.packageName) + " — " + card;
        }
        if (id.startsWith("app:")) {
            return "Приложение: " + applicationLabel(context, id.substring("app:".length()));
        }
        if (id.startsWith("call:")) {
            return "Набрать номер: " + id.substring("call:".length());
        }
        if (id.startsWith("can:")) {
            String command = id.substring("can:".length());
            return command.length() == SteeringCanCommandPolicy.HEX_LENGTH
                    ? "Своя команда: " + SteeringCanCommandPolicy.format(command)
                    : "Своя команда (неверный формат)";
        }
        return "Неизвестное действие: " + id;
    }

    private static String applicationLabel(Context context, String packageName) {
        android.content.pm.PackageManager manager = context.getPackageManager();
        try {
            return manager.getApplicationLabel(manager.getApplicationInfo(packageName, 0))
                    .toString();
        } catch (android.content.pm.PackageManager.NameNotFoundException missing) {
            return packageName;
        }
    }
}
