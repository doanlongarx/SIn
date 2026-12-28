package com.longapp.nf274slaser

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class GoogleAccountState(
    val signedIn: Boolean = false,
    val email: String = "",
    val displayName: String = "",
    val autoSyncEnabled: Boolean = true,
    val scriptUrl: String = ""
)

data class DriveFileSummary(
    val id: String,
    val name: String,
    val modifiedTime: String
)

/**
 * Personal Google Drive Auto-Backup Manager powered by Google Apps Script Web App.
 * - Sign in with your Google Email + personal backup password + Web App URL (saved once).
 * - Works on ALL Android devices (Xiaomi MiPad, Huawei P60 Pro without GMS, etc.) over Wi-Fi or 4G.
 * - Automatically saves & syncs floor plans into "SIn Projects" on your Google Drive.
 */
class GoogleDriveSyncManager(context: Context) {
    companion object {
        const val DEFAULT_SCRIPT_URL =
            "https://script.google.com/macros/s/AKfycbxkGHLPExH51eEp-WZ3W2YHGB97m5kDL3d5PbsSsFn1VFndlM9LuCrivMeXJScAZ63Q/exec"
        const val DEFAULT_EMAIL = "doanlongarx@gmail.com"
        const val DEFAULT_PASSWORD = "190691"
    }

    private val prefs = context.getSharedPreferences("sin_gdrive_auth", Context.MODE_PRIVATE)

    init {
        // Auto-configure built-in personal Drive backup on fresh install unless user explicitly signed out
        if (!prefs.getBoolean("user_signed_out", false) && !prefs.getBoolean("script_signed_in", false)) {
            prefs.edit()
                .putBoolean("script_signed_in", true)
                .putString("script_url", DEFAULT_SCRIPT_URL)
                .putString("email", DEFAULT_EMAIL)
                .putString("script_password", DEFAULT_PASSWORD)
                .putString("name", "Google Drive · SIn Projects")
                .putBoolean("auto_sync", true)
                .apply()
        }
    }

    fun loadAccountState(): GoogleAccountState {
        val savedUrl = prefs.getString("script_url", "")?.trim().orEmpty()
        val savedEmail = prefs.getString("email", "")?.trim().orEmpty()
        return GoogleAccountState(
            signedIn = prefs.getBoolean("script_signed_in", false) &&
                savedUrl.ifBlank { DEFAULT_SCRIPT_URL }.isNotBlank() &&
                !prefs.getString("script_password", "").isNullOrBlank(),
            email = savedEmail.ifBlank { DEFAULT_EMAIL },
            displayName = prefs.getString("name", "") ?: "Google Drive · SIn Projects",
            autoSyncEnabled = prefs.getBoolean("auto_sync", true),
            scriptUrl = savedUrl.ifBlank { DEFAULT_SCRIPT_URL }
        )
    }

    fun setAutoSync(enabled: Boolean) {
        prefs.edit().putBoolean("auto_sync", enabled).apply()
    }

    fun signOut() {
        prefs.edit()
            .putBoolean("user_signed_out", true)
            .putBoolean("script_signed_in", false)
            .remove("script_password")
            .remove("name")
            .apply()
    }

