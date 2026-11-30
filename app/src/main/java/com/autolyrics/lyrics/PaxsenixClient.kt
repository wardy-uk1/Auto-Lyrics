package com.autolyrics.lyrics

import com.autolyrics.model.LyricLine
import com.autolyrics.model.LyricWord
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Paxsenix "Lyrically" API (lyrics.paxsenix.org): free, volunteer-run, no key.
 * Used for Musixmatch lyrics (by title/artist, word-by-word when available)
 * and YouTube Music lyrics (search, then lyrics by video id).
 *
 * The reply format isn't documented, so [extract] looks for lyrics in whatever
 * shape comes back: an LRC string, an array of timed lines, or plain text.
 */
object PaxsenixClient {

    private const val BASE = "https://lyrics.paxsenix.org"
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)      // the service describes itself as slow
        .build()

    fun musixmatch(title: String, artist: String, durationMs: Long): SourceResult? {
        // Try word-by-word first, then normal synced lyrics
        for (type in listOf("word", "default")) {
            val url = "$BASE/musixmatch/lyrics".toHttpUrl().newBuilder()
                .addQueryParameter("t", title)
                .addQueryParameter("a", artist)
                .addQueryParameter("type", type)
                .addQueryParameter("format", "lrc")
            if (durationMs > 0) url.addQueryParameter("d", (durationMs / 1000).toString())
            val body = get(url.build().toString()) ?: continue
            extract(body)?.let { return it }
        }
        return null
    }

    fun youtubeMusic(title: String, artist: String): SourceResult? {
        val searchUrl = "$BASE/youtube/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", "$title $artist")
            .build().toString()
        val searchBody = get(searchUrl) ?: return null
        val ids = findVideoIds(searchBody, title).take(3)
        for (id in ids) {
            val url = "$BASE/youtube/lyrics".toHttpUrl().newBuilder()
                .addQueryParameter("id", id)
                .build().toString()
            val body = get(url) ?: continue
            extract(body)?.let { return it }
        }
        return null
    }

    private fun get(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "AutoLyrics (https://github.com/wardy-uk1/Auto-Lyrics)")
            .header("Accept", "application/json, text/plain, */*")
            .build()
        return try {
            client.newCall(request).execute().use { r ->
                if (!r.isSuccessful) null else r.body?.string()?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    // ---------------- Tolerant reply reader ----------------

    private val LRC_LINE = Regex("""\[\d{1,2}:\d{2}(?:[.:]\d{1,3})?]""")
    private val VIDEO_ID = Regex("""^[A-Za-z0-9_-]{11}$""")
    private val TEXT_KEYS = listOf("text", "words", "line", "content", "lyric", "lyrics", "value")
    private val TIME_KEYS = listOf("startTimeMs", "startTime", "start", "time", "ts", "timestamp", "begin", "offset")
    private val PLAIN_KEYS = listOf("plainLyrics", "plain", "lyrics", "lyric", "text", "body", "content")

    /** Finds lyrics in a reply of unknown shape. */
    internal fun extract(body: String): SourceResult? {
        val trimmed = body.trim()
        // Raw LRC text
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[{") && !trimmed.startsWith("[\"") &&
            LRC_LINE.containsMatchIn(trimmed.take(300))
        ) return SourceResult.fromLrc(trimmed)

        val root = try { JsonParser.parseString(trimmed) } catch (_: Exception) {
            return if (trimmed.lines().size > 3 && !trimmed.startsWith("<")) SourceResult.fromPlain(trimmed) else null
        }
        if (isError(root)) return null

        findLrcString(root)?.let { lrc -> SourceResult.fromLrc(lrc)?.let { return it } }
        findLineArray(root)?.let { return it }
        findPlainString(root)?.let { text -> SourceResult.fromPlain(text)?.let { return it } }
        return null
    }

    private fun isError(el: JsonElement): Boolean {
        if (!el.isJsonObject) return false
        val o = el.asJsonObject
        val hasLyricsLikeKey = o.keySet().any { k -> PLAIN_KEYS.any { it.equals(k, true) } || k.equals("lines", true) }
        return !hasLyricsLikeKey && (o.has("error") || o.has("detail") || o.has("message"))
    }

    /** Any string value that contains LRC timestamps on several lines. */
    private fun findLrcString(el: JsonElement, depth: Int = 0): String? {
        if (depth > 6) return null
        when {
            el.isJsonPrimitive && el.asJsonPrimitive.isString -> {
                val s = el.asString
                if (LRC_LINE.findAll(s).take(3).count() >= 3) return s
            }
            el.isJsonObject -> for ((_, v) in el.asJsonObject.entrySet()) findLrcString(v, depth + 1)?.let { return it }
            el.isJsonArray -> for (v in el.asJsonArray) findLrcString(v, depth + 1)?.let { return it }
        }
        return null
    }

    /** An array of objects each having some text and a time — i.e. timed lines. */
    private fun findLineArray(el: JsonElement, depth: Int = 0): SourceResult? {
        if (depth > 6) return null
        if (el.isJsonArray) {
            parseLineArray(el.asJsonArray)?.let { return it }
            for (v in el.asJsonArray) findLineArray(v, depth + 1)?.let { return it }
        } else if (el.isJsonObject) {
            for ((_, v) in el.asJsonObject.entrySet()) findLineArray(v, depth + 1)?.let { return it }
        }
        return null
    }

    private fun textOf(o: JsonObject): String? {
        for (k in TEXT_KEYS) {
            val v = o.get(k) ?: continue
            if (v.isJsonPrimitive && v.asJsonPrimitive.isString) return v.asString
        }
        return null
    }

    private fun timeOf(o: JsonObject): Double? {
        for (k in TIME_KEYS) {
            val v = o.get(k) ?: continue
            if (!v.isJsonPrimitive) continue
            val p = v.asJsonPrimitive
            if (p.isNumber) return p.asDouble
            if (p.isString) parseClock(p.asString)?.let { return it }
        }
        return null
    }

    /** "01:23.45" or "83.45" -> seconds-or-ms number (unit decided later). */
    private fun parseClock(s: String): Double? {
        s.trim().toDoubleOrNull()?.let { return it }
        val m = Regex("""^(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?$""").find(s.trim()) ?: return null
        val frac = m.groupValues[3]
        val ms = if (frac.isEmpty()) 0.0 else frac.padEnd(3, '0').toDouble()
        // returned in milliseconds; marked by being large
        return m.groupValues[1].toDouble() * 60_000 + m.groupValues[2].toDouble() * 1000 + ms + 0.0001
    }

    private fun parseLineArray(arr: JsonArray): SourceResult? {
        val objs = arr.filter { it.isJsonObject }.map { it.asJsonObject }
        if (objs.size < 3) return null
        val entries = objs.mapNotNull { o ->
            val text = textOf(o) ?: return@mapNotNull null
            Triple(text, timeOf(o), o)
        }
        if (entries.size < objs.size / 2 || entries.size < 3) return null

        val times = entries.mapNotNull { it.second }
        val synced = times.size >= entries.size / 2 && times.any { it > 0 }
        // Songs are well under an hour: a largest value under 3600 means seconds
        val toMs: (Double) -> Long = if ((times.maxOrNull() ?: 0.0) <= 3600.0) { t -> (t * 1000).toLong() } else { t -> t.toLong() }

        val lines = entries.map { (text, time, o) ->
            val words = wordsOf(o, toMs)
            LyricLine(if (synced) toMs(time ?: 0.0) else 0L, text.trim().ifBlank { "♪" }, words)
        }.sortedBy { it.timeMs }
        val result = SourceResult(lines, synced = synced, wordSynced = lines.any { it.words.isNotEmpty() })
        return result.takeIf { it.hasRealText }
    }

    private fun wordsOf(o: JsonObject, toMs: (Double) -> Long): List<LyricWord> {
        for (k in listOf("syllabus", "syllables", "words", "word")) {
            val v = o.get(k) ?: continue
            if (!v.isJsonArray) continue
            return v.asJsonArray.filter { it.isJsonObject }.mapNotNull { w ->
                val wo = w.asJsonObject
                if (wo.get("isBackground")?.asBoolean == true) return@mapNotNull null
                val t = textOf(wo)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val time = timeOf(wo) ?: return@mapNotNull null
                LyricWord(toMs(time), t)
            }
        }
        return emptyList()
    }

    private fun findPlainString(el: JsonElement, depth: Int = 0): String? {
        if (depth > 6 || !el.isJsonObject && !el.isJsonArray) return null
        if (el.isJsonObject) {
            val o = el.asJsonObject
            for (k in PLAIN_KEYS) {
                val v = o.get(k) ?: continue
                if (v.isJsonPrimitive && v.asJsonPrimitive.isString && v.asString.lines().size >= 3) return v.asString
            }
            for ((_, v) in o.entrySet()) findPlainString(v, depth + 1)?.let { return it }
        } else {
            for (v in el.asJsonArray) findPlainString(v, depth + 1)?.let { return it }
        }
        return null
    }

    /** Video ids from a search reply, best title match first. */
    internal fun findVideoIds(body: String, title: String): List<String> {
        val root = try { JsonParser.parseString(body) } catch (_: Exception) { return emptyList() }
        val found = mutableListOf<Pair<String, String>>()   // id to title
        fun walk(el: JsonElement, depth: Int) {
            if (depth > 8) return
            if (el.isJsonObject) {
                val o = el.asJsonObject
                val id = listOf("videoId", "id", "video_id").firstNotNullOfOrNull { k ->
                    o.get(k)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { VIDEO_ID.matches(it) }
                }
                if (id != null) {
                    val t = listOf("title", "name").firstNotNullOfOrNull { k ->
                        o.get(k)?.takeIf { it.isJsonPrimitive }?.asString
                    } ?: ""
                    found.add(id to t)
                }
                for ((_, v) in o.entrySet()) walk(v, depth + 1)
            } else if (el.isJsonArray) {
                for (v in el.asJsonArray) walk(v, depth + 1)
            }
        }
        walk(root, 0)
        val want = title.lowercase().filter { it.isLetterOrDigit() }
        return found
            .distinctBy { it.first }
            .sortedByDescending { (_, t) ->
                val n = t.lowercase().filter { it.isLetterOrDigit() }
                if (want.isNotEmpty() && (n.contains(want) || want.contains(n) && n.isNotEmpty())) 1 else 0
            }
            .map { it.first }
    }
}
