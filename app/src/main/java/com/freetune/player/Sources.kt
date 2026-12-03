package com.freetune.player

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * RADIO = live station, SONG = playable track, ALBUM = Internet Archive album to open,
 * PLAYLIST = an entry in the Library tab (Favourites, a playlist, or "New playlist").
 */
enum class Kind { RADIO, SONG, ALBUM, PLAYLIST }

data class Track(
    val id: String,
    val title: String,
    val subtitle: String,
    /** Stream/file URI for RADIO and SONG; the Internet Archive identifier for ALBUM. */
    val uri: String,
    val art: String? = null,
    val kind: Kind = Kind.SONG,
    /** Popularity, used to order merged search results. */
    val rank: Int = 0,
    /** Length in seconds (0 = unknown), used to tell songs from long DJ mixes. */
    val durationSec: Int = 0,
)

/** Threads for searching several music sources at once. */
internal val searchPool: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newCachedThreadPool()

/** Runs blocking tasks at the same time. Failed tasks give empty lists; throws only if all fail. */
private val pool: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newCachedThreadPool()

internal fun parallel(tasks: List<() -> List<Track>>): List<List<Track>> {
    val futures = tasks.map { t -> pool.submit(java.util.concurrent.Callable { t() }) }
    var firstError: Exception? = null
    val results = futures.map { f ->
        try {
            f.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            if (firstError == null) firstError = (e.cause as? Exception) ?: e
            null
        }
    }
    if (results.all { it == null }) throw firstError ?: IOException("Search failed")
    return results.map { it.orEmpty() }
}

/** Words that describe "what kind of thing" rather than the music itself; ignored in searches. */
private val FILLER = setOf(
    "song", "songs", "music", "musics", "gaan", "gan", "gaan", "mp3", "audio", "full", "album",
    "new", "best", "top", "hit", "hits", "the", "of", "and", "a", "an", "all", "latest", "play",
    "গান", "নতুন",
)

/** The meaningful words of a search; if only filler words were typed, keeps them. */
internal fun keywords(q: String): List<String> {
    val all = words(q)
    val useful = all.filter { it !in FILLER }
    return useful.ifEmpty { all }
}

/** Splits user text into clean lowercase words (works for Bangla script too). */
internal fun words(q: String): List<String> =
    q.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.take(5)

/** Identifies the app to music services (Wikimedia asks for a contact link). */
const val USER_AGENT = "FreeTune/1.0 (Android; https://github.com/hello-nur/FreeTune)"

private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

private object Http {
    /** GET with one automatic retry, for slow or flaky mobile connections. */
    fun get(url: String, connectMs: Int = 10_000): String {
        return try {
            getOnce(url, connectMs)
        } catch (e: IOException) {
            Thread.sleep(500)
            getOnce(url, connectMs)
        }
    }

    private fun getOnce(url: String, connectMs: Int): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", USER_AGENT)
        c.setRequestProperty("Accept", "application/json")
        c.connectTimeout = connectMs
        c.readTimeout = 25_000
        c.instanceFollowRedirects = true
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("Server returned $code")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}

/**
 * Live internet radio from radio-browser.info: a free, open, community directory of
 * 50,000+ stations. No API key needed.
 */
object RadioSource {
    private val servers = listOf(
        "https://de1.api.radio-browser.info",
        "https://nl1.api.radio-browser.info",
        "https://at1.api.radio-browser.info",
        "https://de2.api.radio-browser.info",
    )
    /** The server that answered last time is tried first. */
    @Volatile private var preferred = 0
    private const val COMMON = "hidebroken=true&order=clickcount&reverse=true"

    fun top() = fetch("/json/stations/search?$COMMON&limit=100")
    fun byTag(tag: String) = fetch("/json/stations/search?tag=${enc(tag)}&$COMMON&limit=100")
    fun byCountry(code: String) = fetch("/json/stations/search?countrycode=${enc(code)}&$COMMON&limit=100")
    private fun byName(q: String) = fetch("/json/stations/search?name=${enc(q)}&$COMMON&limit=60")
    private fun byTagPart(q: String) = fetch("/json/stations/search?tag=${enc(q)}&$COMMON&limit=60")
    private fun byCountryName(q: String) = fetch("/json/stations/search?country=${enc(q)}&$COMMON&limit=60")

