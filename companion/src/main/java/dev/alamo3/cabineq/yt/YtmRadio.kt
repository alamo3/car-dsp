package dev.alamo3.cabineq.yt

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * YouTube Music's own radio for one song: the "up next" list its app shows when that song is
 * played by itself. It starts from the song, not from its artist, and needs no account.
 *
 * The request is the website's `next` call with the song's mix playlist ("RDAMVM" + video id).
 * The answer is one panel of songs and a token for the panel after it.
 */
object YtmRadio {
    private const val TAG = "CabinEQYt/Radio"

    class Page(val songs: List<YtmSearch.Song>, val next: String?, val title: String? = null)
    class Playlist(val name: String?, val songs: List<YtmSearch.Song>)

    /** A public or unlisted playlist's songs, as the website queues them when it is played. */
    fun playlist(listId: String, limit: Int): Playlist {
        val out = LinkedHashMap<String, YtmSearch.Song>()
        var name: String? = null
        var token: String? = null
        for (page in 0 until MAX_PLAYLIST_PAGES) {
            val body = JSONObject().put("playlistId", listId).put("isAudioOnly", true).put("enablePersistentPlaylistPanel", true)
            token?.let { body.put("continuation", it) }
            val got = parse(YtmSearch.post("next", body) ?: break)
            name = name ?: got.title
            val before = out.size
            got.songs.forEach { out.putIfAbsent(it.videoId, it) }
            token = got.next
            if (token == null || out.size >= limit || out.size == before) break
        }
        return Playlist(name, out.values.take(limit))
    }

    /** Up to [limit] songs that go with [videoId], in YouTube Music's order, without the song itself. */
    fun songs(videoId: String, limit: Int = 75): List<YtmSearch.Song> {
        val out = LinkedHashMap<String, YtmSearch.Song>()
        var token: String? = null
        for (page in 0 until MAX_PAGES) {
            val body = JSONObject()
                .put("videoId", videoId)
                .put("playlistId", "RDAMVM$videoId")
                .put("isAudioOnly", true)
                .put("enablePersistentPlaylistPanel", true)
                .put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
            token?.let { body.put("continuation", it) }
            // A later page that fails leaves what the earlier ones brought.
            val answer = try { YtmSearch.post("next", body) } catch (e: Exception) {
                if (out.isEmpty()) throw e
                null
            } ?: break
            val got = parse(answer)
            val before = out.size
            got.songs.forEach { if (it.videoId != videoId) out.putIfAbsent(it.videoId, it) }
            token = got.next
            if (token == null || out.size >= limit || out.size == before) break
        }
        Log.i(TAG, "$videoId: ${out.size} songs")
        return out.values.take(limit)
    }

    fun parse(answer: JSONObject): Page {
        val panel = find(answer, "playlistPanelRenderer") ?: find(answer, "playlistPanelContinuation")
            ?: return Page(emptyList(), null)
        val items = panel.optJSONArray("contents") ?: JSONArray()
        val songs = (0 until items.length()).mapNotNull { i -> items.optJSONObject(i)?.let(::entry)?.let(::song) }
        val conts = panel.optJSONArray("continuations")
        val next = (0 until (conts?.length() ?: 0)).firstNotNullOfOrNull { i ->
            conts!!.optJSONObject(i)?.let { it.optJSONObject("nextRadioContinuationData") ?: it.optJSONObject("nextContinuationData") }
                ?.optString("continuation")?.takeIf { it.isNotBlank() }
        }
        val title = (panel.opt("title") as? String ?: text(panel.optJSONObject("title"))).takeIf { it.isNotBlank() }
        return Page(songs, next, title)
    }

    /** The entry's video. One listed as a music video often carries the plain song beside it: that one. */
    private fun entry(item: JSONObject): JSONObject? {
        item.optJSONObject("playlistPanelVideoRenderer")?.let { return it }
        val wrapper = item.optJSONObject("playlistPanelVideoWrapperRenderer") ?: return null
        val primary = wrapper.optJSONObject("primaryRenderer")?.optJSONObject("playlistPanelVideoRenderer")
        if (primary != null && isSong(primary)) return primary
        val others = wrapper.optJSONArray("counterpart")
        for (i in 0 until (others?.length() ?: 0)) {
            val c = others!!.optJSONObject(i)?.optJSONObject("counterpartRenderer")?.optJSONObject("playlistPanelVideoRenderer")
            if (c != null && isSong(c)) return c
        }
        return primary
    }

    private fun watch(v: JSONObject): JSONObject? = v.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")

    private fun isSong(v: JSONObject): Boolean = watch(v)
        ?.optJSONObject("watchEndpointMusicSupportedConfigs")?.optJSONObject("watchEndpointMusicConfig")
        ?.optString("musicVideoType") == "MUSIC_VIDEO_TYPE_ATV"

    private fun song(v: JSONObject): YtmSearch.Song? {
        val id = v.optString("videoId").ifBlank { watch(v)?.optString("videoId").orEmpty() }.ifBlank { return null }
        val title = text(v.optJSONObject("title")).ifBlank { return null }
        val artists = ArrayList<String>()
        var album: String? = null
        val runs = v.optJSONObject("longBylineText")?.optJSONArray("runs")
        for (i in 0 until (runs?.length() ?: 0)) {
            val r = runs!!.optJSONObject(i) ?: continue
            val page = r.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
                ?.optJSONObject("browseEndpointContextSupportedConfigs")
                ?.optJSONObject("browseEndpointContextMusicConfig")?.optString("pageType").orEmpty()
            val t = r.optString("text").trim()
            when {
                page.endsWith("ARTIST") || page.endsWith("USER_CHANNEL") -> artists += t
                page.endsWith("ALBUM") -> album = t
            }
        }
        // No links on the line: the artist is what comes before the first bullet.
        if (artists.isEmpty()) {
            text(v.optJSONObject("longBylineText")).substringBefore("•").trim().takeIf { it.isNotBlank() }?.let { artists += it }
        }
        if (artists.isEmpty()) return null
        val seconds = text(v.optJSONObject("lengthText")).takeIf { ":" in it }
            ?.split(':')?.fold(0) { acc, p -> acc * 60 + (p.trim().toIntOrNull() ?: 0) }
        val thumbs = v.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val thumb = thumbs?.optJSONObject(thumbs.length() - 1)?.optString("url")
            ?.replace(Regex("=w\\d+-h\\d+"), "=w544-h544")
        return YtmSearch.Song(id, title, artists.joinToString(", "), album, seconds, thumb, isSong(v))
    }

    private fun text(o: JSONObject?): String {
        val runs = o?.optJSONArray("runs") ?: return o?.optString("simpleText").orEmpty()
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
    }

    /** The first object under [name], wherever the current layout puts it. */
    private fun find(node: Any?, name: String): JSONObject? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject(name)?.let { return it }
                for (k in node.keys()) find(node.opt(k), name)?.let { return it }
            }
            is JSONArray -> for (i in 0 until node.length()) find(node.opt(i), name)?.let { return it }
        }
        return null
    }

    private const val MAX_PAGES = 3
    private const val MAX_PLAYLIST_PAGES = 25
}
