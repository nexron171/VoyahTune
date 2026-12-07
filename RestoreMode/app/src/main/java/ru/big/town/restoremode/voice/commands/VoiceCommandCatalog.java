package ru.big.town.restoremode.voice.commands;

import ru.big.town.common.CustomVoiceCommandProtocol;
import ru.big.town.common.QuickActionsProtocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** One source for the phrase guide and deterministic, order-independent intent matching. */
public final class VoiceCommandCatalog {
    public static final class Command {
        public final String action, title;
        public final List<String> phrases;
        public final boolean confirm;
        private final List<Set<String>> repairedPhrases = new ArrayList<>();
        final List<VoiceFuzzyMatcher.Phrase> fuzzyPhrases = new ArrayList<>();

        /**
         * Normalized word sets, computed once; match() compares against these instead of
         * re-parsing.
         */
        final List<Set<String>> phraseWordSets = new ArrayList<>();

        Command(String action, String title, boolean confirm, String... phrases) {
            this(action, title, confirm, false, phrases);
        }

        Command(
                String action,
                String title,
                boolean confirm,
                boolean allowRepair,
                String... phrases) {
            this.action = action;
            this.title = title;
            this.confirm = confirm;
            this.phrases = Collections.unmodifiableList(Arrays.asList(phrases));
            if (CustomVoiceCommandProtocol.isAction(action)) return;
            for (String phrase : phrases) {
                Set<String> set = words(phrase);
                if (set != null) {
                    phraseWordSets.add(set);
                }
            }
            if (allowRepair && !confirm) {
                for (String phrase : phrases) {
                    String repaired = VoiceCommandRepair.normalize(phrase, false);
                    if (repaired != null) {
                        Set<String> set = words(repaired);
                        if (set != null) {
                            repairedPhrases.add(set);
                        }
                    }
                    if (!action.startsWith(VoiceFuelCommand.PREFIX)) {
                        VoiceFuzzyMatcher.Phrase fuzzy = VoiceFuzzyMatcher.prepare(phrase);
                        if (fuzzy != null) {
                            fuzzyPhrases.add(fuzzy);
                        }
                    }
                }
            }
        }
    }

    private static final Set<String> FILLER =
            new LinkedHashSet<>(
                    Arrays.asList(
                            "включи",
                            "включить",
                            "включите",
                            "установи",
                            "поставь",
                            "режим",
                            "режима",
                            "на",
                            "пожалуйста"));
    private static final Set<String> REJECT =
            new LinkedHashSet<>(
                    Arrays.asList(
                            "не", "ни", "нет", "нельзя", "отмена", "отмени", "или", "потом",
                            "затем", "если"));

    static String normalize(String text) {
        return text == null
                ? ""
                : text.toLowerCase(Locale.ROOT)
                        .replace('ё', 'е')
                        .replaceAll("[^\\p{L}\\p{N} ]", " ")
                        .trim()
                        .replaceAll("\\s+", " ");
    }

    private static Set<String> words(String text) {
        Set<String> out = new LinkedHashSet<>();
        String intent = null;
        for (String word : normalize(text).split(" ")) {
            if (REJECT.contains(word)) {
                return null;
            }
            if (word.equals("переключи") || word.equals("переключите")) {
                word = "переключить";
            }
            String verb =
                    word.equals("переключить")
                            ? "switch"
                            : Arrays.asList("включи", "включить", "включите", "установи", "поставь")
                                            .contains(word)
                                    ? "on"
                                    : Arrays.asList(
                                                            "выключи",
                                                            "выключить",
                                                            "выключите",
                                                            "отключи",
                                                            "отключить",
                                                            "отключите")
                                                    .contains(word)
                                            ? "off"
                                            : Arrays.asList(
                                                                    "заблокировать",
                                                                    "заблокируй",
                                                                    "заблокируйте")
                                                            .contains(word)
                                                    ? "lock"
                                                    : Arrays.asList(
                                                                            "разблокировать",
                                                                            "разблокируй",
                                                                            "разблокируйте")
                                                                    .contains(word)
                                                            ? "unlock"
                                                            : null;
            if (verb != null) {
                if (intent != null && !intent.equals(verb)) {
                    return null;
                }
                intent = verb;
            }
            if (!word.isEmpty() && !FILLER.contains(word)) {
                out.add(word);
            }
        }
        return out;
    }

    /**
     * Можно ли построить точную голосовую фразу из этого текста: нет отрицаний и разделителей
     * («не», «или», «если», «затем»…) и есть хотя бы одно значимое слово. Используется для проверки
     * имён сценариев, которые становятся частью голосовой команды.
     */
    public static boolean phraseUsable(String text) {
        Set<String> set = words(text);
        return set != null && !set.isEmpty();
    }