    /**
     * Finds stations whose name, genre tags or country contain the text. Each word is also
     * searched on its own, and stations matching more of the words come first.
     */
    fun search(query: String): List<Track> {
        val phrase = query.trim()
        val ws = keywords(phrase).filter { it.length >= 2 }
        val tasks = mutableListOf<() -> List<Track>>(
            { byName(phrase) }, { byTagPart(phrase.lowercase()) }, { byCountryName(phrase) }
        )
        if (ws.size > 1 || (ws.size == 1 && ws[0] != phrase.lowercase())) ws.forEach { w -> tasks += { byName(w) }; tasks += { byTagPart(w) } }
        val results = parallel(tasks)

        val score = HashMap<String, Int>()
        val byId = LinkedHashMap<String, Track>()
        results.forEachIndexed { i, list ->
            val points = if (i < 3) 100 else 1
            list.forEach { t ->
                byId.putIfAbsent(t.id, t)
                score[t.id] = (score[t.id] ?: 0) + points
            }
        }
        return byId.values
            .sortedWith(compareByDescending<Track> { score[it.id] ?: 0 }.thenByDescending { it.rank })
            .take(100)
    }

    private fun fetch(path: String): List<Track> {
        var lastError: Exception? = null
        val start = preferred
        for (k in servers.indices) {
            val i = (start + k) % servers.size
            try {
                val list = parse(JSONArray(Http.get(servers[i] + path, connectMs = 6_000)))
                preferred = i
                return list
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("Radio directory unreachable")
    }

    private fun parse(arr: JSONArray): List<Track> {
        val out = LinkedHashMap<String, Track>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val url = o.optString("url_resolved").ifBlank { o.optString("url") }
            val name = o.optString("name").trim()
            if (url.isBlank() || name.isBlank()) continue
            val tags = o.optString("tags").split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(3)
            val subtitle = listOf(o.optString("country"), tags.joinToString(", "))
                .filter { it.isNotBlank() }.joinToString(" · ")
            val key = name.lowercase() + "|" + url
            if (key in out) continue
            out[key] = Track(
                id = "radio:" + o.optString("stationuuid", url),
                title = name,
                subtitle = subtitle.ifBlank { "Live radio" },
                uri = url,
                art = o.optString("favicon").takeIf { it.startsWith("http") },
                kind = Kind.RADIO,
                rank = o.optInt("clickcount", 0),
            )
        }
        return out.values.toList()
    }
}

/**
 * Free, legal music from the Internet Archive's curated collections only: the Live Music
 * Archive (etree, taping-friendly bands), netlabel releases (Creative Commons) and digitized
 * 78rpm records. Open user-upload collections are excluded because they contain copyrighted
 * songs uploaded without permission.
 */
object ArchiveSource {
    private const val MUSIC_COLLECTIONS = "collection:(etree OR netlabels OR georgeblood OR 78rpm)"

    /** User search: every word must match the start of a word in the title, artist or genre. */
    fun search(text: String): List<Track> {
        val ws = keywords(text)
        if (ws.isEmpty()) return emptyList()
        fun field(w: String) = "(title:$w* OR creator:$w* OR subject:$w*)"
        val all = browse(ws.joinToString(" AND ") { field(it) })
        if (all.isNotEmpty() || ws.size == 1) return all
        // Nothing matched every word: accept items matching any of them.
        return browse(ws.joinToString(" OR ") { field(it) })
    }

