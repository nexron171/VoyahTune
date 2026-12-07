package ru.big.town.restoremode.quickactions;

import android.content.Context;

import ru.big.town.common.QuickActionsProtocol;
import ru.big.town.restoremode.voice.commands.VoiceCommandCatalog;
import ru.big.town.restoremode.voice.commands.VoiceCommands;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Voice-command actions offered to the quick-actions menu, grouped by action prefix. */
public final class QuickActionCatalog {
    public static final class Entry {
        public final String action;
        public final String title;
        public final String group;

        Entry(String action, String title, String group) {
            this.action = action;
            this.title = title;
            this.group = group;
        }
    }

    /** Actions that make no sense (or are unsafe) inside a wheel-driven menu. */
    private static final Set<String> EXCLUDED =
            new LinkedHashSet<>(
                    Arrays.asList(
                            "reboot",
                            "voice_assistant",
                            "system_back",
                            "apply",
                            QuickActionsProtocol.ACTION));

    private static final String[][] GROUP_PREFIXES = {
        {"drive:", "Режимы движения"},
        {"energy:", "Энергорежим"},
        {"recycle:", "Рекуперация"},
        {"forced_ev", "Энергорежим"},
        {"suspension_maintenance", "Подвеска"},
        {"toggle_suspension_maintenance", "Подвеска"},
        {"seat:", "Сиденья"},
        {"wheel_heat", "Обогрев руля"},
        {"window:", "Окна"},
        {"headlights:", "Свет"},
        {"toggle_headlights", "Свет"},
        {"rear_fog", "Свет"},
        {"auto_light:", "Свет"},
        {"hotspot", "Настройки"},
        {"pedestrian", "Звук"},
        {"port_cap:", "Лючки"},
        {"fuel_charge:", "Заряд"},
        {"wash", "Мойка"},
        {"power_hold", "Power Hold"},
        {"scenario:", "Сценарии"},
        {"split:", "Сплиты"},
        {"app:", "Приложения"},
        {"call:", "Звонки"},
        {"can:", "Свои CAN-команды"},
    };

    private QuickActionCatalog() {}

    public static List<Entry> entries(Context context) {
        List<Entry> entries = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (VoiceCommandCatalog.Command command : VoiceCommands.load(context)) {
            if (command == null || command.action == null || command.action.isEmpty()) {
                continue;
            }
            if (EXCLUDED.contains(command.action) || !seen.add(command.action)) {
                continue;
            }
            entries.add(
                    new Entry(
                            command.action,
                            command.title == null ? command.action : command.title,
                            groupOf(command.action)));
        }
        return entries;
    }

    public static String groupOf(String action) {
        for (String[] prefix : GROUP_PREFIXES) {
            if (action.startsWith(prefix[0])) {
                return prefix[1];
            }
        }
        return "Прочее";
    }

    /** Group order for settings; only groups present in [entries] are returned. */
    public static List<String> groupsOf(List<Entry> entries) {
        Set<String> groups = new LinkedHashSet<>();
        for (String[] prefix : GROUP_PREFIXES) {
            for (Entry entry : entries) {
                if (entry.group.equals(prefix[1])) {
                    groups.add(entry.group);
                    break;
                }
            }
        }
        for (Entry entry : entries) {
            groups.add(entry.group);
        }
        return Collections.unmodifiableList(new ArrayList<>(groups));
    }

    public static boolean isExcluded(String action) {
        return action == null || EXCLUDED.contains(action);
    }
}
