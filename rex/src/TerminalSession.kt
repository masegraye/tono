package org.example.kotlintest.rex

import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.example.kotlintest.ghostty.GhosttyMouse
import org.example.kotlintest.ghostty.loadGhostty
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource
import org.example.kotlintest.ghostty.GhosttyRenderer
import org.example.kotlintest.ghostty.GhosttySelection
import org.example.kotlintest.ghostty.MouseAction
import org.example.kotlintest.ghostty.MouseButton
import org.example.kotlintest.ghostty.MouseInput
import org.example.kotlintest.ghostty.SearchHighlights
import org.example.kotlintest.ghostty.GhosttyTerminal
import org.example.kotlintest.ghostty.TerminalColors
import org.example.kotlintest.ghostty.TerminalFrame

/** A terminal's size in cells, and the pixel size of a cell where the server knows it. */
data class GridSize(val columns: Int, val rows: Int, val cellWidthPx: Int = 0, val cellHeightPx: Int = 0)

/**
 * One live terminal: it follows a block's data stream, keeps a local copy of the terminal
 * in step with it, and publishes what to draw.
 *
 * The server's terminal is the real one. This copy exists so the client can draw it and
 * scroll through its history without asking.
 */
class TerminalSession internal constructor(
    val sessionId: String,
    val blockId: String,
    scope: CoroutineScope,
    colors: TerminalColors?,
    private val log: (String) -> Unit = {},
    /**
     * Called with input for the terminal's program that the terminal itself worked out, such
     * as the report of a mouse click. [claims] is true when it is the kind of input that
     * makes this client the terminal's owner, as typing does.
     */
    private val onInput: (data: String, claims: Boolean) -> Unit = { _, _ -> },
    /**
     * Carries a parked or dropped stream on, on a new connection (see [RexTerminalStream.resume]).
     * Without it, such a stream is always started afresh.
     */
    private val resumeStream: (suspend (token: ByteArray, used: Long) -> RexTerminalStream)? = null,
    /**
     * What this terminal last looked like, from an earlier [TerminalSession] of the same block:
     * the [frame] until the snapshot has been restored, for whoever shows it to draw faded.
     */
    lastFrame: TerminalFrame? = null,
    /** Whether frames are drawn from the start: see [draw]. */
    drawn: Boolean = true,
    /** How long the output must have stopped before a terminal asked to [park] is parked: see [park]. */
    private val parkQuietMillis: Long = PARK_QUIET_MILLIS,
    /** How long a terminal asked to [park] may go on taking output before it is parked all the same. */
    private val parkHoldMillis: Long = PARK_HOLD_MILLIS,
    /** Called each time the terminal has been restored and is live. */
    private val onLive: () -> Unit = {},
    private val open: suspend () -> RexTerminalStream,
) {
    sealed interface Status {
        data object Connecting : Status
        data object Live : Status
        /**
         * The server keeps refusing the stream for a [reason] that passes, so it is still
         * being asked for, less and less often. Said only once the first few tries have failed.
         */
        data class Retrying(val reason: String) : Status
        /** The stream is over. [blockClosed] means the terminal itself is gone, so don't retry. */
        data class Ended(val reason: String, val blockClosed: Boolean = false) : Status
    }

    private val mutableFrame = MutableStateFlow(lastFrame)
    private val mutableStatus = MutableStateFlow<Status>(Status.Connecting)
    private val mutableGrid = MutableStateFlow<GridSize?>(null)
    private val mutableExitCode = MutableStateFlow<Int?>(null)

    /** What to draw, or null until the snapshot has arrived. */
    val frame: StateFlow<TerminalFrame?> get() = mutableFrame
    val status: StateFlow<Status> get() = mutableStatus
    /** The terminal's size as the server last set it. */
    val grid: StateFlow<GridSize?> get() = mutableGrid
    /** Set once the terminal's program has exited. */
    val exitCode: StateFlow<Int?> get() = mutableExitCode

    private val mutableLink = MutableStateFlow<TerminalLink?>(null)
    private val mutableOpened = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** The link under the pointer while it is held over one to follow it (see [pointAt]), to mark and to say where it leads. */
    val link: StateFlow<TerminalLink?> get() = mutableLink

    /**
     * The addresses of links as they are clicked with Control held, for whoever shows this
     * terminal to open. Each has been through [openableLink]. One clicked while nobody is
     * listening is not kept.
     */
    val opened: SharedFlow<String> get() = mutableOpened

    /** What the pointer did that is for whoever shows the terminal to act on. */
    enum class Gesture {
        /** The button came up after selecting. Whether anything is selected is for [selectedText] to say. */
        Selected,

        /** A middle click that asks for a paste: see [mouse]. */
        Paste,

        /** A press of the right button that asks for the pane's menu: see [mouse]. */
        Menu,
    }

    private val mutableGestures = MutableSharedFlow<Gesture>(extraBufferCapacity = 4)

    /** The [Gesture]s as they are made. Nothing is kept for a collector that arrives later. */
    val gestures: SharedFlow<Gesture> get() = mutableGestures

    private val mutableSearch = MutableStateFlow<TerminalSearch?>(null)

    /** The terminal's search while it is open: what is looked for and what was found. Null while it is closed. */
    val search: StateFlow<TerminalSearch?> get() = mutableSearch

    /** How many times the search was asked for, and the text last looked for, which it starts with again. Both are the caller's thread's. */
    private var searchesOpened = 0
    private var lastSearched = ""

    /** Whether the terminal's program currently wants pasted text bracketed. */
    @Volatile
    var bracketedPaste: Boolean = false
        private set

    private sealed interface Command {
        class SetColors(val colors: TerminalColors) : Command
        class Scroll(val rows: Int) : Command
        class Mouse(val input: MouseInput, val scrollRows: Int, val timeMillis: Long, val middlePastes: Boolean, val wheel: Int) : Command
        class Overscan(val rows: Int) : Command
        class PointAt(val at: MouseInput?) : Command
        data object ScrollToBottom : Command
        data object SelectAll : Command
        data object ClearSelection : Command
        class ReadSelection(val text: CompletableDeferred<String>) : Command
        /** Look for this from now on, or for nothing when it is null. */
        class Search(val query: String?) : Command
        class SearchStep(val forward: Boolean) : Command
        class JumpToPrompt(val older: Boolean) : Command
    }

    /** Where the pointer is held to follow a link, or null. */
    private var pointingAt: MouseInput? = null

    /** When to scroll the next row, while a selection is dragged past the top or bottom edge. */
    private var scrollNextMillis = 0L

    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val clock = TimeSource.Monotonic.markNow()

    /** Microseconds on a clock that only goes forward, for what the terminal's thread times. */
    private fun elapsedMicros(): Long = clock.elapsedNow().inWholeMicroseconds
    private var colors: TerminalColors? = colors
    private val job = scope.launch(terminalDispatcher) { run() }

    /** Sets the colors the terminal is drawn with where its program hasn't chosen one. */
    fun setColors(colors: TerminalColors) { commands.trySend(Command.SetColors(colors)) }

    /** Scrolls through the history: negative is up, towards older output. */
    fun scroll(rows: Int) { commands.trySend(Command.Scroll(rows)) }

    fun scrollToBottom() { commands.trySend(Command.ScrollToBottom) }

    /**
     * Moves the view to the shell prompt above its first row ([older]), or to the next one
     * below it, putting that prompt on the first row; past the newest prompt is the live
     * screen. Nothing is typed. A shell marks its prompts (OSC 133) when its integration
     * is on; without marks, and at the oldest prompt, nothing moves.
     */
    fun jumpToPrompt(older: Boolean) { commands.trySend(Command.JumpToPrompt(older)) }

    /**
     * Something was typed or pasted into the terminal: the view returns to the live screen,
     * where it will show, and what was selected is let go, as Ghostty does.
     */
    fun typedInto() {
        commands.trySend(Command.ScrollToBottom)
        commands.trySend(Command.ClearSelection)
    }

    /**
     * Tells the terminal's program what the pointer did, if it asked to know. Over a program
     * that hasn't asked, the left button selects text, and a turn of the wheel scrolls
     * through the history, by [scrollRows]: negative is up, towards older output. With Shift
     * held, the left button selects whatever the program asked.
     *
     * The position may be outside the terminal, which matters while selecting: dragging
     * past an edge selects up to it, and past the top or bottom scrolls.
     *
     * A selection the pointer finishes is told of in [gestures]. With [middlePastes], so is
     * a middle click on a program that hasn't asked for the mouse, or with Shift held on one
     * that has, and the program hears nothing of that click.
     *
     * The right button asks for the pane's menu, which is also told of in [gestures], and
     * the program hears nothing of that click either. With Shift held on a program that
     * asked for the mouse, the click is the program's and no menu is asked for.
     *
     * [wheel] is the number [ScrollTelemetry] gave a turn of the wheel, while it is measuring.
     */
    fun mouse(input: MouseInput, scrollRows: Int = 0, middlePastes: Boolean = false, wheel: Int = 0) { commands.trySend(Command.Mouse(input, scrollRows, nowMillis(), middlePastes, wheel)) }

    /**
     * Asks for [rows] rows past the top and the bottom of the view in every [frame] from now
     * on, where there are any, for whoever draws the terminal part of a row away from where
     * it rests. None is the way it starts.
     */
    fun overscan(rows: Int) { commands.trySend(Command.Overscan(rows)) }

    /** Adds a line to the app's debug log, under this terminal's name. */
    fun note(message: String) = log(message)

    /**
     * Says where the pointer is while Control is held, which is how a link is followed: if
     * there is a link there, [link] becomes it, and goes on being whatever is there as the
     * output changes. Null when the pointer has left or Control is up, and [link] with it.
     * Only the position and the cell size of [at] are read.
     */
    fun pointAt(at: MouseInput?) { commands.trySend(Command.PointAt(at)) }

    /** Selects everything in the terminal, its scrollback included. */
    fun selectAll() { commands.trySend(Command.SelectAll) }

    fun clearSelection() { commands.trySend(Command.ClearSelection) }

    /**
     * The selected text, as it is copied: a line the terminal wrapped is one line, and the
     * blanks after the end of a line are left out. Empty when nothing is selected, or the
     * terminal isn't there to ask.
     */
    suspend fun selectedText(): String {
        val text = CompletableDeferred<String>()
        if (!commands.trySend(Command.ReadSelection(text)).isSuccess) return ""
        return withTimeoutOrNull(SELECTION_TIMEOUT_MILLIS) { text.await() } ?: ""
    }

    /**
     * Opens the terminal's search, starting with the text last looked for here, or says
     * again that its field should have the keyboard if it is already open ([TerminalSearch.opened]).
     */
    fun openSearch() {
        val opened = ++searchesOpened
        val wasOpen = mutableSearch.value != null
        mutableSearch.update { (it ?: TerminalSearch(lastSearched, complete = lastSearched.isEmpty())).copy(opened = opened) }
        if (!wasOpen) commands.trySend(Command.Search(lastSearched))
    }

    /**
     * Looks for [query] in the screen and the history, if the search is open. The newest
     * match is selected and scrolled into view; output that arrives later is searched too.
     */
    fun search(query: String) {
        if (mutableSearch.value == null) return
        lastSearched = query
        mutableSearch.update { it?.copy(query = query, total = 0, selected = null, complete = query.isEmpty(), highlights = SearchHighlights.None) }
        commands.trySend(Command.Search(query))
    }

    /**
     * Selects the next match, which is the next older one, or the previous, going round at
     * either end, and scrolls it into view. With the search closed, as Rex Rune does: it
     * comes back on the text last looked for, at its newest match, and the keyboard stays
     * where it is; if nothing was ever looked for, this is [openSearch].
     */
    fun searchStep(forward: Boolean) {
        when {
            mutableSearch.value != null -> commands.trySend(Command.SearchStep(forward))
            lastSearched.isEmpty() -> openSearch()
            else -> {
                mutableSearch.value = TerminalSearch(lastSearched, opened = searchesOpened, complete = false)
                commands.trySend(Command.Search(lastSearched))
            }
        }
    }

    /** Closes the search and takes its marks off the screen. The view stays where it is. */
    fun closeSearch() {
        if (mutableSearch.value == null) return
        mutableSearch.value = null
        commands.trySend(Command.Search(null))
    }

    fun close() = job.cancel()

    /**
     * Lets the stream go without ending it: the server holds it, and whatever the program
     * writes meanwhile, for about a minute (see [RexTerminalStream.park]). The local terminal
     * stays as it is. [resume] picks it up again; nothing is drawn meanwhile.
     *
     * A terminal whose program is printing is parked only once it stops for a moment
     * ([parkQuietMillis]), since output on its way as the connection closes may be lost, and
     * then the server won't resume the stream. Meanwhile it takes its output in, undrawn.
     */
    fun park() {
        parkWanted = true
        lifecycle.trySend(Unit)
    }

    /**
     * Follows the stream again after [park]: only what was missed is sent, if the server
     * still holds the stream. If it doesn't, the terminal is restored afresh from a new
     * snapshot, and says it is [Status.Connecting] meanwhile, its last frame still up.
     */
    fun resume() {
        parkWanted = false
        lifecycle.trySend(Unit)
    }

    /** Whether the terminal has been asked to [park], and not to [resume] since. */
    val parked: Boolean get() = parkWanted

    /**
     * Whether [frame] follows the terminal (on, the way it starts by default), or the terminal
     * only takes its output in, for a tab kept warm out of sight. Undrawn, it takes output a
     * little at a time and lets other terminals have the thread between, so that a busy one
     * doesn't hold up the terminal on screen. Turned back on, it draws at once.
     */
    fun draw(on: Boolean) {
        if (drawWanted == on) return
        drawWanted = on
        lifecycle.trySend(Unit)
    }

    /** See [draw]. */
    val drawn: Boolean get() = drawWanted

    @Volatile private var drawWanted = drawn

    @Volatile private var parkWanted = false
    /** Nudged whenever [parkWanted] changes. Only the latest wish counts, so quick changes are taken as one. */
    private val lifecycle = Channel<Unit>(Channel.CONFLATED)

    /** How a stream's following came to a stop. */
    private sealed interface Stop {
        /** The stream ended: the terminal is through. */
        class Ended(val status: Status.Ended) : Stop
        /** The stream can't be carried on: start a new one, from a new snapshot. */
        class Afresh(val why: String) : Stop
    }

    /** Thrown to stop following the stream, from wherever that is found out. */
    private class Stopped(val stop: Stop) : Exception()

    private suspend fun run() {
        try {
            loadGhostty() // in a browser the terminal library has to be fetched before its first use
            while (true) {
                when (val stop = follow()) {
                    is Stop.Ended -> {
                        log("stream ended: ${stop.status.reason}")
                        mutableStatus.value = stop.status
                        return
                    }
                    is Stop.Afresh -> {
                        log("starting afresh: ${stop.why}")
                        mutableStatus.value = Status.Connecting // the last frame stays up meanwhile
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            log("stream failed: ${failure.message ?: failure}")
            mutableStatus.value = Status.Ended(failure.message ?: failure.toString())
        } finally {
            mutableLink.value = null
        }
    }

    /**
     * One stream, through every connection it has: parked and resumed as asked ([park],
     * [resume]), and resumed when a connection drops by itself. Lives on the terminal's thread.
     */
    private inner class Link(first: RexTerminalStream) {
        /** The connection being read, or null while parked. */
        var stream: RexTerminalStream? = first
            private set
        val nonce = first.nonce
        /** Every stream byte taken from every connection of the stream, the snapshot included: what a RESUME says. */
        var used = 0L
        private var token = first.token
        private var resumeWindowMillis = first.resumeWindowMillis
        private var parkedAt = 0L
        /** Resumes after a dropped connection with nothing received since: a stream that keeps dropping is begun again. */
        private var emptyResumes = 0

        /** Notes [bytes] taken from the stream and used. */
        fun took(bytes: Int) {
            used += bytes
            if (bytes > 0) {
                emptyResumes = 0
                lastOutputAt = nowMillis()
            }
        }

        /** When output last came, and when a park was first asked for and not yet done (0 when none is waiting). */
        private var lastOutputAt = 0L
        private var parkAskedAt = 0L

        /**
         * How long until a park that was asked for may be done, or null if none is waiting: see
         * [settle]. Whoever waits on the stream wakes then and settles again.
         */
        fun parkDelay(): Long? {
            if (!parkWanted || stream == null || parking || parkAskedAt == 0L) return null
            val due = minOf(lastOutputAt + parkQuietMillis, parkAskedAt + parkHoldMillis)
            return (due - nowMillis()).coerceAtLeast(0)
        }

        /** The connection is being closed to park the stream: what is still on its way is read to the end. */
        private var parking = false

        /**
         * Parks or resumes, as [parkWanted] now says.
         *
         * Parking closes the connection and goes on reading until it has ended, taking what
         * arrives meanwhile as usual; the stream is parked then, in [dropped]. A RESUME has to
         * count every byte the server sent: a scratch server (2026-12-11) refused a count short
         * of that with reason 3, though its notes say bytes not used needn't be counted. What
         * was on its way as the connection closed may not arrive (a browser drops it, and Ktor
         * sometimes does), so a terminal busy at that moment can't be resumed, and is restored
         * afresh when it is next shown. A quiet one always can.
         *
         * So a terminal is parked only once its output has stopped for [parkQuietMillis], and
         * until then it goes on taking output in, as a warm one does. One that never stops is
         * parked after [parkHoldMillis] all the same.
         */
        suspend fun settle() {
            val current = stream
            if (!parkWanted) parkAskedAt = 0L
            if (parkWanted && current != null) {
                if (!parking) {
                    val now = nowMillis()
                    if (parkAskedAt == 0L) parkAskedAt = now
                    if (now - lastOutputAt < parkQuietMillis && now - parkAskedAt < parkHoldMillis) return // not quiet yet: see parkDelay
                    parking = true
                    parkAskedAt = 0L
                    current.park()
                }
            } else if (!parkWanted && current == null) {
                // A little short of the server's time, for the time a RESUME takes to get there.
                if (nowMillis() - parkedAt > resumeWindowMillis - minOf(RESUME_MARGIN_MILLIS, resumeWindowMillis / 4)) throw Stopped(Stop.Afresh("parked too long"))
                stream = resumed() ?: throw Stopped(Stop.Afresh("the parked stream couldn't be resumed"))
            }
        }

        /** The connection was closed under it, by the server or by the network: ends, resumes or begins again, as the close says. */
        suspend fun dropped() {
            val reading = stream ?: return
            stream = null
            if (parking) {
                parking = false
                parkedAt = nowMillis()
                log("parked after $used bytes")
                return // and resumed by settle, if it is wanted again already
            }
            val reason = runCatching { reading.closeReason() }.getOrNull()
            val code = reason?.code
            if (reason != null && code in ENDING_CLOSES) throw Stopped(Stop.Ended(Status.Ended(
                reason = reason.message.ifEmpty { null } ?: "The terminal stream ended",
                blockClosed = code == CLOSE_BLOCK_CLOSED,
            )))
            if (code == CLOSE_RECONNECT_REQUIRED) throw Stopped(Stop.Afresh("the server asked for a new stream"))
            // Dropped, by the network or for not answering: carry on where it left off, unless it is parked meanwhile.
            log("the connection dropped${reason?.let { " (${it.code}${it.message.ifEmpty { null }?.let { m -> " $m" } ?: ""})" } ?: ""}")
            parkedAt = nowMillis()
            if (parkWanted) return
            if (++emptyResumes > MAX_EMPTY_RESUMES) throw Stopped(Stop.Afresh("the connection keeps dropping"))
            stream = resumed() ?: throw Stopped(Stop.Afresh("the dropped stream couldn't be resumed"))
        }

        /** Carries the stream on, on a new connection. Null if the server won't. */
        private suspend fun resumed(): RexTerminalStream? {
            val resume = resumeStream ?: return null
            return try {
                resume(token, used).also {
                    token = it.token
                    resumeWindowMillis = it.resumeWindowMillis
                    log("resumed after $used bytes")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                log("couldn't resume: ${failure.message ?: failure}")
                null
            }
        }

        /** Ends the stream on the server, if a connection to it is open. */
        suspend fun close() { stream?.close() }
    }

    /**
     * Opens a stream, restores a local terminal from its snapshot and keeps it in step, through
     * any number of parks and resumes and dropped connections, until the stream ends or has
     * to be started again.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun follow(): Stop {
        var terminal: GhosttyTerminal? = null
        var selection: GhosttySelection? = null
        var renderer: GhosttyRenderer? = null
        var mouse: GhosttyMouse? = null
        var link: Link? = null
        val searching = TerminalSearching(mutableSearch)
        try {
            link = Link(openPatiently())
            val snapshot = receiveSnapshot(link)
            val restored = GhosttyTerminal.restore(snapshot)
            terminal = restored.terminal
            renderer = GhosttyRenderer()
            mouse = GhosttyMouse()
            selection = GhosttySelection()
            val pointer = TerminalPointer(
                mouse, selection,
                // The frame is the one drawn after the terminal last changed, so it is what the terminal holds now.
                linkAt = { at, column, row -> mutableFrame.value?.let { linkAt(DrawnScreen(it, at), column, row) } },
                open = { url ->
                    log("a link was clicked: $url")
                    mutableOpened.tryEmit(url)
                },
                selected = { mutableGestures.tryEmit(Gesture.Selected) },
                paste = { mutableGestures.tryEmit(Gesture.Paste) },
                menu = { mutableGestures.tryEmit(Gesture.Menu) },
            )
            colors?.let(terminal::setColors)
            mutableGrid.value = GridSize(terminal.columns, terminal.rows)
            log("restored from a ${restored.snapshotBytes}-byte snapshot at ${terminal.columns}×${terminal.rows}")

            val live = terminal
            // Kept across parks and resumes, with any part of a message it holds: those bytes were counted as used.
            val scanner = RexStreamScanner(link.nonce)
            // Measuring (ScrollTelemetry) is decided once, when the terminal opens, like the noting of its stream.
            val measuring = ScrollTelemetry.enabled
            val marks = ScrollTelemetry.Marks()
            val turn = ScrollTelemetry.Turn()
            fun apply(bytes: ByteArray, offset: Int) =
                scanner.feed(bytes, offset, onOutput = { data, from, length ->
                    if (measuring) marks.scan(data, from, length)
                    live.write(data, from, length)
                }, onMessage = { handleMessage(live, it) })
            apply(snapshot, restored.snapshotBytes)
            mutableFrame.value = renderer.render(terminal).scrolled(pointer.scrolled)
            bracketedPaste = terminal.bracketedPaste
            mutableSearch.value?.let { searching.find(live, it.query) } // a search left open before starting afresh
            mutableStatus.value = Status.Live
            onLive()

            // What has happened that no frame has been read for yet, and the soonest the next may be read.
            var owed = false
            var output = false
            var dueAt = 0L
            // When the program began the synchronized update it is in the middle of, and whether it has had its time.
            var heldSince = -1L
            var sleptAt = 0L
            while (true) {
                if (measuring) ScrollTelemetry.terminalBusySince = 0
                var dropped = false
                var nudged = false
                val reading = link.stream
                select {
                    if (reading != null) reading.frames.onReceiveCatching { result ->
                        val frame = result.getOrNull() ?: run {
                            dropped = true
                            return@onReceiveCatching
                        }
                        output = true
                        val began = if (measuring) ScrollTelemetry.micros().also { ScrollTelemetry.terminalBusySince = it } else 0L
                        var chunks = 0
                        var fed = 0
                        if (frame is Frame.Binary) {
                            val bytes = frame.readBytes()
                            apply(bytes, 0)
                            chunks++
                            fed += bytes.size
                        }
                        // Take whatever else has already arrived, so a burst of output is drawn once.
                        var budget = if (drawWanted) DRAIN_BYTES else UNDRAWN_DRAIN_BYTES
                        while (budget > 0) {
                            val next = reading.frames.tryReceive().getOrNull() as? Frame.Binary ?: break
                            val bytes = next.readBytes()
                            apply(bytes, 0)
                            budget -= bytes.size
                            chunks++
                            fed += bytes.size
                        }
                        link.took(fed)
                        if (measuring) {
                            if (!owed) turn.wokeAt = began
                            turn.output = true
                            ScrollTelemetry.fed(this@TerminalSession, reading, chunks, fed, ScrollTelemetry.micros() - began, marks.syncBegins, marks.syncEnds, marks.drawn)
                            marks.clear()
                        }
                    }
                    lifecycle.onReceive { nudged = true }
                    // A park waiting for the output to stop: see Link.settle.
                    link.parkDelay()?.let { onTimeout(it) { nudged = true } }
                    commands.onReceive { command ->
                        val began = if (measuring) ScrollTelemetry.micros().also { ScrollTelemetry.terminalBusySince = it } else 0L
                        var done = 1
                        handleCommand(live, renderer, pointer, selection, searching, command)
                        // And whatever else was asked for meanwhile, so that it is all drawn once. A wheel
                        // turned fast asks many times in the time one frame takes: taken one to a frame,
                        // thirty turns went on scrolling for a fifth of a second after the wheel had stopped.
                        var budget = DRAIN_COMMANDS
                        while (budget-- > 0) {
                            val next = commands.tryReceive().getOrNull() ?: break
                            handleCommand(live, renderer, pointer, selection, searching, next)
                            done++
                        }
                        if (measuring) {
                            if (!owed) turn.wokeAt = began
                            turn.commands += done
                            ScrollTelemetry.commandsDone(this@TerminalSession, done, ScrollTelemetry.micros() - began)
                        }
                    }
                    // A frame is owed, and it is too soon after the last or the program is in the middle of drawing: when it no longer is.
                    if (owed && drawWanted) {
                        val until = if (heldSince >= 0) maxOf(dueAt, heldSince + SYNCHRONIZED_UPDATE_MICROS) else dueAt
                        onTimeout(((until - elapsedMicros() + 999) / 1000).coerceAtLeast(0)) { }
                    } else if (searching.behind) {
                        // A long history is searched a little at a time, between frames.
                        onTimeout(0) { }
                    }
                    // Held past the top or bottom edge while selecting: a row at a time, until it isn't.
                    if (pointer.scrollingAt != null) {
                        onTimeout((scrollNextMillis - nowMillis()).coerceAtLeast(0)) {
                            scrollNextMillis = nowMillis() + AUTOSCROLL_MILLIS
                            pointer.scroll(live)
                        }
                    }
                }
                if (dropped) link.dropped()
                if (dropped || nudged) {
                    link.settle()
                    // Just turned on to be drawn, with output not yet drawn: drawn now.
                    if (!(owed && drawWanted)) continue
                }
                // Whatever just happened may have changed what there is to find, or where it is in the view.
                searching.refresh()
                bracketedPaste = terminal.bracketedPaste
                owed = true
                if (!drawWanted) {
                    // Out of sight: drawn when it is wanted, and meanwhile the thread is for the others.
                    yield()
                    continue
                }
                val now = elapsedMicros()
                // A program that says it is in the middle of an update (mode 2026) is not shown half done: the last
                // finished frame stays up until it says it is through, or for a second, as in Ghostty, since it may never say.
                val synchronizing = terminal.mode(MODE_SYNCHRONIZED_UPDATE)
                if (!synchronizing) heldSince = -1 else if (heldSince < 0) heldSince = now
                if (synchronizing && now - heldSince < SYNCHRONIZED_UPDATE_MICROS) {
                    if (measuring) ScrollTelemetry.held(this)
                    continue
                }
                // Frames are read no closer together than this, which lets output that arrives in pieces be drawn
                // together. What is asked meanwhile is still done as it comes: a turn of the wheel that a program
                // takes is sent on now, and not when the frame is read.
                if (now < dueAt) continue
                if (measuring) {
                    val before = ScrollTelemetry.micros()
                    if (!turn.output && turn.commands == 0) {
                        turn.timer = true
                        turn.wokeAt = before
                    }
                    turn.sleptMicros = if (sleptAt == 0L) 0 else turn.wokeAt - sleptAt
                    turn.sync = synchronizing
                    val next = renderer.render(terminal).scrolled(pointer.scrolled)
                    ScrollTelemetry.frame(this, next, ScrollTelemetry.micros() - before, output, turn)
                    mutableFrame.value = next
                    turn.output = false; turn.commands = 0; turn.timer = false
                    sleptAt = ScrollTelemetry.micros()
                } else {
                    mutableFrame.value = renderer.render(terminal).scrolled(pointer.scrolled)
                }
                // Asked again every time, since what is under a pointer that hasn't moved may have changed.
                mutableLink.value = pointingAt?.let { pointer.linkUnder(live, it) }
                owed = false
                output = false
                dueAt = elapsedMicros() + FRAME_INTERVAL_MILLIS * 1000
            }
        } catch (stopped: Stopped) {
            return stopped.stop
        } finally {
            withContext(NonCancellable) { link?.close() }
            renderer?.close()
            mouse?.close()
            searching.close() // before the terminal, like the selection
            selection?.close() // before the terminal, which it lets go of
            terminal?.close()
        }
    }

    /**
     * Opens the stream, and asks again while the server refuses it for a reason that passes
     * ([RexStreamRefused.passes]): for as long as this terminal is wanted, at longer and
     * longer intervals. Each try takes a new ticket. The first few are made quietly.
     */
    private suspend fun openPatiently(): RexTerminalStream {
        var tries = 0
        while (true) {
            try {
                return open().also {
                    if (tries > 0) log("stream opened on try ${tries + 1}")
                    mutableStatus.value = Status.Connecting // its snapshot is still to come
                }
            } catch (refused: RexStreamRefused) {
                if (!refused.passes) throw refused
                val wait = RETRY_MILLIS[minOf(tries, RETRY_MILLIS.lastIndex)]
                // Said once, and again when it stops being quiet: it may go on for as long as the tab is shown.
                if (tries == 0 || tries == QUIET_TRIES) log("stream refused: ${refused.message}. Trying again")
                if (++tries > QUIET_TRIES) mutableStatus.value = Status.Retrying(refused.message.orEmpty())
                delay(wait)
            }
        }
    }

    /**
     * Collects stream bytes until the whole snapshot has arrived. More may follow it in the
     * result, all of it counted in [link]. A terminal parked meanwhile is parked partway
     * through its snapshot, and resumed for the rest.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun receiveSnapshot(link: Link): ByteArray {
        val received = ByteCollector()
        val end = SnapshotEnd()
        link.settle() // parked before the stream had even opened
        while (true) {
            val reading = link.stream
            var dropped = false
            var nudged = false
            var bytes: ByteArray? = null
            select {
                if (reading != null) {
                    reading.frames.onReceiveCatching { result ->
                        val frame = result.getOrNull()
                        if (frame == null) dropped = true else if (frame is Frame.Binary) bytes = frame.readBytes()
                    }
                    onTimeout(SNAPSHOT_TIMEOUT_MILLIS) { error("The terminal's snapshot didn't arrive") }
                }
                lifecycle.onReceive { nudged = true }
                link.parkDelay()?.let { onTimeout(it) { nudged = true } }
            }
            bytes?.let {
                ScrollTelemetry.taken(reading!!)
                received.write(it)
                link.took(it.size)
                if (end.feed(it) != null) return received.toByteArray()
            }
            if (dropped) link.dropped()
            if (dropped || nudged) link.settle()
        }
    }

    private fun handleMessage(terminal: GhosttyTerminal, message: JsonObject) {
        when (message.string("type")) {
            "resize" -> {
                val columns = message["cols"]?.jsonPrimitive?.int ?: return
                val rows = message["rows"]?.jsonPrimitive?.int ?: return
                val cellWidth = message["cell_width_px"]?.jsonPrimitive?.int ?: 0
                val cellHeight = message["cell_height_px"]?.jsonPrimitive?.int ?: 0
                terminal.resize(columns, rows, cellWidth, cellHeight)
                mutableGrid.value = GridSize(columns, rows, cellWidth, cellHeight)
                log("is now $columns×$rows, sized by ${message.string("owner")?.let { "client …" + it.takeLast(6) } ?: "no client"}")
            }
            "child_exited" -> {
                val code = message["exit_code"]?.jsonPrimitive?.int ?: 0
                mutableExitCode.value = code
                log("its program exited with $code")
            }
            // "theme" carries the block owner's colors. This client draws with its own.
        }
    }

    private fun handleCommand(terminal: GhosttyTerminal, renderer: GhosttyRenderer, pointer: TerminalPointer, selection: GhosttySelection, searching: TerminalSearching, command: Command) {
        when (command) {
            is Command.SetColors -> {
                colors = command.colors
                terminal.setColors(command.colors)
                renderer.invalidate()
            }
            is Command.Scroll -> terminal.scrollViewport(command.rows)
            is Command.Mouse -> {
                val input = command.input
                val wasScrolling = pointer.scrollingAt != null
                val before = pointer.scrolled
                val report = pointer.handle(terminal, input, command.scrollRows, command.timeMillis, command.middlePastes)
                val moved = (pointer.scrolled - before).toInt()
                if (!wasScrolling) scrollNextMillis = nowMillis() + AUTOSCROLL_MILLIS
                ScrollTelemetry.wheelHandled(command.wheel, moved, report.size)
                // A click claims the terminal as a key press does; passing over it doesn't.
                if (report.isNotEmpty()) onInput(report.latin1(), input.action == MouseAction.Press && input.button != MouseButton.WheelUp && input.button != MouseButton.WheelDown)
            }
            is Command.PointAt -> pointingAt = command.at
            is Command.Overscan -> renderer.overscan = command.rows
            Command.ScrollToBottom -> terminal.scrollToBottom()
            Command.SelectAll -> selection.selectAll(terminal)
            Command.ClearSelection -> selection.clear(terminal)
            is Command.ReadSelection -> command.text.complete(runCatching { selection.text(terminal) }.getOrDefault(""))
            is Command.Search -> searching.find(terminal, command.query)
            is Command.SearchStep -> searching.step(command.forward)
            is Command.JumpToPrompt -> terminal.scrollByPrompts(if (command.older) -1 else 1)
        }
    }

    private companion object {
        const val SNAPSHOT_TIMEOUT_MILLIS = 15_000L
        const val PARK_QUIET_MILLIS = 1_500L
        const val PARK_HOLD_MILLIS = 30_000L
        /** While it is on, a program is in the middle of drawing and says not to show what it has drawn so far. */
        const val MODE_SYNCHRONIZED_UPDATE = 2026
        /** Frames are read at least this far apart, which lets output that arrives in pieces be drawn together. */
        const val FRAME_INTERVAL_MILLIS = 4L
        /** How long a program may keep its screen from being shown while it draws (mode 2026). Ghostty's, and Rex Rune's. */
        const val SYNCHRONIZED_UPDATE_MICROS = 1_000_000L
        const val DRAIN_BYTES = 4 shl 20
        /** As much output as a terminal that isn't drawn takes before letting the others have the thread. */
        const val UNDRAWN_DRAIN_BYTES = 128 shl 10
        /** How many things asked of the terminal are done before a frame is drawn, when that many are waiting. */
        const val DRAIN_COMMANDS = 256
        const val CLOSE_BLOCK_CLOSED: Short = 4000
        /** Start a new stream with a new ticket: the server couldn't keep what piled up, or won't resume this one. */
        const val CLOSE_RECONNECT_REQUIRED: Short = 1013
        /** Closes that end the stream for good: normal (it ended), the block closed, no such data source, the block failed. */
        val ENDING_CLOSES = setOf<Short>(1000, CLOSE_BLOCK_CLOSED, 1008, 1011)
        /** How long before the server's time is up a parked stream is no longer resumed but started afresh. */
        const val RESUME_MARGIN_MILLIS = 2_000L
        /** How many times in a row a dropped connection is resumed with nothing coming through, before the stream is begun again. */
        const val MAX_EMPTY_RESUMES = 3
        /** How long between rows while a selection is dragged past the top or bottom edge. */
        const val AUTOSCROLL_MILLIS = 30L
        const val SELECTION_TIMEOUT_MILLIS = 1_000L
        /** How long to wait before asking again for a stream the server refused: the last one from then on. */
        val RETRY_MILLIS = longArrayOf(50, 100, 200, 400, 800, 1_600, 3_000, 5_000)
        /** How many refusals in a row go by, about a second and a half, before the pane says so. */
        const val QUIET_TRIES = 5
    }
}
