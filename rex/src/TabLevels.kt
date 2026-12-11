package org.example.kotlintest.rex

/** A tab, wherever it is: a session's window. */
data class TabKey(val sessionId: String, val windowId: String)

/**
 * How ready a tab's terminals are kept to be shown again (spec-002). Phase 1 has the tab on
 * screen and the parked ones; warm tabs come later.
 */
enum class TabLevel {
    /** On screen: its terminals' streams are open and drawn. */
    Active,

    /** Left recently: its terminals keep their local copy, and their streams wait on the server to be resumed. */
    Parked,

    /** Nothing kept: showing it again opens its terminals afresh. */
    Off,
}

/**
 * The tabs shown, newest first, across sessions (and, for whoever keeps one for every host,
 * across hosts). What is shown now is first.
 */
class RecentTabs(private val limit: Int = 64) {
    private val tabs = ArrayList<TabKey>()

    /** Newest first. */
    val order: List<TabKey> get() = tabs.toList()

    /** [tab] is on screen now. */
    fun shown(tab: TabKey) {
        tabs.remove(tab)
        tabs.add(0, tab)
        while (tabs.size > limit) tabs.removeAt(tabs.lastIndex)
    }

    /** [tab] is gone. */
    fun forget(tab: TabKey) { tabs.remove(tab) }

    fun clear() = tabs.clear()
}

/**
 * The level each tab in [recent] (newest first) is at, with [active] on screen: the next
 * [parkedTabs] most recent are parked, and the rest are off. Whether a parked tab's streams
 * are still held by the server is for whoever parked them to know.
 */
fun tabLevels(recent: List<TabKey>, active: TabKey?, parkedTabs: Int = PARKED_TABS): Map<TabKey, TabLevel> {
    val levels = LinkedHashMap<TabKey, TabLevel>()
    if (active != null) levels[active] = TabLevel.Active
    var parked = 0
    for (tab in recent) {
        if (tab in levels) continue
        levels[tab] = if (parked++ < parkedTabs) TabLevel.Parked else TabLevel.Off
    }
    return levels
}

/** How many tabs left are kept parked, beyond the one on screen. */
const val PARKED_TABS = 6

/** How long a parked terminal is kept, at most: the server holds a stream that long (it says, in each WELCOME). */
const val PARKED_MILLIS = 60_000L
