package com.autolyrics.lyrics

import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricWord
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * LyricsPlus: a free, volunteer-run service that gathers lyrics from Apple Music,
 * Musixmatch and Spotify, often with word-by-word timing. Several mirrors are tried
 * in turn; the last one that worked is tried first next time.
 */
object LyricsPlusClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()

    private val SERVERS = listOf(
        "https://lyricsplus.prjktla.my.id",
        "https://lyricsplus.binimum.org",
        "https://lyricsplus.atomix.one",
        "https://lyricsplus-seven.vercel.app"
    )

    @Volatile private var lastWorking: String? = null

    data class Response(
        @SerializedName("type") val type: String?,
        @SerializedName("lyrics") val lyrics: List<Line>?
    )

    data class Line(
        @SerializedName("time") val time: Long?,
        @SerializedName("text") val text: String?,
        @SerializedName("syllabus") val syllabus: List<Syllable>?
    )

    data class Syllable(
        @SerializedName("time") val time: Long?,
        @SerializedName("text") val text: String?,
        @SerializedName("isBackground") val isBackground: Boolean?
    )

    fun getLyrics(title: String, artist: String, album: String, durationMs: Long): SourceResult? {
        if (title.isBlank() || artist.isBlank()) return null
        val order = lastWorking?.let { listOf(it) + SERVERS.filter { s -> s != it } } ?: SERVERS
        for (server in order) {
            val response = fetch(server, title, artist, album, durationMs) ?: continue
            val result = convert(response) ?: continue
            lastWorking = server
            return result
        }
        return null
    }

    private fun fetch(server: String, title: String, artist: String, album: String, durationMs: Long): Response? {
        val url = "$server/v2/lyrics/get".toHttpUrl().newBuilder()
            .addQueryParameter("title", title)
            .addQueryParameter("artist", artist)
        if (durationMs > 0) url.addQueryParameter("duration", (durationMs / 1000).toString())
        if (album.isNotBlank()) url.addQueryParameter("album", album)
        val request = Request.Builder()
            .url(url.build())
            .header("User-Agent", "AutoLyrics (https://github.com/wardy-uk1/Auto-Lyrics)")
            .build()
        return try {
            client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) return null
                gson.fromJson(r.body?.string(), Response::class.java)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Turns the LyricsPlus reply into app lyric lines (word timings when available). */
    internal fun convert(response: Response): SourceResult? {
        val raw = response.lyrics.orEmpty().filter { !it.text.isNullOrBlank() || !it.syllabus.isNullOrEmpty() }
        if (raw.isEmpty()) return null
        val wordType = response.type.equals("Word", ignoreCase = true)
        val synced = raw.any { (it.time ?: 0L) > 0L }

        val lines = raw.map { line ->
            val words = if (wordType) {
                line.syllabus.orEmpty()
                    .filter { it.isBackground != true && !it.text.isNullOrBlank() }
                    .map { LyricWord(it.time ?: 0L, it.text!!.trim()) }
                    .filter { it.text.isNotEmpty() }
            } else emptyList()
            val text = line.text?.trim()?.takeIf { it.isNotEmpty() }
                ?: words.joinToString(" ") { it.text }
            LyricLine(if (synced) (line.time ?: 0L) else 0L, text.ifBlank { "♪" }, words)
        }.sortedBy { it.timeMs }

        val result = SourceResult(lines, synced = synced, wordSynced = wordType && lines.any { it.words.isNotEmpty() })
        return result.takeIf { it.hasRealText }
    }
}