    public static Command match(List<Command> commands, String text) {
        String normalized = normalize(text);
        Command custom = null;
        for (Command command : commands) {
            if (!CustomVoiceCommandProtocol.isAction(command.action)) continue;
            for (String phrase : command.phrases) {
                if (!normalized.equals(normalize(phrase))) continue;
                if (custom != null && !custom.action.equals(command.action)) return null;
                custom = command;
            }
        }
        if (custom != null) return custom;
        Set<String> input = words(text);
        if (input == null || input.isEmpty()) {
            return null;
        }
        Command found = VoiceFuelCommand.match(text);
        Command seat = VoiceSeatCommands.match(commands, text);
        if (seat != null) {
            found = seat;
        }
        Command window = VoiceWindowCommands.match(commands, text);
        if (window != null) {
            if (found != null && !found.action.equals(window.action)) {
                return null;
            }
            found = window;
        }
        for (Command command : commands) {
            // Structured commands retain location, number and repeated tokens for strict parsing.
            if (command.action.startsWith(VoiceFuelCommand.PREFIX)
                    || VoiceSeatCommands.isAction(command.action)
                    || VoiceWindowCommands.isAction(command.action)) {
                continue;
            }
            for (Set<String> phraseWords : command.phraseWordSets) {
                if (!input.equals(phraseWords)) {
                    continue;
                }
                if (found != null && !found.action.equals(command.action)) {
                    return null;
                }
                found = command;
            }
        }
        if (found != null) {
            return found;
        }
        if (VoiceWindowCommands.mentionsWindow(text)) {
            return null;
        }
        // Only trusted vehicle phrases opt in. Apps, calls and user CAN remain exact-only.
        String repaired = VoiceCommandRepair.normalize(text, true);
        if (repaired == null) {
            return VoiceFuzzyMatcher.match(commands, text);
        }
        input = words(repaired);
        if (input == null || input.isEmpty()) {
            return null;
        }
        found = VoiceFuelCommand.match(repaired);
        for (Command command : commands) {
            if (!command.repairedPhrases.contains(input)) {
                continue;
            }
            if (found != null && !found.action.equals(command.action)) {
                return null;
            }
            found = command;
        }
        return found != null ? found : VoiceFuzzyMatcher.match(commands, text);
    }

    private static volatile List<Command> BUILT_INS;

    /** Deterministic catalog, built once per process; returns a mutable copy for the caller. */
    static List<Command> builtIns() {
        List<Command> local = BUILT_INS;
        if (local == null) {
            synchronized (VoiceCommandCatalog.class) {
                if (BUILT_INS == null) {
                    BUILT_INS = Collections.unmodifiableList(buildBuiltIns());
                }
                local = BUILT_INS;
            }
        }
        return new ArrayList<>(local);
    }

