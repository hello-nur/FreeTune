package com.freetune.player

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.freetune.player.databinding.ItemTrackBinding

class TrackAdapter(
    private val onClick: (position: Int) -> Unit,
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

        when (t.kind) {
            Kind.RADIO -> { h.b.badge.visibility = View.VISIBLE; h.b.badge.setText(R.string.badge_live) }
            Kind.ALBUM -> { h.b.badge.visibility = View.VISIBLE; h.b.badge.setText(R.string.badge_album) }
            Kind.SONG -> h.b.badge.visibility = if (playing) View.VISIBLE else View.GONE
        }
        if (t.kind == Kind.SONG && playing) h.b.badge.setText(R.string.badge_playing)

        val fallback = if (t.kind == Kind.RADIO) R.drawable.ic_radio else R.drawable.ic_music
        if (t.art != null) {
            h.b.art.load(t.art) {
                crossfade(true)
                placeholder(fallback)
                error(fallback)
            }
        } else {
            h.b.art.load(fallback)
        }

        h.itemView.setOnClickListener {
            val pos = h.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onClick(pos)
        }
    }
}
