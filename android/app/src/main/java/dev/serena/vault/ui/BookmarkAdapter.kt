package dev.serena.vault.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import coil.load
import dev.serena.vault.R
import dev.serena.vault.databinding.ItemBookmarkBinding
import dev.serena.vault.net.Bookmark
import dev.serena.vault.util.Format

class BookmarkAdapter(
    private val onClick: (Bookmark) -> Unit,
    private val onDelete: (Bookmark) -> Unit
) : RecyclerView.Adapter<BookmarkAdapter.VH>() {

    private var items: List<Bookmark> = emptyList()

    fun submit(list: List<Bookmark>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemBookmarkBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])

    inner class VH(private val b: ItemBookmarkBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(mark: Bookmark) {
            b.title.text = mark.title.ifBlank { "Untitled" }
            b.author.text = mark.author
            b.position.text = "Saved at ${Format.durationMs(mark.positionMs)}"
            if (!mark.coverUrl.isNullOrBlank()) {
                b.cover.load(mark.coverUrl) { placeholder(R.drawable.ic_headphones) }
            } else {
                b.cover.setImageResource(R.drawable.ic_headphones)
            }
            b.root.setOnClickListener { onClick(mark) }
            b.deleteButton.setOnClickListener { onDelete(mark) }
        }
    }
}
