package me.itemforge.util

import java.math.BigDecimal
import java.math.RoundingMode

/** Rounding for computed values that ItemForge stores in the admin's override files. */
object NumberRounding {

    /**
     * Rounds to 6 decimals. Binary floating point turned a batch's 80 % of 17 into
     * 13.600000000000001, which landed in items.json as written (seen in game, 2026-12-10).
     * No item value needs more than 6 decimals. NaN and infinity pass through unchanged.
     */
    fun forStorage(v: Double): Double =
        if (v.isNaN() || v.isInfinite()) v
        else BigDecimal(v).setScale(6, RoundingMode.HALF_UP).toDouble()
}
