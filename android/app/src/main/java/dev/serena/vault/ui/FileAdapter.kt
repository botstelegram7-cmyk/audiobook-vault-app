package dev.serena.vault.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.load
import dev.serena.vault.R
import dev.serena.vault.databinding.ItemFileBinding
import dev.serena.vault.net.DownloadRecord
import dev.serena.vault.net.FileItem
import dev.serena.vault.util.Format

/**
 * One catalog row: cover, title, author, meta line (kind · size · length)
 * and a trailing action button (download / play-offline / downloading).
 */
class FileAdapter(
    private val onClick: (FileItem) -> Unit,
    private val onAction: (FileItem) -> Unit
) : RecyclerView.Adapter<FileAdapter.VH>() {

    private var items: List<FileItem> = emptyList()
    private var downloads: List<DownloadRecord> = emptyList()

    fun submit(list: List<FileItem>) {
        items = list
        notifyDataSetChanged()
    }

    fun append(list: List<FileItem>) {
        items = items + list
        notifyItemRangeInserted(items.size - list.size, list.size)
    }

    fun setDownloads(downloads: List<DownloadRecord>) {
        this.downloads = downloads
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemFileBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    inner class VH(private val b: ItemFileBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(file: FileItem) {
            b.title.text = file.title.ifBlank { "Untitled" }
            b.author.text = file.author
            val bits = mutableListOf<String>()
            bits += when (file.kind) {
                "audio" -> "Audiobook"
                "ebook" -> "Ebook"
                else -> file.ext.ifBlank { "File" }
            }
            if (file.fileSize > 0) bits += Format.size(file.fileSize)
            if (file.duration > 0) bits += Format.duration(file.duration)
            b.meta.text = bits.joinToString(" · ")

            if (!file.coverUrl.isNullOrBlank()) {
                b.cover.load(file.coverUrl) { placeholder(R.drawable.ic_headphones) }
            } else {
                b.cover.setImageResource(R.drawable.ic_headphones)
            }

            val record = downloads.firstOrNull { it.fileUniqueId == file.fileUniqueId }
            when {
                record == null -> {
                    b.actionButton.setImageResource(R.drawable.ic_download)
                    b.actionButton.isVisible = file.streamable
                }
                record.status == DownloadRecord.STATUS_DONE -> {
                    b.actionButton.setImageResource(R.drawable.ic_play)
                    b.actionButton.isVisible = true
                }
                else -> {
                    b.actionButton.setImageResource(R.drawable.ic_downloads)
                    b.actionButton.isVisible = true
                }
            }

            b.root.setOnClickListener { onClick(file) }
            b.actionButton.setOnClickListener { onAction(file) }
        }
    }

    companion object {
        object Diff : DiffUtil.ItemCallback<FileItem>() {
            override fun areItemsTheSame(a: FileItem, b: FileItem) =
                a.fileUniqueId == b.fileUniqueId

            override fun areContentsTheSame(a: FileItem, b: FileItem) = a == b
        }
    }
}
