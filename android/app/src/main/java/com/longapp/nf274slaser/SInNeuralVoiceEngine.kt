package com.longapp.nf274slaser

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

private val VI_DIGITS = arrayOf(
    "không", "một", "hai", "ba", "bốn", "năm", "sáu", "bảy", "tám", "chín"
)

fun formatVietnameseSpeech(mm: Int, style: String = "mm", withUnit: Boolean = true): String {
    val safe = mm.coerceAtLeast(0)
    return when (style) {
        "mm" -> {
            val digits = safe.toString().map { VI_DIGITS[it - '0'] }.joinToString(" ")
            if (withUnit) "$digits mi-li-mét" else digits
        }
        "decimal" -> {
            val m = safe / 1000
            val rem = safe % 1000
            if (rem == 0) {
                if (withUnit) "$m mét" else "$m"
            } else {
                val frac = "%03d".format(Locale.US, rem).trimEnd('0')
                if (withUnit) "$m phẩy $frac mét" else "$m phẩy $frac"
            }
        }
        else -> {
            val m = safe / 1000
            val cm = (safe % 1000) / 10
            val remMm = safe % 10
            val parts = mutableListOf<String>()
            if (m > 0) parts.add("$m mét")
            if (cm > 0) parts.add(if (m > 0 && cm < 10) "linh $cm phân" else "$cm phân")
            if (remMm > 0) {
                if (m > 0 || cm > 0) parts.add("$remMm")
                else parts.add(if (withUnit) "${VI_DIGITS[remMm]} mi-li-mét" else VI_DIGITS[remMm])
            }
            if (parts.isEmpty()) {
                if (withUnit) "không mi-li-mét" else "không"
            } else parts.joinToString(" ")
        }
    }
}

/**
 * Clean full-sentence Northern Vietnamese female voice engine (Ngọc Huyền 2.0):
 *   - ZERO word slicing / ZERO stitching / ZERO accent mixing / ZERO double-voice overlap!
 *   - Local disk cache (0ms repeat playback)
 *   - Parallel hedged fetch across Ngọc Huyền 2.0 servers (single continuous Hanoi female sentence)
 *   - Optional SketchUp PC LAN /api/tts bridge
 *   - Offline fallback to pure Northern Vietnamese Google TextToSpeech
 */
