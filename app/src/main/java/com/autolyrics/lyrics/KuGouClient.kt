package com.autolyrics.lyrics

import android.util.Base64
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * KuGou lyrics (lyrics.kugou.com): free, no account, very large catalogue.
 * Flow: search songs -> pick one matching title/artist/duration -> find its
 * lyrics by hash -> download (base64 LRC) -> strip credit lines.
 */
object KuGouClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private const val UA = "AutoLyrics (https://github.com/wardy-uk1/Auto-Lyrics)"
    private const val DURATION_TOLERANCE_SEC = 8

    data class SongSearch(@SerializedName("data") val data: SongData?)
    data class SongData(@SerializedName("info") val info: List<SongInfo>?)
    data class SongInfo(
        @SerializedName("hash") val hash: String?,
        @SerializedName("duration") val duration: Int?,
        @SerializedName("songname") val songName: String?,
        @SerializedName("singername") val singerName: String?
    )

    data class LyricSearch(@SerializedName("candidates") val candidates: List<Candidate>?)
    data class Candidate(
        @SerializedName("id") val id: Long?,
        @SerializedName("accesskey") val accessKey: String?,
        @SerializedName("duration") val durationMs: Long?,
        @SerializedName("song") val song: String?,
        @SerializedName("singer") val singer: String?
    )

    data class Download(@SerializedName("content") val content: String?)

    fun getLyrics(title: String, artist: String, durationMs: Long): SourceResult? {
        val durationSec = (durationMs / 1000).toInt()
        val keyword = "${title.trim()} - ${artist.trim()}"

        // 1. Search songs, keep ones that really match
        val songs = getJson(
            "https://mobileservice.kugou.com/api/v3/search/song".toHttpUrl().newBuilder()
                .addQueryParameter("version", "9108")
                .addQueryParameter("plat", "0")
                .addQueryParameter("pagesize", "8")
                .addQueryParameter("showtype", "0")
                .addQueryParameter("keyword", keyword)
                .build().toString(),
            SongSearch::class.java
        )?.data?.info.orEmpty()

        for (song in songs) {
            val hash = song.hash ?: continue
            if (!durationOk(song.duration, durationSec)) continue
            if (!namesMatch(song.songName, song.singerName, title, artist)) continue
            val candidate = searchLyrics(hashOrKeyword = hash, byHash = true, durationSec)?.firstOrNull() ?: continue
            download(candidate)?.let { return it }
        }

        // 2. Fall back to a lyrics keyword search
        val candidates = searchLyrics(keyword, byHash = false, durationSec).orEmpty()
        for (c in candidates.take(3)) {
            if (!namesMatch(c.song, c.singer, title, artist)) continue
            if (durationSec > 0 && c.durationMs != null && c.durationMs > 0 &&
                kotlin.math.abs(c.durationMs / 1000 - durationSec) > DURATION_TOLERANCE_SEC
            ) continue
            download(c)?.let { return it }
        }
        return null
    }

    private fun searchLyrics(hashOrKeyword: String, byHash: Boolean, durationSec: Int): List<Candidate>? {
        val url = "https://lyrics.kugou.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("ver", "1")
            .addQueryParameter("man", "yes")
            .addQueryParameter("client", "pc")
        if (byHash) {
            url.addQueryParameter("hash", hashOrKeyword)
        } else {
            url.addQueryParameter("keyword", hashOrKeyword)
            if (durationSec > 0) url.addQueryParameter("duration", (durationSec * 1000).toString())
        }
        return getJson(url.build().toString(), LyricSearch::class.java)?.candidates
    }

    private fun download(c: Candidate): SourceResult? {
        val id = c.id ?: return null
        val key = c.accessKey ?: return null
        val url = "https://lyrics.kugou.com/download".toHttpUrl().newBuilder()
            .addQueryParameter("fmt", "lrc")
            .addQueryParameter("charset", "utf8")
            .addQueryParameter("client", "pc")
            .addQueryParameter("ver", "1")
            .addQueryParameter("id", id.toString())
            .addQueryParameter("accesskey", key)
            .build().toString()
        val content = getJson(url, Download::class.java)?.content ?: return null
        val lrc = try {
            String(Base64.decode(content, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            return null
        }
        return SourceResult.fromLrc(stripCredits(lrc))
    }

    /** Removes "Lyricist: ..." style credit lines and KuGou's own tags near the start and end. */
    internal fun stripCredits(lrc: String): String {
        val timed = lrc.lines().filter { TIMED.matches(it.trim()) }
        fun isCredit(line: String): Boolean {
            val text = line.replace(TS_PREFIX, "").trim()
            return CREDIT.containsMatchIn(text) || text.contains("kugou", ignoreCase = true) || text.contains("酷狗")
        }
        var start = 0
        for (i in 0 until minOf(timed.size, 15)) if (isCredit(timed[i])) start = i + 1
        var end = timed.size
        for (i in timed.indices.reversed().take(10)) if (isCredit(timed[i]) && i >= start) end = minOf(end, i)
        return timed.subList(start, maxOf(start, end)).joinToString("\n")
    }

    private val TIMED = Regex("""^\[\d{2}:\d{2}[.:]\d{2,3}].*""")
    private val TS_PREFIX = Regex("""^(\[\d{2}:\d{2}[.:]\d{2,3}])+""")
    private val CREDIT = Regex("""^[^\s:：]{1,20}\s*[:：]\s*\S""")

    private fun durationOk(songSec: Int?, wantSec: Int): Boolean {
        if (wantSec <= 0 || songSec == null || songSec <= 0) return true
        return kotlin.math.abs(songSec - wantSec) <= DURATION_TOLERANCE_SEC
    }

    private fun norm(s: String?): String =
        (s ?: "").lowercase().replace(Regex("""\s*[(\[（【].*?[)\]）】]"""), "").filter { it.isLetterOrDigit() }

    /** True if the result's title and artist plausibly match (missing fields are allowed). */
    private fun namesMatch(gotTitle: String?, gotArtist: String?, title: String, artist: String): Boolean {
        val gt = norm(gotTitle)
        val wt = norm(title)
        if (gt.isNotEmpty() && wt.isNotEmpty() && !(gt.contains(wt) || wt.contains(gt))) return false
        val ga = norm(gotArtist)
        val wa = norm(MetadataCleaner.primaryArtist(artist))
        if (ga.isNotEmpty() && wa.isNotEmpty() && !(ga.contains(wa) || wa.contains(ga))) return false
        return true
    }

    private fun <T> getJson(url: String, type: Class<T>): T? {
        val request = Request.Builder().url(url).header("User-Agent", UA).build()
        return try {
            client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) return null
                gson.fromJson(r.body?.string(), type)
            }
        } catch (_: Exception) {
            null
        }
    }
}
