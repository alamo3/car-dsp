package dev.alamo3.cabineq.yt

import org.json.JSONArray
import org.json.JSONObject

/** Which of a video's audio streams to play. */
object AudioPick {
    /** The streams only a Premium account is offered: 256 kbps Opus and AAC. */
    val PREMIUM = setOf(774, 141)

    /** Below this (in AAC-equivalent kbps) a stream is worth asking another YouTube app for. */
    const val POOR_KBPS = 100

    fun audio(formats: JSONArray): List<JSONObject> =
        (0 until formats.length()).mapNotNull { formats.optJSONObject(it) }
            .filter { it.optString("mimeType").startsWith("audio/") }

    fun kbps(f: JSONObject): Int = (f.optInt("averageBitrate").takeIf { it > 0 } ?: f.optInt("bitrate")) / 1000

    fun isOpus(f: JSONObject): Boolean = "opus" in f.optString("mimeType")

    /** Bitrate with Opus counted for the more it does per bit: 130 Opus beats 128 AAC, 50 does not. */
    fun worth(f: JSONObject): Int = if (isOpus(f)) kbps(f) * 5 / 4 else kbps(f)

    /**
     * The best of [formats]; null when there is none. Never one of YouTube's "stable volume"
     * copies (isDrc: loud and quiet evened out), and the original language when a video has several.
     */
    fun best(formats: List<JSONObject>): JSONObject? {
        val plain = formats.filter { !it.optBoolean("isDrc") }
        val original = plain.filter { it.optJSONObject("audioTrack")?.optBoolean("audioIsDefault", true) ?: true }
        return original.ifEmpty { plain }.maxByOrNull { worth(it) }
    }

    fun label(f: JSONObject): String =
        "YouTube · ${if (isOpus(f)) "OPUS" else "AAC"}" + kbps(f).let { if (it > 0) " $it kbps" else "" }
}
