package com.deniscerri.ytdl.util

import android.content.ContentValues
import android.content.Context
import android.util.Log
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.deniscerri.ytdl.core.RuntimeManager
import com.deniscerri.ytdl.database.DBManager
import com.deniscerri.ytdl.util.extractors.ytdlp.YTDLPUtil
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Morid: saves one frame of a video at the best quality the site offers (up to 4K).
 * yt-dlp picks the best video-only stream, then ffmpeg grabs the exact frame from it
 * without downloading the whole video. The PNG goes to Pictures/Morid.
 */
object MoridFrameUtil {

    data class Frame(val uri: Uri?, val path: String, val width: Int, val height: Int, val bytes: Long = 0)

    // Best first. AV1 and HDR are tried after plain streams, so colours stay right
    // and the phone's ffmpeg can always decode the frame.
    private val formatChoices = listOf(
        "bv*[height<=2160][vcodec!^=av01][dynamic_range!^=HDR]",
        "bv*[height<=2160][dynamic_range!^=HDR]",
        "bv*[height<=2160]",
        "b"
    )

    /** Stages shown to the user while saving */
    enum class Stage { FINDING_QUALITY, GRABBING_FRAME, SAVING }

    class TimeoutException : Exception()

    private const val TAG = "MoridFrame"
    private const val STEP_TIMEOUT_MS = 90_000L

    /** Runs [block] on its own thread; past the timeout the process [id] is killed and a TimeoutException thrown */
    private fun <T> withProcessTimeout(id: String, block: () -> T): T {
        val runtime = RuntimeManager.getInstance()
        val result = java.util.concurrent.atomic.AtomicReference<Result<T>>()
        val worker = Thread { result.set(runCatching(block)) }
        worker.start()
        worker.join(STEP_TIMEOUT_MS)
        if (worker.isAlive) {
            runCatching { runtime.destroyProcessById(id) }
            worker.join(3000)
            throw TimeoutException()
        }
        return result.get().getOrThrow()
    }

    fun capture(context: Context, url: String, positionMs: Long, title: String, onStage: (Stage) -> Unit = {}): Frame {
        val runtime = RuntimeManager.getInstance()
        runtime.init(context.applicationContext)
        val ffmpeg = runtime.ffmpegLocation.executable.absolutePath
        val ytdlp = YTDLPUtil(context, DBManager.getInstance(context).commandTemplateDao)
        var lastError: Throwable? = null

        // one yt-dlp run with every choice as a fallback chain ("a/b/c"), instead of one run per choice
        val format = formatChoices.joinToString("/")
        run {
            val out = File(context.cacheDir, "morid_frame_${System.currentTimeMillis()}.png")
            try {
                onStage(Stage.FINDING_QUALITY)
                val t0 = System.currentTimeMillis()
                val infoId = "morid_frame_info_${System.nanoTime()}"
                val info = withProcessTimeout(infoId) {
                    runtime.execute(ytdlp.buildFrameStreamRequest(url, format), infoId)
                }
                Log.i(TAG, "quality lookup finished in ${System.currentTimeMillis() - t0} ms, exit ${info.exitCode}")
                val jsonLine = info.out.lines().firstOrNull { it.trim().startsWith("{") }
                    ?: throw Exception(info.err.lines().lastOrNull { it.isNotBlank() } ?: "no stream")
                val json = JSONObject(jsonLine)
                val streamUrl = json.optString("url")
                if (streamUrl.isBlank()) throw Exception("no stream url")

                onStage(Stage.GRABBING_FRAME)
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
                val ffId = "morid_frame_ff_${System.nanoTime()}"
                val t1 = System.currentTimeMillis()
                val ff = withProcessTimeout(ffId) { runtime.executeImpl(cmd, ffId, redirectErrorStream = false) }
                Log.i(TAG, "frame grab finished in ${System.currentTimeMillis() - t1} ms, exit ${ff.exitCode}")
                if (!out.exists() || out.length() == 0L) throw Exception(ff.err.lines().lastOrNull { it.isNotBlank() } ?: "no frame")

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(out.absolutePath, bounds)
                if (bounds.outWidth <= 0) throw Exception("unreadable frame")

                onStage(Stage.SAVING)
                val name = buildName(title, positionMs)
                val saved = saveToGallery(context, out, name)
                return Frame(saved.first, saved.second, bounds.outWidth, bounds.outHeight, out.length())
            } catch (e: TimeoutException) {
                Log.w(TAG, "frame save stopped after the time limit")
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "frame save failed: ${e.javaClass.simpleName} ${e.message?.replace(Regex("https?://\\S+"), "<link>")?.takeLast(300)}")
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
