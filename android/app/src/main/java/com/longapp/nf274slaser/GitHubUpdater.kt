package com.longapp.nf274slaser

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class GitHubReleaseInfo(
    val ok: Boolean,
    val repo: String,
    val currentVersion: String,
    val latestVersion: String = currentVersion,
    val hasUpdate: Boolean = false,
    val releaseNotes: String = "",
    val assetName: String = "",
    val downloadUrl: String = "",
    val assetSizeBytes: Long = 0L,
    val error: String = ""
)

object GitHubUpdater {
    const val DEFAULT_REPO = "doanlongarx/SIn"

    private fun parseSemver(v: String): List<Int> {
        val nums = Regex("\\d+").findAll(v).map { it.value.toIntOrNull() ?: 0 }.toList()
        return listOf(
            nums.getOrElse(0) { 0 },
            nums.getOrElse(1) { 0 },
            nums.getOrElse(2) { 0 }
        )
    }

    fun isNewer(latest: String, current: String): Boolean {
        val a = parseSemver(latest)
        val b = parseSemver(current)
        for (i in 0..2) {
            if (a[i] != b[i]) return a[i] > b[i]
        }
        return false
    }

    suspend fun checkLatestRelease(repoRaw: String, currentVersion: String): GitHubReleaseInfo = withContext(Dispatchers.IO) {
        val repo = repoRaw.trim().trim('/').ifBlank { DEFAULT_REPO }
        try {
            val url = URL("https://api.github.com/repos/$repo/releases/latest")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "SIn-Android/$currentVersion")
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            val code = conn.responseCode
            if (code == 404) {
                return@withContext GitHubReleaseInfo(
                    ok = false,
                    repo = repo,
                    currentVersion = currentVersion,
                    error = "Chưa có bản Release nào trên github.com/$repo"
                )
            }
            if (code != 200) {
                return@withContext GitHubReleaseInfo(
                    ok = false,
                    repo = repo,
                    currentVersion = currentVersion,
                    error = "GitHub HTTP $code"
                )
            }
            val json = JSONObject(conn.inputStream.bufferedReader().readText())
            val tag = json.optString("tag_name", "").trim()
            val latestVer = tag.removePrefix("v").removePrefix("V").ifBlank { currentVersion }
            val notes = json.optString("body", "").trim()
            val assets = json.optJSONArray("assets")

            var apkName = ""
            var apkUrl = ""
            var apkSize = 0L
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val nm = a.optString("name", "")
                    if (nm.lowercase().endsWith(".apk")) {
                        apkName = nm
                        apkUrl = a.optString("browser_download_url", "")
                        apkSize = a.optLong("size", 0L)
                        break
                    }
                }
            }
            GitHubReleaseInfo(
                ok = true,
                repo = repo,
                currentVersion = currentVersion,
                latestVersion = latestVer,
                hasUpdate = isNewer(latestVer, currentVersion) && apkUrl.isNotBlank(),
                releaseNotes = notes,
                assetName = apkName,
                downloadUrl = apkUrl,
                assetSizeBytes = apkSize
            )
        } catch (e: Exception) {
            GitHubReleaseInfo(
                ok = false,
                repo = repo,
                currentVersion = currentVersion,
                error = "Lỗi kết nối GitHub: ${e.javaClass.simpleName}"
            )
        }
    }

    suspend fun downloadAndInstallApk(
        context: Context,
        downloadUrl: String,
        fileName: String,
        onProgress: (Int) -> Unit
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val outDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val apkFile = File(outDir, fileName.ifBlank { "SIn_update.apk" })
            val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15000
                readTimeout = 30000
                setRequestProperty("User-Agent", "SIn-Android")
            }
            if (conn.responseCode !in 200..299) {
                return@withContext Pair(false, "Lỗi tải APK: HTTP ${conn.responseCode}")
            }
            val total = conn.contentLengthLong
            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(apkFile).use { output ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 99) else 50
                        withContext(Dispatchers.Main) { onProgress(pct) }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                onProgress(100)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(permIntent)
                }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(installIntent)
            }
            Pair(true, "Đã tải xong $fileName — mở trình cài đặt Android")
        } catch (e: Exception) {
            Pair(false, "Lỗi tải/cài APK: ${e.message}")
        }
    }
}
