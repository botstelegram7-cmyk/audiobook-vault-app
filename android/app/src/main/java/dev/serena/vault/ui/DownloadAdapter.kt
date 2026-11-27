package dev.serena.vault.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import coil.load
import dev.serena.vault.R
import dev.serena.vault.databinding.ItemDownloadBinding
import dev.serena.vault.net.DownloadRecord
import dev.serena.vault.util.Format

class DownloadAdapter(
    private val onClick: (DownloadRecord) -> Unit,
    private val onDelete: (DownloadRecord) -> Unit
) : RecyclerView.Adapter<DownloadAdapter.VH>() {

    private var items: List<DownloadRecord> = emptyList()

    fun submit(list: List<DownloadRecord>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemDownloadBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])

    inner class VH(private val b: ItemDownloadBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(record: DownloadRecord) {
            b.title.text = record.title.ifBlank { "Untitled" }
            b.author.text = record.author
            if (!record.coverUrl.isNullOrBlank()) {
                b.cover.load(record.coverUrl) { placeholder(R.drawable.ic_headphones) }
            } else {
                b.cover.setImageResource(R.drawable.ic_headphones)
            }
            if (record.status == DownloadRecord.STATUS_DONE) {
                b.progressBar.isVisible = false
                b.status.text =
                    "${Format.size(record.fileSize)} · ${
                        if (record.duration > 0) Format.duration(record.duration) else ""
                    } ${getStringOffline()}"
            } else {
                b.progressBar.isVisible = true
                val pct =
                    if (record.fileSize > 0 && record.progress > 0) {
                        (record.progress * 100 / record.fileSize).toInt()
                    } else 0
                b.progressBar.isIndeterminate = pct == 0
                if (pct > 0) b.progressBar.progress = pct
                b.status.text = "Downloading… ${pct}%"
            }
            b.root.setOnClickListener { onClick(record) }
            b.deleteButton.setOnClickListener { onDelete(record) }
        }
    }

    private fun getStringOffline() = "· offline"
}
