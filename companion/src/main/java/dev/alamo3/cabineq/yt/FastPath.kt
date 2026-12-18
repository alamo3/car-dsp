package dev.alamo3.cabineq.yt

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * An audio link straight from YouTube's own player API, in about a second, instead of a ~20 s
 * yt-dlp run (most of which is starting Python and working through YouTube's web player).
 *
 * It asks as YouTube's VR app (the "android_vr" client yt-dlp also uses): that client is given
 * plain stream URLs, with nothing to decipher. Every link is checked with a two-byte request
 * before it is handed out, and anything off — a refusal, a changed answer, a link that doesn't
 * open — returns null so yt-dlp does the job as before. YouTube changes what its clients get
 * from time to time; then this simply stops being used for a while.
 */
object FastPath {
    private const val TAG = "CabinEQYt/Fast"
    private const val CLIENT_VERSION = "1.65.10"
    private const val UA = "com.google.android.apps.youtube.vr.oculus/$CLIENT_VERSION " +
        "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

    /** After a few misses in a row, yt-dlp alone for a while (each miss costs a second or two). */
    @Volatile private var misses = 0
    @Volatile private var offUntil = 0L
    private const val MISSES_TO_PAUSE = 3
    private const val PAUSE_MS = 30 * 60_000L

    fun audio(id: String): Yt.Result? {
        if (System.currentTimeMillis() < offUntil) return null
        val started = System.currentTimeMillis()
        val r = runCatching { fetch(id) }.onFailure { Log.i(TAG, "$id: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()
        if (r == null) {
            if (++misses >= MISSES_TO_PAUSE) {
                offUntil = System.currentTimeMillis() + PAUSE_MS
                misses = 0
                Log.i(TAG, "missed $MISSES_TO_PAUSE in a row: yt-dlp only for 30 minutes")
            }
            return null
        }
        misses = 0
        Log.i(TAG, "$id in ${System.currentTimeMillis() - started} ms")
        return r
    }

    private fun fetch(id: String): Yt.Result? {
        val t0 = System.currentTimeMillis()
        val client = JSONObject()
            .put("clientName", "ANDROID_VR")
            .put("clientVersion", CLIENT_VERSION)
            .put("deviceMake", "Oculus")
            .put("deviceModel", "Quest 3")
            .put("androidSdkVersion", 32)
            .put("osName", "Android")
            .put("osVersion", "12L")
            .put("userAgent", UA)
            .put("hl", "en")
            .put("gl", "US")
        val body = JSONObject()
            .put("context", JSONObject().put("client", client))
            .put("videoId", id)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
        val conn = (URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 6_000
            readTimeout = 8_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", UA)
            setRequestProperty("X-YouTube-Client-Name", "28")
            setRequestProperty("X-YouTube-Client-Version", CLIENT_VERSION)
        }
        val o = try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode !in 200..299) return null.also { Log.i(TAG, "$id: HTTP ${conn.responseCode}") }
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally { conn.disconnect() }

        val status = o.optJSONObject("playabilityStatus")?.optString("status")
        if (status != "OK") return null.also { Log.i(TAG, "$id: $status") }
        val formats = o.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats") ?: return null
        val audio = (0 until formats.length()).map { formats.getJSONObject(it) }
            .filter { it.optString("mimeType").startsWith("audio/") && it.optString("url").startsWith("https://") }
        if (audio.isEmpty()) return null
        // Opus first (as with yt-dlp), then AAC; the best of each. Not "drc" (dynamics-compressed) copies.
        val plain = audio.filter { !it.optBoolean("isDrc") }.ifEmpty { audio }
        val f = plain.filter { "opus" in it.optString("mimeType") }.maxByOrNull { it.optInt("bitrate") }
            ?: plain.maxByOrNull { it.optInt("bitrate") } ?: return null
        val url = f.getString("url")
        if (!opens(url)) return null.also { Log.i(TAG, "$id: link refused") }

        val details = o.optJSONObject("videoDetails")
        val codec = if ("opus" in f.optString("mimeType")) "OPUS" else "AAC"
        val kbps = (f.optInt("averageBitrate").takeIf { it > 0 } ?: f.optInt("bitrate")) / 1000
        return Yt.Result(
            url = url,
            headers = mapOf("User-Agent" to UA),
            videoId = id,
            title = details?.optString("title").orEmpty(),
            channel = details?.optString("author").orEmpty(),
            durationSec = details?.optString("lengthSeconds")?.toIntOrNull() ?: 0,
            quality = "YouTube · $codec" + if (kbps > 0) " $kbps kbps" else "",
            ytMs = System.currentTimeMillis() - t0,
            path = "fast",
        )
    }

    /** The first two bytes, as the player will ask: a link YouTube refuses (403) fails here, not mid-song. */
    private fun opens(url: String): Boolean {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 5_000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Range", "bytes=0-1")
        }
        return try { c.responseCode == 206 || c.responseCode == 200 } catch (e: Exception) { false } finally { c.disconnect() }
    }
}
