package dev.serena.vault.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.ActivityBookBinding
import dev.serena.vault.download.DownloadManager
import dev.serena.vault.net.DownloadRecord
import dev.serena.vault.net.FileDetail
import dev.serena.vault.net.FileItem
import dev.serena.vault.player.PlayerActivity
import dev.serena.vault.player.PlayerService
import dev.serena.vault.util.Cover
import dev.serena.vault.util.Format
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * The book detail page - the "opening the book" moment.
 *
 * Cover, title, author, narrator, about, duration and the two primary
 * actions: Read and Listen - two modes of the same book.  Related books
 * (same author or series) appear at the bottom.
 */
class BookActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBookBinding
    private var detail: FileDetail? = null
    private var localPath: String? = null
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val downloads: DownloadManager get() = VaultApp.instance.downloads

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBookBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.hide()

        val fid = intent.getStringExtra(EXTRA_FID)
        if (fid.isNullOrBlank()) {
            finish()
            return
        }
        localPath = downloads.localPathFor(fid)

        binding.bookBack.setOnClickListener { finish() }
        binding.bookBookmark.setOnClickListener { onBookmark(fid) }
        binding.bookDownload.setOnClickListener { onDownload(fid) }
        binding.bookRead.setOnClickListener { onRead(fid) }
        binding.bookListen.setOnClickListener { onListen(fid) }
        binding.bookErrorRetry.setOnClickListener { loadDetail(fid) }

        loadDetail(fid)
    }

    private fun loadDetail(fid: String) {
        binding.bookError.isVisible = false
        binding.bookSkeleton.isVisible = true
        uiScope.launch {
            val app = VaultApp.instance
            val result = runCatching { app.api.detail(fid) }
            if (isFinishing) return@launch
            val d: FileDetail =
                result.getOrElse {
                    binding.bookSkeleton.isVisible = false
                    binding.bookError.isVisible = true
                    return@launch
                }
            detail = d
            binding.bookSkeleton.isVisible = false
            renderDetail(d)
            loadRelated(d)
        }
    }

    private fun renderDetail(d: FileDetail) {
        Cover.load(binding.bookCover, d.fileUniqueId, d.coverUrl)
        binding.bookTitle.text = d.title.ifBlank { getString(R.string.untitled) }
        binding.bookAuthor.text =
            d.author.ifBlank { getString(R.string.untitled) }.let { "by $it" }
        binding.bookNarrator.isVisible = d.narrator.isNotBlank()
        binding.bookNarrator.text =
            if (d.narrator.isNotBlank()) getString(R.string.detail_narrated_by, d.narrator) else ""

        val meta =
            buildList {
                if (d.year != null && d.year > 0) add(d.year.toString())
                if (d.language.isNotBlank()) add(d.language.uppercase())
                if (d.series.isNotBlank()) add(getString(R.string.detail_series, d.series))
            }
        binding.bookMeta.isVisible = meta.isNotEmpty()
        binding.bookMeta.text = meta.joinToString("  ·  ")

        // tags as quiet chips
        binding.bookTags.layoutManager =
            androidx.recyclerview.widget.LinearLayoutManager(
                this,
                androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL,
                false
            )
        val tags = d.tags.filter { it.isNotBlank() }.take(8)
        if (tags.isNotEmpty()) {
            binding.bookTags.isVisible = true
            val inf = LayoutInflater.from(this)
            tags.forEach { tag ->
                val chip = inf.inflate(R.layout.item_chip, binding.bookTags, false) as TextView
                chip.text = tag
                binding.bookTags.addView(chip)
            }
        } else {
            binding.bookTags.isVisible = false
        }

        val about = d.description.ifBlank { "" }
        binding.bookDescription.isVisible = about.isNotEmpty()
        binding.bookDescription.text = about

        binding.bookStats.text =
            buildList {
                if (d.duration > 0) add(getString(R.string.detail_duration, Format.clock(d.duration)))
                if (d.fileSize > 0) add(Format.size(d.fileSize))
                if (d.downloads > 0) add("${d.downloads} downloads")
            }.joinToString("  ·  ")

        // Read is real only for books that carry text (EPUB/PDF). Otherwise it
        // stays dimmed but tappable: the tap explains the unavailable state
        // instead of faking a page (a disabled button can't tell you why).
        binding.bookRead.alpha = if (d.readable) 1f else 0.45f
    }

    private fun loadRelated(d: FileDetail) {
        uiScope.launch {
            // same author first; fall back to same series
            val res =
                runCatching {
                    val byAuthor =
                        if (d.author.isNotBlank()) {
                            VaultApp.instance.api.files(d.author, null, "popular", 4, 0)
                        } else null
                    val files =
                        (byAuthor?.files ?: emptyList()).filter {
                            it.fileUniqueId != d.fileUniqueId
                        }
                    if (files.isNotEmpty() || byAuthor == null) files
                    else {
                        if (d.series.isNotBlank()) {
                            VaultApp.instance.api.files(d.series, null, "recent", 4, 0)
                                .files
                                .filter { it.fileUniqueId != d.fileUniqueId }
                        } else emptyList()
                    }
                }.getOrNull()
                    ?: emptyList()
            if (isFinishing) return@launch
            if (res.isEmpty()) return@launch
            binding.relatedTitle.isVisible = true
            binding.relatedRow.isVisible = true
            val inf = LayoutInflater.from(this@BookActivity)
            res.take(3).forEach { item ->
                val card = inf.inflate(R.layout.item_row_book, binding.relatedRow, false)
                val cover = card.findViewById<android.widget.ImageView>(R.id.row_cover)
                val title = card.findViewById<TextView>(R.id.row_title)
                val author = card.findViewById<TextView>(R.id.row_author)
                val badge = card.findViewById<TextView>(R.id.row_badge)
                Cover.load(cover, item.fileUniqueId, item.coverUrl)
                title.text = item.title.ifBlank { getString(R.string.untitled) }
                author.text = item.author
                if (item.duration > 0) {
                    badge.isVisible = true
                    badge.text = Format.clockShort(item.duration)
                }
                card.setOnClickListener {
                    val intent = Intent(this@BookActivity, BookActivity::class.java)
                    intent.putExtra(EXTRA_FID, item.fileUniqueId)
                    startActivity(intent)
                }
                binding.relatedRow.addView(card)
            }
        }
    }

    // ── the two modes of the same book ────────────────────────────────── #

    private fun onListen(fid: String) {
        val d = detail ?: return
        // A book that has no audio but has text goes straight to the reader.
        if (!d.streamable && d.readable) {
            ReadActivity.open(this, fid, d.title.ifBlank { d.fileName }, d.isPdf)
            return
        }
        val local = localPath?.let { File(it) }
        PlayerActivity.open(
            this,
            fid,
            local?.takeIf { it.exists() }?.absolutePath,
            d.title,
            d.author,
            d.coverUrl
        )
    }

    private fun onRead(fid: String) {
        val d = detail ?: return
        if (!d.readable) {
            // No text to show - be honest instead of faking a page.
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.action_read)
                .setMessage(R.string.read_error_not_readable)
                .setPositiveButton(R.string.cancel, null)
                .show()
            return
        }
        ReadActivity.open(this, fid, d.title.ifBlank { d.fileName }, d.isPdf)
    }

    private fun onBookmark(fid: String) {
        val playing = PlayerService.currentFid()
        if (playing == fid) {
            PlayerService.saveBookmark(this)
        } else {
            // nothing from this book is playing - start it, then the
            // player's bookmark saves the exact position
            onListen(fid)
        }
    }

    private fun onDownload(fid: String) {
        val d = detail ?: return
        if (!d.streamable) {
            Toast.makeText(this, R.string.not_streamable, Toast.LENGTH_LONG).show()
            return
        }
        if (downloads.isDownloading(fid)) {
            downloads.cancel(fid)
            return
        }
        val record =
            DownloadRecord(
                fileUniqueId = fid,
                title = d.title,
                author = d.author,
                kind = d.kind,
                fileName = d.fileName,
                fileSize = d.fileSize,
                duration = d.duration,
                coverUrl = d.coverUrl,
                status = DownloadRecord.STATUS_DOWNLOADING
            )
        val url = d.streamUrl
        if (url.isNullOrBlank()) {
            Toast.makeText(this, R.string.network_error, Toast.LENGTH_LONG).show()
            return
        }
        downloads.start(record, url)
        Toast.makeText(this, R.string.download_started, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_FID = "extra_fid"

        fun open(context: Context, item: FileItem) {
            context.startActivity(
                Intent(context, BookActivity::class.java).putExtra(EXTRA_FID, item.fileUniqueId)
            )
        }

        fun openByFid(context: Context, fid: String) {
            context.startActivity(Intent(context, BookActivity::class.java).putExtra(EXTRA_FID, fid))
        }
    }
}
