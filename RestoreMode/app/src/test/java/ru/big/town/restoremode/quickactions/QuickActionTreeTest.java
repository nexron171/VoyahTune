package ru.big.town.restoremode.quickactions;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE)
public class QuickActionTreeTest {
    @Test
    public void roundTripKeepsGroupAndItemOrder() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Режимы движения", "drive:ECO", "Эко");
        tree.add("Режимы движения", "drive:SPORT", "Спорт");
        tree.add("Свет", "toggle_headlights", "Фары");

        QuickActionTree restored = QuickActionTree.fromJson(tree.toJson());

        assertEquals(Arrays.asList("Режимы движения", "Свет"), restored.groupNames());
        assertEquals(3, restored.total());
        List<QuickActionTree.Item> items = restored.items("Режимы движения");
        assertEquals("drive:ECO", items.get(0).action);
        assertEquals("Спорт", items.get(1).label);
    }

    @Test
    public void malformedOrEmptyJsonYieldsEmptyTree() {
        assertTrue(QuickActionTree.fromJson(null).isEmpty());
        assertTrue(QuickActionTree.fromJson("not a json").isEmpty());
        assertTrue(QuickActionTree.fromJson("{\"groups\":[{\"name\":\"\"}]}").isEmpty());
    }

    @Test
    public void rejectsDuplicateActionEvenInAnotherGroup() {
        QuickActionTree tree = QuickActionTree.empty();
        assertTrue(tree.add("Режимы движения", "drive:ECO", "Эко"));
        assertFalse(tree.add("Режимы движения", "drive:ECO", "Эко"));
        assertFalse(tree.add("Прочее", "drive:ECO", "Эко"));
        assertEquals(1, tree.total());
    }

    @Test
    public void limitCapsTotalItems() {
        QuickActionTree tree = QuickActionTree.empty();
        for (int index = 0; index < QuickActionTree.MAX_ITEMS; index++) {
            assertTrue(tree.add("Прочее", "action:" + index, "Действие " + index));
        }
        assertFalse(tree.add("Прочее", "action:overflow", "Лишнее"));
        assertEquals(QuickActionTree.MAX_ITEMS, tree.total());
    }

    @Test
    public void moveChangesOrderAndRefusesEdges() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Свет", "a", "A");
        tree.add("Свет", "b", "B");
        tree.add("Свет", "c", "C");

        assertTrue(tree.move("Свет", "c", -1));
        assertEquals(
                Arrays.asList("a", "c", "b"),
                Arrays.asList(
                        tree.items("Свет").get(0).action,
                        tree.items("Свет").get(1).action,
                        tree.items("Свет").get(2).action));
        assertFalse(tree.move("Свет", "a", -1));
        assertFalse(tree.move("Свет", "b", 1));
    }

    @Test
    public void renameChangesOnlyTheRequestedLabel() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Свет", "a", "Очень длинное название");
        tree.add("Свет", "b", "B");

        assertTrue(tree.rename("Свет", "a", "Свет"));
        assertEquals("Свет", tree.items("Свет").get(0).label);
        assertFalse(tree.rename("Свет", "a", " "));
        assertFalse(tree.rename("Нет", "a", "X"));
    }

    @Test
    public void removingLastItemDropsGroup() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Свет", "a", "A");
        assertTrue(tree.remove("Свет", "a"));
        assertTrue(tree.groupNames().isEmpty());
    }

    private static List<String> rootKeys(QuickActionTree tree) {
        List<String> keys = new ArrayList<>();
        for (QuickActionTree.RootEntry root : tree.rootEntries()) {
            keys.add(root.key());
        }
        return keys;
    }

    @Test
    public void pinnedItemAppearsOnFirstLevelAndCanBeUnpinned() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Свет", "toggle_headlights", "Фары");
        tree.add("Режимы движения", "drive:SPORT", "Спорт");

        assertTrue(tree.setPinned("Режимы движения", "drive:SPORT", true));
        // The only item of the group is pinned, so the group itself disappears from the root.
        assertEquals(Arrays.asList("g:Свет", "a:drive:SPORT"), rootKeys(tree));

        assertTrue(tree.setPinned("Режимы движения", "drive:SPORT", false));
        assertEquals(Arrays.asList("g:Свет", "g:Режимы движения"), rootKeys(tree));
    }

    @Test
    public void rootOrderInterleavesPinnedItemsWithGroups() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Свет", "a", "Фары");
        tree.add("Сиденья", "b", "Сиденье");
        tree.add("Сиденья", "c", "Обогрев");
        tree.setPinned("Сиденья", "b", true);

        assertTrue(tree.moveRoot("a:b", -1));
        assertEquals(Arrays.asList("g:Свет", "a:b", "g:Сиденья"), rootKeys(tree));
        assertTrue(tree.moveRoot("a:b", -1));
        assertEquals(Arrays.asList("a:b", "g:Свет", "g:Сиденья"), rootKeys(tree));
        assertFalse(tree.moveRoot("a:b", -1));
        assertFalse(tree.moveRoot("g:Сиденья", 1));
    }

    @Test
    public void roundTripKeepsPinnedItemsAndRootOrder() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Свет", "a", "Фары");
        tree.add("Сиденья", "b", "Сиденье");
        tree.setPinned("Сиденья", "b", true);
        tree.moveRoot("a:b", -1);

        QuickActionTree restored = QuickActionTree.fromJson(tree.toJson());

        assertEquals(rootKeys(tree), rootKeys(restored));
        assertTrue(restored.items("Сиденья").get(0).pinned);
    }

    @Test
    public void removingPinnedItemOrGroupDropsItsRootEntry() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Сиденья", "b", "Сиденье");
        tree.setPinned("Сиденья", "b", true);
        assertTrue(tree.remove("Сиденья", "b"));
        assertTrue(tree.rootEntries().isEmpty());
    }

    @Test
    public void staleRootKeysAreDroppedAndMissingGroupsAppended() {
        QuickActionTree tree =
                QuickActionTree.fromJson(
                        "{\"groups\":[{\"name\":\"Свет\",\"items\":[{\"action\":\"a\",\"label\":\"Фары\"}]}],"
                                + "\"rootOrder\":[\"g:Удалённая\",\"g:Свет\"]}");

        assertEquals(Arrays.asList("g:Свет"), rootKeys(tree));
    }

    @Test
    public void fullyPinnedGroupLeavesTheFirstLevel() {
        QuickActionTree tree = QuickActionTree.empty();
        tree.add("Свет", "a", "Фары");
        tree.add("Свет", "b", "Габариты");

        assertTrue(tree.setPinned("Свет", "a", true));
        assertEquals(Arrays.asList("g:Свет", "a:a"), rootKeys(tree));

        assertTrue(tree.setPinned("Свет", "b", true));
        assertEquals(Arrays.asList("a:a", "a:b"), rootKeys(tree));
        assertFalse(tree.hasUnpinned("Свет"));

        assertTrue(tree.setPinned("Свет", "a", false));
        assertEquals(Arrays.asList("a:b", "g:Свет"), rootKeys(tree));
        assertTrue(tree.hasUnpinned("Свет"));
    }

    @Test
    public void fullyPinnedGroupStaysReachableThroughItsItems() {
        QuickActionTree tree = QuickActionTree.fromJson(
                "{\"groups\":[{\"name\":\"Свет\",\"items\":["
                        + "{\"action\":\"a\",\"label\":\"Фары\",\"pinned\":true}]}],"
                        + "\"rootOrder\":[\"g:Свет\",\"a:a\"]}");

        assertEquals(Arrays.asList("a:a"), rootKeys(tree));
        assertEquals(1, tree.items("Свет").size());
        assertEquals("Свет", tree.groupNames().get(0));
    }

    @Test
    public void presetsAreUsable() {
        QuickActionTree tree = QuickActionTree.presets();
        assertTrue(tree.total() >= 8);
        assertTrue(tree.contains("Режимы движения", "drive:SPORT"));
        assertTrue(tree.contains("Рекуперация", "recycle:HIGH"));
    }
}
