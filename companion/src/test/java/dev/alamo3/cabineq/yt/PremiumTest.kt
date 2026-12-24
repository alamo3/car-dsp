package dev.alamo3.cabineq.yt

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PremiumTest {
    private fun f(itag: Int, codec: String, kbps: Int, more: String = "") =
        JSONObject("""{"itag":$itag,"mimeType":"audio/x; codecs=\"$codec\"","averageBitrate":${kbps * 1000}$more}""")

    @Test fun `opus wins at a similar bitrate, not when it is the thin copy`() {
        assertEquals(251, AudioPick.best(listOf(f(140, "mp4a.40.2", 129), f(251, "opus", 128)))!!.optInt("itag"))
        assertEquals(140, AudioPick.best(listOf(f(140, "mp4a.40.2", 129), f(249, "opus", 50), f(250, "opus", 68)))!!.optInt("itag"))
    }

    @Test fun `evened-out copies are never picked, dubbed ones only without an original`() {
        assertNull(AudioPick.best(listOf(f(251, "opus", 130, ""","isDrc":true"""))))
        val dub = f(251, "opus", 140, ""","audioTrack":{"audioIsDefault":false}""")
        assertEquals(140, AudioPick.best(listOf(dub, f(140, "mp4a.40.2", 129, ""","audioTrack":{"audioIsDefault":true}""")))!!.optInt("itag"))
        assertEquals(251, AudioPick.best(listOf(dub))!!.optInt("itag"))
    }

    @Test fun `a locked link takes both answers`() {
        val l = Premium.Link.of(JSONObject("""{"signatureCipher":"s=AB%3DCD&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fitag%3D774%26n%3Dold%26clen%3D9"}"""))
        assertEquals("AB=CD", l.sig)
        assertEquals("old", l.n)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=774&n=new-1&clen=9&sig=DC%3DBA", l.unlocked("DC=BA", "new-1"))
    }

    @Test fun `a plain link only needs n, and dollar signs in an answer survive`() {
        val l = Premium.Link.of(JSONObject("""{"url":"https://x.googlevideo.com/v?n=a&c=WEB_REMIX"}"""))
        assertNull(l.sig)
        assertEquals("https://x.googlevideo.com/v?n=%241b&c=WEB_REMIX", l.unlocked(null, "${'$'}1b"))
    }

    @Test fun `the account's signature and cookies`() {
        assertEquals("abc/1", Account.sid("X=1; SAPISID=abc/1; Y=2"))
        assertEquals("q", Account.sid("__Secure-3PAPISID=q"))
        assertNull(Account.sid("X=1; NOTSAPISID=no"))
        // sha1("1700000000 abc/1 https://music.youtube.com")
        assertEquals("SAPISIDHASH 1700000000_48b0b1c5a54c49df79b3ba6a4f05f45c3bc97282", Account.authorization("abc/1", 1700000000))
    }

    @Test fun `what the page says about the session`() {
        val s = Premium.readSession("""ytcfg.set({"LOGGED_IN":true,"INNERTUBE_CLIENT_VERSION":"1.2","VISITOR_DATA":"Cgt\u003d","SESSION_INDEX":"1","DELEGATED_SESSION_ID":"77"});""")
        assertTrue(s.loggedIn)
        assertEquals(listOf("1.2", "1", "77"), listOf(s.version, s.index, s.channel))
        assertFalse(Premium.readSession("""{"LOGGED_IN":false}""").loggedIn)
    }

    @Test fun `solver answers and refusals`() {
        assertEquals(mapOf("a" to "b"), JsSolver.read(JSONObject("""{"type":"result","data":{"a":"b"}}"""), "n"))
        val e = runCatching { JsSolver.read(JSONObject("""{"type":"error","error":"no solutions\n at x"}"""), "n") }.exceptionOrNull()
        assertEquals("n not solved: no solutions", e?.message)
    }
}
