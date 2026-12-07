package ru.big.town.restoremode.quickactions;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Ordered groups, their items and the explicit order of the first menu level. */
public final class QuickActionTree {
    public static final class Item {
        public final String action;
        public final String label;
        public final boolean pinned;

        Item(String action, String label, boolean pinned) {
            this.action = action;
            this.label = label;
            this.pinned = pinned;
        }
    }

    /** One entry of the first level: either a whole group or a pinned action. */
    public static final class RootEntry {
        public final String group;
        public final String action;
        public final String label;

        RootEntry(String group, String action, String label) {
            this.group = group;
            this.action = action;
            this.label = label;
        }

        public boolean isGroup() {
            return action == null;
        }

        public String key() {
            return isGroup() ? GROUP_KEY + group : ACTION_KEY + action;
        }
    }

    private static final String GROUP_KEY = "g:";
    private static final String ACTION_KEY = "a:";

    public static final int MAX_ITEMS = 40;

    private final Map<String, List<Item>> groups = new LinkedHashMap<>();
    private final List<String> rootOrder = new ArrayList<>();

    public static QuickActionTree empty() {
        return new QuickActionTree();
    }

    /** Starter set so the menu is useful right after installation. */
    public static QuickActionTree presets() {
        QuickActionTree tree = empty();
        tree.add("Режимы движения", "drive:ECO", "Эко");
        tree.add("Режимы движения", "drive:COMFORT", "Комфорт");
        tree.add("Режимы движения", "drive:SPORT", "Спорт");
        tree.add("Рекуперация", "recycle:LOW", "Низкая");
        tree.add("Рекуперация", "recycle:MEDIUM", "Стандартная");
        tree.add("Рекуперация", "recycle:HIGH", "Высокая");
        tree.add("Энергорежим", "energy:EV", "Электро");
        tree.add("Энергорежим", "energy:REV", "Гибрид");
        tree.add("Энергорежим", "energy:SREV", "Сохранение заряда");
        tree.add("Свет", "toggle_headlights", "Фары: вкл/выкл");
        return tree;
    }

    public static QuickActionTree fromJson(String json) {
        QuickActionTree tree = empty();
        if (json == null || json.trim().isEmpty()) {
            return tree;
        }
        try {
            JSONObject stored = new JSONObject(json);
            JSONArray storedGroups = stored.optJSONArray("groups");
            for (int groupIndex = 0; storedGroups != null && groupIndex < storedGroups.length(); groupIndex++) {
                JSONObject group = storedGroups.optJSONObject(groupIndex);
                String name = group == null ? null : group.optString("name", "");
                if (name.isEmpty()) {
                    continue;
                }
                JSONArray items = group.optJSONArray("items");
                for (int itemIndex = 0; items != null && itemIndex < items.length(); itemIndex++) {
                    JSONObject item = items.optJSONObject(itemIndex);
                    String action = item == null ? null : item.optString("action", "");
                    if (action.isEmpty()) {
                        continue;
                    }
                    tree.add(name, action, item.optString("label", action));
                    if (item.optBoolean("pinned", false)) {
                        tree.setPinned(name, action, true);
                    }
                }
            }
            JSONArray storedRoot = stored.optJSONArray("rootOrder");
            if (storedRoot != null) {
                tree.rootOrder.clear();
                for (int index = 0; index < storedRoot.length(); index++) {
                    String key = storedRoot.optString(index, "");
                    if (!key.isEmpty() && !tree.rootOrder.contains(key)) {
                        tree.rootOrder.add(key);
                    }
                }
            }
        } catch (JSONException malformed) {
            return empty();
        }
        tree.normalizeRootOrder();
        return tree;
    }

    public String toJson() {
        JSONArray storedGroups = new JSONArray();
        try {
            for (Map.Entry<String, List<Item>> group : groups.entrySet()) {
                JSONArray items = new JSONArray();
                for (Item item : group.getValue()) {
                    items.put(
                            new JSONObject()
                                    .put("action", item.action)
                                    .put("label", item.label)
                                    .put("pinned", item.pinned));
                }
                storedGroups.put(new JSONObject().put("name", group.getKey()).put("items", items));
            }
            JSONArray storedRoot = new JSONArray();
            for (String key : rootOrder) {
                storedRoot.put(key);
            }
            return new JSONObject()
                    .put("groups", storedGroups)
                    .put("rootOrder", storedRoot)
                    .toString();
        } catch (JSONException impossible) {
            return "";
        }
    }

    public List<String> groupNames() {
        return new ArrayList<>(groups.keySet());
    }

    public List<Item> items(String group) {
        List<Item> items = groups.get(group);
        return items == null ? new ArrayList<>() : new ArrayList<>(items);
    }

    /** Entries of the first level in the configured order; self-heals stale keys. */
    public List<RootEntry> rootEntries() {
        normalizeRootOrder();
        List<RootEntry> entries = new ArrayList<>();
        for (String key : rootOrder) {
            if (key.startsWith(GROUP_KEY)) {
                String name = key.substring(GROUP_KEY.length());
                entries.add(new RootEntry(name, null, name));
            } else if (key.startsWith(ACTION_KEY)) {
                String action = key.substring(ACTION_KEY.length());
                for (Map.Entry<String, List<Item>> group : groups.entrySet()) {
                    for (Item item : group.getValue()) {
                        if (item.action.equals(action)) {
                            entries.add(new RootEntry(group.getKey(), action, item.label));
                        }
                    }
                }
            }
        }
        return entries;
    }

