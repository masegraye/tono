package org.example.kotlintest.rex

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tabs likely to be shown next are kept warm, their streams open and their output taken in
 * undrawn, so showing one is instant; tabs left further back are parked, then let go with
 * their last frame kept, which is shown faded while the tab is restored (spec-002, phases 2
 * and 3). Against [StandInRexServer], with real sockets.
 */
class WarmTabsTest {
    private val blocks = (1..6).map { "block:$it" }

    private fun withHost(keeping: TabKeeping = TabKeeping(neighbourWaitMillis = 300), check: suspend (StandInRexServer, RexHost) -> Unit) = runBlocking {
        StandInRexServer(blocks).use { server ->
            val client = rexHttpClient()
            val scope = CoroutineScope(Dispatchers.Default + Job())
            val log = RexLog()
            try {
                val host = RexHost(SavedHost("stand-in", server.address), client, scope, TonoClient, log = log, keeping = keeping)
                withTimeout(5_000) { host.state.first { it.terminals.isNotEmpty() } }
                try {
                    check(server, host)
                } catch (failure: Throwable) {
                    log.entries.value.forEach { println("LOG ${it.message}") }
                    throw failure
                }
                host.close()
            } finally {
                scope.cancel()
                client.close()
            }
        }
    }

    private suspend fun eventually(millis: Long = 5_000, condition: () -> Boolean): Boolean =
        withTimeoutOrNull(millis) { while (!condition()) delay(10) } != null

    private fun TerminalSession?.firstRow(): String = this?.frame?.value?.rows?.firstOrNull()?.text()?.trimEnd().orEmpty()

    private fun RexHost.terminal(block: String) = state.value.terminals[block]

    private suspend fun RexHost.show(server: StandInRexServer, index: Int): TerminalSession {
        showTab(server.sessionId, server.windows[index])
        return withTimeout(5_000) { state.first { "block:${index + 1}" in it.terminals } }.terminals.getValue("block:${index + 1}")
    }

    private suspend fun TerminalSession.live() = withTimeout(5_000) { status.first { it == TerminalSession.Status.Live } }

    @Test
    fun `a tab's neighbours are warmed once it has been on screen a moment, and show at once`() = withHost { server, host ->
        host.terminal("block:1")!!.live()
        assertEquals(setOf("block:1"), server.open, "at first only the tab on screen")
        assertTrue(eventually { host.warmBlocks == setOf("block:2") && "block:2" in server.open }, "its neighbour is warmed: ${host.keptBlocks}, ${server.open}")
        val warm = assertNotNull(host.keptTerminal("block:2"))
        warm.live()
        assertFalse(warm.drawn)
        assertEquals(setOf("block:1"), host.state.value.terminals.keys, "a warm terminal isn't on screen")

        server.write("block:2", "meanwhile")
        delay(300)
        assertEquals("", warm.firstRow(), "output taken in while warm isn't drawn")
        val shown = host.show(server, 1)
        assertTrue(shown === warm, "showing the tab shows the warm terminal")
        assertTrue(eventually(1_000) { shown.firstRow() == "meanwhile" }, "and draws what it took in: '${shown.firstRow()}'")
        assertEquals(listOf("block:1", "block:2"), server.hellos.distinct())
        assertEquals(1, server.hellos.count { it == "block:2" })
        assertEquals(emptyList(), server.resumes, "nothing had to be resumed")
    }

    @Test
    fun `flicking through tabs warms no tab passed's neighbours`() = withHost { server, host ->
        host.terminal("block:1")!!.live()
        host.show(server, 2)
        delay(50)
        host.show(server, 4)
        delay(150)
        assertFalse("block:4" in server.hellos || "block:6" in server.hellos, "no neighbours yet: ${server.hellos}")
        assertTrue(eventually { "block:4" in server.open && "block:6" in server.open }, "the last tab's neighbours are warmed: ${server.open}")
        assertFalse("block:2" in server.hellos, "tab 3's neighbour was never opened: ${server.hellos}")
        assertEquals(setOf("block:1", "block:3", "block:4", "block:6"), host.warmBlocks, "the recent tabs and the neighbours")
    }

    @Test
    fun `tabs further back are parked, then let go with their last frame kept`() =
        withHost(TabKeeping(warmRecent = 1, warmNeighbours = false, parkedTabs = 1)) { server, host ->
            server.write("block:1", "one")
            host.terminal("block:1")!!.live()
            assertTrue(eventually { host.terminal("block:1").firstRow() == "one" })
            for (index in 1..3) host.show(server, index).live()
            // Tab 4 on screen, 3 warm, 2 parked, 1 off.
            assertTrue(eventually { host.keptBlocks == mapOf("block:3" to TabLevel.Warm, "block:2" to TabLevel.Parked) }, "${host.keptBlocks}")
            // Tab 1 went off before it had been quiet long enough to park, so its stream was ended, not parked.
            assertTrue(eventually { server.open == setOf("block:4", "block:3") && server.waiting == setOf("block:2") }, "open ${server.open}, waiting ${server.waiting}")
            assertTrue("block:1" in host.keptFrames, "the tab let go keeps its last frame")

            // Shown again, it draws that frame until its new snapshot is restored.
            server.snapshots.value = false
            val again = host.show(server, 0)
            assertEquals(TerminalSession.Status.Connecting, again.status.value)
            assertEquals("one", again.firstRow(), "the last frame, while it restores")
            server.write("block:1", " two")
            server.snapshots.value = true
            again.live()
            assertTrue(eventually { again.firstRow() == "one two" }, "then the terminal itself: '${again.firstRow()}'")
        }

    @Test
    fun `a parked tab shown again is resumed, and a warm one comes back from parked`() =
        withHost(TabKeeping(warmRecent = 1, warmNeighbours = false, parkedTabs = 2)) { server, host ->
            host.terminal("block:1")!!.live()
            host.show(server, 1).live()
            host.show(server, 2).live()
            // Tab 3 on screen, 2 warm, 1 parked.
            assertTrue(eventually { host.keptBlocks == mapOf("block:2" to TabLevel.Warm, "block:1" to TabLevel.Parked) }, "${host.keptBlocks}")
            assertTrue(eventually { "block:1" in server.waiting })
            server.write("block:1", "while parked")
            val back = host.show(server, 0)
            assertTrue(eventually { back.firstRow() == "while parked" }, "'${back.firstRow()}'")
            assertEquals(listOf("block:1"), server.resumes)
            assertEquals(1, server.hellos.count { it == "block:1" })
            // Tab 1 on screen, 3 warm, 2 parked.
            assertTrue(eventually { host.keptBlocks == mapOf("block:3" to TabLevel.Warm, "block:2" to TabLevel.Parked) }, "${host.keptBlocks}")
        }

    @Test
    fun `a closed tab's terminal and frame are forgotten`() = withHost { server, host ->
        host.terminal("block:1")!!.live()
        assertTrue(eventually { "block:2" in host.warmBlocks })
        server.closeBlock("block:2")
        assertTrue(eventually { "block:2" !in host.keptBlocks && "block:2" !in server.open }, "${host.keptBlocks}")
        assertFalse("block:2" in host.keptFrames)
    }
}
