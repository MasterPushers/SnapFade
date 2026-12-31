package app.snapfade

import kotlin.random.Random

/** One colour per block. Neighbours are swapped and jittered: plain block averages of text can be decoded back. */
fun pixelate(px: IntArray, width: Int, height: Int, block: Int, seed: Int): IntArray {
    val cols = (width + block - 1) / block
    val rows = (height + block - 1) / block
    val average = IntArray(cols * rows) { i ->
        val left = i % cols * block
        val top = i / cols * block
        val right = minOf(left + block, width)
        val bottom = minOf(top + block, height)
        var r = 0L
        var g = 0L
        var b = 0L
        for (y in top until bottom) for (x in left until right) {
            val c = px[y * width + x]
            r += c shr 16 and 0xFF
            g += c shr 8 and 0xFF
            b += c and 0xFF
        }
        val n = (right - left) * (bottom - top)
        ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
    }
    val random = Random(seed)
    return IntArray(cols * rows) { i ->
        val x = (i % cols + random.nextInt(-1, 2)).coerceIn(0, cols - 1)
        val y = (i / cols + random.nextInt(-1, 2)).coerceIn(0, rows - 1)
        val c = average[y * cols + x]
        val shift = random.nextInt(-JITTER, JITTER + 1)
        fun channel(bits: Int) = ((c shr bits and 0xFF) + shift).coerceIn(0, 255) shl bits
        (0xFF shl 24) or channel(16) or channel(8) or channel(0)
    }
}

private const val JITTER = 14
