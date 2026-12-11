package org.example.kotlintest

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import dev.mg.omarchy.theme.bundledOmarchyPalettes
import dev.mg.omarchy.theme.compose.omarchyColorScheme
import dev.mg.omarchy.theme.compose.omarchyShapes
import org.example.kotlintest.rex.TerminalSession
import org.jetbrains.skia.Bitmap
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A terminal being restored under the last frame its tab showed (spec-002, phase 2), as the
 * desktop draws it offscreen: the frame faded, with "Restoring…" on a chip over it. The frame
 * here is a block of one color standing in for a terminal's picture. The pictures are left in
 * `<project>/build/stale-frame-renders/` to be looked at.
 */
class StaleFrameRenderTest {
    private val outputDir: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "project.yaml").isFile }
        .resolve("build/stale-frame-renders")
        .apply { mkdirs() }

    private val scheme = omarchyColorScheme(bundledOmarchyPalettes.first { it.slug == "retro-82" })
    private val width = 400
    private val height = 200
    private val frameColor = Color(0xFF20C040)

    private fun draw(name: String, content: @Composable () -> Unit): Bitmap {
        val scene = ImageComposeScene(width, height, Density(1f)) {
            MaterialTheme(colorScheme = scheme, shapes = omarchyShapes()) {
                Surface(color = MaterialTheme.colorScheme.background) { Box(Modifier.fillMaxSize()) { content() } }
            }
        }
        try {
            val image = scene.render(0)
            File(outputDir, "$name.png").writeBytes(image.encodeToData()!!.bytes)
            return Bitmap.makeFromImage(image)
        } finally {
            scene.close()
        }
    }

    private fun terminal(status: TerminalSession.Status, hasFrame: Boolean) = draw(status.javaClass.simpleName + if (hasFrame) "-frame" else "") {
        TerminalWithStatus(status, hasFrame) { faded ->
            if (hasFrame) Box(faded.fillMaxSize().background(frameColor))
        }
    }

    private fun Bitmap.at(x: Int, y: Int): Int = getColor(x, y)

    private fun channels(color: Int) = listOf((color shr 16) and 0xFF, (color shr 8) and 0xFF, color and 0xFF)

    private fun near(a: Int, b: Int, tolerance: Int = 3) = channels(a).zip(channels(b)).all { (x, y) -> abs(x - y) <= tolerance }

    /** The color [over] faded to [alpha] over [under]. */
    private fun faded(over: Color, under: Color, alpha: Float): Int =
        Color(
            red = over.red * alpha + under.red * (1 - alpha),
            green = over.green * alpha + under.green * (1 - alpha),
            blue = over.blue * alpha + under.blue * (1 - alpha),
        ).toArgb()

    @Test
    fun `a live terminal is drawn as it is, with nothing over it`() {
        val drawn = terminal(TerminalSession.Status.Live, hasFrame = true)
        assertTrue(near(drawn.at(10, 10), frameColor.toArgb()))
        assertTrue(near(drawn.at(width / 2, height / 2), frameColor.toArgb()), "no chip in the middle")
    }

    @Test
    fun `a last frame shown while restoring is faded, with a chip saying so`() {
        val drawn = terminal(TerminalSession.Status.Connecting, hasFrame = true)
        val expected = faded(frameColor, scheme.background, STALE_FRAME_ALPHA)
        assertTrue(near(drawn.at(10, 10), expected, tolerance = 4), "faded: ${Integer.toHexString(drawn.at(10, 10))}, wanted ${Integer.toHexString(expected)}")
        // The chip's color is behind the text, at the middle of the picture, edge to edge of the chip.
        val chip = scheme.surfaceVariant.toArgb()
        val row = height / 2
        val chipped = (0 until width).count { near(drawn.at(it, row - 8), chip, tolerance = 2) }
        assertTrue(chipped > 40, "a chip under the text: $chipped pixels of its color")
    }

    @Test
    fun `a terminal restoring with no frame says so on the panel, as before`() {
        val drawn = terminal(TerminalSession.Status.Connecting, hasFrame = false)
        val background = scheme.background.toArgb()
        assertTrue(near(drawn.at(10, 10), background))
        val chip = scheme.surfaceVariant.toArgb()
        val chipped = (0 until width).count { near(drawn.at(it, height / 2 - 8), chip, tolerance = 2) && !near(chip, background, 2) }
        assertEquals(0, chipped, "no chip")
    }
}
