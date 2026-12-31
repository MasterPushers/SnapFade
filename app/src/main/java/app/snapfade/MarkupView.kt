package app.snapfade

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

enum class Tool(
    val label: Int, val icon: Int, val hint: Int, private val sizes: ClosedFloatingPointRange<Float>, var color: Int, var size: Float
) {
    CROP(R.string.crop, R.drawable.ic_crop, R.string.crop_hint, 0f..0f, 0, 0f),
    PEN(R.string.pen, R.drawable.ic_pen, R.string.pen_hint, 2f..16f, RED, 0.25f),
    ARROW(R.string.arrow, R.drawable.ic_arrow, R.string.arrow_hint, 3f..18f, RED, 0.35f),
    BOX(R.string.box, R.drawable.ic_box, R.string.box_hint, 2f..12f, RED, 0.2f),
    MARKER(R.string.marker, R.drawable.ic_marker, R.string.marker_hint, 10f..44f, YELLOW, 0.35f),
    TEXT(R.string.text, R.drawable.ic_text, R.string.text_tool_hint, 12f..56f, RED, 0.25f),
    MOSAIC(R.string.mosaic, R.drawable.ic_mosaic, R.string.mosaic_hint, 8f..32f, 0, 0.25f);

    fun dp(position: Float) = sizes.start + (sizes.endInclusive - sizes.start) * position
}

const val RED = 0xFFFF2D55.toInt()
const val YELLOW = 0xFFFFCC00.toInt()

