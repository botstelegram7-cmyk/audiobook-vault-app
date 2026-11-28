package dev.serena.vault.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import dev.serena.vault.R
import dev.serena.vault.net.FileItem
import dev.serena.vault.net.ShelfItem
import dev.serena.vault.util.Cover
import dev.serena.vault.util.Format

/** What the browse list currently shows. */
sealed class Filter {
    data object None : Filter()
    data class Search(val q: String) : Filter()
    data class Author(val name: String) : Filter()
    data class Genre(val name: String) : Filter()
    data class Series(val name: String) : Filter()
    data object AudioOnly : Filter()

    fun title(ctx: android.content.Context): String =
        when (this) {
            is None -> ctx.getString(R.string.section_all)
            is Search -> if (q.isBlank()) ctx.getString(R.string.section_all) else "“$q”"
            is Author -> "By $name"
            is Genre -> name
            is Series -> name
            is AudioOnly -> ctx.getString(R.string.section_audiobooks)
        }

    fun query(): String =
        when (this) {
            is None -> ""
            is Search -> q
            is Author -> name
            is Genre -> name
            is Series -> name
            is AudioOnly -> ""
        }

    /** Catalog kind filter (the browse list honours this). */
    fun kind(): String? =
        when (this) {
            is AudioOnly -> "audio"
            else -> null
        }
}

/** One book as shown in the horizontal rows (Continue Listening / Recently
 * Added / Related).  [progressMs] set → a "resume from" line is shown.
 */
data class RowBook(
    val fid: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val durationSec: Long,
    val progressMs: Long? = null,
    val kind: String = "audio"
)

/** The row model of the home RecyclerView. */
sealed class HomeRow {
    data object Header : HomeRow()
    /** [filter] set → "See all" applies that filter instead of the Saved tab. */
    data class Section(
        val title: String,
        val showAll: Boolean = false,
        val filter: Filter? = null
    ) : HomeRow()
    data class RowCards(
        val items: List<RowBook>,
        val showMore: Boolean = false,
        val filter: Filter? = null
    ) : HomeRow()
    data class Chips(val items: List<ShelfItem>, val kind: Int) : HomeRow()
    data class BookCard(val item: FileItem) : HomeRow()
    data object Footer : HomeRow()

    companion object {
        const val CHIP_SHELF = 0
        const val CHIP_PLAIN = 1
    }
}

/**
 * The Library home: a single RecyclerView with header, section titles,
 * cover rows, chip rows and full-width book cards.
 */
