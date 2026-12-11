package me.itemforge.util

import kotlin.test.Test
import kotlin.test.assertEquals

class NumberRoundingTest {

    @Test
    fun `float noise from a batch scale is removed`() {
        // The values measured in game, 2026-12-10: 80 % of the iron armor's health.
        assertEquals(13.6, NumberRounding.forStorage(17.0 * (80.0 / 100.0)))
        assertEquals(5.6, NumberRounding.forStorage(7.0 * (80.0 / 100.0)))
        assertEquals(6.656, NumberRounding.forStorage(8.32 * (80.0 / 100.0)))
    }

    @Test
    fun `real precision and whole numbers are kept`() {
        assertEquals(0.000001, NumberRounding.forStorage(0.000001))
        assertEquals(250.0, NumberRounding.forStorage(250.0))
        assertEquals(-2.5, NumberRounding.forStorage(-2.5))
    }

    @Test
    fun `non-finite values pass through`() {
        assertEquals(Double.NaN, NumberRounding.forStorage(Double.NaN))
        assertEquals(Double.POSITIVE_INFINITY, NumberRounding.forStorage(Double.POSITIVE_INFINITY))
    }
}
