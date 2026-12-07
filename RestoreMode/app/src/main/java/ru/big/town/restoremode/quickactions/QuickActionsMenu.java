package ru.big.town.restoremode.quickactions;

import java.util.ArrayList;
import java.util.List;

/** Navigation state of the quick-actions menu: groups first, then their items. */
public final class QuickActionsMenu {
    public static final class Entry {
        public final String label;
        public final boolean group;
        public final String action;
        public final String groupName;

        Entry(String label, boolean group, String action, String groupName) {
            this.label = label;
            this.group = group;
            this.action = action;
            this.groupName = groupName;
        }
    }

    private final QuickActionTree tree;
    private String group;
    private int index;

    public QuickActionsMenu(QuickActionTree tree) {
        this.tree = tree;
    }

    public boolean atRoot() {
        return group == null;
    }

    public List<Entry> entries() {
        List<Entry> entries = new ArrayList<>();
        if (group == null) {
            for (QuickActionTree.RootEntry root : tree.rootEntries()) {
                entries.add(new Entry(root.label, root.isGroup(), root.action, root.group));
            }
        } else {
            for (QuickActionTree.Item item : tree.items(group)) {
                entries.add(new Entry(item.label, false, item.action, group));
            }
        }
        return entries;
    }

    public int index() {
        return index;
    }

    public String title() {
        return group == null ? "Быстрые действия" : group;
    }

    public String positionText() {
        int size = entries().size();
        return size == 0 ? "Действия не настроены" : (index + 1) + " из " + size;
    }

    public boolean highlightedIsGroup() {
        List<Entry> entries = entries();
        return index >= 0 && index < entries.size() && entries.get(index).group;
    }

    public String highlightedAction() {
        List<Entry> entries = entries();
        if (index < 0 || index >= entries.size()) {
            return null;
        }
        return entries.get(index).action;
    }

    public void move(int delta) {
        int size = entries().size();
        if (size == 0) {
            index = 0;
            return;
        }
        index = ((index + delta) % size + size) % size;
    }

    public void highlight(int position) {
        int size = entries().size();
        if (size == 0) {
            index = 0;
            return;
        }
        index = Math.max(0, Math.min(size - 1, position));
    }

    /** Enters the highlighted group. Returns false when the highlighted entry is not a group. */
    public boolean descend() {
        List<Entry> entries = entries();
        if (index < 0 || index >= entries.size() || !entries.get(index).group) {
            return false;
        }
        group = entries.get(index).groupName;
        index = 0;
        return true;
    }

    /** Returns to the group list. Returns false when already at the root. */
    public boolean ascend() {
        if (group == null) {
            return false;
        }
        String previous = group;
        group = null;
        List<Entry> roots = entries();
        for (int position = 0; position < roots.size(); position++) {
            if (roots.get(position).group && previous.equals(roots.get(position).groupName)) {
                index = position;
                break;
            }
        }
        return true;
    }
}