    /** Raw Archive query, e.g. `subject:jazz` or `collection:etree`. */
    fun browse(lucene: String): List<Track> {
        // Live Music Archive concerts use mediatype "etree", everything else "audio".
        val q = "($lucene) AND mediatype:(audio OR etree) AND $MUSIC_COLLECTIONS"
        val url = "https://archive.org/advancedsearch.php?q=${enc(q)}" +
            "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator" +
            "&sort%5B%5D=${enc("downloads desc")}&rows=60&page=1&output=json"
        val docs = JSONObject(Http.get(url)).getJSONObject("response").getJSONArray("docs")
        val out = ArrayList<Track>()
        for (i in 0 until docs.length()) {
            val d = docs.getJSONObject(i)
            val id = d.optString("identifier")
            if (id.isBlank()) continue
            out += Track(
                id = "ia:$id",
                title = d.optString("title").ifBlank { id },
                subtitle = creatorOf(d).ifBlank { "Internet Archive" },
                uri = id,
                art = "https://archive.org/services/img/$id",
                kind = Kind.ALBUM,
            )
        }
        return out
    }

    /** All playable MP3 tracks inside one Archive item (album / concert). */
    fun tracks(identifier: String): List<Track> {
        val root = JSONObject(Http.get("https://archive.org/metadata/${enc(identifier)}"))
        val meta = root.optJSONObject("metadata") ?: JSONObject()
        val albumTitle = meta.optString("title").ifBlank { identifier }
        val artist = creatorOf(meta).ifBlank { albumTitle }
        val files = root.optJSONArray("files") ?: JSONArray()

        val mp3s = ArrayList<JSONObject>()
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            if (f.optString("name").endsWith(".mp3", ignoreCase = true)) mp3s += f
        }
        if (mp3s.isEmpty()) return emptyList()

        // Items often hold the same songs at several bitrates; keep one copy of each.
        val preferred = listOf("VBR MP3", "320Kbps MP3", "256Kbps MP3", "192Kbps MP3",
            "128Kbps MP3", "64Kbps MP3")
        val formats = mp3s.map { it.optString("format") }.toSet()
        val chosen = preferred.firstOrNull { it in formats }
        val picked = if (chosen != null) mp3s.filter { it.optString("format") == chosen } else mp3s

        val art = "https://archive.org/services/img/$identifier"
        return picked
            .sortedWith(compareBy<JSONObject>({ trackNo(it) }, { it.optString("name") }))
            .take(300)
            .map { f ->
                val name = f.optString("name")
                val path = name.split('/').joinToString("/") { enc(it).replace("+", "%20") }
                Track(
                    id = "ia:$identifier/$name",
                    title = f.optString("title").ifBlank { name.substringAfterLast('/').substringBeforeLast('.') },
                    subtitle = f.optString("creator").ifBlank { f.optString("artist").ifBlank { artist } },
                    uri = "https://archive.org/download/$identifier/$path",
                    art = art,
                    kind = Kind.SONG,
                )
            }
    }

    private fun trackNo(f: JSONObject): Int =
        Regex("\\d+").find(f.optString("track"))?.value?.toIntOrNull() ?: Int.MAX_VALUE

    private fun creatorOf(o: JSONObject): String {
        o.optJSONArray("creator")?.let { arr ->
            return (0 until arr.length()).joinToString(", ") { arr.optString(it) }
        }
        return o.optString("creator")
    }
}

/**
 * Audius: a free, open music platform with an official free API. Full songs, streamed
 * on demand, no key needed. Most content is uploaded by artists; uploads are moderated by
 * Audius (rights holders can have them removed).
 */
object AudiusSource {
    private const val API = "https://api.audius.co/v1"
    private const val APP = "app_name=FreeTune"

    fun search(query: String): List<Track> {
        val first = parse(Http.get("$API/tracks/search?query=${enc(query)}&$APP&limit=50"))
        if (first.isNotEmpty()) return first
        // Retry with only the meaningful words ("bangla song" -> "bangla").
        val kw = keywords(query).joinToString(" ")
        return if (kw.isNotBlank() && kw != query.trim().lowercase())
            parse(Http.get("$API/tracks/search?query=${enc(kw)}&$APP&limit=50")) else first
    }

    fun trending(genre: String? = null): List<Track> {
        val g = genre?.let { "&genre=${enc(it)}" }.orEmpty()
        return parse(Http.get("$API/tracks/trending?$APP&limit=60$g"))
    }

