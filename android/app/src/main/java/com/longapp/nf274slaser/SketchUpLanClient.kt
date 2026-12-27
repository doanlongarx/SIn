package com.longapp.nf274slaser

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    suspend fun backupPlanToPcDrive(hostPort: String, project: FloorPlanProject): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
        val resp = postJson(hostPort, "/api/backup_plan", project.toJson())
        if (resp == null) return@withContext Pair(false, false)
        val saved = resp.optJSONObject("saved")
        val hasDrive = !saved?.optString("gdrive", "").isNullOrBlank()
        Pair(true, hasDrive)
    }

    private fun postJson(hostPort: String, path: String, payload: JSONObject): JSONObject? {
        return try {
            val base = normalizeBaseUrl(hostPort)
            val body = payload.toString().toByteArray(Charsets.UTF_8)
            val conn = (URL("$base$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3000
                readTimeout = 4000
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
