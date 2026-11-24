package org.example.kotlintest

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.mg.omarchy.theme.bundledOmarchyPalettes
import dev.mg.omarchy.theme.compose.omarchyColorScheme
import dev.mg.omarchy.theme.compose.omarchyShapes
import org.jetbrains.skia.Bitmap
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.awt.event.KeyEvent as AwtKeyEvent

/**
 * The bar that offers notifications, as the desktop draws it, offscreen, at a phone's width
 * and at a window's, in two themes: Allow Notifications is a filled button, all of the line
 * can be read, and both buttons do what they say. The pictures are left in
 * `<project>/build/notification-bar-renders/` to be looked at.
 */
@OptIn(androidx.compose.ui.InternalComposeUiApi::class)
class NotificationBarRenderTest {
    private val outputDir: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "project.yaml").isFile }
        .resolve("build/notification-bar-renders")
        .apply { mkdirs() }

    private val themes = listOf("retro-82", "tokyo-night")
    private var allowed = 0
    private var declined = 0

    /** The bar at the top of a picture [width] wide, over a marker in the error color that shows where it ends. */
    private inner class Picture(theme: String, val width: Int, val height: Int = 220) : AutoCloseable {
        val scheme = omarchyColorScheme(bundledOmarchyPalettes.first { it.slug == theme })
        private val source = object : java.awt.Component() {}
        private var millis = 0L
        val scene = ImageComposeScene(width, height, Density(1f)) {
            MaterialTheme(colorScheme = scheme, shapes = omarchyShapes()) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Column {
                        NotificationQuestionBar(onAllow = { allowed++ }, onDecline = { declined++ })
                        Surface(Modifier.fillMaxWidth().height(4.dp), color = MaterialTheme.colorScheme.error) { Box {} }
                    }
                }
            }
        }

        fun draw(name: String? = null): Bitmap {
            repeat(30) {
                millis += 16
                scene.render(millis * 1_000_000)
                Snapshot.sendApplyNotifications()
            }
            val image = scene.render(millis * 1_000_000)
            if (name != null) File(outputDir, "$name.png").apply { delete() }.writeBytes(image.encodeToData()!!.bytes)
            return Bitmap.makeFromImage(image)
        }

        fun tap(at: Offset) {
            scene.sendPointerEvent(PointerEventType.Press, at, timeMillis = millis, type = PointerType.Touch)
            draw()
            scene.sendPointerEvent(PointerEventType.Release, at, timeMillis = millis, type = PointerType.Touch)
            draw()
        }

        fun press(key: Key, code: Int) {
            for ((type, awt) in listOf(KeyEventType.KeyDown to AwtKeyEvent.KEY_PRESSED, KeyEventType.KeyUp to AwtKeyEvent.KEY_RELEASED)) {
                scene.sendKeyEvent(KeyEvent(key = key, type = type, nativeEvent = AwtKeyEvent(source, awt, 0L, 0, code, AwtKeyEvent.CHAR_UNDEFINED)))
            }
        }

        override fun close() = scene.close()
    }

    private fun near(pixel: Int, color: Color, by: Int = 2): Boolean {
        val want = color.toArgb()
        return (0..2).all { abs(((pixel shr (it * 8)) and 0xff) - ((want shr (it * 8)) and 0xff)) <= by }
    }

    /** The smallest box around every pixel that [matches]: left, top, right, bottom, the last two past the end. */
    private fun Bitmap.boxWhere(rows: IntRange = 0 until height, matches: (x: Int, y: Int) -> Boolean): List<Int>? {
        var box: IntArray? = null
        for (y in rows) for (x in 0 until width) {
            if (!matches(x, y)) continue
            val b = box ?: intArrayOf(x, y, x + 1, y + 1).also { box = it }
            if (x < b[0]) b[0] = x
            if (y < b[1]) b[1] = y
            if (x >= b[2]) b[2] = x + 1
            if (y >= b[3]) b[3] = y + 1
        }
        return box?.toList()
    }

    private fun Bitmap.boxOf(color: Color) = boxWhere { x, y -> near(getColor(x, y), color) }

    @Test
    fun `Allow Notifications is a filled button, and the line is read whole at a phone's width`() {
        for (theme in themes) {
            val barHeights = HashMap<Int, Int>()
            for (width in listOf(360, 520, 1100)) Picture(theme, width).use { picture ->
                val scheme = picture.scheme
                val bar = picture.draw("$theme-$width")
                val button = checkNotNull(bar.boxOf(scheme.primary)) { "$theme $width: a filled button" }
                val end = checkNotNull(bar.boxOf(scheme.error)) { "$theme $width: where the bar ends" }[1]
                barHeights[width] = end
                assertEquals(40, button[3] - button[1], "$theme $width: the button is a dialog's height")
                assertTrue(button[2] - button[0] > 120, "$theme $width: and wide enough for its words: $button")
                assertTrue(button[0] > 0 && button[2] <= width - 8 && button[3] < end, "$theme $width: all of it within the bar: $button of $width by $end")
                // The line: everything in the bar that isn't the background, left of or above the buttons.
                val background = bar.getColor(2, 2)
                if (width < 640) {
                    val line = checkNotNull(bar.boxWhere(0 until button[1] - 8) { x, y -> bar.getColor(x, y) != background }) { "$theme $width: the line above the buttons" }
                    assertTrue(line[0] >= 12 && line[2] <= width - 12, "$theme $width: the line keeps within the bar's margins: $line")
                    assertTrue(line[3] <= button[1] - 8, "$theme $width: and ends above the buttons: $line, $button")
                    if (width == 360) assertTrue(line[3] - line[1] > 24, "$theme $width: on more than one line: $line")
                } else {
                    assertTrue(end <= 64, "$theme $width: one line, with the buttons beside it: $end")
                }

                // The ring goes to whichever has the keyboard, and takes no room.
                picture.press(Key.Tab, AwtKeyEvent.VK_TAB)
                val first = picture.draw("$theme-$width-tab")
                picture.press(Key.Tab, AwtKeyEvent.VK_TAB)
                val second = picture.draw("$theme-$width-tab-tab")
                fun ring(of: Bitmap) = checkNotNull(of.boxWhere { x, y -> of.getColor(x, y) != bar.getColor(x, y) && near(of.getColor(x, y), scheme.onSurface) }) { "$theme $width: a ring" }
                val quietRing = ring(first)
                val filledRing = ring(second)
                assertTrue(quietRing[2] <= button[0], "$theme $width: No Thanks is first, left of the filled button: $quietRing, $button")
                assertEquals(listOf(button[0] - 4, button[1] - 4, button[2] + 4, button[3] + 4).map { it / 2 }, filledRing.map { it / 2 }, "$theme $width: the ring hugs the filled button")
                assertEquals(end, checkNotNull(second.boxOf(scheme.error))[1], "$theme $width: nothing moved for the ring")

                // A finger on each does what it says.
                allowed = 0; declined = 0
                picture.tap(Offset((button[0] + button[2]) / 2f, (button[1] + button[3]) / 2f))
                assertEquals(1 to 0, allowed to declined, "$theme $width: Allow Notifications")
                picture.tap(Offset((quietRing[0] + quietRing[2]) / 2f, (quietRing[1] + quietRing[3]) / 2f))
                assertEquals(1 to 1, allowed to declined, "$theme $width: No Thanks")
            }
            assertTrue(barHeights.getValue(360) > barHeights.getValue(1100), "$theme: the narrow bar is the taller: $barHeights")
        }
    }
}