class SInNeuralVoiceEngine(private val context: Context) : TextToSpeech.OnInitListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheDir = File(context.cacheDir, "sin_tts_nh2").apply { mkdirs() }

    private val mirrors = listOf(
        "huan29-ngoc-huyen-tts.hf.space",
        "huan29-ngoc-huyen-tts-2.hf.space",
        "huan29-ngoc-huyen-tts-3.hf.space",
        "pipfr-ngoc-huyen-tts-4.hf.space",
        "pipfr-ngoc-huyen-tts-5.hf.space",
        "pipfx1-ngoc-huyen-tts-7.hf.space"
    )
    private val bestMirrorIdx = AtomicInteger(0)

    private val playerLock = Any()
    private var mediaPlayer: MediaPlayer? = null
    private var speakJob: Job? = null
    private val speakGen = AtomicInteger(0)

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    @Volatile private var ttsReady = false

    init {
        // Pre-warm test sample 3450 silently in background so 🔊 THỬ plays immediately
        scope.launch {
            runCatching { getOrFetchAudio(3450, "mm", true, "") }
            runCatching { getOrFetchAudio(3450, "mm", false, "") }
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts ?: return
            val res = engine.setLanguage(Locale("vi", "VN"))
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            if (ttsReady) {
                selectNorthernFemaleVoice(engine)
                engine.setSpeechRate(1.05f)
                engine.setPitch(1.0f)
            }
        }
    }

    private fun selectNorthernFemaleVoice(engine: TextToSpeech) {
        try {
            val voices = engine.voices ?: return
            val viVoices = voices.filter { it.locale?.language.equals("vi", ignoreCase = true) }
            if (viVoices.isEmpty()) return
            val best = viVoices.maxByOrNull { v ->
                val n = v.name.lowercase(Locale.US)
                var score = 0
                if (n.contains("gft") || n.contains("vic") || n.contains("vie")) score += 50
                if (n.contains("female") || n.contains("nu")) score += 30
                if (n.contains("vid") || n.contains("vif") || n.contains("male") || n.contains("nam")) score -= 50
                if (!v.isNetworkConnectionRequired) score += 20
                score += v.quality / 10
                score
            }
            if (best != null) engine.voice = best
        } catch (_: Exception) {
        }
    }

    fun speak(mm: Int, style: String, withUnit: Boolean, pcHost: String = "") {
        val gen = speakGen.incrementAndGet()
        speakJob?.cancel()
        stopAllPlayback()
        speakJob = scope.launch {
            val audioFile = getOrFetchAudio(mm, style, withUnit, pcHost)
            if (gen != speakGen.get()) return@launch
            if (audioFile != null && audioFile.exists() && audioFile.length() > 1000L) {
                playFileSingle(audioFile, gen)
            } else {
                speakOfflineFallback(formatVietnameseSpeech(mm, style, withUnit), gen)
            }
        }
    }

    private fun stopAllPlayback() {
        synchronized(playerLock) {
            mediaPlayer?.let { p ->
                try { p.stop() } catch (_: Exception) {}
                try { p.release() } catch (_: Exception) {}
                mediaPlayer = null
            }
        }
        try { tts?.stop() } catch (_: Exception) {}
    }

    private suspend fun getOrFetchAudio(mm: Int, style: String, withUnit: Boolean, pcHost: String): File? {
        val phrase = formatVietnameseSpeech(mm, style, withUnit)
        val key = sha256Hex("nh2_v1|$phrase").take(24)
        val wavFile = File(cacheDir, "$key.wav")
        if (wavFile.exists() && wavFile.length() > 1000L) return wavFile

        // Tier 1: If LAN PC bridge is connected, pull cached/hedged Ngọc Huyền 2.0 WAV straight from PC
        if (pcHost.isNotBlank()) {
            val lanBytes = fetchFromPcBridge(pcHost, mm, style, withUnit)
            if (lanBytes != null && lanBytes.size > 1000) {
                val ext = if (lanBytes.size > 4 && lanBytes[0] == 'R'.code.toByte() && lanBytes[1] == 'I'.code.toByte()) "wav" else "mp3"
                val out = File(cacheDir, "$key.$ext")
                trimCacheIfNeeded()
                out.writeBytes(lanBytes)
                return out
            }
        }

        // Tier 2: Hedged parallel fetch from 2 Ngọc Huyền 2.0 servers (single continuous Northern sentence!)
        val wavBytes = fetchNgocHuyenHedged(phrase)
        if (wavBytes != null && wavBytes.size > 1000) {
            trimCacheIfNeeded()
            wavFile.writeBytes(wavBytes)
            return wavFile
        }

        return null
    }

    private suspend fun fetchNgocHuyenHedged(phrase: String): ByteArray? {
        val i0 = bestMirrorIdx.get() % mirrors.size
        val i1 = (i0 + 1) % mirrors.size
        val winner = CompletableDeferred<ByteArray?>()
        val remaining = AtomicInteger(2)

        val jobs = listOf(i0, i1).map { idx ->
            scope.launch {
                val bytes = runCatching { callNgocHuyenMirror(mirrors[idx], phrase) }.getOrNull()
                if (bytes != null && bytes.size > 1000) {
                    bestMirrorIdx.set(idx)
                    winner.complete(bytes)
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        }
        val res = withTimeoutOrNull(7000L) { winner.await() }
        jobs.forEach { it.cancel() }
        return res
    }

    private fun callNgocHuyenMirror(host: String, phrase: String): ByteArray? {
        val nhText = phrase.replace("mi-li-mét", "mi li mét")
        val payload = JSONObject().put("data", JSONArray().put(nhText).put(1.40)).toString()
        val conn1 = (URL("https://$host/gradio_api/call/thuyet_minh").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 4000
            readTimeout = 4500
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        conn1.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        if (conn1.responseCode != 200) {
            conn1.disconnect()
            return null
        }
        val body1 = conn1.inputStream.bufferedReader().use { it.readText() }
        conn1.disconnect()
        val eid = JSONObject(body1).optString("event_id", "")
        if (eid.isBlank()) return null

        val conn2 = (URL("https://$host/gradio_api/call/thuyet_minh/$eid").openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 7000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        var audioUrl: String? = null
        BufferedReader(InputStreamReader(conn2.inputStream, Charsets.UTF_8)).use { br ->
            while (true) {
                val line = br.readLine() ?: break
                val trimmed = line.trim()
                if (trimmed.startsWith("data:")) {
                    val raw = trimmed.removePrefix("data:").trim()
                    if (raw == "null") continue
                    runCatching {
                        val arr = JSONArray(raw)
                        for (k in 0 until arr.length()) {
                            val obj = arr.optJSONObject(k)
                            val u = obj?.optString("url", "")
                            if (!u.isNullOrBlank()) {
                                audioUrl = u
                                break
                            }
                        }
                    }
                    if (audioUrl != null) break
                }
            }
        }
        conn2.disconnect()
        val urlStr = audioUrl ?: return null

        val conn3 = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 6000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        val wav = if (conn3.responseCode == 200) conn3.inputStream.use { it.readBytes() } else null
        conn3.disconnect()
        return if (wav != null && wav.size > 1000 && wav[0] == 'R'.code.toByte() && wav[1] == 'I'.code.toByte()) wav else null
    }

    private fun fetchFromPcBridge(pcHost: String, mm: Int, style: String, withUnit: Boolean): ByteArray? {
        return try {
            val base = if (pcHost.startsWith("http")) pcHost else "http://$pcHost"
            val uFlag = if (withUnit) "1" else "0"
            val url = "$base/api/tts?mm=$mm&style=${URLEncoder.encode(style, "UTF-8")}&unit=$uFlag"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 6500
            }
            val data = if (conn.responseCode == 200) conn.inputStream.use { it.readBytes() } else null
            conn.disconnect()
            data
        } catch (_: Exception) {
            null
        }
    }

    private fun playFileSingle(file: File, gen: Int) {
        synchronized(playerLock) {
            if (gen != speakGen.get()) return
            try { tts?.stop() } catch (_: Exception) {}
            mediaPlayer?.let { p ->
                try { p.stop() } catch (_: Exception) {}
                try { p.release() } catch (_: Exception) {}
                mediaPlayer = null
            }
            try {
                val mp = MediaPlayer()
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener { p ->
                    synchronized(playerLock) { if (mediaPlayer === p) mediaPlayer = null }
                    try { p.release() } catch (_: Exception) {}
                }
                mp.setOnErrorListener { p, _, _ ->
                    synchronized(playerLock) { if (mediaPlayer === p) mediaPlayer = null }
                    try { p.release() } catch (_: Exception) {}
                    true
                }
                mp.prepare()
                if (gen != speakGen.get()) {
                    mp.release()
                    return
                }
                mediaPlayer = mp
                mp.start()
            } catch (_: Exception) {
                mediaPlayer = null
            }
        }
    }

    private suspend fun speakOfflineFallback(phrase: String, gen: Int) {
        withContext(Dispatchers.Main) {
            if (gen != speakGen.get() || !ttsReady) return@withContext
            stopAllPlayback()
            tts?.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "sin_$gen")
        }
    }

    private fun trimCacheIfNeeded() {
        try {
            val files = cacheDir.listFiles() ?: return
            if (files.size > 300) {
                files.sortedBy { it.lastModified() }.take(100).forEach { it.delete() }
            }
        } catch (_: Exception) {
        }
    }

    private fun sha256Hex(s: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun shutdown() {
        speakJob?.cancel()
        scope.cancel()
        stopAllPlayback()
        try { tts?.shutdown() } catch (_: Exception) {}
    }
}