    private fun parse(body: String): List<Track> {
        val data = JSONObject(body).optJSONArray("data") ?: return emptyList()
        val out = LinkedHashMap<String, Track>()
        for (i in 0 until data.length()) {
            val t = data.optJSONObject(i) ?: continue
            // Skip tracks that are deleted, not streamable, or locked behind a purchase/follow.
            if (t.optBoolean("is_delete", false)) continue
            if (!t.optBoolean("is_streamable", true)) continue
            if (!t.isNull("stream_conditions") && t.has("stream_conditions")) continue
            val duration = t.optInt("duration", 0)
            if (duration in 1..59) continue // short clips, not songs
            val id = t.optString("id")
            val title = t.optString("title").trim()
            if (id.isBlank() || title.isBlank()) continue
            val artist = t.optJSONObject("user")?.optString("name").orEmpty().trim()
            val key = (title + "|" + artist).lowercase()
            if (key in out) continue
            val artObj = t.optJSONObject("artwork")
            val art = artObj?.optString("480x480")?.takeIf { it.startsWith("http") }
                ?: artObj?.optString("150x150")?.takeIf { it.startsWith("http") }
            val mins = duration / 60
            val secs = duration % 60
            out[key] = Track(
                id = "audius:$id",
                title = title,
                subtitle = listOf(artist, if (duration > 0) "%d:%02d".format(mins, secs) else "", "Audius")
                    .filter { it.isNotBlank() }.joinToString(" · "),
                uri = "$API/tracks/$id/stream?$APP",
                art = art,
                kind = Kind.SONG,
                rank = t.optInt("play_count", 0),
                durationSec = duration,
            )
        }
        return out.values.toList()
    }
}

private fun durationText(seconds: Int): String {
    if (seconds <= 0) return ""
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/**
 * hearthis.at: a music platform for artists and DJs (songs, remixes, DJ mixes) with a free
 * public API. No key needed.
 */
object HearthisSource {
    private const val API = "https://api-v2.hearthis.at"

    fun search(query: String): List<Track> =
        parse(Http.get("$API/search?t=${enc(query)}&type=tracks&page=1&count=30"))

    fun popular(): List<Track> = parse(Http.get("$API/feed/?type=popular&page=1&count=40"))

    private fun parse(body: String): List<Track> {
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Track>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val stream = t.optString("stream_url")
            val title = t.optString("title").trim()
            if (!stream.startsWith("http") || title.isBlank()) continue
            if (t.optBoolean("fan_exclusive_play", false) || t.optString("private") == "1") continue
            val duration = t.optInt("duration", 0)
            if (duration in 1..59) continue
            val user = t.optJSONObject("user")?.optString("username").orEmpty().trim()
            out += Track(
                id = "hearthis:" + t.optString("id"),
                title = title,
                subtitle = listOf(user, durationText(duration), "hearthis")
                    .filter { it.isNotBlank() }.joinToString(" · "),
                uri = stream,
                art = t.optString("artwork_url").takeIf { it.startsWith("http") },
                kind = Kind.SONG,
                rank = t.optInt("playback_count", 0),
                durationSec = duration,
            )
        }
        return out
    }
}

/**
 * Wikimedia Commons: free and public-domain recordings (classical, folk, anthems,
 * Creative Commons songs). No key needed.
 */
object CommonsSource {
    private const val API = "https://commons.wikimedia.org/w/api.php"

