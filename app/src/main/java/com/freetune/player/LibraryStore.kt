package com.freetune.player

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class Playlist(val id: String, var name: String, val tracks: MutableList<Track>)

/**
 * Your favourites and playlists, saved in a small file on the phone.
 * Everything here works offline except playing songs that stream from the internet.
 */
object LibraryStore {

    val favorites = mutableListOf<Track>()
    val playlists = mutableListOf<Playlist>()
    private var loaded = false
    private lateinit var appContext: Context

    private fun file() = File(appContext.filesDir, "library.json")

    fun init(ctx: Context) {
        if (loaded) return
        appContext = ctx.applicationContext
        loaded = true
        try {
            val f = file()
            if (!f.exists()) return
            val o = JSONObject(f.readText())
            o.optJSONArray("favorites")?.let { favorites += tracksFrom(it) }
            o.optJSONArray("playlists")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    playlists += Playlist(
                        p.getString("id"),
                        p.optString("name", "Playlist"),
                        tracksFrom(p.optJSONArray("tracks") ?: JSONArray()).toMutableList(),
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    // ----- Favourites -----

    fun isFavorite(id: String) = favorites.any { it.id == id }

    /** Returns true if the track is now a favourite. */
    fun toggleFavorite(t: Track): Boolean {
        val existing = favorites.indexOfFirst { it.id == t.id }
        val nowFav = if (existing >= 0) {
            favorites.removeAt(existing); false
        } else {
            favorites.add(0, t); true
        }
        save()
        return nowFav
    }

    // ----- Playlists -----

    fun playlist(id: String) = playlists.firstOrNull { it.id == id }

    fun createPlaylist(name: String): Playlist {
        val p = Playlist(UUID.randomUUID().toString(), name.trim().ifBlank { "My playlist" }, mutableListOf())
        playlists.add(0, p)
        save()
        return p
    }

    fun renamePlaylist(id: String, name: String) {
        playlist(id)?.name = name.trim().ifBlank { return }
        save()
    }

    fun deletePlaylist(id: String) {
        playlists.removeAll { it.id == id }
        save()
    }

    /** Returns false if the song was already in the playlist. */
    fun addToPlaylist(id: String, t: Track): Boolean {
        val p = playlist(id) ?: return false
        if (p.tracks.any { it.id == t.id }) return false
        p.tracks += t
        save()
        return true
    }

    fun removeFromPlaylist(id: String, trackId: String) {
        if (id == FAVORITES) favorites.removeAll { it.id == trackId }
        else playlist(id)?.tracks?.removeAll { it.id == trackId }
        save()
    }

    /** Songs in a list by id: [FAVORITES] or a playlist id. */
    fun tracksOf(id: String): List<Track> =
        if (id == FAVORITES) favorites.toList() else playlist(id)?.tracks?.toList().orEmpty()

    fun nameOf(id: String): String =
        if (id == FAVORITES) "Favourites" else playlist(id)?.name ?: "Playlist"

    /** Every saved song once, for searching the library. */
    fun allTracks(): List<Track> =
        (favorites + playlists.flatMap { it.tracks }).distinctBy { it.id }

    const val FAVORITES = "fav"

    // ----- Storage -----

    private fun save() {
        try {
            val o = JSONObject()
            o.put("favorites", tracksTo(favorites))
            o.put("playlists", JSONArray().apply {
                playlists.forEach { p ->
                    put(JSONObject().apply {
                        put("id", p.id)
                        put("name", p.name)
                        put("tracks", tracksTo(p.tracks))
                    })
                }
            })
            val f = file()
            val tmp = File(f.parentFile, "library.json.tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(f)
        } catch (_: Exception) {
        }
    }

    private fun tracksTo(list: List<Track>) = JSONArray().apply {
        list.forEach { t ->
            put(JSONObject().apply {
                put("id", t.id)
                put("title", t.title)
                put("subtitle", t.subtitle)
                put("uri", t.uri)
                t.art?.let { put("art", it) }
                put("kind", t.kind.name)
            })
        }
    }

    private fun tracksFrom(arr: JSONArray): List<Track> = (0 until arr.length()).mapNotNull { i ->
        val j = arr.optJSONObject(i) ?: return@mapNotNull null
        Track(
            id = j.optString("id"),
            title = j.optString("title"),
            subtitle = j.optString("subtitle"),
            uri = j.optString("uri"),
            art = j.optString("art").takeIf { it.isNotBlank() },
            kind = runCatching { Kind.valueOf(j.optString("kind")) }.getOrDefault(Kind.SONG),
        )
    }
}
