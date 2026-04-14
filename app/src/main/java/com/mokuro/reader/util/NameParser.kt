package com.mokuro.reader.util

/**
 * Parses common manga folder/file naming conventions to extract a clean title,
 * volume number, and chapter number.
 *
 * Patterns handled:
 *   "[Scanlator] My Manga v03 [HQ]"   → title "My Manga", vol "03"
 *   "My_Manga_Vol.1"                   → title "My Manga", vol "1"
 *   "My Manga - Volume 03 (Digital)"   → title "My Manga", vol "03"
 *   "My Manga c001-010"                → title "My Manga", ch "001-010"
 *   "My Manga v1.5"                    → title "My Manga", vol "1.5"
 *   "MY_MANGA_V01"                     → title "My Manga", vol "01"
 *   "my manga tome 2"                  → title "My Manga", vol "2"
 */
object NameParser {

    data class Parsed(
        val title: String,     // cleaned manga title
        val volume: String?,   // raw volume string, e.g. "03" or "1.5"
        val chapter: String?   // raw chapter string, e.g. "001" or "001-010"
    )

    // v01 / vol01 / vol.01 / volume 01 / tome01
    // Lookbehind prevents matching mid-word (e.g. "overlord", "evangelion")
    private val rxVol = Regex(
        """(?<![a-zA-Z])v(?:ol(?:ume)?|(?:ol)?tome)?\.?\s{0,2}(\d{1,4}(?:[._]\d+)?)(?![a-zA-Z\d])""",
        setOf(RegexOption.IGNORE_CASE)
    )

    // ch001 / chap001 / chapter 001 / ch.001-010
    private val rxCh = Regex(
        """(?<![a-zA-Z])ch(?:a(?:p(?:ter)?)?)?\.?\s{0,2}(\d{1,4}(?:-\d+)?)(?![a-zA-Z\d])""",
        setOf(RegexOption.IGNORE_CASE)
    )

    // Bracketed metadata: [Scanlator] (Digital) {HQ}
    private val rxBracket = Regex("""[\[({][^\](){}]{0,60}[\])}]""")

    // Trailing separators / noise
    private val rxTrailingSep = Regex("""[\s_\-–—]+$""")

    // Common noise words left after removing vol/ch tokens
    private val rxNoise = Regex(
        """(?i)\b(?:digital|hq|lq|web|scan|raw|complete|omnibus)\b"""
    )

    fun parse(raw: String): Parsed {
        // Normalise separators
        var s = raw.replace('_', ' ').trim()

        // Remove bracketed metadata
        s = rxBracket.replace(s, " ")

        // Extract volume and chapter (search on normalised string)
        val volMatch = rxVol.find(s)
        val volume = volMatch?.groupValues?.getOrNull(1)

        val chMatch = rxCh.find(s)
        val chapter = chMatch?.groupValues?.getOrNull(1)

        // Strip vol/ch tokens from the title candidate
        s = rxVol.replace(s, " ")
        s = rxCh.replace(s, " ")

        // Remove leftover noise words
        s = rxNoise.replace(s, " ")

        // Clean trailing separators and collapse spaces
        s = rxTrailingSep.replace(s, "")
        s = s.replace(Regex("""\s{2,}"""), " ").trim()

        // Title case if string looks all-lowercase or all-uppercase
        val hasLower = s.any { it.isLowerCase() }
        val hasUpper = s.any { it.isUpperCase() }
        val title = when {
            s.isBlank() -> raw.replace('_', ' ').trim()
            !hasLower || !hasUpper -> toTitleCase(s)
            else -> s
        }

        return Parsed(title, volume, chapter)
    }

    /**
     * Returns a human-friendly display string.
     *
     * Examples:
     *   "[Group] My_Manga_v03 [HQ]" → "My Manga Vol.03"
     *   "MY_MANGA_VOLUME_01"        → "My Manga Vol.01"
     *   "some_manga_c001-010"       → "Some Manga Ch.001-010"
     */
    fun prettify(raw: String): String {
        val p = parse(raw)
        return buildString {
            append(p.title)
            when {
                p.volume != null && p.chapter != null ->
                    append(" Vol.${p.volume} Ch.${p.chapter}")
                p.volume  != null -> append(" Vol.${p.volume}")
                p.chapter != null -> append(" Ch.${p.chapter}")
            }
        }.trim()
    }

    /**
     * Sort key for consistent ordering: lowercase title | zero-padded first number.
     * Volumes of the same series will group together and sort numerically.
     *
     *   "My Manga Vol.03" → "my manga|000003"
     *   "My Manga Vol.10" → "my manga|000010"
     */
    fun sortKey(raw: String): String {
        val p = parse(raw)
        val digits = (p.volume ?: p.chapter ?: "")
            .replace(Regex("""[^\d].*"""), "")   // keep only leading digit run
            .padStart(6, '0')
        return "${p.title.lowercase()}|$digits"
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun toTitleCase(s: String): String {
        val words = s.split(' ')
        return words.mapIndexed { i, w ->
            // Short connectors (of, the, a, an, in, …) stay lowercase except first word
            if (i > 0 && w.length <= 3 && w.all { it.isLetter() })
                w.lowercase()
            else
                w.replaceFirstChar { it.titlecase() }
        }.joinToString(" ")
    }
}
