package org.example.kotlintest.rex

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which tabs are kept at which level (spec-002): the recency list, neighbours and caps. */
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
    fun `the tab on screen is active, the next ten warm, the next six parked, and the rest off`() {
        val recent = (1..20).map(::tab) // newest first
        val levels = tabLevels(recent, active = tab(1))
        assertEquals(TabLevel.Active, levels[tab(1)])
        assertEquals((2..11).map(::tab), levels.filterValues { it == TabLevel.Warm }.keys.toList())
        assertEquals((12..17).map(::tab), levels.filterValues { it == TabLevel.Parked }.keys.toList())
        assertEquals((18..20).map(::tab), levels.filterValues { it == TabLevel.Off }.keys.toList())
    }

    @Test
    fun `neighbours are warm whether shown before or not, and take no recent tab's place`() {
        val recent = listOf(tab(5), tab(9), tab(8), tab(7), tab(6), tab(4))
        val levels = tabLevels(recent, active = tab(5), neighbours = listOf(tab(4), tab(6)), keeping = TabKeeping(warmRecent = 3, parkedTabs = 1))
        assertEquals(setOf(tab(4), tab(6), tab(9), tab(8), tab(7)), levels.filterValues { it == TabLevel.Warm }.keys)
        assertEquals(emptySet(), levels.filterValues { it == TabLevel.Parked }.keys, "the three warm recent ones are 9, 8, 7; 6 and 4 are neighbours")
        val never = tabLevels(listOf(tab(1)), active = tab(1), neighbours = listOf(tab(2)))
        assertEquals(TabLevel.Warm, never[tab(2)], "a neighbour never shown")
    }

    @Test
    fun `a tab on screen that isn't first in the list doesn't take a place`() {
        val levels = tabLevels(listOf(tab(2), tab(3), tab(1)), active = tab(3), keeping = TabKeeping(warmRecent = 0, parkedTabs = 1))
        assertEquals(mapOf(tab(3) to TabLevel.Active, tab(2) to TabLevel.Parked, tab(1) to TabLevel.Off), levels)
    }

    @Test
    fun `a tab's neighbours are the ones either side of it`() {
        val windows = listOf("a", "b", "c")
        assertEquals(listOf("b"), neighboursOf(windows, "a"))
        assertEquals(listOf("a", "c"), neighboursOf(windows, "b"))
        assertEquals(listOf("b"), neighboursOf(windows, "c"))
        assertEquals(emptyList(), neighboursOf(listOf("a"), "a"))
        assertEquals(emptyList(), neighboursOf(windows, "x"))
    }
}
