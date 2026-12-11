package org.example.kotlintest.rex

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which tabs are kept parked (spec-002): the recency list and its cap. */
class TabLevelsTest {
    private fun tab(n: Int) = TabKey("session:1", "window:$n")

    @Test
    fun `the tabs shown are kept newest first, each once`() {
        val recent = RecentTabs()
        listOf(1, 2, 3, 2, 1).forEach { recent.shown(tab(it)) }
        assertEquals(listOf(tab(1), tab(2), tab(3)), recent.order)
        recent.forget(tab(2))
        assertEquals(listOf(tab(1), tab(3)), recent.order)
    }

    @Test
    fun `the list keeps only so many`() {
        val recent = RecentTabs(limit = 3)
        (1..5).forEach { recent.shown(tab(it)) }
        assertEquals(listOf(tab(5), tab(4), tab(3)), recent.order)
    }

    @Test
    fun `the tab on screen is active, the next most recent are parked, and the rest are off`() {
        val recent = (1..9).map(::tab) // newest first
        val levels = tabLevels(recent, active = tab(1), parkedTabs = 6)
        assertEquals(TabLevel.Active, levels[tab(1)])
        assertEquals((2..7).map(::tab), levels.filterValues { it == TabLevel.Parked }.keys.toList())
        assertEquals(listOf(tab(8), tab(9)), levels.filterValues { it == TabLevel.Off }.keys.toList())
    }

    @Test
    fun `a tab on screen that isn't first in the list doesn't take a parked place`() {
        val levels = tabLevels(listOf(tab(2), tab(3), tab(1)), active = tab(3), parkedTabs = 1)
        assertEquals(mapOf(tab(3) to TabLevel.Active, tab(2) to TabLevel.Parked, tab(1) to TabLevel.Off), levels)
    }
}
