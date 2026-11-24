package org.example.kotlintest

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.key
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A list of rows that can be dragged to a new place, in a column that scrolls, as the
 * sidebar's tabs are: what a finger does to it and what a mouse does, offscreen. A finger's
 * swipe scrolls and only a finger that has rested drags; a mouse drags at once.
 */
class ReorderTouchTest {
    private val width = 240
    private val height = 200
    private val rowHeight = 40
    private val rows = List(10) { "tab$it" }

    private class Seen {
        val scroll = ScrollState(0)
        val moves = ArrayList<Pair<String, String?>>()
        val clicks = ArrayList<String>()
        var draggedMidway: String? = null
    }

    /**
     * Presses at [from] with [pointer], waits [restMillis], moves to [to] in steps and lets go.
     * [touchNeedsLongPress] is the handle's own setting.
     */
    private fun gesture(pointer: PointerType, from: Offset, to: Offset, restMillis: Long = 0, touchNeedsLongPress: Boolean = true): Seen {
        val seen = Seen()
        lateinit var order: ReorderState
        ImageComposeScene(width, height, Density(1f)) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().verticalScroll(seen.scroll)) {
                        order = rememberReorder(rows) { moved, before -> seen.moves += moved to before }
                        for (row in rows) key(row) {
                            Box(
                                Modifier.reorderItem(order, row).reorderHandle(order, row, touchNeedsLongPress)
                                    .fillMaxWidth().height(rowHeight.dp).clickable { seen.clicks += row },
                            )
                        }
                    }
                }
            }
        }.use { scene ->
            var now = 0L
            fun frame() { now += 16; scene.render(now * 1_000_000) }
            fun send(type: PointerEventType, at: Offset) { scene.sendPointerEvent(type, at, timeMillis = now, type = pointer); frame() }
            frame()
            if (pointer == PointerType.Mouse) send(PointerEventType.Move, from)
            send(PointerEventType.Press, from)
            if (restMillis > 0) {
                // The wait for a long press is on the real clock.
                val until = System.currentTimeMillis() + restMillis
                while (System.currentTimeMillis() < until) { Thread.sleep(16); frame() }
            }
            for (step in 1..10) {
                send(PointerEventType.Move, from + (to - from) * (step / 10f))
                if (step == 5) seen.draggedMidway = rows.firstOrNull(order::isDragging)
            }
            send(PointerEventType.Release, to)
            repeat(5) { frame() }
        }
        return seen
    }

    private val onSecondRow = Offset(120f, rowHeight * 1.5f)
    /** Past the middle of the fifth row, so a row dragged here from the second lands after it. */
    private val threeRowsDown = Offset(120f, rowHeight * 4.75f)

    @Test
    fun `everything but a mouse has to rest before it drags`() {
        assertFalse(dragStartsAfterLongPress(PointerType.Mouse))
        for (pointer in listOf(PointerType.Touch, PointerType.Stylus, PointerType.Eraser, PointerType.Unknown)) assertTrue(dragStartsAfterLongPress(pointer), "$pointer")
        assertFalse(dragStartsAfterLongPress(PointerType.Touch, touchNeedsLongPress = false), "a grip is dragged at once")
    }

    @Test
    fun `a finger's swipe scrolls the list and moves no row`() {
        // Swiping up, from the fifth row to the second.
        val seen = gesture(PointerType.Touch, threeRowsDown, onSecondRow)
        assertTrue(seen.scroll.value > rowHeight * 2, "scrolled by about the swipe: ${seen.scroll.value}")
        assertEquals(null, seen.draggedMidway)
        assertTrue(seen.moves.isEmpty(), "no row moved: ${seen.moves}")
        assertTrue(seen.clicks.isEmpty(), "and none was clicked: ${seen.clicks}")
    }

    @Test
    fun `a finger that rested on a row drags it, and the list stays where it was`() {
        val seen = gesture(PointerType.Touch, onSecondRow, threeRowsDown, restMillis = 700)
        assertEquals("tab1", seen.draggedMidway)
        assertEquals(listOf<Pair<String, String?>>("tab1" to "tab5"), seen.moves)
        assertEquals(0, seen.scroll.value)
        assertTrue(seen.clicks.isEmpty(), "lifting the finger isn't a click: ${seen.clicks}")
    }

    @Test
    fun `a finger that rested and lifted without moving neither moves the row nor clicks it`() {
        val seen = gesture(PointerType.Touch, onSecondRow, onSecondRow, restMillis = 700)
        assertTrue(seen.moves.isEmpty(), "${seen.moves}")
        assertTrue(seen.clicks.isEmpty(), "${seen.clicks}")
    }

    @Test
    fun `a finger's tap is a click`() {
        val seen = gesture(PointerType.Touch, onSecondRow, onSecondRow)
        assertEquals(listOf("tab1"), seen.clicks)
        assertTrue(seen.moves.isEmpty())
    }

    @Test
    fun `a mouse drags a row at once, and its click is a click`() {
        val dragged = gesture(PointerType.Mouse, onSecondRow, threeRowsDown)
        assertEquals("tab1", dragged.draggedMidway)
        assertEquals(listOf<Pair<String, String?>>("tab1" to "tab5"), dragged.moves)
        assertEquals(0, dragged.scroll.value)
        assertTrue(dragged.clicks.isEmpty(), "${dragged.clicks}")

        val clicked = gesture(PointerType.Mouse, onSecondRow, onSecondRow)
        assertEquals(listOf("tab1"), clicked.clicks)
        assertTrue(clicked.moves.isEmpty())
    }

    @Test
    fun `a grip is dragged by a finger at once`() {
        val seen = gesture(PointerType.Touch, onSecondRow, threeRowsDown, touchNeedsLongPress = false)
        assertEquals("tab1", seen.draggedMidway)
        assertEquals(listOf<Pair<String, String?>>("tab1" to "tab5"), seen.moves)
    }
}