    private static List<Command> buildBuiltIns() {
        List<Command> all = new ArrayList<>();
        VoiceSeatCommands.addTo(all);
        VoiceWindowCommands.addTo(all);
        VoiceClimateCommands.addTo(all);
        binary(all, "wheel_heat", "Подогрев руля", "подогрев руля", "обогрев руля");
        mode(all, "drive:SPORT", "Режим движения: Спорт", "спорт", "спортивный");
        mode(all, "drive:ECO", "Режим движения: Эко", "эко", "экономичный");
        mode(all, "drive:COMFORT", "Режим движения: Комфорт", "комфорт", "комфортный");
        mode(
                all,
                "drive:OUTING",
                "Режим движения: Outing",
                "загород",
                "загородный",
                "внедорожье",
                "внедорожный");
        addVehicle(
                all,
                "drive:OUTING",
                "Режим Outing — поднять подвеску",
                "поднять подвеску",
                "подними подвеску",
                "поднимите подвеску");
        mode(all, "drive:SNOW", "Режим движения: Снег", "снег", "снежный");
        mode(
                all,
                "drive:INDIVIDUAL",
                "Режим движения: Индивидуальный",
                "индивидуальный",
                "свой",
                "собственный");
        mode(all, "energy:EV", "Энергорежим: Электро", "электро", "электрический");
        mode(all, "energy:REV", "Энергорежим: Гибрид", "гибрид", "гибридный");
        mode(
                all,
                "energy:SREV",
                "Энергорежим: Топливо / сохранение заряда",
                "топливо",
                "топливный",
                "сохранение заряда");
        for (int percent = 25; percent <= 80; percent += 5) {
            all.add(VoiceFuelCommand.command(percent));
        }
        mode(all, "recycle:LOW", "Рекуперация: Низкая", "низкая рекуперация", "слабая рекуперация");
        mode(
                all,
                "recycle:MEDIUM",
                "Рекуперация: Стандартная",
                "стандартная рекуперация",
                "средняя рекуперация");
        mode(
                all,
                "recycle:HIGH",
                "Рекуперация: Высокая",
                "высокая рекуперация",
                "сильная рекуперация");
        binary(
                all,
                "forced_ev",
                "Принудительный электрорежим",
                "форсированный электро",
                "форс и ви",
                "форсированный электрорежим",
                "принудительный электрорежим",
                "форсед и ви");
        addSuspensionMaintenance(all);
        binary(
                all,
                "pedestrian",
                "Звук предупреждения пешеходов",
                "звук пешеходов",
                "предупреждение пешеходов");
        binary(
                all,
                "rear_fog",
                "Задняя противотуманка",
                "заднюю противотуманку",
                "задний противотуманный фонарь",
                "задние противотуманки");
        binary(
                all,
                "hotspot",
                "Точка доступа Android",
                "точку доступа",
                "точку доступа андроид",
                "раздачу интернета");
        addVehicle(
                all,
                "rear_fog:toggle",
                "Задняя противотуманка: вкл/выкл",
                "переключи заднюю противотуманку");
        add(all, "hotspot:toggle", "Точка доступа Android: вкл/выкл", "переключи точку доступа");
        binary(all, "headlights", "Ближний свет", "фары", "ближний свет");
        addVehicle(
                all,
                "headlights:parking",
                "Фары: габариты",
                "габариты",
                "ходовые огни",
                "включи габариты",
                "включить габариты",
                "включи ходовые огни",
                "включить ходовые огни");
        addVehicle(
                all,
                "headlights:auto",
                "Штатный свет: Авто",
                "автоматический свет",
                "фары авто",
                "включи авто свет");
        binary(all, "auto_light", "Автосвет VoyahTune", "автосвет воя тюн", "автосвет приложения");
        addVehicle(
                all,
                "toggle_headlights",
                "Переключить фары: выкл / ближний",
                "переключи фары",
                "переключить фары");
        addVehicle(
                all,
                "toggle_headlights_auto",
                "Переключить фары: ближний / авто",
                "переключи фары авто",
                "переключить фары авто",
                "переключи авто свет",
                "переключить авто свет");
        portCap(
                all,
                "port_cap:fuel",
                "Открыть лючок бензобака (только в P)",
                "бензобак",
                "бак",
                "люк бензобака",
                "лючок бензобака",
                "люк бака",
                "лючок бака",
                "топливный люк",
                "топливный лючок");
        portCap(
                all,
                "port_cap:charge",
                "Открыть лючок зарядки (только в P)",
                "зарядку",
                "зарядка",
                "люк зарядки",
                "лючок зарядки",
                "зарядный люк",
                "зарядный лючок",
                "люк для зарядки",
                "лючок для зарядки",
                "люк зарядного порта",
                "лючок зарядного порта");
        addVehicle(
                all,
                "power_hold",
                "Power Hold — оставить автомобиль включённым",
                "пауэр холд",
                "оставь машину включенной",
                "режим ожидания");
        addVehicle(all, "wash", "Режим мойки", "мойка", "включи мойку", "режим мойки");
        addVehicle(
                all,
                "battery_heat",
                "Запросить прогрев батареи",
                "прогрей батарею",
                "прогрев батареи",
                "включи подогрев батареи");
        clusterNavigator(all);
        add(
                all,
                "apply",
                "Применить сохранённые настройки",
                "примени настройки",
                "применить настройки",
                "восстанови настройки автомобиля");
        add(
                all,
                "open_voyahtune",
                "Открыть VoyahTune",
                "открой воя тюн",
                "открой приложение воя тюн",
                "открой настройки автомобиля");
        add(all, "system_back", "Назад", "назад", "вернись назад", "вернуться назад");
        add(
                all,
                QuickActionsProtocol.ACTION,
                "Меню быстрых действий",
                "открой быстрые действия",
                "открыть быстрые действия",
                "меню быстрых действий",
                "быстрые действия");
        all.add(
                new Command(
                        "close_all",
                        "Закрыть сторонние приложения",
                        true,
                        "закрой все приложения",
                        "закрыть все приложения"));
        all.add(
                new Command(
                        "reboot",
                        "Перезагрузить головное устройство",
                        true,
                        "перезагрузи систему",
                        "перезагрузи головное устройство",
                        "перезагрузка системы"));
        return all;
    }

    private static void portCap(List<Command> all, String action, String title, String... names) {
        List<String> phrases = new ArrayList<>();
        for (String name : names) {
            Collections.addAll(
                    phrases, name, "открой " + name, "открыть " + name, "откройте " + name);
        }
        addVehicle(all, action, title, phrases.toArray(new String[0]));
    }

