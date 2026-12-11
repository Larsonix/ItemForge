package me.itemforge.util

import kotlin.test.Test
import kotlin.test.assertEquals

class ValueFormatterTest {

    @Test
    fun `whole and fractional numbers format cleanly`() {
        assertEquals("25", ValueFormatter.formatNumber(25.0))
        assertEquals("1.5", ValueFormatter.formatNumber(1.50))
        assertEquals("12%", ValueFormatter.formatPercent(0.12))
    }

    @Test
    fun `non-finite values do not throw (finding #46)`() {
        // toBigDecimal() threw NumberFormatException here, breaking that item's editor open.
        assertEquals("NaN", ValueFormatter.formatNumber(Double.NaN))
        assertEquals("Infinity", ValueFormatter.formatNumber(Double.POSITIVE_INFINITY))
        assertEquals("NaN%", ValueFormatter.formatPercent(Double.NaN))
    }

    @Test
    fun `item ids lose their type prefix`() {
        assertEquals("Iron Chest", ValueFormatter.formatItemId("Armor_Iron_Chest"))
        assertEquals("Max Durability", ValueFormatter.formatFieldName("MaxDurability"))
    }
}
