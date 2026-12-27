package dev.alamo3.cabineq.yt

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Reading YouTube Music's "up next" panel, in the shape its website gets it. */
class YtmRadioTest {
    private fun video(id: String, title: String, type: String, byline: String = """{"text":"Avicii","navigationEndpoint":{"browseEndpoint":{"browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ARTIST"}}}}},{"text":" • "},{"text":"True","navigationEndpoint":{"browseEndpoint":{"browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ALBUM"}}}}}""") =
        """{"playlistPanelVideoRenderer":{"videoId":"$id","title":{"runs":[{"text":"$title"}]},
            "longBylineText":{"runs":[$byline]},"lengthText":{"runs":[{"text":"4:07"}]},
            "thumbnail":{"thumbnails":[{"url":"https://x/a=w60-h60-l90"},{"url":"https://x/a=w120-h120-l90"}]},
            "navigationEndpoint":{"watchEndpoint":{"videoId":"$id","watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{"musicVideoType":"$type"}}}}}}"""

    private fun panel(name: String, items: String, token: String?) = JSONObject(
        """{"contents":{"tabs":[{"content":{"$name":{"contents":[$items]""" +
            (token?.let { ""","continuations":[{"nextRadioContinuationData":{"continuation":"$it"}}]""" } ?: "") + "}}}]}}")

    @Test fun `songs, artist, album, length and the next page's token`() {
        val p = YtmRadio.parse(panel("playlistPanelRenderer", video("aaa", "Wake Me Up", "MUSIC_VIDEO_TYPE_ATV"), "TOKEN"))
        val s = p.songs.single()
        assertEquals("aaa", s.videoId); assertEquals("Wake Me Up", s.title); assertEquals("Avicii", s.artist)
        assertEquals("True", s.album); assertEquals(247, s.durationSec); assertEquals(true, s.isSong)
        assertEquals("https://x/a=w544-h544-l90", s.thumbnail)
        assertEquals("TOKEN", p.next)
    }

    @Test fun `a music video with the plain song beside it gives the song`() {
        val wrapped = """{"playlistPanelVideoWrapperRenderer":{"primaryRenderer":${video("vid", "Levels (Official Video)", "MUSIC_VIDEO_TYPE_OMV")},
            "counterpart":[{"counterpartRenderer":${video("song", "Levels", "MUSIC_VIDEO_TYPE_ATV")}}]}}"""
        assertEquals("song", YtmRadio.parse(panel("playlistPanelRenderer", wrapped, null)).songs.single().videoId)
    }

    @Test fun `a later page, unlinked artists, and junk entries`() {
        val items = listOf(video("bbb", "Titanium", "MUSIC_VIDEO_TYPE_ATV", """{"text":"David Guetta & Sia • Nothing but the Beat • 2011"}"""),
            """{"automixPreviewVideoRenderer":{}}""").joinToString(",")
        val p = YtmRadio.parse(panel("playlistPanelContinuation", items, null))
        assertEquals("David Guetta & Sia", p.songs.single().artist)
        assertNull(p.next)
    }

    @Test fun `a playlist - whole list from one source, proper artists from the other`() {
        val listed = Yt.readListing(JSONObject("""{"title":"Drive","entries":[
            {"id":"aaa","title":"Wake Me Up","channel":"Avicii - Topic","duration":247.0},
            {"id":"x","title":"[Deleted video]","channel":null},
            {"id":"ccc","title":"Bootleg","channel":"Some DJ","duration":null}]}"""))
        val music = YtmRadio.Playlist(null, YtmRadio.parse(panel("playlistPanelRenderer", video("aaa", "Wake Me Up", "MUSIC_VIDEO_TYPE_ATV"), null)).songs)
        val p = Yt.mergeListing(listed, music)
        assertEquals("Drive", p.name)
        assertEquals(listOf("aaa", "ccc"), p.songs.map { it.videoId })
        assertEquals("True", p.songs[0].album)
        assertEquals(listOf(true, false), p.songs.map { it.isSong })
        assertEquals("either alone will do", 1, Yt.mergeListing(null, music).songs.size)
    }

    @Test fun `an answer with no panel is empty, not a crash`() {
        assertEquals(0, YtmRadio.parse(JSONObject("""{"contents":{}}""")).songs.size)
    }
}
