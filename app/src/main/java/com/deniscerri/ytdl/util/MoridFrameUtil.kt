package com.deniscerri.ytdl.util

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.deniscerri.ytdl.core.RuntimeManager
import com.deniscerri.ytdl.core.models.YTDLRequest
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Morid: saves one frame of a video at the best quality the site offers (up to 4K).
 * yt-dlp picks the best video-only stream, then ffmpeg grabs the exact frame from it
 * without downloading the whole video. The PNG goes to Pictures/Morid.
 */
object MoridFrameUtil {

    data class Frame(val uri: Uri?, val path: String, val width: Int, val height: Int)

    // Best first. AV1 and HDR are tried after plain streams, so colours stay right
    // and the phone's ffmpeg can always decode the frame.
    private val formatChoices = listOf(
        "bv*[height<=2160][vcodec!^=av01][dynamic_range!^=HDR]",
        "bv*[height<=2160][dynamic_range!^=HDR]",
        "bv*[height<=2160]",
        "b"
    )

    fun capture(context: Context, url: String, positionMs: Long, title: String): Frame {
        val runtime = RuntimeManager.getInstance()
        runtime.init(context.applicationContext)
        val ffmpeg = runtime.ffmpegLocation.executable.absolutePath
        var lastError: Throwable? = null

        for (format in formatChoices) {
            val out = File(context.cacheDir, "morid_frame_${System.currentTimeMillis()}.png")
            try {
                val request = YTDLRequest(url)
                    .addOption("-f", format)
                    .addOption("-j")
                    .addOption("--no-playlist")
                    .addOption("--no-warnings")
                val info = runtime.execute(request)
                val jsonLine = info.out.lines().firstOrNull { it.trim().startsWith("{") } ?: continue
                val json = JSONObject(jsonLine)
                val streamUrl = json.optString("url")
                if (streamUrl.isBlank()) continue

                val cmd = mutableListOf(ffmpeg, "-hide_banner", "-loglevel", "error", "-y")
                json.optJSONObject("http_headers")?.let { h ->
                    val headers = h.keys().asSequence().joinToString("") { k -> "$k: ${h.optString(k)}\r\n" }
                    if (headers.isNotBlank()) { cmd += "-headers"; cmd += headers }
                }
                cmd += listOf(
                    "-ss", String.format(Locale.US, "%.3f", positionMs / 1000.0),
                    "-i", streamUrl,
                    "-frames:v", "1", "-update", "1",
                    out.absolutePath
                )
                runtime.executeImpl(cmd, redirectErrorStream = true)
                if (!out.exists() || out.length() == 0L) continue

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(out.absolutePath, bounds)
                if (bounds.outWidth <= 0) continue

                val name = buildName(title, positionMs)
                val saved = saveToGallery(context, out, name)
                return Frame(saved.first, saved.second, bounds.outWidth, bounds.outHeight)
            } catch (e: Throwable) {
                lastError = e
            } finally {
                out.delete()
            }
        }
        throw lastError ?: Exception("no frame")
    }

    private fun buildName(title: String, positionMs: Long): String {
        val clean = title.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), " ").trim().take(60).ifBlank { "frame" }
        val total = positionMs / 1000
        val stamp = String.format(Locale.US, "%02d-%02d-%02d.%03d", total / 3600, (total / 60) % 60, total % 60, positionMs % 1000)
        return "$clean $stamp.png"
    }

    private fun saveToGallery(context: Context, file: File, name: String): Pair<Uri?, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Morid")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw Exception("gallery refused the file")
            resolver.openOutputStream(uri)?.use { o -> file.inputStream().use { it.copyTo(o) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri to (Environment.DIRECTORY_PICTURES + "/Morid/" + name)
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Morid").apply { mkdirs() }
            val target = File(dir, name)
            file.copyTo(target, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf("image/png"), null)
            return Uri.fromFile(target) to target.absolutePath
        }
    }
}