    public boolean moveRoot(String key, int delta) {
        normalizeRootOrder();
        int index = rootOrder.indexOf(key);
        int target = index + delta;
        if (index < 0 || target < 0 || target >= rootOrder.size()) {
            return false;
        }
        rootOrder.add(target, rootOrder.remove(index));
        return true;
    }

    public boolean setPinned(String group, String action, boolean pinned) {
        List<Item> items = groups.get(group);
        if (items == null) {
            return false;
        }
        for (int index = 0; index < items.size(); index++) {
            Item item = items.get(index);
            if (!item.action.equals(action)) {
                continue;
            }
            if (item.pinned != pinned) {
                items.set(index, new Item(item.action, item.label, pinned));
                if (pinned) {
                    rootOrder.add(ACTION_KEY + action);
                } else {
                    rootOrder.remove(ACTION_KEY + action);
                }
            }
            return true;
        }
        return false;
    }

    /** A group with only pinned items would duplicate them on the first level. */
    public boolean hasUnpinned(String group) {
        List<Item> items = groups.get(group);
        if (items == null) {
            return false;
        }
        for (Item item : items) {
            if (!item.pinned) {
                return true;
            }
        }
        return false;
    }

    public boolean contains(String group, String action) {
        for (Item item : items(group)) {
            if (item.action.equals(action)) {
                return true;
            }
        }
        return false;
    }

    public boolean add(String group, String action, String label) {
        if (group == null
                || group.isEmpty()
                || action == null
                || action.isEmpty()
                || total() >= MAX_ITEMS
                || containsAnywhere(action)) {
            return false;
        }
        List<Item> items = groups.get(group);
        if (items == null) {
            items = new ArrayList<>();
            groups.put(group, items);
            rootOrder.add(GROUP_KEY + group);
        }
        items.add(new Item(action, label == null || label.isEmpty() ? action : label, false));
        return true;
    }

    public boolean remove(String group, String action) {
        List<Item> items = groups.get(group);
        if (items == null) {
            return false;
        }
        boolean removed = items.removeIf(item -> item.action.equals(action));
        if (removed) {
            rootOrder.remove(ACTION_KEY + action);
        }
        if (items.isEmpty()) {
            groups.remove(group);
            rootOrder.remove(GROUP_KEY + group);
        }
        return removed;
    }

    public boolean rename(String group, String action, String label) {
        List<Item> items = groups.get(group);
        if (items == null || label == null || label.trim().isEmpty()) {
            return false;
        }
        for (int index = 0; index < items.size(); index++) {
            if (items.get(index).action.equals(action)) {
                items.set(index, new Item(action, label.trim(), items.get(index).pinned));
                return true;
            }
        }
        return false;
    }

    public boolean move(String group, String action, int delta) {
        List<Item> items = groups.get(group);
        if (items == null) {
            return false;
        }
        for (int index = 0; index < items.size(); index++) {
            if (!items.get(index).action.equals(action)) {
                continue;
            }
            int target = index + delta;
            if (target < 0 || target >= items.size()) {
                return false;
            }
            items.add(target, items.remove(index));
            return true;
        }
        return false;
    }

    public int total() {
        int total = 0;
        for (List<Item> items : groups.values()) {
            total += items.size();
        }
        return total;
    }

    public boolean isEmpty() {
        return total() == 0;
    }

    private void normalizeRootOrder() {
        List<String> ordered = new ArrayList<>();
        for (String key : rootOrder) {
            if (resolves(key) && !ordered.contains(key)) {
                ordered.add(key);
            }
        }
        for (String name : groups.keySet()) {
            String key = GROUP_KEY + name;
            if (hasUnpinned(name) && !ordered.contains(key)) {
                ordered.add(key);
            }
        }
        for (List<Item> items : groups.values()) {
            for (Item item : items) {
                String key = ACTION_KEY + item.action;
                if (item.pinned && !ordered.contains(key)) {
                    ordered.add(key);
                }
            }
        }
        rootOrder.clear();
        rootOrder.addAll(ordered);
    }

    private boolean resolves(String key) {
        if (key.startsWith(GROUP_KEY)) {
            return hasUnpinned(key.substring(GROUP_KEY.length()));
        }
        if (key.startsWith(ACTION_KEY)) {
            return pinnedItem(key.substring(ACTION_KEY.length())) != null;
        }
        return false;
    }

    private Item pinnedItem(String action) {
        for (List<Item> items : groups.values()) {
            for (Item item : items) {
                if (item.pinned && item.action.equals(action)) {
                    return item;
                }
            }
        }
        return null;
    }

    private boolean containsAnywhere(String action) {
        for (String name : groups.keySet()) {
            if (contains(name, action)) {
                return true;
            }
        }
        return false;
    }
}
