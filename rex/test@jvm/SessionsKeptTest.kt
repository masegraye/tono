package org.example.kotlintest.rex

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
 * Tabs are kept across the sessions this client stays attached to (spec-002, adr-003): a
 * session left is disowned, not detached from, so its streams go on and its tabs stay warm
 * or parked, while other clients keep its terminals. Past the sessions kept, the least
 * recent is detached from. And the tab on screen is restored before any warm one is opened.
 */
class SessionsKeptTest {
    private fun withHost(server: StandInRexServer, keeping: TabKeeping = TabKeeping(neighbourWaitMillis = 0), check: suspend (StandInRexServer, RexHost) -> Unit) = runBlocking {
        server.use {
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

    /** Shows tab [tab] (from 0) of session [session] (from 1), and waits for its terminal to be live. */
    private suspend fun RexHost.show(server: StandInRexServer, session: Int, tab: Int, block: String): TerminalSession {
        showTab("session:$session", server.windowsOf(session)[tab])
        val terminal = withTimeout(5_000) { state.first { block in it.terminals } }.terminals.getValue(block)
        withTimeout(5_000) { terminal.status.first { it == TerminalSession.Status.Live } }
        return terminal
    }

    @Test
    fun `a session left keeps its tabs warm, and gives up its terminals to other clients`() =
        withHost(StandInRexServer(listOf("block:1", "block:2"), moreSessions = listOf(listOf("block:a", "block:b")))) { server, host ->
            val first = host.show(server, 1, 0, "block:1")
            server.write("block:1", "one")
            assertTrue(eventually { first.firstRow() == "one" })

            host.show(server, 2, 0, "block:a")
            assertTrue("disown session:1" in server.sessionCalls, "${server.sessionCalls}")
            assertFalse(server.sessionCalls.any { it.startsWith("detach") }, "${server.sessionCalls}")
            assertTrue(eventually { "block:1" in host.warmBlocks && "block:1" in server.open }, "kept warm: ${host.keptBlocks}, open ${server.open}")
            server.write("block:1", " two")

            val again = host.show(server, 1, 0, "block:1")
            assertTrue(again === first, "the same terminal")
            assertTrue(eventually(1_000) { again.firstRow() == "one two" }, "'${again.firstRow()}'")
            assertEquals(1, server.hellos.count { it == "block:1" }, "fetched once: ${server.openings}")
            assertTrue("disown session:2" in server.sessionCalls, "${server.sessionCalls}")
        }

    @Test
    fun `past the sessions kept, the least recent is detached from, and its tabs open afresh`() =
        withHost(StandInRexServer(listOf("block:1"), moreSessions = listOf(listOf("block:2"), listOf("block:3"), listOf("block:4")))) { server, host ->
            host.show(server, 1, 0, "block:1")
            host.show(server, 2, 0, "block:2")
            host.show(server, 3, 0, "block:3")
            assertTrue(eventually { host.warmBlocks == setOf("block:1", "block:2") }, "two sessions back are kept: ${host.keptBlocks}")
            host.show(server, 4, 0, "block:4")
            assertTrue(eventually { "detach session:1" in server.sessionCalls }, "${server.sessionCalls}")
            assertTrue(eventually { host.warmBlocks == setOf("block:2", "block:3") && "block:1" !in server.open }, "${host.keptBlocks}, open ${server.open}")
            assertEquals(setOf("session:2", "session:3", "session:4"), server.attached)

            host.show(server, 1, 0, "block:1")
            assertEquals(2, server.hellos.count { it == "block:1" }, "opened afresh: ${server.openings}")
            assertTrue(eventually { "detach session:2" in server.sessionCalls }, "${server.sessionCalls}")
        }

    @Test
    fun `the tab on screen is restored before any warm terminal is opened, and they follow one at a time`() =
        withHost(StandInRexServer((1..4).map { "block:$it" }).also { it.snapshots.value = false }) { server, host ->
            assertTrue(eventually { "block:1" in server.hellos })
            delay(500)
            assertEquals(listOf("block:1"), server.hellos, "nothing else while the tab on screen restores")
            server.snapshots.value = true
            assertTrue(eventually { "block:2" in server.open }, "then its neighbour: ${server.openings}")

            // Each warm terminal waits for the one before it.
            server.snapshots.value = false
            host.showTab(server.sessionId, server.windows[2])
            assertTrue(eventually { "block:3" in server.hellos })
            delay(500)
            assertEquals(listOf("block:1", "block:2", "block:3"), server.hellos, "block:4, tab 3's other neighbour, waits: ${server.openings}")
            server.snapshots.value = true
            assertTrue(eventually { "block:4" in server.open }, "${server.openings}")
        }
}
