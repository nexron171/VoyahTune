package ru.big.town.restoremode.quickactions;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class QuickActionCatalogTest {
    @Test
    public void groupsFollowActionPrefix() {
        assertEquals("Режимы движения", QuickActionCatalog.groupOf("drive:SPORT"));
        assertEquals("Рекуперация", QuickActionCatalog.groupOf("recycle:MEDIUM"));
        assertEquals("Сиденья", QuickActionCatalog.groupOf("seat:driver:heat:on"));
        assertEquals("Сценарии", QuickActionCatalog.groupOf("scenario:morning"));
        assertEquals("Свои CAN-команды", QuickActionCatalog.groupOf("can:64088000"));
        assertEquals("Прочее", QuickActionCatalog.groupOf("unknown-action"));
    }

    @Test
    public void unsafeOrRecursiveActionsAreExcluded() {
        assertTrue(QuickActionCatalog.isExcluded("quick_actions"));
        assertTrue(QuickActionCatalog.isExcluded("reboot"));
        assertTrue(QuickActionCatalog.isExcluded(null));
        assertFalse(QuickActionCatalog.isExcluded("drive:ECO"));
    }
}
