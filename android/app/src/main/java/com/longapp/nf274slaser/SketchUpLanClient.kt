package com.longapp.nf274slaser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL

data class DiscoveredPc(
    val ip: String,
    val port: Int,
    val pcName: String,
    val hasGdrive: Boolean = false
)

object SketchUpLanClient {
    const val DEFAULT_HTTP_PORT = 47835
    const val DISCOVERY_UDP_PORT = 47836

    suspend fun discoverPc(timeoutMs: Int = 1800): DiscoveredPc? = withContext(Dispatchers.IO) {
        var sock: DatagramSocket? = null
        try {
            sock = DatagramSocket()
            sock.broadcast = true
            sock.soTimeout = timeoutMs
            val msg = "SIN_DISCOVER".toByteArray(Charsets.UTF_8)
            val pkt = DatagramPacket(
                msg,
                msg.size,
                InetAddress.getByName("255.255.255.255"),
                DISCOVERY_UDP_PORT
            )
            sock.send(pkt)

            val buf = ByteArray(1024)
            val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            val json = JSONObject(String(resp.data, 0, resp.length, Charsets.UTF_8))
            DiscoveredPc(
                ip = json.optString("ip", resp.address.hostAddress ?: ""),
                port = json.optInt("port", DEFAULT_HTTP_PORT),
                pcName = json.optString("pc", "SIn SketchUp"),
                hasGdrive = json.optBoolean("gdrive", false)
            )
        } catch (_: Exception) {
            null
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }
    }

    suspend fun pingPc(hostPort: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val base = normalizeBaseUrl(hostPort)
            val conn = (URL("$base/api/ping").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
            }
            val code = conn.responseCode
            if (code == 200) {
                val j = JSONObject(conn.inputStream.bufferedReader().readText())
                val pc = j.optString("pc", "PC")
                val su = j.optBoolean("sketchup_running", false)
                val gd = j.optBoolean("gdrive_mounted", false)
                val extra = buildString {
                    append(if (su) "SketchUp sẵn sàng" else "Đã nối")
                    if (gd) append(" • Google Drive OK")
                }
                Pair(true, "$pc ($extra)")
            } else {
                Pair(false, "PC phản hồi HTTP $code")
            }
        } catch (e: Exception) {
            Pair(false, "Chưa nối được SketchUp PC")
        }
    }

    suspend fun pushMeasurement(
        hostPort: String,
        mm: Int,
        label: String,
        autoType: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        postJson(hostPort, "/api/measure", JSONObject().apply {
            put("mm", mm)
            put("label", label)
            put("source", "SIn Mobile")
            put("auto_type", autoType)
        }) != null
    }

    suspend fun pushFloorPlan(
        hostPort: String,
        project: FloorPlanProject,
        exportMode: String = "3d"
    ): Boolean = withContext(Dispatchers.IO) {
        val payload = project.toJson().apply { put("exportMode", exportMode.lowercase()) }
        postJson(hostPort, "/api/import_plan", payload) != null
    }

    suspend fun backupPlanToPcDrive(hostPort: String, project: FloorPlanProject, projectLocked: Boolean = false): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
        val resp = postJson(hostPort, "/api/backup_plan", project.toJson(projectLocked))
        if (resp == null) return@withContext Pair(false, false)
        val saved = resp.optJSONObject("saved")
        val hasDrive = !saved?.optString("gdrive", "").isNullOrBlank()
        Pair(true, hasDrive)
    }

    /** True bidirectional sync between Android & SketchUp PC (merges projects, drawings, lock states, tombstones). */
    suspend fun syncWorkspaceWithPc(
        hostPort: String,
        projects: List<SurveyProject>,
        drawings: List<FloorPlanProject>,
        deletedProjects: Map<String, Long>,
        deletedDrawings: Map<String, Long>
    ): WorkspaceSnapshot? = withContext(Dispatchers.IO) {
        val lockMap = projects.associate { it.id to it.locked }
        val payload = JSONObject().apply {
            put("projects", JSONArray().apply { projects.forEach { put(it.toJson()) } })
            put("drawings", JSONArray().apply { drawings.forEach { put(it.toJson(lockMap[it.projectId] == true)) } })
            put("deletedProjects", JSONObject().apply { deletedProjects.forEach { (k, v) -> put(k, v) } })
            put("deletedDrawings", JSONObject().apply { deletedDrawings.forEach { (k, v) -> put(k, v) } })
        }
        val resp = postJson(hostPort, "/api/projects/sync", payload, timeoutMs = 8000) ?: return@withContext null
        if (!resp.optBoolean("ok", false)) return@withContext null

        val outProjects = mutableListOf<SurveyProject>()
        resp.optJSONArray("projects")?.let { arr ->
            for (i in 0 until arr.length()) outProjects.add(SurveyProject.fromJson(arr.getJSONObject(i)))
        }
        val outDrawings = mutableListOf<FloorPlanProject>()
        resp.optJSONArray("drawings")?.let { arr ->
            for (i in 0 until arr.length()) outDrawings.add(FloorPlanProject.fromJson(arr.getJSONObject(i)))
        }
        val outDelP = LinkedHashMap<String, Long>()
        resp.optJSONObject("deletedProjects")?.let { obj ->
            obj.keys().forEach { k -> outDelP[k] = obj.optLong(k, 0L) }
        }
        val outDelD = LinkedHashMap<String, Long>()
        resp.optJSONObject("deletedDrawings")?.let { obj ->
            obj.keys().forEach { k -> outDelD[k] = obj.optLong(k, 0L) }
        }
        WorkspaceSnapshot(outProjects, outDrawings, outDelP, outDelD)
    }

    private fun postJson(hostPort: String, path: String, payload: JSONObject, timeoutMs: Int = 4000): JSONObject? {
        return try {
            val base = normalizeBaseUrl(hostPort)
            val body = payload.toString().toByteArray(Charsets.UTF_8)
            val conn = (URL("$base$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3000
                readTimeout = timeoutMs
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode == 200) {
                JSONObject(conn.inputStream.bufferedReader().readText())
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeBaseUrl(raw: String): String {
        val s = raw.trim().removeSuffix("/")
        val withScheme = if (s.startsWith("http://") || s.startsWith("https://")) s else "http://$s"
        val hostPart = withScheme.substringAfter("://")
        return if (hostPart.contains(":")) withScheme else "$withScheme:$DEFAULT_HTTP_PORT"
    }
}
