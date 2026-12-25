package com.deniscerri.ytdl.work

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.deniscerri.ytdl.R
import com.deniscerri.ytdl.core.packages.PackageBase.Companion.sharedClient
import com.deniscerri.ytdl.util.NotificationUtil
import com.deniscerri.ytdl.util.UpdateUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Morid: downloads an app update in the background, so it goes on when the app is closed or the
 * screen turns off. It shows its progress as a notification, resumes a cut download where it stopped,
 * checks the file (same app, same signing key, newer version) and then offers the install.
 */
class MoridUpdateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    companion object {
        const val UNIQUE_NAME = "morid_app_update"
        const val KEY_URL = "url"
        const val KEY_TAG = "tag"
        const val KEY_FILE = "file"
        const val KEY_PROGRESS = "progress"
        const val KEY_ERROR = "error"
        private const val PROGRESS_ID = 7301
        private const val READY_ID = 7302

        fun start(context: Context, url: String, tag: String): java.util.UUID {
            val request = OneTimeWorkRequestBuilder<MoridUpdateWorker>()
                .setInputData(workDataOf(KEY_URL to url, KEY_TAG to tag))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.REPLACE, request)
            return request.id
        }

        fun installIntent(context: Context, file: File): Intent {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    private fun progressNotification(tag: String, percent: Int) =
        NotificationCompat.Builder(applicationContext, NotificationUtil.DOWNLOAD_WORKER_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_update_app)
            .setContentTitle(applicationContext.getString(R.string.morid_update_downloading, tag))
            .setContentText("$percent%")
            .setProgress(100, percent, percent <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    private fun foreground(tag: String, percent: Int): ForegroundInfo {
        val n = progressNotification(tag, percent)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(PROGRESS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(PROGRESS_ID, n)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foreground(inputData.getString(KEY_TAG) ?: "", 0)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val url = inputData.getString(KEY_URL) ?: return@withContext Result.failure()
        val tag = inputData.getString(KEY_TAG) ?: ""
        val ctx = applicationContext
        val updateUtil = UpdateUtil(ctx)

        if (!url.startsWith(UpdateUtil.TRUSTED_DOWNLOAD_PREFIX)) {
            return@withContext Result.failure(workDataOf(KEY_ERROR to ctx.getString(R.string.morid_update_untrusted)))
        }
        runCatching { setForeground(foreground(tag, 0)) }

        // the app's private folder: no other app can swap the file between the check and the install
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.filter { !it.name.startsWith(url.substringAfterLast("/").replace(Regex("[^A-Za-z0-9._-]"), "_")) }?.forEach { it.delete() }
        val name = url.substringAfterLast("/").replace(Regex("[^A-Za-z0-9._-]"), "_")
        val part = File(dir, "$name.part")
        val done = File(dir, name)

        try {
            if (!done.exists()) {
                // resume from where an earlier try stopped
                val already = if (part.exists()) part.length() else 0L
                val request = Request.Builder().url(url).apply {
                    if (already > 0) header("Range", "bytes=$already-")
                }.build()
                sharedClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext if (response.code in 500..599 || response.code == 429) Result.retry()
                        else Result.failure(workDataOf(KEY_ERROR to ctx.getString(R.string.errored)))
                    }
                    val resumed = response.code == 206 && already > 0
                    val body = response.body
                    val total = if (resumed) already + body.contentLength() else body.contentLength()
                    var written = if (resumed) already else 0L
                    var lastPercent = -1
                    body.byteStream().use { input ->
                        FileOutputStream(part, resumed).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                if (isStopped) return@withContext Result.retry()
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                written += read
                                if (total > 0) {
                                    val percent = ((written * 100) / total).toInt()
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        setProgress(workDataOf(KEY_PROGRESS to percent))
                                        runCatching { setForeground(foreground(tag, percent)) }
                                    }
                                }
                            }
                        }
                    }
                }
                if (!part.renameTo(done)) return@withContext Result.retry()
            }

            // same checks as before any install: same app, same signing key, newer version
            val problem = updateUtil.verifyUpdateApk(done)
            if (problem != null) {
                done.delete()
                return@withContext Result.failure(workDataOf(KEY_ERROR to problem))
            }

            showReady(tag, done)
            Result.success(workDataOf(KEY_FILE to done.absolutePath))
        } catch (e: Exception) {
            // network dropped or the screen turned off: try again later, keeping what was downloaded
            if (runAttemptCount < 8) Result.retry()
            else Result.failure(workDataOf(KEY_ERROR to (e.message ?: ctx.getString(R.string.errored))))
        }
    }

    private fun showReady(tag: String, file: File) {
        val ctx = applicationContext
        val pending = PendingIntent.getActivity(
            ctx, READY_ID, installIntent(ctx, file),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(ctx, NotificationUtil.DOWNLOAD_FINISHED_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_update_app)
            .setContentTitle(ctx.getString(R.string.morid_update_ready, tag))
            .setContentText(ctx.getString(R.string.morid_update_ready_tap))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        val allowed = Build.VERSION.SDK_INT < 33 ||
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (allowed) runCatching { NotificationManagerCompat.from(ctx).notify(READY_ID, n) }
    }
}
