package com.freetune.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Saves the play queue (songs, current song, position, shuffle/repeat) to a small file,
 * so a paused song is still there after the app is closed and opened again.
 */
object QueueStore {

    class Saved(
        val items: List<MediaItem>,
        val index: Int,
        val positionMs: Long,
        val shuffle: Boolean,
        val repeatMode: Int,
    )

    private fun file(ctx: Context) = File(ctx.filesDir, "queue.json")

    fun save(ctx: Context, player: Player) {
        try {
            val f = file(ctx)
            if (player.mediaItemCount == 0) {
                f.delete()
                return
            }
            val items = JSONArray()
            for (i in 0 until player.mediaItemCount) {
                val m = player.getMediaItemAt(i)
                val uri = m.localConfiguration?.uri ?: m.requestMetadata.mediaUri ?: continue
                items.put(JSONObject().apply {
                    put("id", m.mediaId)
                    put("uri", uri.toString())
                    put("title", m.mediaMetadata.title?.toString().orEmpty())
                    put("artist", m.mediaMetadata.artist?.toString().orEmpty())
                    m.mediaMetadata.artworkUri?.let { put("art", it.toString()) }
                })
            }
            val state = JSONObject().apply {
                put("index", player.currentMediaItemIndex)
                put("position", player.currentPosition.coerceAtLeast(0))
                put("shuffle", player.shuffleModeEnabled)
                put("repeat", player.repeatMode)
                put("items", items)
            }
            // Write to a temp file first so a crash mid-write can't corrupt the saved queue.
            val tmp = File(f.parentFile, "queue.json.tmp")
            tmp.writeText(state.toString())
            tmp.renameTo(f)
        } catch (_: Exception) {
        }
    }

    fun load(ctx: Context): Saved? {
        return try {
            val f = file(ctx)
            if (!f.exists()) return null
            val o = JSONObject(f.readText())
            val arr = o.getJSONArray("items")
            val items = (0 until arr.length()).map { i ->
                val j = arr.getJSONObject(i)
                val uri = Uri.parse(j.getString("uri"))
                MediaItem.Builder()
                    .setMediaId(j.optString("id"))
                    .setUri(uri)
                    .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(uri).build())
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(j.optString("title"))
                            .setArtist(j.optString("artist"))
                            .setArtworkUri(j.optString("art").takeIf { it.isNotBlank() }?.let(Uri::parse))
                            .setIsPlayable(true)
                            .setIsBrowsable(false)
                            .build()
                    )
                    .build()
            }
            if (items.isEmpty()) return null
            val index = o.optInt("index", 0).coerceIn(0, items.size - 1)
            // Live radio has no position to return to; start it fresh.
            val isRadio = items[index].mediaId.startsWith("radio:")
            Saved(
                items = items,
                index = index,
                positionMs = if (isRadio) C.TIME_UNSET else o.optLong("position", 0L),
                shuffle = o.optBoolean("shuffle", false),
                repeatMode = o.optInt("repeat", Player.REPEAT_MODE_OFF),
            )
        } catch (_: Exception) {
            null
        }
    }
}
