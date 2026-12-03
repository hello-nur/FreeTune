package com.freetune.player

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.freetune.player.databinding.ItemTrackBinding

class TrackAdapter(
    private val onClick: (position: Int) -> Unit,
    private val onFavorite: (position: Int) -> Unit,
    private val onMore: (position: Int, anchor: View) -> Unit,
) : RecyclerView.Adapter<TrackAdapter.Holder>() {

    var items: List<Track> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    var playingId: String? = null
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }

    class Holder(val b: ItemTrackBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: Holder, position: Int) {
        val t = items[position]
        val ctx = h.itemView.context
        h.b.title.text = t.title
        h.b.subtitle.text = t.subtitle

        val playing = t.id == playingId
        h.b.title.setTextColor(
            ContextCompat.getColor(ctx, if (playing) R.color.brand else R.color.text_primary)
        )

        h.b.badge.visibility = View.VISIBLE
        when {
            t.kind == Kind.RADIO -> h.b.badge.setText(R.string.badge_live)
            t.kind == Kind.ALBUM -> h.b.badge.setText(R.string.badge_album)
            t.kind == Kind.SONG && playing -> h.b.badge.setText(R.string.badge_playing)
            else -> h.b.badge.visibility = View.GONE
        }

        // Heart: songs and stations can be favourited.
        val canFav = t.kind == Kind.SONG || t.kind == Kind.RADIO
        h.b.fav.visibility = if (canFav) View.VISIBLE else View.GONE
        if (canFav) {
            val fav = LibraryStore.isFavorite(t.id)
            h.b.fav.setImageResource(if (fav) R.drawable.ic_heart else R.drawable.ic_heart_outline)
            ImageViewCompat.setImageTintList(
                h.b.fav, ColorStateList.valueOf(
                    ContextCompat.getColor(ctx, if (fav) R.color.brand else R.color.text_secondary)
                )
            )
        }

        // ⋮ menu: songs, stations, and your own playlists (not Favourites / "New playlist").
        val canMore = canFav || (t.kind == Kind.PLAYLIST && t.uri != LibraryStore.FAVORITES && t.uri != NEW_PLAYLIST)
        h.b.more.visibility = if (canMore) View.VISIBLE else View.GONE
        ImageViewCompat.setImageTintList(
            h.b.more, ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.text_secondary))
        )

        val fallback = when {
            t.kind == Kind.RADIO -> R.drawable.ic_radio
            t.kind == Kind.PLAYLIST && t.uri == LibraryStore.FAVORITES -> R.drawable.ic_heart
            t.kind == Kind.PLAYLIST && t.uri == NEW_PLAYLIST -> R.drawable.ic_add
            t.kind == Kind.PLAYLIST -> R.drawable.ic_queue_music
            else -> R.drawable.ic_music
        }
        if (t.art != null) {
            h.b.art.load(t.art) {
                crossfade(true)
                placeholder(fallback)
                error(fallback)
            }
        } else {
            h.b.art.load(fallback)
        }

        h.itemView.setOnClickListener { h.pos()?.let(onClick) }
        h.b.fav.setOnClickListener { h.pos()?.let(onFavorite) }
        h.b.more.setOnClickListener { v -> h.pos()?.let { onMore(it, v) } }
        h.itemView.setOnLongClickListener { v ->
            val p = h.pos()
            if (p != null && canMore) { onMore(p, h.b.more); true } else false
        }
    }

    private fun Holder.pos(): Int? =
        bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }

    companion object {
        const val NEW_PLAYLIST = "new"
    }
}