class HomeAdapter(
    private val onBook: (FileItem) -> Unit,
    private val onRowBook: (RowBook) -> Unit,
    private val onChip: (ShelfItem, Int) -> Unit,
    /** null → the Saved tab; else apply that filter to the browse list. */
    private val onMore: (Filter?) -> Unit,
    private val onSeeAll: (Filter?) -> Unit,
    private val onLoadMore: () -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val rows = mutableListOf<HomeRow>()

    fun submit(newRows: List<HomeRow>) {
        rows.clear()
        rows.addAll(newRows)
        notifyDataSetChanged()
    }

    val footerPosition: Int get() = rows.indexOfLast { it is HomeRow.Footer }

    override fun getItemViewType(position: Int): Int =
        when (rows[position]) {
            is HomeRow.Header -> 0
            is HomeRow.Section -> 1
            is HomeRow.RowCards -> 2
            is HomeRow.Chips -> 3
            is HomeRow.BookCard -> 4
            is HomeRow.Footer -> 5
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inf = LayoutInflater.from(parent.context)
        return when (viewType) {
            0 -> HeaderVH(inf.inflate(R.layout.item_home_header, parent, false))
            1 -> SectionVH(inf.inflate(R.layout.item_home_section, parent, false))
            2 -> RowCardsVH(inf.inflate(R.layout.item_home_row_cards, parent, false))
            3 -> ChipsVH(inf.inflate(R.layout.item_chip_row, parent, false))
            4 -> BookCardVH(inf.inflate(R.layout.item_book_card, parent, false))
            else ->
                FooterVH(
                    View(parent.context).apply {
                        layoutParams =
                            RecyclerView.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                8
                            )
                    }
                )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is HomeRow.Header -> (holder as HeaderVH).bind()
            is HomeRow.Section -> (holder as SectionVH).bind(row)
            is HomeRow.RowCards -> (holder as RowCardsVH).bind(row)
            is HomeRow.Chips -> (holder as ChipsVH).bind(row)
            is HomeRow.BookCard -> (holder as BookCardVH).bind(row.item)
            is HomeRow.Footer -> Unit
        }
    }

    override fun getItemCount(): Int = rows.size

    // ── view holders ──────────────────────────────────────────────────── #

    inner class HeaderVH(view: View) : RecyclerView.ViewHolder(view) {
        private val greeting: TextView = view.findViewById(R.id.header_greeting)

        fun bind() {
            val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            val res =
                when {
                    hour in 5..11 -> R.string.greeting_morning
                    hour in 12..16 -> R.string.greeting_afternoon
                    else -> R.string.greeting_evening
                }
            greeting.setText(res)
        }
    }

    inner class SectionVH(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.section_title)
        private val all: TextView = view.findViewById(R.id.section_all)

        fun bind(row: HomeRow.Section) {
            title.text = row.title
            if (row.showAll) {
                all.visibility = View.VISIBLE
                all.text = "See all"
                all.setOnClickListener { onSeeAll(row.filter) }
            } else {
                all.visibility = View.GONE
            }
        }
    }

    inner class RowCardsVH(view: View) : RecyclerView.ViewHolder(view) {
        // NOTE: the slots are FrameLayouts in item_home_row_cards.xml - a
        // List<LinearLayout> here used to ClassCastException the moment a
        // row card row was laid out (latent since the v1.0.1 redesign,
        // masked while /files requests timed out).
        private val slots: List<FrameLayout> =
            listOf(
                view.findViewById(R.id.slot_0),
                view.findViewById(R.id.slot_1),
                view.findViewById(R.id.slot_2)
            )
        private val more: ImageButton = view.findViewById(R.id.row_more)

        fun bind(row: HomeRow.RowCards) {
            slots.forEachIndexed { index, slot ->
                slot.removeAllViews()
                val item = row.items.getOrNull(index) ?: return@forEachIndexed
                val card =
                    LayoutInflater.from(slot.context)
                        .inflate(R.layout.item_row_book, slot, false)
                val cover: ImageView = card.findViewById(R.id.row_cover)
                val title: TextView = card.findViewById(R.id.row_title)
                val author: TextView = card.findViewById(R.id.row_author)
                val badge: TextView = card.findViewById(R.id.row_badge)
                val progress: TextView = card.findViewById(R.id.row_progress)
                Cover.load(cover, item.fid, item.coverUrl)
                title.text = item.title.ifBlank { slot.context.getString(R.string.untitled) }
                author.text = item.author
                when {
                    item.progressMs != null -> {
                        progress.visibility = View.VISIBLE
                        progress.text =
                            if (item.durationSec > 0) {
                                "Resume ${Format.clock(item.progressMs!! / 1000)}"
                            } else {
                                Format.clock(item.progressMs!! / 1000)
                            }
                    }
                    item.durationSec > 0 -> {
                        badge.visibility = View.VISIBLE
                        badge.text = Format.clockShort(item.durationSec)
                    }
                    else -> Unit
                }
                card.setOnClickListener { onRowBook(item) }
                slot.addView(card)
            }
            more.visibility = if (row.showMore) View.VISIBLE else View.GONE
            more.setOnClickListener { onMore(row.filter) }
        }
    }

    inner class ChipsVH(view: View) : RecyclerView.ViewHolder(view) {
        private val container: LinearLayout = view.findViewById(R.id.chip_container)

        fun bind(row: HomeRow.Chips) {
            container.removeAllViews()
            val max = 8
            row.items.take(max).forEach { shelf ->
                val chip: View
                if (row.kind == HomeRow.CHIP_SHELF) {
                    chip =
                        LayoutInflater.from(container.context)
                            .inflate(R.layout.item_shelf, container, false)
                    chip.findViewById<TextView>(R.id.shelf_name).text = shelf.name
                    chip.findViewById<TextView>(R.id.shelf_count).text =
                        container.context.getString(R.string.shelf_count, shelf.count)
                } else {
                    chip =
                        LayoutInflater.from(container.context)
                            .inflate(R.layout.item_chip, container, false)
                    (chip as TextView).text = shelf.name
                }
                chip.setOnClickListener { onChip(shelf, row.kind) }
                container.addView(chip)
            }
        }
    }

    inner class BookCardVH(view: View) : RecyclerView.ViewHolder(view) {
        private val cover: ImageView = view.findViewById(R.id.card_cover)
        private val title: TextView = view.findViewById(R.id.card_title)
        private val author: TextView = view.findViewById(R.id.card_author)
        private val meta: TextView = view.findViewById(R.id.card_meta)

        fun bind(item: FileItem) {
            Cover.load(cover, item.fileUniqueId, item.coverUrl)
            title.text = item.title.ifBlank { itemView.context.getString(R.string.untitled) }
            author.text = item.author
            val parts =
                buildList {
                    if (item.duration > 0) add(Format.clockShort(item.duration))
                    if (item.fileSize > 0) add(Format.size(item.fileSize))
                    add(itemView.context.getString(kindLabel(item.kind)))
                }
            meta.text = parts.joinToString("  ·  ")
            itemView.setOnClickListener { onBook(item) }
        }
    }

    class FooterVH(view: View) : RecyclerView.ViewHolder(view)

    private fun kindLabel(kind: String): Int =
        when (kind) {
            "audio" -> R.string.kind_audio
            "ebook" -> R.string.kind_ebook
            else -> R.string.kind_other
        }
}
