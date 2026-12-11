package org.example.kotlintest.rex

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Whether terminals kept warm hold up the one on screen (spec-002, phase 3): all terminals
 * share one thread. The terminal on screen is scrolled a row at a time, and each time the
 * wait for the frame that shows it is timed, with the five other tabs warm and quiet, and
 * then warm with their programs printing as fast as a busy agent or a build does, and faster.
 *
 * As a test it runs a short version and checks the waits stay short. For the numbers, run it
 * with `TONO_WARM_MEASURE=<label>`: the table goes to `<project>/build/warm-measure/<label>.md`.
 */
class WarmLoadMeasureTest {
    private val label: String? = System.getenv("TONO_WARM_MEASURE")?.takeIf { it.isNotEmpty() }
    private val turns = if (label != null) 400 else 60

    private class Waits(val name: String, val millis: List<Double>, val warmBytesPerSecond: Double) {
        fun at(share: Double) = millis.sorted()[((millis.size - 1) * share).toInt()]
        override fun toString() = "| $name | %.1f | %.2f | %.2f | %.2f | %.2f |".format(warmBytesPerSecond / 1e6, at(0.5), at(0.9), at(0.99), millis.max())
    }

    /** Scrolls block:1 [turns] times with [warm] tabs' programs each printing [bytesPerSecond]. */
    private fun measure(name: String, bytesPerSecond: Int): Waits = runBlocking {
        val blocks = (1..6).map { "block:$it" }
        StandInRexServer(blocks).use { server ->
            val client = rexHttpClient()
            val scope = CoroutineScope(Dispatchers.Default + Job())
            try {
                // History to scroll through.
                server.write("block:1", (1..2_000).joinToString("") { "\u001b[3${it % 7 + 1}mline $it of the terminal on screen\u001b[0m\r\n" })
                val host = RexHost(SavedHost("stand-in", server.address), client, scope, TonoClient,
                    keeping = TabKeeping(warmRecent = 5, neighbourWaitMillis = 0))
                // Every tab shown once, so that all are recent and warm, and the first is on screen.
                for (index in listOf(5, 4, 3, 2, 1, 0)) {
                    host.showTab(server.sessionId, server.windows[index])
                    withTimeout(5_000) { host.state.first { "block:${index + 1}" in it.terminals } }
                }
                withTimeout(10_000) { while (host.warmBlocks.size < 5) delay(10) }
                val terminal = host.state.value.terminals.getValue("block:1")
                withTimeout(5_000) { terminal.status.first { it == TerminalSession.Status.Live } }

                val writers = if (bytesPerSecond == 0) emptyList() else blocks.drop(1).map { block ->
                    scope.launch {
                        val chunk = 8 shl 10
                        val pause = (1_000L * chunk / bytesPerSecond).coerceAtLeast(1)
                        var n = 0
                        while (isActive) {
                            val text = StringBuilder()
                            while (text.length < chunk) text.append("\u001b[3${n % 7 + 1}m$block busy output ${n++} with some words in it\u001b[0m\r\n")
                            server.write(block, text.toString())
                            delay(pause)
                        }
                    }
                }
                delay(500) // the load under way
                val sentBefore = blocks.drop(1).sumOf { server.delivered(it) }
                val started = System.nanoTime()
                val waits = ArrayList<Double>()
                repeat(turns) { turn ->
                    // The terminal on screen prints nothing meanwhile, so the next frame is the one the scroll made.
                    val before = terminal.frame.value
                    val began = System.nanoTime()
                    terminal.scroll(if (turn % 2 == 0) -1 else 1)
                    withTimeout(5_000) { terminal.frame.first { it != null && it !== before } }
                    waits += (System.nanoTime() - began) / 1e6
                    delay(16) // a wheel's notches, about a frame apart
                }
                val rate = (blocks.drop(1).sumOf { server.delivered(it) } - sentBefore) / ((System.nanoTime() - started) / 1e9)
                writers.forEach { it.cancel() }
                host.close()
                Waits(name, waits, rate)
            } finally {
                scope.cancel()
                client.close()
            }
        }
    }

    @Test
    fun `the terminal on screen scrolls promptly while warm terminals are busy`() {
        val results = listOf(
            measure("5 warm, quiet", 0),
            measure("5 warm, 100 KB/s each", 100_000),
            measure("5 warm, 1 MB/s each", 1_000_000),
            measure("5 warm, as fast as they can", Int.MAX_VALUE),
        )
        val table = buildString {
            appendLine("Wait from a scroll asked to the frame that shows it, in ms, $turns turns each.")
            appendLine()
            appendLine("| Load | warm output, MB/s in all | median | p90 | p99 | worst |")
            appendLine("|---|---|---|---|---|---|")
            results.forEach { appendLine(it) }
        }
        println(table)
        label?.let { name ->
            val dir = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "project.yaml").isFile }.resolve("build/warm-measure").apply { mkdirs() }
            File(dir, "$name.md").writeText(table)
        }
        // Lax, so as not to fail on a loaded machine: a frame a little behind is fine; whole tenths of a second aren't.
        for (result in results) assertTrue(result.at(0.9) < 100.0, "the terminal on screen is held up: $result")
    }
}
