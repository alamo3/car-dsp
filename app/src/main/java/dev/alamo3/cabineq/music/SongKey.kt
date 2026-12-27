package dev.alamo3.cabineq.music

import java.text.Normalizer

/**
 * One spelling for a song and an artist across catalogues. The same recording is "Get Lucky" in
 * one place and "Get Lucky (feat. Pharrell Williams) - Radio Edit" in another; history, dedupe,
 * discovery and search all have to agree that it is one song.
 */
object SongKey {
    /** "(feat. X)", "[with Y]", " ft. Z" */
    private val FEATURING = Regex("""(?i)\s*[(\[](feat|ft|featuring|with)\b[^)\]]*[)\]]|\s+(feat|ft|featuring)\.?\s.*$""")
    /** "(Remastered 2011)", "[Radio Edit]", " - Single Version" */
    private val DECORATION = Regex(
        """(?i)\s*[(\[][^)\]]*\b(remaster(ed)?|radio edit|single version|album version|mono|stereo)\b[^)\]]*[)\]]""" +
            """|\s+-\s+[^-]*\b(remaster(ed)?|radio edit|single version|album version|mono|stereo)\b.*$"""
    )

    /** The title without credits and release decorations (still as written otherwise). */
    fun plainTitle(title: String): String =
        title.replace(FEATURING, "").replace(DECORATION, "").trim().ifBlank { title.trim() }

    /** Title|primary-artist, simplified. */
    fun of(title: String, artist: String?): String =
        "${simplify(plainTitle(title)).ifBlank { simplify(title) }}|${artist(artist).orEmpty()}"

    /** Primary artist, simplified; "&" stays ("Simon & Garfunkel" is one act). */
    fun artist(name: String?): String? =
        name?.split(',')?.first()?.split(Regex("(?i)\\s+(feat|ft|featuring)\\.?\\s+"))?.first()
            ?.let(::simplify)?.ifBlank { null }

    /** One act whose name has a comma in it. */
    private val COMMA_NAMES = Regex("""(?i)\b(tyler, the creator|earth, wind (?:&|and) fire|crosby, stills)""")
    private val CREDIT_SPLIT = Regex("""(?i)\s*[,;]\s*|\s+(?:feat|ft|featuring|vs|x)\.?\s+""")
    private val TITLE_CREDIT = Regex("""(?i)(?:[(\[]\s*(?:feat|ft|featuring)\.?\s+([^)\]]+)[)\]]|\s(?:feat|ft|featuring)\.?\s+([^(\[]+)$)""")

    /**
     * Everyone credited on a song, as written, in order: the artist line, then "(feat. X)" in the
     * title. "&" is not split in the artist line ("Above & Beyond" is one act).
     */
    fun credits(title: String?, artist: String?): List<String> {
        val held = COMMA_NAMES.replace(artist.orEmpty()) { it.value.replace(',', '\u0001') }
        val main = held.split(CREDIT_SPLIT).map { it.replace('\u0001', ',') }
        val guests = title?.let { TITLE_CREDIT.find(it) }
            ?.let { m -> m.groupValues[1].ifBlank { m.groupValues[2] } }
            ?.split(Regex("""\s*[,&]\s*""")).orEmpty()
        return (main + guests).map { it.trim() }.filter { artist(it) != null }.distinctBy { artist(it) }
    }

    /** [credits], and the two sides of an "A & B" as well: every name a listener might mean. */
    fun names(title: String?, artist: String?): List<String> = credits(title, artist)
        .flatMap { c -> if ('&' in c && !COMMA_NAMES.containsMatchIn(c)) listOf(c) + c.split('&').map { it.trim() } else listOf(c) }
        .filter { artist(it) != null }.distinctBy { artist(it) }

    /** Lowercase, accents folded, punctuation gone, single spaces. */
    fun simplify(s: String): String = words(s).joinToString(" ")

    private val STYLISED_S = Regex("""(?<=\p{L})\$|\$(?=\p{L})""")
    private val STYLISED_I = Regex("""(?<=\p{L})!(?=\p{L})""")

    fun words(s: String?): List<String> {
        if (s.isNullOrBlank()) return emptyList()
        return Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .lowercase()
            // Stylised names are one word, not two: Ke$ha is "kesha", P!nk is "pink", A$AP is
            // "asap". Catalogues disagree on which spelling they list.
            .replace(STYLISED_S, "s").replace(STYLISED_I, "i")
            .replace("&", " and ").split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
    }
}
