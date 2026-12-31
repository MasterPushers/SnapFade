package app.snapfade

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.hypot

/** One annotation, in pixels of the original screenshot. */
sealed interface Op {
    fun draw(canvas: Canvas)
}

private fun line(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
    strokeWidth = width
    this.color = color
}

private class Pen(points: List<PointF>, color: Int, width: Float) : Op {
    private val paint = line(color, width)
    private val path = Path().apply {
        moveTo(points[0].x, points[0].y)
        points.zipWithNext { a, b -> quadTo(a.x, a.y, (a.x + b.x) / 2, (a.y + b.y) / 2) }
        lineTo(points.last().x, points.last().y)
    }
    val bounds = RectF().also { path.computeBounds(it, true) }

    override fun draw(canvas: Canvas) = canvas.drawPath(path, paint)
}

/** What a shape is made of; [from] and [to] are opposite ends or corners, [size] is the slider position. */
data class Spec(
    val tool: Tool, val from: PointF, val to: PointF, val color: Int, val size: Float,
    val text: String = "", val seed: Int = 0, val points: List<PointF> = emptyList()
) {
    val rect get() = RectF(minOf(from.x, to.x), minOf(from.y, to.y), maxOf(from.x, to.x), maxOf(from.y, to.y))
}

/** An annotation that stays movable, stretchable and restylable. */
class Shape(val spec: Spec, density: Float, textWidth: Int, below: (Canvas) -> Unit) : Op {
    private val width = spec.tool.dp(spec.size) * density
    private val art: Op = with(spec) {
        when (tool) {
            Tool.PEN -> Pen(points, color, width)
            Tool.ARROW -> Arrow(from, to, color, width)
            Tool.MARKER -> Marker(from, to, color, width)
            Tool.TEXT -> Label(text, from, color, width, textWidth)
            Tool.MOSAIC -> Mosaic(rect, width.toInt(), seed, below)
            else -> Box(rect, color, width)
        }
    }

    val bounds: RectF = when (art) {
        is Label -> art.bounds
        is Pen -> art.bounds
        else -> spec.rect
    }

    val handles: List<PointF> = when (spec.tool) {
        Tool.TEXT, Tool.PEN -> emptyList()
        Tool.ARROW, Tool.MARKER -> listOf(spec.from, spec.to)
        else -> with(bounds) { listOf(PointF(left, top), PointF(right, top), PointF(right, bottom), PointF(left, bottom)) }
    }

    override fun draw(canvas: Canvas) = art.draw(canvas)

    fun hit(p: PointF, slop: Float): Boolean {
        val outer = RectF(bounds).apply { inset(-slop, -slop) }
        return when (spec.tool) {
            Tool.ARROW, Tool.MARKER -> distance(p, spec.from, spec.to) < slop + width / 2
            Tool.PEN -> (spec.points + spec.points.last()).zipWithNext().any { (a, b) -> distance(p, a, b) < slop + width / 2 }
            Tool.BOX -> outer.contains(p.x, p.y) && !RectF(bounds).apply { inset(slop, slop) }.contains(p.x, p.y)
            else -> outer.contains(p.x, p.y)
        }
    }

    private fun distance(p: PointF, a: PointF, b: PointF): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        if (dx == 0f && dy == 0f) return hypot(p.x - a.x, p.y - a.y)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / (dx * dx + dy * dy)).coerceIn(0f, 1f)
        return hypot(p.x - a.x - t * dx, p.y - a.y - t * dy)
    }
}

private class Marker(private val from: PointF, private val to: PointF, color: Int, width: Float) : Op {
    private val paint = line(color, width).apply { alpha = 110; strokeCap = Paint.Cap.BUTT }

    override fun draw(canvas: Canvas) = canvas.drawLine(from.x, from.y, to.x, to.y, paint)
}

private class Box(private val rect: RectF, color: Int, width: Float) : Op {
    private val paint = line(color, width)

    override fun draw(canvas: Canvas) = canvas.drawRoundRect(rect, paint.strokeWidth, paint.strokeWidth, paint)
}

/** Tapered shaft: thin at the tail, wide at the head. */
private class Arrow(from: PointF, to: PointF, color: Int, width: Float) : Op {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val path = Path().apply {
        val length = hypot(to.x - from.x, to.y - from.y)
        val dx = (to.x - from.x) / length
        val dy = (to.y - from.y) / length
        val head = minOf(width * 4.5f, length * 0.6f)
        val half = head * 0.45f
        val shaft = head * 0.14f
        fun at(along: Float, side: Float) = PointF(to.x - dx * along - dy * side, to.y - dy * along + dx * side)
        val outline = listOf(
            at(length, shaft * 0.4f), at(head * 0.85f, shaft), at(head, half), PointF(to.x, to.y),
            at(head, -half), at(head * 0.85f, -shaft), at(length, -shaft * 0.4f)
        )
        moveTo(outline[0].x, outline[0].y)
        outline.drop(1).forEach { lineTo(it.x, it.y) }
        close()
    }

    override fun draw(canvas: Canvas) = canvas.drawPath(path, paint)
}

private class Label(text: String, private val at: PointF, private val color: Int, size: Float, maxWidth: Int) : Op {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        typeface = Typeface.DEFAULT_BOLD
        strokeJoin = Paint.Join.ROUND
        strokeWidth = size * 0.16f
    }
    private val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, maxWidth).build()
    val bounds = RectF(at.x, at.y, at.x + (0 until layout.lineCount).maxOf { layout.getLineWidth(it) }, at.y + layout.height)

    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(at.x, at.y)
        paint.style = Paint.Style.STROKE
        paint.color = if (Color.luminance(color) > 0.4f) Color.BLACK else Color.WHITE
        layout.draw(canvas)
        paint.style = Paint.Style.FILL
        paint.color = color
        layout.draw(canvas)
        canvas.restore()
    }
}

private class Mosaic(private val rect: RectF, block: Int, seed: Int, below: (Canvas) -> Unit) : Op {
    private val tiles: Bitmap
    private val target: RectF

    init {
        val w = rect.width().toInt()
        val h = rect.height().toInt()
        val source = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        below(Canvas(source).apply { translate(-rect.left, -rect.top) })
        val px = IntArray(w * h).also { source.getPixels(it, 0, w, 0, 0, w, h) }
        val cols = (w + block - 1) / block
        val rows = (h + block - 1) / block
        tiles = Bitmap.createBitmap(pixelate(px, w, h, block, seed), cols, rows, Bitmap.Config.ARGB_8888)
        target = RectF(rect.left, rect.top, rect.left + cols * block, rect.top + rows * block)
    }

    override fun draw(canvas: Canvas) {
        canvas.save()
        canvas.clipRect(rect)
        canvas.drawBitmap(tiles, null, target, null)
        canvas.restore()
    }
}
