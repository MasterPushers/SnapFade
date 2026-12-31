package app.snapfade

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import java.io.File

/** Annotates a cached shot, then puts the result back on the clipboard. */
class EditActivity : Activity() {

    private lateinit var markup: MarkupView
    private val hint get() = findViewById<TextView>(R.id.hint)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val file = File(Shots.dir(this), intent.getStringExtra(EXTRA_NAME)!!)
        // the shot may have expired while the popup or list was still open
        val bitmap = BitmapFactory.decodeFile(file.path) ?: return finish()

        setContentView(R.layout.activity_edit)
        markup = MarkupView(this, bitmap)
        findViewById<ViewGroup>(R.id.canvas).addView(markup, 0)
        markup.onChanged = ::refresh
        markup.onTouched = { hint.visibility = View.GONE }
        markup.askText = ::askText
        markup.onSelection = ::placeDelete

        val tools = findViewById<ViewGroup>(R.id.tools)
        for (tool in Tool.entries) {
            val button = layoutInflater.inflate(R.layout.edit_tool, tools, false) as TextView
            button.setText(tool.label)
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(0, tool.icon, 0, 0)
            button.tag = tool
            button.setOnClickListener { pick(tool) }
            tools.addView(button)
        }

        val colors = findViewById<ViewGroup>(R.id.colors)
        for ((color, name) in COLORS) {
            val dot = layoutInflater.inflate(R.layout.edit_color, colors, false) as FrameLayout
            dot.getChildAt(0).background.setTint(color)
            dot.contentDescription = getString(name)
            dot.tag = color
            dot.setOnClickListener { markup.setColor(color) }
            colors.addView(dot)
        }

        findViewById<SeekBar>(R.id.size).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) markup.setSize(progress / 100f)
            }
            override fun onStartTrackingTouch(bar: SeekBar) { markup.showSize = true }
            override fun onStopTrackingTouch(bar: SeekBar) { markup.showSize = false }
        })

        findViewById<View>(R.id.apply_crop).setOnClickListener { pick(Tool.PEN) }
        findViewById<View>(R.id.undo).setOnClickListener { markup.undo() }
        findViewById<View>(R.id.redo).setOnClickListener { markup.redo() }
        findViewById<View>(R.id.delete).setOnClickListener { markup.delete() }
        findViewById<View>(R.id.close).setOnClickListener { leave() }
        findViewById<View>(R.id.done).setOnClickListener {
            save(markup.render(), file)
            Shots.copyToClipboard(this, file)
            Shots.scheduleExpiry(this, file)
            ShotService.showPopup(this, file)
            finish()
        }
        pick(Tool.PEN)
    }

    private fun pick(tool: Tool) {
        markup.tool = tool
        hint.setText(tool.hint)
        hint.visibility = View.VISIBLE
    }

    private fun refresh() {
        val tool = markup.tool
        val tools = findViewById<ViewGroup>(R.id.tools)
        for (i in 0 until tools.childCount) tools.getChildAt(i).run { isSelected = tag == tool }
        val colors = findViewById<ViewGroup>(R.id.colors)
        for (i in 0 until colors.childCount) colors.getChildAt(i).run { isSelected = tag == tool.color }

        findViewById<View>(R.id.options).visibility = if (tool == Tool.CROP) View.GONE else View.VISIBLE
        findViewById<View>(R.id.crop_options).visibility = if (tool == Tool.CROP) View.VISIBLE else View.GONE
        colors.visibility = if (tool == Tool.MOSAIC) View.GONE else View.VISIBLE
        findViewById<SeekBar>(R.id.size).progress = (tool.size * 100).toInt()
        findViewById<View>(R.id.size_label).visibility = if (tool == Tool.MOSAIC) View.VISIBLE else View.GONE
        val icon = when (tool) {
            Tool.MOSAIC -> R.drawable.ic_block
            Tool.TEXT -> R.drawable.ic_letter
            else -> R.drawable.ic_circle
        }
        findViewById<ImageView>(R.id.small).setImageResource(icon)
        findViewById<ImageView>(R.id.large).setImageResource(icon)

        findViewById<View>(R.id.undo).setActive(markup.canUndo)
        findViewById<View>(R.id.redo).setActive(markup.canRedo)
        findViewById<View>(R.id.done).visibility = if (tool == Tool.CROP) View.INVISIBLE else View.VISIBLE
    }

    /** Above the selected shape, below it, or in the corner when neither fits. */
    private fun placeDelete(shape: RectF?) {
        val button = findViewById<View>(R.id.delete)
        button.visibility = if (shape == null) View.INVISIBLE else View.VISIBLE
        if (shape == null) return
        val gap = 14 * resources.displayMetrics.density
        val above = shape.top - gap - button.height
        val below = shape.bottom + gap
        val right = (markup.width - button.width).toFloat()
        val fits = above >= 0 || below + button.height <= markup.height
        button.x = if (fits) (shape.centerX() - button.width / 2).coerceIn(0f, right) else right
        button.y = if (above >= 0) above else if (fits) below else 0f
    }

    private fun View.setActive(on: Boolean) {
        isEnabled = on
        alpha = if (on) 1f else 0.3f
    }

    private fun askText(current: String, done: (String) -> Unit) {
        val input = layoutInflater.inflate(R.layout.edit_text, null)
        val field = input.findViewById<EditText>(R.id.field)
        field.append(current)
        val dialog = AlertDialog.Builder(this)
            .setView(input)
            .setPositiveButton(if (current.isEmpty()) R.string.add else R.string.change) { _, _ -> done(field.text.toString()) }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.window!!.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        field.requestFocus()
    }

    private fun leave() {
        if (markup.tool == Tool.CROP) {
            markup.cancelCrop()
            return pick(Tool.PEN)
        }
        if (!markup.canUndo) return finish()
        AlertDialog.Builder(this)
            .setMessage(R.string.discard_question)
            .setPositiveButton(R.string.discard) { _, _ -> finish() }
            .setNegativeButton(R.string.keep_editing, null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = leave()

    private fun save(bitmap: Bitmap, file: File) {
        val format = if (file.extension.equals("png", true)) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val tmp = File(cacheDir, "edit.tmp")
        tmp.outputStream().use { check(bitmap.compress(format, 95, it)) }
        check(tmp.renameTo(file))
    }

    companion object {
        const val EXTRA_NAME = "name"
        private val COLORS = listOf(
            RED to R.string.red, YELLOW to R.string.yellow, 0xFF34C759.toInt() to R.string.green,
            0xFF0A84FF.toInt() to R.string.blue, 0xFFFFFFFF.toInt() to R.string.white, 0xFF000000.toInt() to R.string.black
        )
    }
}