@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class MarkupView(ctx: Context, private val base: Bitmap) : View(ctx) {

    private class State(val ops: List<Shape>, val crop: RectF)
    private enum class Edge { LEFT, TOP, RIGHT, BOTTOM }
    private enum class Gesture { DRAW, MOVE, HANDLE, FRAME, ZOOM }

    private val density = resources.displayMetrics.density
    private val full = RectF(0f, 0f, base.width.toFloat(), base.height.toFloat())
    private val history = History(State(emptyList(), full))
    private val state get() = history.current

    /** Position in the ops of the shape with handles. */
    private var selected: Int? = null
    private val shape get() = selected?.let { state.ops[it] }

    private var gesture = Gesture.DRAW
    private var draft: Shape? = null
    private val points = mutableListOf<PointF>()
    private var start = PointF()
    private var last = PointF()
    private var seed = 0
    private var grabbed: Spec? = null
    private var handle = 0
    private var stepped = false
    private var touching = false

    private var frame = RectF(full)
    private var grabbedFrame = frame
    private var edges = emptySet<Edge>()
    private var span = 0f
    private var focus = PointF()

    private val zoom = Matrix()
    private val toView = Matrix()
    private val toImage = Matrix()

    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint().apply { color = 0xB3000000.toInt() }
    private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    var onChanged: () -> Unit = {}
    var onTouched: () -> Unit = {}
    /** Where the selected shape is on screen; null without one or while a finger is down. */
    var onSelection: (RectF?) -> Unit = {}
    /** Asks for text; the current text is empty for a new label. */
    var askText: (String, (String) -> Unit) -> Unit = { _, _ -> }

    var showSize = false
        set(value) { field = value; stepped = false; invalidate() }

    var tool = Tool.PEN
        set(value) {
            if (field == Tool.CROP) applyCrop()
            if (field == Tool.CROP || value == Tool.CROP) zoom.reset()
            field = value
            frame = RectF(state.crop)
            selected = null
            refresh()
        }

    private val framed get() = tool == Tool.CROP && frame != state.crop
    val canUndo get() = framed || history.canUndo
    val canRedo get() = !framed && history.canRedo

    fun undo() {
        if (!framed) history.undo()
        restored()
    }

    fun redo() {
        history.redo()
        restored()
    }

    private fun restored() {
        selected = null
        if (frame != state.crop) zoom.reset()
        frame = RectF(state.crop)
        refresh()
    }

    fun delete() {
        history.push(State(remade(state.ops - state.ops[selected!!], selected!!), state.crop))
        restored()
    }

    fun cancelCrop() {
        frame = RectF(state.crop)
    }

    private fun applyCrop() {
        // whole pixels, or the export gets resampled
        frame = RectF(Rect().also(frame::round))
        if (framed) history.push(State(state.ops, frame))
    }

    fun setColor(color: Int) {
        tool.color = color
        stepped = false
        shape?.takeIf { it.spec.color != color }?.let { change(it.spec.copy(color = color)) }
        refresh()
    }

    fun setSize(size: Float) {
        tool.size = size
        shape?.let {
            val spec = it.spec.copy(size = size)
            change(if (spec.tool == Tool.TEXT) inside(spec) else spec)
        }
        refresh()
    }

    fun render(): Bitmap {
        if (tool == Tool.CROP) applyCrop()
        val c = state.crop
        return Bitmap.createBitmap(c.width().toInt(), c.height().toInt(), Bitmap.Config.ARGB_8888).also {
            paint(Canvas(it).apply { translate(-c.left, -c.top) }, state.ops)
        }
    }

    private fun refresh() {
        invalidate()
        onChanged()
    }

    private fun make(spec: Spec, below: List<Shape>) =
        Shape(spec, density, (base.width * 0.9f).toInt()) { paint(it, below) }

    /** Replaces the selected shape; one drag of a finger or of the slider is one undo step. */
    private fun change(spec: Spec) {
        val i = selected!!
        val next = State(remade(state.ops.toMutableList().also { it[i] = make(spec, state.ops.take(i)) }, i + 1), state.crop)
        if (stepped) history.amend(next) else history.push(next)
        stepped = true
    }

    /** Mosaics show what lies below them, so a change below repaints them. */
    private fun remade(ops: List<Shape>, first: Int) = ops.foldIndexed(emptyList<Shape>()) { i, below, s ->
        below + if (i >= first && s.spec.tool == Tool.MOSAIC) make(s.spec, below) else s
    }

    private fun add(shape: Shape) {
        history.push(State(state.ops + shape, state.crop))
        // handwriting: the next stroke must not drag the previous one
        selected = if (tool == Tool.PEN) null else state.ops.lastIndex
    }

    private fun paint(canvas: Canvas, ops: List<Shape>) {
        canvas.drawBitmap(base, null, full, image)
        ops.forEach { it.draw(canvas) }
    }

    override fun onDraw(canvas: Canvas) {
        val pad = 14 * density
        val content = if (tool == Tool.CROP) full else state.crop
        toView.setRectToRect(content, RectF(pad, pad, width - pad, height - pad), Matrix.ScaleToFit.CENTER)
        toView.postConcat(zoom)
        toView.invert(toImage)

        canvas.save()
        canvas.concat(toView)
        canvas.save()
        canvas.clipRect(content)
        paint(canvas, state.ops)
        draft?.draw(canvas)
        canvas.restore()
        if (tool == Tool.CROP) drawFrame(canvas)
        canvas.restore()

        shape?.let { drawSelection(canvas, it) }
        onSelection(shape?.takeIf { !touching }?.let { RectF(it.bounds).also(toView::mapRect) })
        if (showSize && selected == null) drawSize(canvas)
    }

    private fun drawSelection(canvas: Canvas, shape: Shape) {
        thin.color = BLUE
        thin.strokeWidth = 1.5f * density
        if (shape.spec.tool in listOf(Tool.TEXT, Tool.MOSAIC, Tool.PEN)) {
            canvas.drawRect(RectF(shape.bounds).also(toView::mapRect), thin)
        }
        for (h in shape.handles) {
            val p = floatArrayOf(h.x, h.y).also(toView::mapPoints)
            canvas.drawCircle(p[0], p[1], 8 * density, fill.apply { color = Color.WHITE })
            canvas.drawCircle(p[0], p[1], 6 * density, fill.apply { color = BLUE })
        }
    }

    private fun drawSize(canvas: Canvas) {
        val r = toView.mapRadius(tool.dp(tool.size) * density) / 2
        val dot = RectF(width / 2f - r, height / 2f - r, width / 2f + r, height / 2f + r)
        val round = if (tool == Tool.MOSAIC) 0f else r
        canvas.drawRoundRect(dot, round, round, fill.apply { color = if (tool == Tool.MOSAIC) Color.GRAY else tool.color })
        canvas.drawRoundRect(dot, round, round, thin.apply { color = Color.WHITE; strokeWidth = density })
    }

    private fun drawFrame(canvas: Canvas) {
        canvas.save()
        canvas.clipOutRect(frame)
        canvas.drawRect(full, shade)
        canvas.restore()
        val dp = toImage.mapRadius(density)
        thin.strokeWidth = dp
        thin.color = Color.WHITE
        canvas.drawRect(frame, thin)
        thin.alpha = 90
        for (i in 1..2) {
            val x = frame.left + frame.width() * i / 3
            val y = frame.top + frame.height() * i / 3
            canvas.drawLine(x, frame.top, x, frame.bottom, thin)
            canvas.drawLine(frame.left, y, frame.right, y, thin)
        }
        val arm = minOf(22 * dp, frame.width() / 3, frame.height() / 3)
        val cx = frame.centerX()
        val cy = frame.centerY()
        val handles = Path().apply {
            for ((x, dx) in listOf(frame.left to arm, frame.right to -arm)) for ((y, dy) in listOf(frame.top to arm, frame.bottom to -arm)) {
                moveTo(x + dx, y)
                lineTo(x, y)
                lineTo(x, y + dy)
            }
            for (y in listOf(frame.top, frame.bottom)) { moveTo(cx - arm / 2, y); lineTo(cx + arm / 2, y) }
            for (x in listOf(frame.left, frame.right)) { moveTo(x, cy - arm / 2); lineTo(x, cy + arm / 2) }
        }
        // dark rim keeps the white handles visible on a white screenshot
        canvas.drawPath(handles, thin.apply { color = 0xFF1C1C1E.toInt(); strokeWidth = 7 * dp })
        canvas.drawPath(handles, thin.apply { color = Color.WHITE; strokeWidth = 4 * dp })
    }

    private fun toImage(e: MotionEvent): PointF {
        val p = floatArrayOf(e.x, e.y).also(toImage::mapPoints)
        val area = if (tool == Tool.CROP) full else state.crop
        return PointF(p[0].coerceIn(area.left, area.right), p[1].coerceIn(area.top, area.bottom))
    }

    /** Screen dp as image pixels at the current zoom. */
    private fun reach(dp: Int) = toImage.mapRadius(dp * density)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        touching = e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { onTouched(); begin(toImage(e)) }
            MotionEvent.ACTION_POINTER_DOWN -> {
                draft = null
                if (gesture == Gesture.FRAME) { frame = RectF(grabbedFrame); onChanged() }
                gesture = Gesture.ZOOM
                trackFingers(e)
            }
            MotionEvent.ACTION_POINTER_UP -> span = 0f
            MotionEvent.ACTION_MOVE -> if (gesture == Gesture.ZOOM) pinch(e) else drag(toImage(e))
            MotionEvent.ACTION_UP -> if (gesture != Gesture.ZOOM) finish()
            MotionEvent.ACTION_CANCEL -> draft = null
        }
        invalidate()
        return true
    }

    private fun begin(p: PointF) {
        start = p
        last = p
        stepped = false
        seed = Random.nextInt()
        points.clear()
        points += p
        if (tool == Tool.TEXT && shape?.hit(p, reach(12)) != true) shapeAt(p, Tool.TEXT)?.let(::select)
        val near = shape?.handles?.withIndex()?.minByOrNull { (_, h) -> hypot(h.x - p.x, h.y - p.y) }
        gesture = when {
            tool == Tool.CROP -> Gesture.FRAME
            near != null && hypot(near.value.x - p.x, near.value.y - p.y) < grip(shape!!, p) -> Gesture.HANDLE
            shape?.hit(p, if (tool == Tool.MOSAIC || tool == Tool.MARKER) 0f else reach(12)) == true -> Gesture.MOVE
            else -> Gesture.DRAW
        }
        grabbed = shape?.spec
        when (gesture) {
            Gesture.FRAME -> {
                grabbedFrame = RectF(frame)
                edges = edgesAt(p)
            }
            Gesture.HANDLE -> handle = near!!.index
            Gesture.DRAW -> if (tool == Tool.PEN) drag(p)
            else -> {}
        }
    }

    /** Tight outside the shape, so that a new one can start next to it; the middle of a small one still moves it. */
    private fun grip(s: Shape, p: PointF) =
        minOf(reach(if (s.bounds.contains(p.x, p.y) || s.handles.size == 2 && s.hit(p, 0f)) 22 else 10), hypot(s.bounds.width(), s.bounds.height()) / 3)

    private fun shapeAt(p: PointF, only: Tool? = null): Int? = state.ops.indices.lastOrNull { i ->
        val s = state.ops[i]
        (only == null || s.spec.tool == only) && s.hit(p, reach(12))
    }

    private fun drag(p: PointF) {
        when (gesture) {
            Gesture.FRAME -> moveFrame(p.x - last.x, p.y - last.y)
            Gesture.MOVE -> if (stepped || moved(p)) change(shifted(grabbed!!, p.x - start.x, p.y - start.y))
            Gesture.HANDLE -> if (stepped || moved(p)) stretched(grabbed!!, p).takeIf(::visible)?.let(::change)
            else -> draft = when {
                tool == Tool.PEN -> {
                    points += p
                    make(Spec(tool, start, p, tool.color, tool.size, points = points.toList()), state.ops)
                }
                tool == Tool.TEXT || !moved(p) -> null
                else -> Spec(tool, start, level(start, p), tool.color, tool.size, seed = seed).takeIf(::visible)?.let { make(it, state.ops) }
            }
        }
        last = p
        if (stepped) onChanged()
    }

    private fun shifted(s: Spec, dx: Float, dy: Float) =
        s.copy(
            from = PointF(s.from.x + dx, s.from.y + dy), to = PointF(s.to.x + dx, s.to.y + dy),
            points = s.points.map { PointF(it.x + dx, it.y + dy) }
        )

    private fun stretched(s: Spec, p: PointF): Spec = when (s.tool) {
        Tool.ARROW, Tool.MARKER -> if (handle == 0) s.copy(from = level(s.to, p)) else s.copy(to = level(s.from, p))
        else -> {
            // the corner opposite to the grabbed one stays
            val r = s.rect
            val fixed = PointF(if (handle == 0 || handle == 3) r.right else r.left, if (handle < 2) r.bottom else r.top)
            s.copy(from = fixed, to = p)
        }
    }

    /** A nearly horizontal marker line snaps to horizontal. */
    private fun level(from: PointF, p: PointF) =
        if (tool == Tool.MARKER && abs(p.y - from.y) < abs(p.x - from.x) / 6) PointF(p.x, from.y) else p

    private fun visible(s: Spec) = when (s.tool) {
        Tool.BOX, Tool.MOSAIC -> s.rect.width() >= 1 && s.rect.height() >= 1
        else -> s.from != s.to
    }

    private fun moved(p: PointF) = hypot(p.x - start.x, p.y - start.y) > reach(8)

    private fun finish() {
        val op = draft
        draft = null
        val tap = !stepped && !moved(last)
        val at = start
        when {
            op != null -> add(op)
            gesture == Gesture.FRAME || !tap -> {}
            tool == Tool.TEXT && gesture == Gesture.MOVE -> askText(grabbed!!.text) { retype(it) }
            shapeAt(at) != null -> select(shapeAt(at)!!)
            selected != null -> selected = null
            tool == Tool.TEXT -> askText("") { type(it, at) }
        }
        refresh()
    }

    private fun select(i: Int) {
        val spec = state.ops[i].spec
        if (tool != spec.tool) tool = spec.tool
        tool.color = spec.color
        tool.size = spec.size
        selected = i
        onChanged()
    }

    private fun type(text: String, at: PointF) {
        if (text.isBlank()) return
        add(make(inside(Spec(Tool.TEXT, at, at, tool.color, tool.size, text)), state.ops))
        refresh()
    }

    private fun inside(label: Spec): Spec {
        val b = make(label, emptyList()).bounds
        val area = state.crop
        val x = b.left.coerceAtMost(area.right - b.width()).coerceAtLeast(area.left)
        val y = b.top.coerceAtMost(area.bottom - b.height()).coerceAtLeast(area.top)
        return shifted(label, x - b.left, y - b.top)
    }

    private fun retype(text: String) {
        val label = shape!!
        if (text.isBlank()) return delete()
        if (text != label.spec.text) change(inside(label.spec.copy(text = text)))
        refresh()
    }

    private fun edgesAt(p: PointF): Set<Edge> {
        val reach = reach(28)
        val hit = buildSet {
            val x = if (p.x < frame.centerX()) Edge.LEFT to frame.left else Edge.RIGHT to frame.right
            val y = if (p.y < frame.centerY()) Edge.TOP to frame.top else Edge.BOTTOM to frame.bottom
            if (abs(p.x - x.second) < reach) add(x.first)
            if (abs(p.y - y.second) < reach) add(y.first)
        }
        return hit.ifEmpty { if (frame.contains(p.x, p.y)) Edge.entries.toSet() else emptySet() }
    }

    private fun moveFrame(dx: Float, dy: Float) {
        if (edges.size == 4) {
            frame.offset(dx.coerceIn(-frame.left, full.right - frame.right), dy.coerceIn(-frame.top, full.bottom - frame.bottom))
        } else {
            val min = minOf(MIN_CROP_DP * density, full.width(), full.height())
            if (Edge.LEFT in edges) frame.left = (frame.left + dx).coerceIn(0f, frame.right - min)
            if (Edge.RIGHT in edges) frame.right = (frame.right + dx).coerceIn(frame.left + min, full.right)
            if (Edge.TOP in edges) frame.top = (frame.top + dy).coerceIn(0f, frame.bottom - min)
            if (Edge.BOTTOM in edges) frame.bottom = (frame.bottom + dy).coerceIn(frame.top + min, full.bottom)
        }
        onChanged()
    }

    private fun trackFingers(e: MotionEvent) {
        span = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
        focus = PointF((e.getX(0) + e.getX(1)) / 2, (e.getY(0) + e.getY(1)) / 2)
    }

    private fun pinch(e: MotionEvent) {
        if (e.pointerCount < 2) return
        val before = span
        val from = focus
        trackFingers(e)
        if (before == 0f) return
        val old = zoom.mapRadius(1f)
        val factor = (old * span / before).coerceIn(1f, MAX_ZOOM) / old
        zoom.postTranslate(focus.x - from.x, focus.y - from.y)
        zoom.postScale(factor, factor, focus.x, focus.y)
        val box = RectF(0f, 0f, width.toFloat(), height.toFloat()).also(zoom::mapRect)
        zoom.postTranslate(
            minOf(0f, -box.left) + maxOf(0f, width - box.right),
            minOf(0f, -box.top) + maxOf(0f, height - box.bottom)
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = zoom.reset()

    private companion object {
        const val MIN_CROP_DP = 40
        const val MAX_ZOOM = 8f
        const val BLUE = 0xFF0A84FF.toInt()
    }
}
