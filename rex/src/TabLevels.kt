package org.example.kotlintest.rex

/** A tab, wherever it is: a session's window. */
data class TabKey(val sessionId: String, val windowId: String)

/** How ready a tab's terminals are kept to be shown again (spec-002). Across the sessions a client stays attached to. */
enum class TabLevel {
    /** On screen: its terminals' streams are open and drawn. */
    Active,

    /** Likely to be shown next: its terminals' streams stay open and their output is taken in, but nothing is drawn. Showing it is instant. */
    Warm,

    /** Left a little while ago: its terminals keep their local copy, and their streams wait on the server to be resumed. */
    Parked,

    /** Nothing kept but, for a tab that was shown, its last frame: showing it again opens its terminals afresh. */
    Off,
}

/** How many tabs are kept at each level, and for how long. Constants, not settings; tests choose their own. */
data class TabKeeping(
    /**
     * How many of the most recently shown tabs, beyond the one on screen, are kept warm. Ten,
     * not the three first tried: working across five or six tabs for a few minutes pushed the
     * one gone back to past three, and from there past the server's minute for a parked stream.
     */
    val warmRecent: Int = 10,
    /** Whether the tabs either side of the one on screen are kept warm, shown before or not. */
    val warmNeighbours: Boolean = true,
    /** How long a tab is on screen before its neighbours are warmed, so that flicking through tabs doesn't open each one passed. */
    val neighbourWaitMillis: Long = 500,
    /** How many tabs after the warm ones, most recent first, are kept parked. */
    val parkedTabs: Int = 6,
    /** How long a parked terminal is kept, at most: the server holds a stream that long (it says so in each WELCOME). */
    val parkedMillis: Long = 60_000,
    /** How long a terminal's output must have stopped before it is parked; until then it is kept as a warm one is. */
    val parkQuietMillis: Long = 1_500,
    /** How long a terminal that never stops printing is kept before it is parked all the same. */
    val parkHoldMillis: Long = 30_000,
    /**
     * How many sessions this client stays attached to: the one shown and those shown just before
     * it. Their tabs are kept as the shown session's are; a session detached from loses its
     * streams. A session left is disowned, so other clients keep its terminals (adr-003).
     */
    val attachedSessions: Int = 3,
    /**
     * How long after input is sent to a program no warm terminal is opened, so that its snapshot
     * doesn't share the link with the typing or scrolling. Restores under way go on.
     */
    val inputQuietMillis: Long = 3_000,
)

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
 * The level each tab is at, with [active] on screen: [neighbours] are warm, and of the tabs in
 * [recent] (newest first) the next [TabKeeping.warmRecent] are warm, the next
 * [TabKeeping.parkedTabs] parked, and the rest off. Tabs in neither list aren't in the result:
 * they are off. Whether a parked tab's streams are still held by the server is for whoever
 * parked them to know.
 */
fun tabLevels(
    recent: List<TabKey>,
    active: TabKey?,
    neighbours: Collection<TabKey> = emptyList(),
    keeping: TabKeeping = TabKeeping(),
): Map<TabKey, TabLevel> {
    val levels = LinkedHashMap<TabKey, TabLevel>()
    if (active != null) levels[active] = TabLevel.Active
    for (tab in neighbours) if (tab !in levels) levels[tab] = TabLevel.Warm
    var warm = 0
    var parked = 0
    for (tab in recent) {
        if (tab in levels) continue
        levels[tab] = when {
            warm < keeping.warmRecent -> TabLevel.Warm.also { warm++ }
            parked < keeping.parkedTabs -> TabLevel.Parked.also { parked++ }
            else -> TabLevel.Off
        }
    }
    return levels
}

/** The tabs either side of [windowId] in [windows] (a session's tab order): none, one or two. */
fun neighboursOf(windows: List<String>, windowId: String): List<String> {
    val at = windows.indexOf(windowId)
    if (at < 0) return emptyList()
    return listOfNotNull(windows.getOrNull(at - 1), windows.getOrNull(at + 1))
}
