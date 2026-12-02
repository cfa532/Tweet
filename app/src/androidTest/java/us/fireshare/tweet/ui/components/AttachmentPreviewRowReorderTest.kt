package us.fireshare.tweet.ui.components

import android.net.Uri
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AttachmentPreviewRowReorderTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun longPressAndDragRightMovesTheFirstTileLast() {
        val a = EditorAttachment.Upload(Uri.parse("content://test/a"))
        val b = EditorAttachment.Upload(Uri.parse("content://test/b"))
        val c = EditorAttachment.Upload(Uri.parse("content://test/c"))
        val items = mutableStateListOf<EditorAttachment>(a, b, c)
        rule.setContent {
            AttachmentPreviewRow(
                attachments = items.toList(),
                onRemoveAttachment = {},
                onMoveAttachment = { from, to -> items.add(to, items.removeAt(from)) }
            )
        }
        rule.waitForIdle()
        rule.onRoot().performTouchInput {
            down(Offset(60f, centerY))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 200)
            repeat(60) { moveBy(Offset(15f, 0f)) }
            up()
        }
        rule.waitForIdle()
        assertEquals(listOf(b, c, a), items.toList())
    }

    // A frame between touch events, as when the display keeps up with the touch rate.
    @Test
    fun dragWithAFramePerEventMovesTheFirstTileLast() {
        val a = EditorAttachment.Upload(Uri.parse("content://test/a"))
        val b = EditorAttachment.Upload(Uri.parse("content://test/b"))
        val c = EditorAttachment.Upload(Uri.parse("content://test/c"))
        val items = mutableStateListOf<EditorAttachment>(a, b, c)
        val moves = mutableListOf<String>()
        rule.setContent {
            AttachmentPreviewRow(
                attachments = items.toList(),
                onRemoveAttachment = {},
                onMoveAttachment = { from, to -> moves += "$from->$to"; items.add(to, items.removeAt(from)) }
            )
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.onRoot().performTouchInput { down(Offset(60f, centerY)) }
        rule.mainClock.advanceTimeBy(1000)
        repeat(60) {
            rule.onRoot().performTouchInput { moveBy(Offset(15f, 0f), delayMillis = 0) }
            rule.mainClock.advanceTimeByFrame()
        }
        rule.onRoot().performTouchInput { up() }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals("moves=$moves", listOf(b, c, a), items.toList())
    }
}
