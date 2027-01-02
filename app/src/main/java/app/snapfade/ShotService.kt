package app.snapfade

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore.Images.Media
import android.provider.MediaStore.VOLUME_EXTERNAL
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import java.io.File

/**
 * Foreground service that watches MediaStore: when the system screenshot lands, copies it to
 * the app cache, puts it on the clipboard, deletes it from the gallery, shows the Save popup.
 */
class ShotService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var overlay: View? = null
    private val seen = HashSet<Long>()
    private val pendingDeletes = HashMap<String, Runnable>()
    private var pendingCopy: Runnable? = null
    private var countdownRunnable: Runnable? = null
    private var savedName: String? = null
    private val wm by lazy { getSystemService(WindowManager::class.java) }
    private val images: Uri = Media.getContentUri(VOLUME_EXTERNAL) // every volume: screenshots may be saved to an SD card
    private val dismissRunnable = Runnable { removeOverlay() }

    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) = onMediaChanged()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, notification())
        // deletes that were still waiting when the process died; a shot we no longer hold stays where it is
        Shots.pendingDeletes(this).forEach { (name, src) ->
            if (File(Shots.dir(this), name).exists()) runCatching { contentResolver.delete(src, null, null) }
            Shots.setPendingDelete(this, name, null)
        }
        contentResolver.registerContentObserver(images, true, observer)
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY

    override fun onDestroy() {
        running = false
        contentResolver.unregisterContentObserver(observer)
        cancelPendingCopy()
        // turning off must not strand shots in the gallery
        pendingDeletes.values.toList().forEach { handler.removeCallbacks(it); it.run() }
        removeOverlay()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.deleteNotificationChannel("service") // v0.3 pre-release channel at IMPORTANCE_LOW
        // MIN: no status-bar icon, collapsed into the shade's silent section
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_MIN)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_text))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun onMediaChanged() {
        if (!Environment.isExternalStorageManager()) return // need All files access to delete
        val since = System.currentTimeMillis() / 1000 - 20
        contentResolver.query(
            images,
            arrayOf(Media._ID, Media.DISPLAY_NAME, Media.OWNER_PACKAGE_NAME, Media.DATE_ADDED),
            "${Media.DATE_ADDED} >= ? AND (${Media.RELATIVE_PATH} LIKE '%Screenshot%' OR ${Media.DISPLAY_NAME} LIKE 'Screenshot%')",
            arrayOf(since.toString()),
            "${Media.DATE_ADDED} DESC, ${Media._ID} DESC"
        )?.use { c ->
            if (!c.moveToFirst()) return
            val id = c.getLong(0)
            val name = c.getString(1)
            if (c.getString(2) == packageName || name == savedName || !seen.add(id)) return // our own Save, or seen
            // an old image pasted by a file manager is not a capture, unless it is what an editor saved from Edit
            if (Shots.isStale(name, c.getLong(3)) && !Shots.isOwnEdit(this, name)) return
            if (!grab(ContentUris.withAppendedId(images, id), name)) seen.remove(id) // look again on its next change
        }
    }

    /** False while there is nothing to read: some apps add the gallery row before they write the file. */
    private fun copy(src: Uri, file: File): Boolean {
        val tmp = File(cacheDir, "grab.tmp") // not straight into the shot: a failed read must not wipe one we hold
        val n = runCatching {
            contentResolver.openInputStream(src)?.use { i -> tmp.outputStream().use { i.copyTo(it) } }
        }.getOrNull() ?: 0
        return n > 0 && tmp.renameTo(file)
    }

    /** False when the row is not readable yet; it is looked at again on its next change. */
    private fun grab(src: Uri, name: String): Boolean {
        Shots.sweep(this)
        val file = File(Shots.dir(this), name)
        if (!copy(src, file)) return false
        // other apps are handed the gallery file and read it back (on-screen translation, Pixel Capture more),
        // so it outlives the grab for DELETE_DELAY_MS
        val delete = Runnable {
            pendingDeletes.remove(name)
            // a different size by now: it was still being written at the grab, or edited in place. Keep the final one.
            val size = runCatching { contentResolver.openFileDescriptor(src, "r")?.use { it.statSize } }.getOrNull()
            if (file.exists() && size != null && size != file.length()) copy(src, file)
            runCatching { contentResolver.delete(src, null, null) }
            Shots.setPendingDelete(this, name, null)
        }
        pendingDeletes[name] = delete
        Shots.setPendingDelete(this, name, src) // on disk too: the process can die inside the delay
        handler.postDelayed(delete, DELETE_DELAY_MS)
        Shots.scheduleExpiry(this, file)

        // Delay clipboard copy by COPY_DELAY_SEC so OEM screenshot UIs (e.g. Nothing OS, Pixel)
        // aren't immediately dismissed by Android's clipboard chip; a newer capture (long screenshot)
        // cancels the earlier shot's pending copy and starts its own countdown.
        cancelPendingCopy()
        val copy = Runnable {
            pendingCopy = null
            countdownRunnable?.let { handler.removeCallbacks(it) }
            countdownRunnable = null
            Shots.copyToClipboard(this, file)
            overlay?.findViewById<android.widget.TextView>(R.id.label)?.setText(R.string.copied_short)
        }
        pendingCopy = copy
        handler.postDelayed(copy, COPY_DELAY_SEC * 1000L)
        showOverlay(file)
        return true
    }

    private fun cancelPendingCopy() {
        pendingCopy?.let { handler.removeCallbacks(it) }
        pendingCopy = null
        countdownRunnable?.let { handler.removeCallbacks(it) }
        countdownRunnable = null
    }

    private fun showOverlay(file: File) {
        removeOverlay()
        if (!Settings.canDrawOverlays(this)) return Shots.toastCopied(this)

        val view = LayoutInflater.from(this).inflate(R.layout.overlay_shot, null)
        val label = view.findViewById<android.widget.TextView>(R.id.label)
        var remaining = COPY_DELAY_SEC
        label.text = getString(R.string.copy_countdown, remaining)
        label.setOnClickListener {
            cancelPendingCopy()
            Shots.copyToClipboard(this, file)
            label.setText(R.string.copied_short)
        }
        val tick = object : Runnable {
            override fun run() {
                remaining--
                if (remaining > 0 && overlay === view && pendingCopy != null) {
                    label.text = getString(R.string.copy_countdown, remaining)
                    handler.postDelayed(this, 1_000L)
                }
            }
        }
        countdownRunnable = tick
        handler.postDelayed(tick, 1_000L)

        view.findViewById<View>(R.id.save).setOnClickListener {
            // still in the gallery during the delete delay: leaving it there is the save
            pendingDeletes.remove(file.name)?.let {
                handler.removeCallbacks(it)
                Shots.setPendingDelete(this, file.name, null)
            } ?: saveToGallery(file)
            toast(getString(R.string.saved))
            removeOverlay()
        }
        view.findViewById<View>(R.id.edit).setOnClickListener {
            cancelPendingCopy()
            Shots.edit(this, file)
            removeOverlay()
        }
        view.findViewById<View>(R.id.share).setOnClickListener {
            cancelPendingCopy()
            Shots.share(this, file)
            removeOverlay()
        }
        view.findViewById<View>(R.id.dismiss).setOnClickListener { removeOverlay() }

        val pos = Shots.getOverlayPos(this)
        val isTop = pos == Shots.POS_TOP_LEFT || pos == Shots.POS_TOP_RIGHT
        val isLeft = pos == Shots.POS_BOTTOM_LEFT || pos == Shots.POS_TOP_LEFT
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            // Explicit LEFT/RIGHT (not END/START) so RTL locales never flip or misplace the popup
            gravity = (if (isTop) Gravity.TOP else Gravity.BOTTOM) or
                (if (isLeft) Gravity.LEFT else Gravity.RIGHT)
            val d = resources.displayMetrics.density
            x = (OVERLAY_EDGE_DP * d).toInt()
            y = ((if (isTop) OVERLAY_TOP_DP else OVERLAY_BOTTOM_DP) * d).toInt()
        }
        if (runCatching { wm.addView(view, lp) }.isFailure) return Shots.toastCopied(this)
        overlay = view
        val delayMs = Shots.overlayMs(this)
        if (delayMs > 0) handler.postDelayed(dismissRunnable, delayMs)
    }

    private fun removeOverlay() {
        handler.removeCallbacks(dismissRunnable)
        countdownRunnable?.let { handler.removeCallbacks(it) }
        countdownRunnable = null
        overlay?.let { runCatching { wm.removeView(it) } }
        overlay = null
    }

    /** Owner is us, so the observer skips it; savedName is a belt-and-braces guard. */
    private fun saveToGallery(file: File) {
        savedName = file.name
        Shots.saveToGallery(this, file)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        const val COPY_DELAY_SEC = 6
        const val DELETE_DELAY_MS = 10_000L
        const val OVERLAY_BOTTOM_DP = 110
        const val OVERLAY_TOP_DP = 56
        const val OVERLAY_EDGE_DP = 16
        private const val CHANNEL = "quiet"
        private const val NOTIF_ID = 1

        @Volatile var running = false
            private set

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, ShotService::class.java))
        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, ShotService::class.java))
    }
}
