package com.deniscerri.ytdl.util

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.preference.PreferenceManager
import com.deniscerri.ytdl.BuildConfig
import com.deniscerri.ytdl.R
import com.deniscerri.ytdl.core.RuntimeManager
import com.deniscerri.ytdl.core.models.YTDLRequest
import com.deniscerri.ytdl.core.packages.PackageBase.Companion.sharedClient
import com.deniscerri.ytdl.database.models.GithubRelease
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.cancellation.CancellationException


class UpdateUtil(var context: Context) {
    private val tag = "UpdateUtil"
    private val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    private val channelMap = mapOf(
        Pair<String, RuntimeManager.UpdateChannel>("stable", RuntimeManager.UpdateChannel.STABLE),
        Pair<String, RuntimeManager.UpdateChannel>("nightly", RuntimeManager.UpdateChannel.NIGHTLY),
        Pair<String, RuntimeManager.UpdateChannel>("master", RuntimeManager.UpdateChannel.MASTER)
    )

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun tryGetNewVersion() : Result<GithubRelease> {
        // Morid: updates come from Morid's own public release page (RELEASES_URL), never from the original app.
        // Android only installs an update signed with the same key, so a foreign file can't replace the app.
        try {
            val skippedVersions = sharedPreferences.getString("skip_updates", "")?.split(",")?.distinct()?.toMutableList() ?: mutableListOf()
            val res = fetchReleases()

            if (res.isEmpty()){
                return Result.failure(Error(context.getString(R.string.network_error)))
            }
            sharedPreferences.edit().putLong(APP_LAST_CHECK_KEY, System.currentTimeMillis()).apply()

            val v = findUpdate(res)

            if (v == null || skippedVersions.contains(v.tag_name)) {
                return Result.failure(Error(context.getString(R.string.you_are_in_latest_version)))
            }
            return Result.success(v)
        }catch (e: Exception){
            e.printStackTrace()
            return Result.failure(e)
        }
    }

    private fun parseVersion(tag: String): List<Int>? =
        tag.removePrefix("v").replace("-beta", "").split(".").map { it.toIntOrNull() ?: return null }

    /** Part by part, so 1.10.0 is newer than 1.9.1.1, and 1.9.1 equals 1.9.1.0 */
    private fun compareVersions(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }

    /** The release to offer from a newest first list, null if already on the latest */
    private fun findUpdate(releases: List<GithubRelease>): GithubRelease? {
        val useBeta = sharedPreferences.getBoolean("update_beta", false)
        val useNightly = sharedPreferences.getBoolean("update_nightly", false)

        if (useNightly) {
            // nightlies share the stable version name, so a nightly is new if it was published after this app was installed/updated
            val installedAt = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            return releases.firstOrNull { it.tag_name.startsWith("nightly-") }?.takeIf { it.published_at.time > installedAt }
        }

        val currentVersion = BuildConfig.VERSION_NAME

        val current = parseVersion(currentVersion) ?: return null
        fun GithubRelease.isNewer() = compareVersions(parseVersion(tag_name)!!, current) > 0
        // old beta tags aren't all flagged as pre-releases on GitHub, so check the name too
        fun GithubRelease.isPreRelease() = prerelease || tag_name.contains("beta", true)

        val versioned = releases.filter { parseVersion(it.tag_name) != null }
        val stable = versioned.firstOrNull { !it.isPreRelease() } ?: return null

        if (useBeta) {
            if (stable.isNewer()) return stable
            return (versioned.firstOrNull { it.isPreRelease() } ?: stable).takeIf { it.isNewer() }
        }

        //if current version is beta but wants to downgrade to stable, allow it
        if (currentVersion.contains("beta", true)) return stable
        return stable.takeIf { it.isNewer() }
    }

    private fun fetchReleases(): List<GithubRelease> {
        val conn: HttpURLConnection
        var json = listOf<GithubRelease>()
        try {
            conn = URL(RELEASES_URL).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 10000
            conn.readTimeout = 5000
            if (conn.responseCode < 300) {
                val myType = object : TypeToken<List<GithubRelease>>() {}.type
                json = Gson().fromJson(InputStreamReader(conn.inputStream), myType)
            }
            conn.disconnect()
        } catch (e: Exception) {
            Log.e(tag, e.toString())
        }
        return json
    }

    data class YTDLPUpdateResponse (
        val status: YTDLPUpdateStatus,
        val message: String = ""
    )

    enum class YTDLPUpdateStatus {
        DONE, ALREADY_UP_TO_DATE, PROCESSING, ERROR
    }

