package app.snapfade

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorTest {
    @Test fun undoRedoRoundTrip() {
        val h = History(0).apply { push(1); push(2) }
        h.undo()
        assertEquals(1, h.current)
        h.redo()
        assertEquals(2, h.current)
        assertFalse(h.canRedo)
        h.undo()
        h.push(3)
        assertFalse(h.canRedo)
        h.undo()
        assertEquals(1, h.current)
    }

    @Test fun pixelateHidesDetailAndCoversPartialBlocks() {
        val stripes = IntArray(25 * 13) { if (it % 2 == 0) -1 else 0xFF shl 24 }
        val out = pixelate(stripes, 25, 13, 10, seed = 1)
        assertEquals(3 * 2, out.size)
        for (c in out) assertTrue("grey, not a stripe colour", (c and 0xFF) in 100..155)
        assertTrue("same seed, same picture", out.contentEquals(pixelate(stripes, 25, 13, 10, seed = 1)))
        assertFalse(out.contentEquals(pixelate(stripes, 25, 13, 10, seed = 2)))
    }
}
