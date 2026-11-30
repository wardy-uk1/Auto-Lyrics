package com.autolyrics.lyrics

import android.content.Context
import com.autolyrics.model.LyricLine

/** Lyrics from one source, already parsed. */
data class SourceResult(
    val lines: List<LyricLine>,
    /** Lines have timestamps. */
    val synced: Boolean,
    /** Individual words have timestamps (karaoke). */
    val wordSynced: Boolean = false
) {
    val hasRealText: Boolean
        get() = lines.any { it.text.isNotBlank() && it.text != "♪" }

    companion object {
        private val LINE_TS = Regex("""\[\d{1,2}:\d{2}(?:[.:]\d{1,3})?]""")
        private val WORD_TS = Regex("""<\d{1,2}:\d{2}[.:]\d{1,3}>""")
        private val ANY_TS = Regex("""\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?]""")

        /** Builds a result from LRC text (enhanced LRC with <mm:ss.xx> word times is supported). */
        fun fromLrc(lrc: String): SourceResult? {
            if (!LINE_TS.containsMatchIn(lrc)) return fromPlain(lrc)
            // Normalise [m:ss], [mm:ss:xx] and [mm:ss.x] to [mm:ss.xx]
            val normalised = ANY_TS.replace(lrc) { m ->
                val min = m.groupValues[1].padStart(2, '0')
                val frac = m.groupValues[3]
                val ms = when (frac.length) { 0 -> "00"; 1 -> frac + "0"; else -> frac }
                "[$min:${m.groupValues[2]}.$ms]"
            }
            val word = WORD_TS.containsMatchIn(normalised)
            val plain = LrcParser.parse(WORD_TS.replace(normalised, "").replace(Regex(" {2,}"), " "))
            val lines = if (!word) plain else {
                // Lines without word timings keep their plain text instead of becoming "♪"
                val karaoke = LrcParser.parseKaraoke(normalised)
                if (karaoke.size != plain.size) karaoke else karaoke.zip(plain) { k, p ->
                    if (k.words.isEmpty() || k.text.isBlank() || k.text == "♪") p else k
                }
            }
            val result = SourceResult(lines, synced = true, wordSynced = word && lines.any { it.words.isNotEmpty() })
            return result.takeIf { it.hasRealText }
        }

        /** Builds an unsynced result from plain text. */
        fun fromPlain(text: String): SourceResult? {
            val lines = text.lines().map { it.trim() }.filter { it.isNotBlank() }.map { LyricLine(0L, it) }
            return SourceResult(lines, synced = false).takeIf { it.hasRealText }
        }
    }
}

/**
 * All lyrics sources. The user can untick and reorder them in the phone settings;
 * they're tried in order until one has synced lyrics.
 */
enum class LyricsSource(val id: String, val label: String, val description: String) {
    SYNCLRC("synclrc", "SyncLRC", "Synced and word-by-word lyrics"),
    LRCLIB("lrclib", "LRCLIB", "Large open database of synced lyrics"),
    KUGOU("kugou", "KuGou", "Huge catalogue, synced lyrics"),
    NETEASE("netease", "NetEase", "Synced lyrics, strong on Asian music"),
    LYRICSPLUS("lyricsplus", "LyricsPlus", "Word-by-word lyrics (Apple Music, Musixmatch, Spotify) · volunteer-run"),
    MUSIXMATCH("musixmatch", "Musixmatch (via Paxsenix)", "Word-by-word lyrics · volunteer-run, can be slow"),
    YOUTUBE("youtube", "YouTube Music (via Paxsenix)", "Best match for Metrolist songs, mostly plain lyrics · volunteer-run");

    companion object {
        private const val PREFS = "auto_lyrics_prefs"
        private const val KEY_ORDER = "lyrics_sources_order"
        private const val KEY_DISABLED = "lyrics_sources_disabled"

        fun byId(id: String): LyricsSource? = entries.firstOrNull { it.id == id }

        /** All sources in the user's order (new sources are added at the end). */
        fun ordered(context: Context): List<LyricsSource> {
            val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_ORDER, null)
                ?.split(',')
                ?.mapNotNull { byId(it.trim()) }
                .orEmpty()
            return (saved + entries.filter { it !in saved }).distinct()
        }

        fun disabled(context: Context): Set<LyricsSource> =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY_DISABLED, emptySet()).orEmpty()
                .mapNotNull { byId(it) }.toSet()

        /** Sources to use, in order. */
        fun enabledInOrder(context: Context): List<LyricsSource> {
            val off = disabled(context)
            return ordered(context).filter { it !in off }
        }

        fun save(context: Context, order: List<LyricsSource>, disabled: Set<LyricsSource>) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_ORDER, order.joinToString(",") { it.id })
                .putStringSet(KEY_DISABLED, disabled.map { it.id }.toSet())
                .apply()
        }
    }
}
