
/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.loc.hexis.core.tasks

import kotlinx.serialization.Serializable

@Serializable
data class PomodoroSettings(
    val focusMinutes: Float = 25f,
    val shortBreakMinutes: Float = 5f,
    val longBreakMinutes: Float = 15f,
    val longBreakInterval: Int = 4,
    val countIncompleteTowardsStreak: Boolean = true,
    val countIncompleteTowardsTotal: Boolean = true,
) {
    val isValid: Boolean
        get() =
            listOf(focusMinutes, shortBreakMinutes, longBreakMinutes).all {
                it.isFinite() && it in (1f / 60f)..1440f
            } && longBreakInterval in 0..100
}