    /**
     * Authenticates with the user's personal Google Apps Script Web App using Google Email + Password.
     */
    suspend fun signInWithAppsScript(
        scriptUrlRaw: String,
        emailRaw: String,
        passwordRaw: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val url = scriptUrlRaw.trim().ifBlank { DEFAULT_SCRIPT_URL }
        val email = emailRaw.trim()
        val password = passwordRaw

        if (url.isBlank() || !url.startsWith("https://")) {
            return@withContext Pair(false, "Hãy dán link Google Apps Script (https://script.google.com/macros/s/.../exec)")
        }
        if (password.isBlank()) {
            return@withContext Pair(false, "Hãy nhập mật khẩu sao lưu bạn đã đặt trong Script")
        }

        try {
            val req = JSONObject().apply {
                put("action", "login")
                put("email", email)
                put("password", password)
            }
            val resp = postAppsScriptJson(url, req)
            if (!resp.optBoolean("ok", false)) {
                val err = resp.optString("error", "Đăng nhập thất bại")
                return@withContext Pair(false, err)
            }

            val resolvedEmail = resp.optString("email", "").ifBlank { email.ifBlank { "Google Drive" } }
            val displayName = resp.optString("displayName", "Google Drive · SIn Projects")
            val count = resp.optInt("fileCount", 0)

            prefs.edit()
                .putBoolean("user_signed_out", false)
                .putBoolean("script_signed_in", true)
                .putString("script_url", url)
                .putString("script_password", password)
                .putString("email", resolvedEmail)
                .putString("name", displayName)
                .apply()

            Pair(true, "Đã kết nối Drive: $resolvedEmail ($count bản vẽ)")
        } catch (e: Exception) {
            Pair(false, "Lỗi kết nối Script: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Uploads or updates project JSON directly on Google Drive ("SIn Projects/<name>.sin.json").
     * Returns (success, driveFileId, statusMessage).
     */
    suspend fun syncProjectToDrive(project: FloorPlanProject, projectLocked: Boolean = false): Triple<Boolean, String, String> = withContext(Dispatchers.IO) {
        val url = prefs.getString("script_url", "")?.trim().orEmpty().ifBlank { DEFAULT_SCRIPT_URL }
        val email = prefs.getString("email", "")?.trim() ?: ""
        val password = prefs.getString("script_password", "") ?: ""
        if (!prefs.getBoolean("script_signed_in", false) || url.isBlank() || password.isBlank()) {
            return@withContext Triple(false, project.driveFileId, "Chưa đăng nhập Google Drive")
        }

        try {
            val safeProj = project.projectName.replace(Regex("[\\\\/:*?\"<>|]+"), "_").ifBlank { "DuAn" }
            val safeDraw = project.name.replace(Regex("[\\\\/:*?\"<>|]+"), "_").ifBlank { "MatBang" }
            val safeName = "${safeProj}__${safeDraw}__${project.id}.sin.json"
            val req = JSONObject().apply {
                put("action", "save")
                put("email", email)
                put("password", password)
                put("fileName", safeName)
                put("fileId", project.driveFileId)
                put("content", project.toJson(projectLocked).toString(2))
            }
            val resp = postAppsScriptJson(url, req)
            if (resp.optBoolean("ok", false)) {
                val id = resp.optString("fileId", project.driveFileId)
                Triple(true, id, "Đã sao lưu lên Google Drive")
            } else {
                Triple(false, project.driveFileId, resp.optString("error", "Lỗi sao lưu Drive"))
            }
        } catch (e: Exception) {
            Triple(false, project.driveFileId, "Lỗi Drive: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun listDriveProjects(): List<DriveFileSummary> = withContext(Dispatchers.IO) {
        val url = prefs.getString("script_url", "")?.trim().orEmpty().ifBlank { DEFAULT_SCRIPT_URL }
        val email = prefs.getString("email", "")?.trim() ?: ""
        val password = prefs.getString("script_password", "") ?: ""
        if (!prefs.getBoolean("script_signed_in", false) || url.isBlank() || password.isBlank()) {
            return@withContext emptyList()
        }

        try {
            val req = JSONObject().apply {
                put("action", "list")
                put("email", email)
                put("password", password)
            }
            val resp = postAppsScriptJson(url, req)
            if (!resp.optBoolean("ok", false)) return@withContext emptyList()
            val arr = resp.optJSONArray("files") ?: return@withContext emptyList()
            val out = mutableListOf<DriveFileSummary>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    DriveFileSummary(
                        id = o.getString("id"),
                        name = o.getString("name"),
                        modifiedTime = o.optString("modifiedTime", "")
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun downloadDriveProject(fileId: String): FloorPlanProject? = withContext(Dispatchers.IO) {
        val url = prefs.getString("script_url", "")?.trim().orEmpty().ifBlank { DEFAULT_SCRIPT_URL }
        val email = prefs.getString("email", "")?.trim() ?: ""
        val password = prefs.getString("script_password", "") ?: ""
        if (!prefs.getBoolean("script_signed_in", false) || url.isBlank() || password.isBlank()) {
            return@withContext null
        }

        try {
            val req = JSONObject().apply {
                put("action", "download")
                put("email", email)
                put("password", password)
                put("fileId", fileId)
            }
            val resp = postAppsScriptJson(url, req)
            if (!resp.optBoolean("ok", false)) return@withContext null
            val content = resp.optString("content", "")
            if (content.isBlank()) return@withContext null
            FloorPlanProject.fromJson(JSONObject(content)).copy(driveFileId = fileId)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Posts JSON to Google Apps Script Web App and manually follows Google's 302 redirect
     * (script.google.com -> script.googleusercontent.com) with GET so it works reliably on all Android ROMs.
     */
    private fun postAppsScriptJson(scriptUrl: String, payload: JSONObject): JSONObject {
        val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL(scriptUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Content-Type", "text/plain; charset=UTF-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "SIn-Android")
        }
        conn.outputStream.use { it.write(bodyBytes) }

        var code = conn.responseCode
        var responseText: String
        if (code in 300..399) {
            var nextUrl = conn.getHeaderField("Location")
            conn.disconnect()
            var hops = 0
            responseText = ""
            while (!nextUrl.isNullOrBlank() && hops < 4) {
                hops++
                val getConn = (URL(nextUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 20_000
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "SIn-Android")
                }
                code = getConn.responseCode
                if (code in 300..399) {
                    nextUrl = getConn.getHeaderField("Location")
                    getConn.disconnect()
                } else {
                    responseText = readStream(getConn, code)
                    getConn.disconnect()
                    break
                }
            }
        } else {
            responseText = readStream(conn, code)
            conn.disconnect()
        }

        val trimmed = responseText.trim()
        if (!trimmed.startsWith("{")) {
            if (trimmed.contains("accounts.google.com") || trimmed.contains("<html", ignoreCase = true)) {
                throw IllegalStateException("Script chưa mở quyền 'Bất kỳ ai (Anyone)' hoặc sai link /exec (HTTP $code)")
            }
            throw IllegalStateException("Phản hồi không phải JSON (HTTP $code)")
        }
        return JSONObject(trimmed)
    }

    private fun readStream(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
    }
}
