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
 * A stand-in Rex server with real sockets: one session (or more) with a tab for each of its blocks, each
 * tab a single terminal, whose streams keep the protocol's rules for resuming as a scratch Rex
 * server was seen to: a stream closed with anything but 1000, or dropped, waits for a RESUME
 * that carries its latest token and the count of every byte sent (fewer is refused with
 * reason 3, more with 5), and goes on from there. A HELLO for a stream that waits ends it.
 */
internal class StandInRexServer(
    private val blocks: List<String> = listOf("block:1", "block:2", "block:3"),
    /** More sessions, `session:2` on, each with a tab for each of its blocks: `window:<session>.<n>`. */
    private val moreSessions: List<List<String>> = emptyList(),
    /** How long a parked stream is held, as the WELCOME says. */
    private val resumeWindowMillis: Int = 60_000,
) : AutoCloseable {
    val sessionId = "session:1"
    val windows = blocks.indices.map { "window:${it + 1}" }

    /** Every session's id, and its tabs and their blocks in order. */
    private val sessionBlocks: Map<String, List<String>> = buildMap {
        put(sessionId, blocks)
        moreSessions.forEachIndexed { index, more -> put("session:${index + 2}", more) }
    }
    private fun windowsOf(session: String) = sessionBlocks.getValue(session).indices.map { if (session == sessionId) "window:${it + 1}" else "window:${session.substringAfter(':')}.${it + 1}" }
    /** The tabs of session [number] (1 is [sessionId]). */
    fun windowsOf(number: Int) = windowsOf("session:$number")
    private fun sessionOf(block: String) = sessionBlocks.entries.first { block in it.value }.key

    /** What the client asked of sessions, in order: `attach session:2`, `disown session:1`, `detach session:1`. */
    val sessionCalls = CopyOnWriteArrayList<String>()
    /** The sessions the client is attached to. */
    val attached: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Every opening of a data connection, in order: the block, "hello" or "resume <count>", and the reason it was refused for, or null. */
    val openings = CopyOnWriteArrayList<Triple<String, String, Int?>>()
    val hellos: List<String> get() = openings.filter { it.second == "hello" && it.third == null }.map { it.first }
    val resumes: List<String> get() = openings.filter { it.second.startsWith("resume") && it.third == null }.map { it.first }
    val refusals: List<Triple<String, String, Int?>> get() = openings.filter { it.third != null }

    /** While false, a new stream is welcomed and its snapshot held back, so that its terminal stays restoring. */
    val snapshots = kotlinx.coroutines.flow.MutableStateFlow(true)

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

        suspend fun attach(socket: WebSocketSession, from: Int, welcomed: Boolean = false) {
            this.socket = socket
            if (!welcomed) {
                token = Random.nextBytes(16)
                socket.send(Frame.Binary(true, welcome(token)))
            }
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
    private val historyLock = Mutex()
    private val tickets = ConcurrentHashMap<String, String>()
    private val ticketNumbers = AtomicInteger()
    private val layout = Mutex()
    private val actives = HashMap<String, String>().apply { for (session in sessionBlocks.keys) put(session, windowsOf(session).first()) }
    private var revision = 1L
    private val closedBlocks = ConcurrentHashMap.newKeySet<String>()
    private val detached = java.util.concurrent.ConcurrentLinkedQueue<String>()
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
        // With the history, so that a stream starting meanwhile has the text in its snapshot or after it, never neither.
        val stream = historyLock.withLock {
            histories.getOrPut(block) { StringBuilder() }.append(text)
            streams[block]
        } ?: return
        stream.lock.withLock {
            val bytes = text.encodeToByteArray()
            stream.sent.write(bytes)
            stream.socket?.let { socket -> runCatching { socket.send(Frame.Binary(true, bytes)); socket.flush() }.onSuccess { stream.delivered += bytes.size } }
        }
    }

    /** How many bytes of [block]'s current stream have been sent. */
    fun delivered(block: String): Int = streams[block]?.delivered ?: 0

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
        control.send(Frame.Text(sessionEvent("block_closed", sessionOf(block)) { put("block_id", block) }.toString()))
        control.send(Frame.Text(sessionEvent("session_view_changed", sessionOf(block)) { put("revision", revision) }.toString()))
    }

    private fun sessionEvent(type: String, session: String = sessionId, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("type", "event")
        putJsonObject("payload") {
            put("type", "session_event")
            putJsonObject("payload") {
                put("session_id", session)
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

    private fun view(session: String = sessionId) = buildJsonObject {
        val windows = windowsOf(session)
        put("revision", revision)
        put("session_id", session)
        put("label", if (session == sessionId) "stand-in" else "stand-in $session")
        put("active_window_id", actives.getValue(session))
        putJsonArray("windows") {
            for ((index, block) in sessionBlocks.getValue(session).withIndex()) {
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
                            putJsonArray("sessions") {
                                for (session in sessionBlocks.keys) add(buildJsonObject { put("session_id", session); put("label", if (session == sessionId) "stand-in" else "stand-in $session") })
                            }
                        }
                    }
                    "session.list" -> buildJsonObject {
                        putJsonArray("sessions") {
                            for (session in sessionBlocks.keys) add(buildJsonObject { put("session_id", session); put("label", if (session == sessionId) "stand-in" else "stand-in $session") })
                        }
                    }
                    "session.attach" -> {
                        val session = payload?.string("session_id") ?: sessionId
                        sessionCalls += "attach $session"
                        attached += session
                        buildJsonObject { put("view", view(session)) }
                    }
                    "session.view" -> view(payload?.string("session_id") ?: sessionId)
                    "session.disown_block" -> {
                        sessionCalls += "disown ${payload?.string("session_id")}"
                        EMPTY
                    }
                    "session.detach" -> {
                        val session = payload?.string("session_id") ?: sessionId
                        sessionCalls += "detach $session"
                        attached -= session
                        detached += session
                        EMPTY
                    }
                    "session.focus_window" -> {
                        val session = payload?.string("session_id") ?: sessionId
                        actives[session] = payload?.string("window_id") ?: actives.getValue(session)
                        revision++
                        event = sessionEvent("session_view_changed", session) { put("revision", revision) }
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
            // As the server does: detaching from a session ends its streams, waiting ones too.
            while (true) {
                val session = detached.poll() ?: break
                for (block in sessionBlocks.getValue(session)) {
                    val stream = streams.remove(block) ?: continue
                    stream.lock.withLock { stream.socket?.let { runCatching { it.close(CloseReason(CloseReason.Codes.GOING_AWAY, "data provider canceled")) } } }
                }
            }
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
                stream = historyLock.withLock {
                    Stream(block, snapshotOf(histories[block]?.toString().orEmpty())).also { streams[block] = it }
                }
                started.getOrPut(block) { AtomicInteger() }.incrementAndGet()
                openings += Triple(block, "hello", null)
                if (!snapshots.value) {
                stream.token = Random.nextBytes(16)
                send(Frame.Binary(true, welcome(stream.token)))
                flush()
                snapshots.first { it }
                stream.lock.withLock { stream.attach(this, from = 0, welcomed = true) }
            } else {
                stream.lock.withLock { stream.attach(this, from = 0) }
            }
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
