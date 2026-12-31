package app.snapfade

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore.Images.Media
import android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs

object Shots {
    const val CLIP_LABEL = "SnapFade"
    const val KEY_PATH = "path"
    private const val PREFS = "snapfade"
    private const val KEY_TTL = "ttl_hours"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_EDITING = "editing"
    private const val KEY_DELETE = "delete:"
    private const val KEY_OVERLAY_SEC = "overlay_sec"
    private const val KEY_OVERLAY_POS = "overlay_pos"
    private const val KEY_ALL_PHOTOS = "all_photos"
    const val DEFAULT_TTL_HOURS = 6
    val EXPIRY_OPTIONS = intArrayOf(1, 3, 6, 12, 24)
    const val DEFAULT_OVERLAY_SEC = 15
    val OVERLAY_OPTIONS = intArrayOf(6, 10, 15, 30, 0) // 0 = keep until dismissed
    const val POS_BOTTOM_LEFT = "BL"
    const val POS_BOTTOM_RIGHT = "BR"
    const val POS_TOP_LEFT = "TL"
    const val POS_TOP_RIGHT = "TR"
    val OVERLAY_POSITIONS = arrayOf(POS_BOTTOM_LEFT, POS_BOTTOM_RIGHT, POS_TOP_LEFT, POS_TOP_RIGHT)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun ttlMs(ctx: Context): Long = TimeUnit.HOURS.toMillis(getTtlHours(ctx).toLong())

    fun getTtlHours(ctx: Context): Int = prefs(ctx).getInt(KEY_TTL, DEFAULT_TTL_HOURS)

    fun setTtlHours(ctx: Context, hours: Int) = prefs(ctx).edit().putInt(KEY_TTL, hours).apply()

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()

    fun getOverlaySec(ctx: Context): Int = prefs(ctx).getInt(KEY_OVERLAY_SEC, DEFAULT_OVERLAY_SEC)

    fun setOverlaySec(ctx: Context, sec: Int) = prefs(ctx).edit().putInt(KEY_OVERLAY_SEC, sec).apply()

    fun overlayMs(ctx: Context): Long = getOverlaySec(ctx) * 1000L

    fun getOverlayPos(ctx: Context): String =
        prefs(ctx).getString(KEY_OVERLAY_POS, POS_BOTTOM_RIGHT) ?: POS_BOTTOM_RIGHT

    fun setOverlayPos(ctx: Context, pos: String) = prefs(ctx).edit().putString(KEY_OVERLAY_POS, pos).apply()

    fun isAllPhotos(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ALL_PHOTOS, false)

    fun setAllPhotos(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(KEY_ALL_PHOTOS, on).apply()

    // read as UTC whatever the phone's zone is: a formatter keeps the zone it was built in, the phone may not
    private val stamp = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
        isLenient = false
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /** The capture time in a media filename, digits only. */
    private fun digits(name: String) = name.filter(Char::isDigit).take(14)

    /**
     * True when the capture time in a file's name is not the time its gallery row was created:
     * an old file that a file manager, sync or restore has just copied, not a new capture.
     * OEMs write the name in local time or UTC, so any whole quarter-hour offset counts as a match.
     * A name without a timestamp cannot be judged and passes.
     */
    fun isStale(name: String, addedSec: Long): Boolean {
        val shot = runCatching { stamp.parse(digits(name)) }.getOrNull() ?: return false
        val lag = addedSec - shot.time / 1000
        return abs(lag) > 15 * 3600 || Math.floorMod(lag + 20, 900L) > 120
    }

    /**
     * True for what an editor saved from the shot last handed to it by [edit]: editors keep the
     * capture time in the name ("..._edited", "...~2"), so the result looks stale and is ours anyway.
     */
    fun isOwnEdit(ctx: Context, name: String) = digits(name) == prefs(ctx).getString(KEY_EDITING, null)

    /** Gallery rows whose delayed delete has not run yet, by shot name. On disk so they survive the process. */
    fun pendingDeletes(ctx: Context): Map<String, Uri> = prefs(ctx).all
        .filterKeys { it.startsWith(KEY_DELETE) }
        .map { (k, v) -> k.removePrefix(KEY_DELETE) to Uri.parse(v.toString()) }.toMap()

    /** commit, not apply: a Save that is lost with the process would be deleted on the next start. */
    fun setPendingDelete(ctx: Context, name: String, src: Uri?) = prefs(ctx).edit()
        .apply { if (src == null) remove(KEY_DELETE + name) else putString(KEY_DELETE + name, src.toString()) }
        .commit()

    fun dir(ctx: Context): File = File(ctx.cacheDir, "shots").apply { mkdirs() }

    fun all(ctx: Context): List<File> =
        dir(ctx).listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun msLeft(ctx: Context, f: File): Long = f.lastModified() + ttlMs(ctx) - System.currentTimeMillis()

    fun sweep(ctx: Context) = all(ctx).filter { msLeft(ctx, it) <= 0 }.forEach { it.delete() }

    fun timeLeft(ctx: Context, f: File): String {
        val m = (msLeft(ctx, f) / 60_000).coerceAtLeast(0)
        return ctx.getString(R.string.time_left, m / 60, m % 60)
    }

    fun uri(ctx: Context, f: File): Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)

    fun remove(ctx: Context, f: File) {
        val cm = ctx.getSystemService(ClipboardManager::class.java)
        if (cm.primaryClip?.getItemAt(0)?.uri == uri(ctx, f)) cm.clearPrimaryClip()
        f.delete()
        WorkManager.getInstance(ctx).cancelUniqueWork(f.name)
    }

    fun copyToClipboard(ctx: Context, f: File) {
        val uri = uri(ctx, f)
        for (p in listOf("com.android.systemui", "android")) {
            runCatching { ctx.grantUriPermission(p, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        ctx.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newUri(ctx.contentResolver, CLIP_LABEL, uri))
    }

    /** Android 13+ shows its own "Copied" chip on setPrimaryClip; only toast below that. */
    fun toastCopied(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(ctx, R.string.copied, Toast.LENGTH_SHORT).show()
        }
    }

    private fun mime(f: File): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension) ?: "image/png"

    fun share(ctx: Context, f: File) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime(f)
            putExtra(Intent.EXTRA_STREAM, uri(ctx, f))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /**
     * Opens the shot in an image editor (crop, markup). The gallery copy is gone by now, so the
     * OEM screenshot preview's own Edit button has nothing to open; this is the replacement.
     * Read-only grant on purpose: with write access Pixel Markup truncates the file on open
     * (0 bytes, blank canvas). Editors save their result as a new gallery file instead; if it
     * lands in the Screenshots folder the observer picks it up as a fresh temporary shot.
     */
    fun edit(ctx: Context, f: File) {
        prefs(ctx).edit().putString(KEY_EDITING, digits(f.name)).apply()
        val intent = Intent(Intent.ACTION_EDIT).apply {
            setDataAndType(uri(ctx, f), mime(f))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun scheduleExpiry(ctx: Context, f: File) {
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            f.name, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ExpireWorker>()
                .setInitialDelay(ttlMs(ctx), TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(KEY_PATH to f.path))
                .build()
        )
    }

    fun saveToGallery(ctx: Context, f: File) {
        val values = ContentValues().apply {
            put(Media.DISPLAY_NAME, f.name)
            put(Media.MIME_TYPE, mime(f))
            put(Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Screenshots")
            put(Media.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(Media.getContentUri(VOLUME_EXTERNAL_PRIMARY), values) ?: return
        resolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
        values.clear()
        values.put(Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    }
}