    fun search(query: String, limit: Int = 20): List<Track> {
        val url = "$API?action=query&format=json&generator=search&gsrnamespace=6" +
            "&gsrlimit=$limit&gsrsearch=${enc("$query filetype:audio")}" +
            "&prop=imageinfo&iiprop=url%7Cmime%7Cextmetadata&iiextmetadatafilter=Artist"
        val pages = JSONObject(Http.get(url)).optJSONObject("query")?.optJSONObject("pages")
            ?: return emptyList()
        val found = ArrayList<Pair<Int, Track>>()
        for (key in pages.keys()) {
            val p = pages.optJSONObject(key) ?: continue
            val info = p.optJSONArray("imageinfo")?.optJSONObject(0) ?: continue
            val mime = info.optString("mime")
            // Android can play these; MIDI and odd formats are skipped.
            val playable = mime.startsWith("audio/") && !mime.contains("midi") || mime == "application/ogg"
            if (!playable) continue
            val fileUrl = info.optString("url")
            if (!fileUrl.startsWith("http")) continue
            val title = p.optString("title").removePrefix("File:")
                .substringBeforeLast('.').replace('_', ' ').trim()
            val artist = info.optJSONObject("extmetadata")?.optJSONObject("Artist")
                ?.optString("value").orEmpty()
                .replace(Regex("<[^>]+>"), "").replace(Regex("\\s+"), " ").trim().take(40)
            found += p.optInt("index", 999) to Track(
                id = "commons:" + p.optString("pageid"),
                title = title,
                subtitle = listOf(artist, "Wikimedia").filter { it.isNotBlank() }.joinToString(" · "),
                uri = fileUrl,
                art = null,
                kind = Kind.SONG,
            )
        }
        return found.sortedBy { it.first }.map { it.second }
    }
}

/**
 * Jamendo: about 600,000 free Creative Commons songs by independent artists.
 * Needs a free client id (GitHub secret JAMENDO_CLIENT_ID); without it this source is off.
 */
object JamendoSource {
    private const val API = "https://api.jamendo.com/v3.0/tracks/"
    private val key get() = BuildConfig.JAMENDO_CLIENT_ID
    val enabled get() = key.isNotBlank()

    fun search(query: String): List<Track> {
        if (!enabled) return emptyList()
        return parse(Http.get("$API?client_id=$key&format=json&limit=30&audioformat=mp32&search=${enc(query)}"))
    }

    /** Most played this month, optionally for one genre tag (e.g. "pop", "chillout"). */
    fun popular(tag: String? = null): List<Track> {
        if (!enabled) return emptyList()
        val t = tag?.let { "&tags=${enc(it)}" }.orEmpty()
        return parse(Http.get("$API?client_id=$key&format=json&limit=50&audioformat=mp32&order=popularity_month$t"))
    }

    private fun parse(body: String): List<Track> {
        val o = JSONObject(body)
        val headers = o.optJSONObject("headers")
        if (headers != null && headers.optString("status") == "failed") {
            throw IOException("Jamendo: " + headers.optString("error_message").take(60))
        }
        val arr = o.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<Track>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val audio = t.optString("audio")
            val title = t.optString("name").trim()
            if (!audio.startsWith("http") || title.isBlank()) continue
            val duration = t.optInt("duration", 0)
            out += Track(
                id = "jamendo:" + t.optString("id"),
                title = title,
                subtitle = listOf(t.optString("artist_name").trim(), durationText(duration), "Jamendo")
                    .filter { it.isNotBlank() }.joinToString(" · "),
                uri = audio,
                art = (t.optString("image").ifBlank { t.optString("album_image") }).takeIf { it.startsWith("http") },
                kind = Kind.SONG,
                durationSec = duration,
            )
        }
        return out
    }
}

/** Music files already stored on the phone. */
object LocalSource {
    fun load(context: Context): List<Track> {
        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
        )
        val out = ArrayList<Track>()
        context.contentResolver.query(
            uri, projection, "${MediaStore.Audio.Media.IS_MUSIC} != 0", null,
            "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val albumIdCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val artist = c.getString(artistCol)?.takeUnless { it == "<unknown>" }.orEmpty()
                val album = c.getString(albumCol).orEmpty()
                out += Track(
                    id = "local:$id",
                    title = c.getString(titleCol) ?: "Unknown",
                    subtitle = listOf(artist, album).filter { it.isNotBlank() }.joinToString(" · ")
                        .ifBlank { "On this phone" },
                    uri = ContentUris.withAppendedId(uri, id).toString(),
                    art = "content://media/external/audio/albumart/${c.getLong(albumIdCol)}",
                    kind = Kind.SONG,
                )
            }
        }
        return out
    }
}