    suspend fun updateYTDL(c: String? = null) : YTDLPUpdateResponse =
        withContext(Dispatchers.IO){
            val sharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
            if (updatingYTDL) {
                return@withContext YTDLPUpdateResponse(YTDLPUpdateStatus.PROCESSING)
            }

            updatingYTDL = true

            try {
                val channel = if (c.isNullOrBlank()) sharedPreferences.getString("ytdlp_source", "nightly") else c

                val response = when(channel) {
                    "stable", "nightly", "master" -> {
                        val res = RuntimeManager.getInstance().updateYTDL(context, channelMap[channel]!!)
                        if (res != RuntimeManager.UpdateStatus.DONE) {
                            YTDLPUpdateResponse(YTDLPUpdateStatus.ALREADY_UP_TO_DATE)
                        }else {
                            val version = RuntimeManager.getInstance().version(context)
                            YTDLPUpdateResponse(YTDLPUpdateStatus.DONE, "Updated yt-dlp to ${channel}@${version}")
                        }
                    }
                    else -> {
                        val request = YTDLRequest(emptyList())
                        request.addOption("--update-to", "$channel")

                        val res = RuntimeManager.getInstance().execute(request)
                        val out = res.out.lines().last { it.isNotBlank() }

                        when {
                            out.contains("ERROR") -> YTDLPUpdateResponse(YTDLPUpdateStatus.ERROR, out)
                            out.contains("yt-dlp is up to date") -> YTDLPUpdateResponse(YTDLPUpdateStatus.ALREADY_UP_TO_DATE, out)
                            else -> YTDLPUpdateResponse(YTDLPUpdateStatus.DONE, out)
                        }
                    }
                }

                if (response.status == YTDLPUpdateStatus.DONE || response.status == YTDLPUpdateStatus.ALREADY_UP_TO_DATE) {
                    sharedPreferences.edit().putLong(YTDLP_LAST_CHECK_KEY, System.currentTimeMillis()).apply()
                }
                response
            } finally {
                updatingYTDL = false
            }
        }

    @SuppressLint("Range", "UnspecifiedRegisterReceiverFlag")
    suspend fun downloadReleaseApk(release: GithubRelease, onProgress: (Long) -> Unit) : Result<File> {
        return withContext(Dispatchers.IO) {
            try {
                val releaseVersion = release.assets.firstOrNull {
                    it.name.contains(Build.SUPPORTED_ABIS[0])
                    && !it.name.contains("fdroid")
                    && !it.name.contains("izzy")
                }!!
                // Morid: only files from Morid's own update page, over HTTPS
                if (!releaseVersion.browser_download_url.startsWith(TRUSTED_DOWNLOAD_PREFIX)) {
                    return@withContext Result.failure(Exception(context.getString(R.string.morid_update_untrusted)))
                }
                File(FileUtil.getDefaultApksPath()).mkdirs()
                val safeName = releaseVersion.browser_download_url.substringAfterLast("/").replace(Regex("[^A-Za-z0-9._-]"), "_")
                val tempApk = File(FileUtil.getDefaultApksPath(), safeName)

                //download
                val request = Request.Builder()
                    .url(releaseVersion.browser_download_url)
                    .build()

                val response = sharedClient.newCall(request).execute()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(Throwable(response.body.string()))
                }

                val body = response.body
                val totalBytes = body.contentLength()
                var bytesDownloaded = 0L

                body.byteStream().use { inputStream ->
                    tempApk.outputStream().use { outputStream ->
                        val buffer = ByteArray(8192) // 8KB buffer
                        var bytesRead: Int

                        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
                            if (!isActive) throw CancellationException("Download cancelled by user")

                            outputStream.write(buffer, 0, bytesRead)
                            bytesDownloaded += bytesRead

                            // Calculate percentage
                            if (totalBytes > 0) onProgress((bytesDownloaded * 100) / totalBytes)
                        }
                    }
                }

                // Morid: before the installer opens, the file must be this same app, signed with this
                // same key, and newer than what is installed. Anything else is deleted.
                val problem = verifyUpdateApk(tempApk)
                if (problem != null) {
                    tempApk.delete()
                    return@withContext Result.failure(Exception(problem))
                }
                Result.success(tempApk)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }


    @Suppress("DEPRECATION")
    private fun signerDigests(info: android.content.pm.PackageInfo?): Set<String> {
        if (info == null) return emptySet()
        val sigs: Array<android.content.pm.Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.let { si -> if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory }
        } else info.signatures
        val md = java.security.MessageDigest.getInstance("SHA-256")
        return sigs.orEmpty().map { sig -> md.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }

    /** null when the downloaded file is a genuine, newer Morid; otherwise the reason it was refused */
    @Suppress("DEPRECATION")
    fun verifyUpdateApk(apk: File): String? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                    else android.content.pm.PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: return context.getString(R.string.morid_update_bad_file)
        archive.applicationInfo?.let { it.sourceDir = apk.absolutePath; it.publicSourceDir = apk.absolutePath }
        if (archive.packageName != context.packageName) return context.getString(R.string.morid_update_bad_file)
        val installed = pm.getPackageInfo(context.packageName, flags)
        val newCerts = signerDigests(archive)
        val myCerts = signerDigests(installed)
        if (newCerts.isEmpty() || newCerts != myCerts) return context.getString(R.string.morid_update_bad_signature)
        val newVersion = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(archive)
        val myVersion = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(installed)
        if (newVersion <= myVersion) return context.getString(R.string.morid_update_not_newer)
        return null
    }

    companion object {
        const val TRUSTED_DOWNLOAD_PREFIX = "https://github.com/a14805276-hub/morid-updates/releases/download/"
        const val RELEASES_URL = "https://api.github.com/repos/a14805276-hub/morid-updates/releases"
        const val APP_LAST_CHECK_KEY = "app_last_update_check"
        const val YTDLP_LAST_CHECK_KEY = "ytdlp_last_update_check"
        var updatingYTDL = false
        var updatingApp = false
    }
}