    /**
     * Навигация на приборной панели: Native перезапускает приложение из глобального свойства
     * «voyahtune_cluster_navi_component» на дисплее кластера, закрывает карточку либо освобождает
     * карточку и возвращает приложение на экран головного устройства.
     */
    private static void clusterNavigator(List<Command> all) {
        addVehicle(
                all,
                "cluster_navi:start",
                "Навигация на экране водителя: запустить",
                clusterNaviCardPhrases("запусти", "открой"));
        // A short closing phrase means "the navigator is gone everywhere": same stop and card off,
        // never a relaunch.
        List<String> stop =
                new ArrayList<>(Arrays.asList(clusterNaviCardPhrases("закрой", "заверши", "выключи")));
        Collections.addAll(stop, clusterNaviShortPhrases("закрой", "заверши", "выключи"));
        addVehicle(
                all,
                "cluster_navi:stop",
                "Навигация на экране водителя: закрыть",
                stop.toArray(new String[0]));
        // Short form without «на экране водителя»: the navigator goes back to its own screen.
        addVehicle(
                all,
                "cluster_navi:main_screen",
                "Навигатор на экране головного устройства",
                clusterNaviShortPhrases("запусти", "открой"));
    }

    private static String[] clusterNaviCardPhrases(String... verbs) {
        String[] objects = {"навигатор", "приложение"};
        String[] surfaces = {"экране", "панели"};
        List<String> phrases = new ArrayList<>();
        for (String verb : verbs) {
            for (String object : objects) {
                for (String surface : surfaces) {
                    phrases.add(verb + " " + object + " на " + surface + " водителя");
                }
            }
        }
        return phrases.toArray(new String[0]);
    }

    private static String[] clusterNaviShortPhrases(String... verbs) {
        String[] objects = {"навигатор", "навигацию"};
        List<String> phrases = new ArrayList<>();
        for (String verb : verbs) {
            for (String object : objects) {
                phrases.add(verb + " " + object);
            }
        }
        return phrases.toArray(new String[0]);
    }

    private static void mode(List<Command> all, String action, String title, String... names) {
        List<String> phrases = new ArrayList<>();
        for (String name : names) {
            Collections.addAll(
                    phrases,
                    name,
                    "включи " + name,
                    name + " режим",
                    "включи " + name + " режим",
                    "включи режим " + name,
                    "переключи на " + name,
                    "поставь " + name);
            if (action.startsWith("drive:") || action.startsWith("energy:")) {
                Collections.addAll(
                        phrases,
                        "режим " + name,
                        "включить режим " + name,
                        "включить " + name + " режим",
                        "переключи на режим " + name,
                        "переключи на " + name + " режим");
            }
        }
        addVehicle(all, action, title, phrases.toArray(new String[0]));
    }

    private static void addSuspensionMaintenance(List<Command> all) {
        List<String> on = new ArrayList<>(), off = new ArrayList<>();
        for (String name :
                new String[] {"сервисный режим подвески", "режим обслуживания подвески"}) {
            Collections.addAll(on, "включи " + name, "включить " + name, "включите " + name);
            Collections.addAll(
                    off,
                    "выключи " + name,
                    "выключить " + name,
                    "отключи " + name,
                    "отключить " + name);
        }
        Collections.addAll(
                on,
                "заблокировать подвеску",
                "заблокируй подвеску",
                "заблокируйте подвеску",
                "заблокировать подвеска");
        Collections.addAll(
                off,
                "разблокировать подвеску",
                "разблокируй подвеску",
                "разблокируйте подвеску",
                "разблокировать подвеска");
        addVehicle(
                all,
                "suspension_maintenance:on",
                "Сервисный режим подвески: включить",
                on.toArray(new String[0]));
        addVehicle(
                all,
                "suspension_maintenance:off",
                "Сервисный режим подвески: выключить",
                off.toArray(new String[0]));
    }

    private static void binary(List<Command> all, String action, String title, String... names) {
        List<String> on = new ArrayList<>(), off = new ArrayList<>();
        for (String name : names) {
            Collections.addAll(on, "включи " + name, "включить " + name);
            Collections.addAll(off, "выключи " + name, "отключи " + name, "выключить " + name);
        }
        addVehicle(all, action + ":on", title + ": включить", on.toArray(new String[0]));
        addVehicle(all, action + ":off", title + ": выключить", off.toArray(new String[0]));
    }

    static void add(List<Command> all, String action, String title, String... phrases) {
        all.add(new Command(action, title, false, phrases));
    }

    static void addVehicle(List<Command> all, String action, String title, String... phrases) {
        all.add(new Command(action, title, false, true, phrases));
    }
}
