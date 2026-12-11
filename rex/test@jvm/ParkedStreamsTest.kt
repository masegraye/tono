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
    private class StandInServer(
        private val blocks: List<String> = listOf("block:1", "block:2", "block:3"),
        /** How long a parked stream is held, as the WELCOME says. */
        private val resumeWindowMillis: Int = 60_000,
    ) : AutoCloseable {
        val sessionId = "session:1"
        val windows = blocks.indices.map { "window:${it + 1}" }

        /** Every opening of a data connection, in order: the block, "hello" or "resume <count>", and the reason it was refused for, or null. */
        val openings = CopyOnWriteArrayList<Triple<String, String, Int?>>()
        val hellos: List<String> get() = openings.filter { it.second == "hello" && it.third == null }.map { it.first }
        val resumes: List<String> get() = openings.filter { it.second.startsWith("resume") && it.third == null }.map { it.first }
        val refusals: List<Triple<String, String, Int?>> get() = openings.filter { it.third != null }

        /** Refuse every RESUME with this reason, while it is set. */
        @Volatile var refuseResumes: Int? = null

        /** Blocks with a connection open now. */
        val open: Set<String> get() = streams.filterValues { it.socket != null }.keys
        /** Blocks whose stream waits for a resume. */
        val waiting: Set<String> get() = streams.filterValues { it.socket == null }.keys
        /** How many streams each block has had. */
        val started = ConcurrentHashMap<String, AtomicInteger>()

        private inner class Stream(val block: String, snapshot: ByteArray) {
            val lock = Mutex()
            /** Every byte of the stream, from its snapshot on. */
            val sent = ByteArrayOutputStream()
            var token = ByteArray(16)
            /** How many of [sent]'s bytes have been sent on its connections: all a RESUME may count, and no fewer. */
            var delivered = 0
            var socket: WebSocketSession? = null
            var parkedAt = 0L

            init {
                sent.write(snapshot)
            }

            suspend fun attach(socket: WebSocketSession, from: Int) {
                token = Random.nextBytes(16)
                this.socket = socket
                socket.send(Frame.Binary(true, welcome(token)))
                val bytes = sent.toByteArray()
                // In pieces, as a real stream comes: where one ends means nothing.
                var at = from
                while (at < bytes.size) {
                    val end = minOf(bytes.size, at + 1000)
                    socket.send(Frame.Binary(true, bytes.copyOfRange(at, end)))
                    at = end
                }
                socket.flush() // sent is sent: a frame left in the queue is dropped when the handler ends
                delivered = bytes.size
            }
        }

        private val streams = ConcurrentHashMap<String, Stream>()
        /** What each block's program has written, for the snapshot a new stream starts with. */
        private val histories = ConcurrentHashMap<String, StringBuilder>()
        private val tickets = ConcurrentHashMap<String, String>()
        private val ticketNumbers = AtomicInteger()
        private val layout = Mutex()
        private var active = windows.first()
        private var revision = 1L
        private val closedBlocks = ConcurrentHashMap.newKeySet<String>()
        @Volatile private var control: DefaultWebSocketServerSession? = null

        private val engine = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                webSocket("/api/control", protocol = "rex.control.v1") { control() }
                // Raw, to see the client's close the moment it comes, and send nothing after it, as the server doesn't.
                webSocketRaw("/api/data", protocol = RexTerminalStream.SUBPROTOCOL) { data() }
            }
        }.start()

        val address: String = runBlocking { "http://127.0.0.1:${engine.engine.resolvedConnectors().first().port}" }

        /** The block's program writes [text]: into its stream, if it has one, and its history. */
        suspend fun write(block: String, text: String) {
            histories.getOrPut(block) { StringBuilder() }.append(text)
            val stream = streams[block] ?: return
            stream.lock.withLock {
                val bytes = text.encodeToByteArray()
                stream.sent.write(bytes)
                stream.socket?.let { socket -> runCatching { socket.send(Frame.Binary(true, bytes)); socket.flush() }.onSuccess { stream.delivered += bytes.size } }
            }
        }

        /** Drops a block's connection without a word, as a network does. The stream waits for a resume. */
        suspend fun drop(block: String) {
            val stream = streams[block] ?: return
            stream.lock.withLock {
                val socket = stream.socket ?: return
                stream.socket = null
                stream.parkedAt = System.currentTimeMillis()
                socket.close(CloseReason(CloseReason.Codes.GOING_AWAY, "keepalive timeout"))
            }
        }

        /** Closes a block, and with it its tab and its stream. */
        suspend fun closeBlock(block: String) {
            closedBlocks += block
            streams.remove(block)?.let { stream ->
                stream.lock.withLock { stream.socket?.close(CloseReason(4000, "block closed")) }
            }
            val control = control ?: return
            layout.withLock { revision++ }
            control.send(Frame.Text(sessionEvent("block_closed") { put("block_id", block) }.toString()))
            control.send(Frame.Text(sessionEvent("session_view_changed") { put("revision", revision) }.toString()))
        }

        private fun sessionEvent(type: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
            put("type", "event")
            putJsonObject("payload") {
                put("type", "session_event")
                putJsonObject("payload") {
                    put("session_id", sessionId)
                    putJsonObject("event") {
                        put("type", type)
                        putJsonObject("payload", fields)
                    }
                }
            }
        }

        private fun welcome(token: ByteArray) = ByteArray(32).also { bytes ->
            bytes[0] = 0x81.toByte()
            token.copyInto(bytes, 1)
            for (index in 0 until 4) bytes[20 + index] = (resumeWindowMillis shr (8 * index)).toByte()
            bytes[24] = 7
        }

        private suspend fun snapshotOf(history: String): ByteArray = withContext(terminalDispatcher) {
            GhosttyTerminal.create(40, 5).use { terminal ->
                val bytes = history.encodeToByteArray()
                terminal.write(bytes, 0, bytes.size)
                terminal.snapshot()
            }
        }

        private fun view() = buildJsonObject {
            put("revision", revision)
            put("session_id", sessionId)
            put("label", "stand-in")
            put("active_window_id", active)
            putJsonArray("windows") {
                for ((index, block) in blocks.withIndex()) {
                    if (block in closedBlocks) continue
                    add(buildJsonObject {
                        put("window_id", windows[index])
                        put("label", "Tab ${index + 1}")
                        put("focused_block_id", block)
                        putJsonArray("layers") {
                            add(buildJsonObject {
                                put("layer_id", "layer:${index + 1}")
                                put("kind", "tiled")
                                putJsonObject("layout") {
                                    put("rect", buildJsonArray { listOf(0, 0, 1, 1).forEach { add(JsonPrimitive(it)) } })
                                    put("block_id", block)
                                }
                                putJsonArray("blocks") {
                                    add(buildJsonObject {
                                        put("block_id", block)
                                        put("label", "shell")
                                        put("creator_name", "com.superlogical.terminal")
                                        put("flavor", "com.superlogical.terminal.shell")
                                    })
                                }
                            })
                        }
                    })
                }
            }
        }

        private suspend fun DefaultWebSocketServerSession.control() {
            control = this
            incoming.receive() // the hello
            send(Frame.Text(buildJsonObject {
                put("type", "welcome")
                put("protocol", "rex.control.v1")
                put("api_revision", RexControl.API_REVISION)
                putJsonObject("client") {
                    put("id", "client:1")
                    put("reconnect_token", "token")
                }
            }.toString()))
            for (frame in incoming) {
                val request = Json.parseToJsonElement((frame as? Frame.Text ?: continue).readText()).jsonObject
                val payload = request["payload"] as? JsonObject
                var event: JsonObject? = null
                val result = layout.withLock {
                    when (request.string("method")) {
                        "session.bootstrap" -> buildJsonObject {
                            put("client_id", "client:1")
                            putJsonObject("attach_all") {
                                putJsonArray("sessions") { add(buildJsonObject { put("session_id", sessionId); put("label", "stand-in") }) }
                            }
                        }
                        "session.attach" -> buildJsonObject { put("view", view()) }
                        "session.view" -> view()
                        "session.focus_window" -> {
                            active = payload?.string("window_id") ?: active
                            revision++
                            event = sessionEvent("session_view_changed") { put("revision", revision) }
                            EMPTY
                        }
                        "data.connect" -> {
                            val ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also { bytes ->
                                var number = ticketNumbers.incrementAndGet()
                                for (index in 0 until 4) { bytes[index] = number.toByte(); number = number shr 8 }
                            })
                            tickets[ticket] = payload?.string("block_id").orEmpty()
                            buildJsonObject { put("ticket", ticket); put("expires_in_ms", 60_000) }
                        }
                        else -> EMPTY
                    }
                }
                send(Frame.Text(buildJsonObject {
                    put("type", "response")
                    put("id", request.string("id"))
                    put("payload", result)
                }.toString()))
                event?.let { send(Frame.Text(it.toString())) }
            }
        }

        private suspend fun WebSocketSession.reject(block: String, kind: String, reason: Int) {
            openings += Triple(block, kind, reason)
            send(Frame.Binary(true, byteArrayOf(0x82.toByte(), reason.toByte())))
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "data handshake rejected"))
        }

        private suspend fun WebSocketSession.data() {
            val opening = (incoming.receive() as Frame.Binary).readBytes()
            val stream: Stream
            when (opening[0].toInt()) {
                0x01 -> {
                    val block = tickets.remove(Base64.getUrlEncoder().withoutPadding().encodeToString(opening.copyOfRange(1, 17)))
                        ?: return reject("?", "hello", 1)
                    val before = streams[block]
                    // One connection to a stream at a time. A HELLO for a stream that waits ends it and starts another.
                    if (before != null && before.socket != null) return reject(block, "hello", 2)
                    stream = Stream(block, snapshotOf(histories[block]?.toString().orEmpty()))
                    streams[block] = stream
                    started.getOrPut(block) { AtomicInteger() }.incrementAndGet()
                    openings += Triple(block, "hello", null)
                    stream.lock.withLock { stream.attach(this, from = 0) }
                }
                0x02 -> {
                    val token = opening.copyOfRange(1, 17)
                    val count = littleEndian(opening, 17, 8)
                    val found = streams.values.firstOrNull { it.token.contentEquals(token) }
                    val kind = "resume $count"
                    // A RESUME replaces a connection the server hasn't yet seen go.
                    if (found == null) return reject("?", kind, 1)
                    refuseResumes?.let { return reject(found.block, kind, it) }
                    if (System.currentTimeMillis() - found.parkedAt > resumeWindowMillis) {
                        streams.remove(found.block)
                        return reject(found.block, kind, 1)
                    }
                    stream = found
                    stream.lock.withLock {
                        // As the server does: what it sent can't be sent again, so the count is all of it.
                        if (count != stream.delivered.toLong()) {
                            streams.remove(stream.block)
                            return reject(stream.block, "$kind of ${stream.delivered}", if (count < stream.delivered) 3 else 5)
                        }
                        openings += Triple(stream.block, kind, null)
                        stream.attach(this, from = count.toInt())
                    }
                }
                else -> return reject("?", "?", 5)
            }
            var reason: CloseReason? = null
            try {
                for (frame in incoming) {
                    if (frame !is Frame.Close) continue // the client's pings, and anything else it says
                    reason = frame.readReason()
                    break
                }
            } finally {
                stream.lock.withLock {
                    if (stream.socket === this) {
                        stream.socket = null
                        stream.parkedAt = System.currentTimeMillis()
                        // Closed with 1000: the stream is over. Anything else: it waits for a resume.
                        if (reason?.code == CloseReason.Codes.NORMAL.code) streams.remove(stream.block, stream)
                    }
                }
                runCatching { outgoing.send(Frame.Close(reason ?: CloseReason(CloseReason.Codes.NORMAL, ""))) }
            }
        }

        override fun close() { engine.stop(0, 0) }
    }

    private fun withHost(server: StandInServer = StandInServer(), check: suspend (StandInServer, RexHost) -> Unit) = runBlocking {
        server.use {
            val client = rexHttpClient()
            val scope = CoroutineScope(Dispatchers.Default + Job())
            try {
                val log = RexLog()
                val host = RexHost(SavedHost("stand-in", server.address), client, scope, TonoClient, log = log)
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

    private suspend fun RexHost.show(server: StandInServer, index: Int) {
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
    fun `a tab parked longer than the server holds it opens afresh`() = withHost(StandInServer(resumeWindowMillis = 400)) { server, host ->
        host.live("block:1")
        server.write("block:1", "old")
        assertTrue(eventually { host.firstRow("block:1") == "old" })
        host.show(server, 1)
        delay(600)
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
