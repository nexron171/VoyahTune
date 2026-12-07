package ru.big.town.restoremode.quickactions;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class QuickActionsMenuTest {
    private QuickActionTree tree() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Режимы движения", "drive:ECO", "Эко");
        tree.add("Режимы движения", "drive:SPORT", "Спорт");
        tree.add("Свет", "toggle_headlights", "Фары");
        return tree;
    }

    @Test
    public void rootShowsGroupsAndMenuKeepsGroupOrder() {
        QuickActionsMenu menu = new QuickActionsMenu(tree());
        assertEquals(2, menu.entries().size());
        assertEquals("Режимы движения", menu.entries().get(0).label);
        assertEquals("Быстрые действия", menu.title());
        assertNull(menu.highlightedAction());
    }

    @Test
    public void descendThenAscendRestoresGroupHighlight() {
        QuickActionsMenu menu = new QuickActionsMenu(tree());
        menu.move(1);
        assertTrue(menu.descend());
        assertFalse(menu.atRoot());
        assertEquals("Свет", menu.title());
        assertEquals("toggle_headlights", menu.highlightedAction());

        assertTrue(menu.ascend());
        assertTrue(menu.atRoot());
        assertEquals(1, menu.index());
    }

    @Test
    public void moveWrapsInsideGroupAndAtRoot() {
        QuickActionsMenu menu = new QuickActionsMenu(tree());
        menu.move(-1);
        assertEquals(1, menu.index());
        menu.move(1);
        assertEquals(0, menu.index());
        menu.descend();
        menu.move(-1);
        assertEquals("Спорт", menu.entries().get(menu.index()).label);
    }

    @Test
    public void descendIsRejectedOnItemAndAscendOnRoot() {
        QuickActionsMenu menu = new QuickActionsMenu(tree());
        assertFalse(menu.ascend());
        menu.descend();
        assertFalse(menu.descend());
        assertEquals("1 из 2", menu.positionText());
    }

    @Test
    public void emptyTreeReportsNoActions() {
        QuickActionsMenu menu = new QuickActionsMenu(QuickActionTree.empty());
        assertTrue(menu.entries().isEmpty());
        assertEquals("Действия не настроены", menu.positionText());
        assertFalse(menu.descend());
        assertNull(menu.highlightedAction());
    }

    @Test
    public void pinnedItemRunsFromTheRootWithoutDescending() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Режимы движения", "drive:SPORT", "Спорт");
        tree.add("Свет", "toggle_headlights", "Фары");
        tree.setPinned("Свет", "toggle_headlights", true);
        // The group disappears because its only item is pinned; move the pinned entry to the top.
        tree.moveRoot("a:toggle_headlights", -1);

        QuickActionsMenu menu = new QuickActionsMenu(tree);

        assertEquals("Фары", menu.entries().get(0).label);
        assertEquals("toggle_headlights", menu.highlightedAction());
        assertFalse(menu.descend());
        assertEquals("1 из 2", menu.positionText());

        menu.move(1);
        assertEquals("Режимы движения", menu.entries().get(1).label);
        assertTrue(menu.descend());
        assertTrue(menu.ascend());
        assertEquals(1, menu.index());
    }

    @Test
    public void highlightIsClampedToVisibleRange() {
        QuickActionsMenu menu = new QuickActionsMenu(tree());
        menu.highlight(99);
        assertEquals(1, menu.index());
        menu.highlight(-5);
        assertEquals(0, menu.index());
    }
}
