package org.example.kotlintest.rex

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.server.websocket.webSocketRaw
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readReason
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.example.kotlintest.ghostty.GhosttyTerminal

/**
 * The terminal of a tab left is parked, not ended, and resumed when the tab is shown again:
 * the server sends only what was missed, with no snapshot (spec-002, phase 1). A stream the
 * server no longer holds, or won't resume, is opened afresh.
 *
 * Against a stand-in server with real sockets that keeps to the protocol's rules for
 * resuming, as a scratch Rex server was seen to: a stream closed with anything but 1000, or
 * dropped, waits for a RESUME that carries its latest token and the count of every byte sent
 * (fewer is refused with reason 3, more with 5), and goes on from there.
 */
class ParkedStreamsTest {
    private fun withHost(server: StandInRexServer = StandInRexServer(), check: suspend (StandInRexServer, RexHost) -> Unit) = runBlocking {
        server.use {
            val client = rexHttpClient()
            val scope = CoroutineScope(Dispatchers.Default + Job())
            try {
                val log = RexLog()
                val host = RexHost(SavedHost("stand-in", server.address), client, scope, TonoClient, log = log, keeping = ONLY_PARKING)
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

    private fun RexHost.terminal(block: String) = state.value.terminals[block]

    /** The first row of [block]'s terminal as last drawn, or "" while it isn't open. */
    private fun RexHost.firstRow(block: String): String = terminal(block)?.frame?.value?.rows?.firstOrNull()?.text()?.trimEnd().orEmpty()

    private suspend fun RexHost.show(server: StandInRexServer, index: Int) {
        showTab(server.sessionId, server.windows[index])
        withTimeout(5_000) { state.first { "block:${index + 1}" in it.terminals } }
    }

    private suspend fun RexHost.live(block: String) =
        withTimeout(5_000) { state.first { block in it.terminals }.terminals.getValue(block).status.first { it == TerminalSession.Status.Live } }

    @Test
    fun `a tab left and come back to is resumed with what was missed and no snapshot`() = withHost { server, host ->
        host.live("block:1")
        server.write("block:1", "one")
        assertTrue(eventually { host.firstRow("block:1") == "one" })
        val first = host.terminal("block:1")

        host.show(server, 1)
        assertTrue(eventually { server.waiting == setOf("block:1") && server.open == setOf("block:2") }, "the tab left is parked: open ${server.open}, waiting ${server.waiting}")
        assertEquals(setOf("block:1"), host.parkedBlocks)
        server.write("block:1", " two") // while nobody is looking

        host.show(server, 0)
        assertTrue(eventually { host.firstRow("block:1") == "one two" }, "what was written while it was parked shows: '${host.firstRow("block:1")}'")
        assertTrue(host.terminal("block:1") === first, "it is the same terminal")
        assertEquals(listOf("block:1", "block:2"), server.hellos, "block:1 was opened once")
        assertEquals(listOf("block:1"), server.resumes)
        assertEquals(emptyList(), server.refusals)
        assertTrue(eventually { server.open == setOf("block:1") && server.waiting == setOf("block:2") })
    }

    @Test
    fun `the count of bytes used stays exact across many parks`() = withHost { server, host ->
        host.live("block:1")
        val written = StringBuilder()
        for (round in 1..6) {
            // Some written while it is on screen, and some while it is parked.
            "a$round".also { written.append(it); server.write("block:1", it) }
            assertTrue(eventually { host.firstRow("block:1") == written.toString() }, "round $round, on screen: '${host.firstRow("block:1")}'")
            host.show(server, 1)
            // Written once the server holds the stream: output on its way as the connection closes may be lost, which is another test.
            assertTrue(eventually { "block:1" in server.waiting }, "round $round: parked")
            "b$round".also { written.append(it); server.write("block:1", it) }
            host.show(server, 0)
        }
        assertTrue(eventually { host.firstRow("block:1") == written.toString() }, "nothing lost or doubled: '${host.firstRow("block:1")}'")
        assertEquals(1, server.hellos.count { it == "block:1" }, "${server.openings}")
        assertEquals(6, server.resumes.count { it == "block:1" })
        assertEquals(emptyList(), server.refusals)
    }

    @Test
    fun `a terminal busy as it is parked comes back whole, resumed or restored afresh`() = withHost { server, host ->
        host.live("block:1")
        val written = StringBuilder()
        var writing = true
        val writer = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            var n = 0
            while (writing) {
                val text = "${n++ % 10}"
                written.append(text)
                server.write("block:1", text)
                delay(1)
            }
        }
        repeat(5) {
            host.show(server, 1)
            delay(20)
            host.show(server, 0)
            delay(20)
        }
        writing = false
        writer.join()
        host.live("block:1")
        // The last rows of what was written, as a 40-column terminal shows them.
        val expected = written.toString().chunked(40).last()
        assertTrue(eventually { host.terminal("block:1")?.frame?.value?.rows?.map { it.text().trimEnd() }?.contains(expected) == true },
            "nothing lost or doubled: ${host.terminal("block:1")?.frame?.value?.rows?.map { it.text() }} ${server.openings}")
        assertEquals(emptyList(), server.refusals.filter { it.third != 3 }, "a resume may only be refused for output lost on its way")
    }

    @Test
    fun `a terminal left while it prints is parked once it stops, and resumes`() = withHost { server, host ->
        host.live("block:1")
        var writing = true
        val written = StringBuilder()
        val writer = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch {
            var n = 0
            while (writing) {
                val text = "${n++ % 10}"
                written.append(text)
                server.write("block:1", text)
                delay(20)
            }
        }
        delay(200)
        host.show(server, 1)
        delay(1_000)
        assertTrue("block:1" in server.open, "still connected while it prints: open ${server.open}, waiting ${server.waiting}")
        assertEquals(setOf("block:1"), host.parkedBlocks, "though its tab is parked")
        writing = false
        writer.join()
        assertTrue(eventually { server.waiting == setOf("block:1") }, "parked once quiet: open ${server.open}, waiting ${server.waiting}")
        host.show(server, 0)
        val expected = written.toString().chunked(40).last()
        assertTrue(eventually { host.terminal("block:1")?.frame?.value?.rows?.map { it.text().trimEnd() }?.contains(expected) == true }, "nothing lost")
        assertEquals(listOf("block:1"), server.resumes, "resumed: ${server.openings}")
        assertEquals(emptyList(), server.refusals)
        assertEquals(1, server.hellos.count { it == "block:1" })
    }

    @Test
    fun `a dropped connection is resumed by itself`() = withHost { server, host ->
        host.live("block:1")
        server.write("block:1", "before")
        assertTrue(eventually { host.firstRow("block:1") == "before" })
        server.drop("block:1")
        assertTrue(eventually { server.resumes == listOf("block:1") }, "resumed: ${server.openings}")
        server.write("block:1", " after")
        assertTrue(eventually { host.firstRow("block:1") == "before after" }, "'${host.firstRow("block:1")}'")
        assertEquals(listOf("block:1"), server.hellos)
    }

    @Test
    fun `a resume refused falls back to a fresh snapshot`() = withHost { server, host ->
        host.live("block:1")
        server.write("block:1", "kept")
        assertTrue(eventually { host.firstRow("block:1") == "kept" })
        host.show(server, 1)
        assertTrue(eventually { server.waiting == setOf("block:1") })
        server.refuseResumes = 3
        server.write("block:1", " all")
        host.show(server, 0)
        assertTrue(eventually { server.hellos.count { it == "block:1" } == 2 }, "opened afresh: ${server.openings}")
        assertTrue(eventually { host.firstRow("block:1") == "kept all" }, "from the new snapshot: '${host.firstRow("block:1")}'")
        assertEquals(TerminalSession.Status.Live, host.terminal("block:1")?.status?.value)
    }

    @Test
    fun `a tab parked longer than the server holds it opens afresh`() = withHost(StandInRexServer(resumeWindowMillis = 400)) { server, host ->
        host.live("block:1")
        server.write("block:1", "old")
        assertTrue(eventually { host.firstRow("block:1") == "old" })
        host.show(server, 1)
        delay(1_200) // parked after 300 ms of quiet, then held past the server's 400
        server.write("block:1", " new")
        host.show(server, 0)
        assertTrue(eventually { host.firstRow("block:1") == "old new" }, "'${host.firstRow("block:1")}'")
        assertEquals(2, server.hellos.count { it == "block:1" }, "no resume was tried: ${server.openings}")
        assertEquals(emptyList(), server.resumes)
    }

    @Test
    fun `quick switches leave one stream of each terminal, open or parked`() = withHost { server, host ->
        host.live("block:1")
        repeat(300) {
            host.showTab(server.sessionId, server.windows[(it + 1) % 3])
            delay(2)
        }
        assertTrue(eventually { host.moving.value == 0 }, "the switches were all carried out")
        val shown = host.state.value.window?.panes?.single()?.blockId
        assertTrue(eventually(3_000) { server.open == setOf(shown) }, "only the tab on screen has a connection: ${server.open}")
        assertEquals(setOf(shown), host.state.value.terminals.keys)
        assertTrue(eventually { (server.waiting + server.open).size == host.parkedBlocks.size + 1 && server.waiting == host.parkedBlocks })
        assertEquals(emptyList(), server.refusals.filter { it.third != 1 }, "nothing was refused but late resumes")
        // Each comes back as it was left.
        for (index in 0..2) {
            server.write("block:${index + 1}", "x$index")
            host.show(server, index)
            host.live("block:${index + 1}")
            assertTrue(eventually { host.firstRow("block:${index + 1}") == "x$index" }, "block:${index + 1}: '${host.firstRow("block:${index + 1}")}'")
        }
    }

    @Test
    fun `a closed tab leaves the parked ones`() = withHost { server, host ->
        host.live("block:1")
        host.show(server, 1)
        host.live("block:2")
        host.show(server, 2)
        assertTrue(eventually { host.parkedBlocks == setOf("block:1", "block:2") }, "${host.parkedBlocks}")
        server.closeBlock("block:1")
        assertTrue(eventually { host.parkedBlocks == setOf("block:2") }, "${host.parkedBlocks}")
    }
}

/** Tabs left are parked, never kept warm: for the tests of parking, and of what is opened and closed. */
internal val ONLY_PARKING = TabKeeping(warmRecent = 0, warmNeighbours = false, parkQuietMillis = 300)
