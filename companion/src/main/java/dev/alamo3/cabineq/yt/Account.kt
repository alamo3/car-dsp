package dev.alamo3.cabineq.yt

import android.webkit.CookieManager
import java.security.MessageDigest

/**
 * The Google account signed in on [SignInActivity]. All there is of it is the cookies Google set
 * in this app's own web view: they stay in the app's private storage (never backed up), are only
 * ever sent to Google, and must never be logged.
 */
object Account {
    const val MUSIC = "https://music.youtube.com"

    fun cookies(): String? = runCatching { CookieManager.getInstance().getCookie("$MUSIC/") }.getOrNull()

    fun signedIn(): Boolean = cookies()?.let { sid(it) != null } == true

    fun signOut(done: () -> Unit) {
        CookieManager.getInstance().run { removeAllCookies { flush(); done() } }
    }

    /** Keeps what Google renewed, as a browser would; without it the session goes stale. */
    fun keep(setCookies: List<String>?) {
        if (setCookies.isNullOrEmpty()) return
        val m = CookieManager.getInstance()
        setCookies.forEach { m.setCookie("$MUSIC/", it) }
        m.flush()
    }

    fun sid(cookies: String): String? {
        val all = cookies.split(';').map { it.trim() }
        return listOf("SAPISID=", "__Secure-3PAPISID=").firstNotNullOfOrNull { name ->
            all.firstOrNull { it.startsWith(name) }?.removePrefix(name)?.takeIf { it.isNotBlank() }
        }
    }

    /** The signature YouTube's own pages send with a signed-in request. */
    fun authorization(sid: String, seconds: Long = System.currentTimeMillis() / 1000, origin: String = MUSIC): String {
        val hash = MessageDigest.getInstance("SHA-1").digest("$seconds $sid $origin".toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${seconds}_$hash"
    }
}
