package com.fallahibagaskara.museswitcher

import kotlin.math.roundToInt

/** Only combine two explicitly comparable absolute balances. Percentages,
 * formatted labels and unknown caps are not absolute amounts. */
object QuotaTotals {
    data class Balance(val remaining: Double, val capacity: Double, val unit: String) {
        fun valid() = unit.isNotBlank() && remaining.isFinite() && capacity.isFinite() &&
            remaining >= 0 && capacity >= 0 && remaining <= capacity
    }

    fun remainingPercent(plan: Balance?, additional: Balance?): Int? {
        if (plan == null || additional == null || !plan.valid() || !additional.valid() ||
            plan.unit != additional.unit) return null
        val capacity = plan.capacity + additional.capacity
        val remaining = plan.remaining + additional.remaining
        if (capacity <= 0 || !capacity.isFinite() || !remaining.isFinite()) return null
        return (remaining / capacity * 100).roundToInt()
    }
}
