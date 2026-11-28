package dev.serena.vault.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.ActivitySearchBinding
import dev.serena.vault.net.FileItem
import dev.serena.vault.net.Shelves
import dev.serena.vault.util.Cover
import dev.serena.vault.util.Format
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Search — a full screen, never an overlay over the home.
 *
 * The field stays pinned on top while the keyboard resizes the body
 * (adjustResize), so the layout can't be broken by the soft keyboard.
 * One body, four designed states at a time:
 *   idle (recent searches + suggestions) → loading (skeleton rows)
 *   → results (books + matching authors) → no-match / error+retry.
 */
class SearchActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySearchBinding
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val api get() = VaultApp.instance.api
    private val prefs get() = VaultApp.instance.prefs

    private lateinit var adapter: SearchAdapter
    private val debouncer = Handler(Looper.getMainLooper())
    private var searchJob: Job? = null
    private var shelvesCache: Shelves? = null
    /** Bumped per search; a stale in-flight search must not render over a newer one. */
    private var searchGeneration = 0

    private var lastQuery = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.hide()

        adapter =
            SearchAdapter(
                onBook = { BookActivity.openByFid(this, it) },
                onAuthor = { searchFor(it) }
            )
        binding.resultsList.layoutManager = LinearLayoutManager(this)
        binding.resultsList.adapter = adapter

        binding.searchBack.setOnClickListener { finish() }
        binding.errorRetry.setOnClickListener { runSearch(lastQuery) }

        binding.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch(binding.searchInput.text.toString())
                true
            } else false
        }
        binding.searchInput.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    val text = s?.toString().orEmpty()
                    binding.searchClear.isVisible = text.isNotEmpty()
                    debouncer.removeCallbacksAndMessages(null)
                    if (text.isBlank()) {
                        searchJob?.cancel()
                        showIdle()
                    } else {
                        debouncer.postDelayed({ runSearch(text) }, 350)
                    }
                }
            }
        )
        binding.searchClear.setOnClickListener {
            binding.searchInput.setText("")
            binding.searchInput.requestFocus()
            showIme()
        }

        loadSuggestions()
        binding.searchInput.requestFocus()
        showIme()
    }

    // ── states ────────────────────────────────────────────────────────── #

    private fun showIdle() {
        searchJob?.cancel()
        searchGeneration++ // any in-flight search is now stale
        lastQuery = ""
        binding.resultsList.isVisible = false
        binding.loadingState.isVisible = false
        binding.emptyState.isVisible = false
        binding.errorState.isVisible = false
        binding.idleState.isVisible = true
        renderRecents()
    }

    private fun renderRecents() {
        val container = binding.recentsContainer
        container.removeAllViews()
        binding.recentsLabel.isVisible = false
        scope.launch(Dispatchers.IO) {
            val recents = prefs.recentSearches()
            launch(Dispatchers.Main) {
                recents.forEach { chip(container, it) { searchFor(it) } }
                binding.recentsLabel.isVisible = recents.isNotEmpty()
            }
        }
    }

    private fun loadSuggestions() {
        scope.launch {
            val shelves =
                runCatching {
                    shelvesCache ?: api.shelves(12).also { shelvesCache = it }
                }.getOrNull() ?: return@launch
            val items =
                (shelves.authors.take(6) + shelves.genres.take(6))
                    .map { it.name }
                    .distinct()
                    .take(10)
            val container = binding.suggestContainer
            container.removeAllViews()
            items.forEach { chip(container, it) { searchFor(it) } }
        }
    }

    private fun chip(container: ViewGroup, label: String, onClick: () -> Unit) {
        val tv =
            LayoutInflater.from(this).inflate(R.layout.item_chip, container, false) as TextView
        tv.text = label
        tv.setOnClickListener { onClick() }
        container.addView(tv)
    }

    private fun showLoading() {
        binding.idleState.isVisible = false
        binding.resultsList.isVisible = false
        binding.emptyState.isVisible = false
        binding.errorState.isVisible = false
        binding.loadingState.isVisible = true
    }

    private fun showResults(books: List<FileItem>, authors: List<String>) {
        binding.idleState.isVisible = false
        binding.loadingState.isVisible = false
        binding.errorState.isVisible = false
        if (books.isEmpty() && authors.isEmpty()) {
            binding.emptyText.text = getString(R.string.no_results, lastQuery)
            binding.emptyState.isVisible = true
            binding.resultsList.isVisible = false
            return
        }
        adapter.submit(books, authors)
        binding.resultsList.isVisible = true
        binding.emptyState.isVisible = false
    }

    private fun showError() {
        binding.idleState.isVisible = false
        binding.loadingState.isVisible = false
        binding.emptyState.isVisible = false
        binding.resultsList.isVisible = false
        binding.errorState.isVisible = true
    }

    // ── search ────────────────────────────────────────────────────────── #

    private fun searchFor(query: String) {
        binding.searchInput.setText(query)
        runSearch(query)
    }

    private fun runSearch(raw: String) {
        val q = raw.trim()
        if (q.isBlank()) {
            showIdle()
            return
        }
        lastQuery = q
        if (q != binding.searchInput.text.toString()) binding.searchInput.setText(q)
        scope.launch { prefs.addRecentSearch(q) }
        showLoading()
        searchJob?.cancel()
        val generation = ++searchGeneration
        searchJob =
            scope.launch {
                val books =
                    runCatching { api.files(q, null, "recent", 30, 0).files }.getOrNull()
                val authors =
                    runCatching {
                        val shelves = shelvesCache ?: api.shelves(40).also { shelvesCache = it }
                        shelves.authors
                            .filter { it.name.contains(q, ignoreCase = true) }
                            .map { it.name }
                            .take(6)
                    }.getOrNull()
                // A newer search (or clearing the field) superseded us - drop this render.
                if (generation != searchGeneration) return@launch
                if (books == null && authors == null) {
                    showError()
                } else {
                    showResults(books.orEmpty(), authors.orEmpty())
                }
            }
    }

    private fun showIme() {
        binding.searchInput.post {
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(binding.searchInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ── results adapter ───────────────────────────────────────────────── #

    private class SearchAdapter(
        private val onBook: (String) -> Unit,
        private val onAuthor: (String) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private sealed class Row {
            data class Section(val label: String) : Row()
            data class Book(val item: FileItem) : Row()
            data class Author(val name: String) : Row()
        }

        private val rows = mutableListOf<Row>()

        fun submit(books: List<FileItem>, authors: List<String>) {
            rows.clear()
            if (books.isNotEmpty()) {
                rows.add(Row.Section(label = "")) // label set at bind (needs context)
                books.forEach { rows.add(Row.Book(it)) }
            }
            if (authors.isNotEmpty()) {
                rows.add(Row.Section(label = ""))
                authors.forEach { rows.add(Row.Author(it)) }
            }
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int =
            when (rows[position]) {
                is Row.Section -> 0
                is Row.Book -> 1
                is Row.Author -> 2
            }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return when (viewType) {
                0 -> SectionVH(inf.inflate(R.layout.item_search_section, parent, false) as TextView)
                1 -> BookVH(inf.inflate(R.layout.item_search_book, parent, false))
                else -> AuthorVH(inf.inflate(R.layout.item_author_row, parent, false))
            }
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Section -> {
                    // sections are ordered: first = Books, second = Authors
                    val ctx = holder.itemView.context
                    val idx = rows.subList(0, position).count { it is Row.Section }
                    (holder as SectionVH).label.text =
                        ctx.getString(if (idx == 0) R.string.search_books else R.string.search_authors)
                }
                is Row.Book -> (holder as BookVH).bind(row.item)
                is Row.Author -> (holder as AuthorVH).bind(row.name)
            }
        }

        inner class SectionVH(view: TextView) : RecyclerView.ViewHolder(view) {
            val label: TextView = view
        }

        inner class BookVH(view: View) : RecyclerView.ViewHolder(view) {
            private val cover = view.findViewById<android.widget.ImageView>(R.id.cover)
            private val title = view.findViewById<TextView>(R.id.title)
            private val author = view.findViewById<TextView>(R.id.author)
            private val meta = view.findViewById<TextView>(R.id.meta)

            init {
                itemView.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        (rows[pos] as? Row.Book)?.let { onBook(it.item.fileUniqueId) }
                    }
                }
            }

            fun bind(item: FileItem) {
                Cover.load(cover, item.fileUniqueId, item.coverUrl)
                title.text = item.title
                author.text =
                    buildString {
                        if (item.author.isNotBlank()) append(item.author)
                        if (item.series.isNotBlank()) {
                            if (isNotEmpty()) append("  ·  ")
                            append(item.series)
                        }
                    }
                meta.text =
                    buildString {
                        val kind =
                            when (item.kind) {
                                "audio" -> itemView.context.getString(R.string.kind_audio)
                                "ebook" -> itemView.context.getString(R.string.kind_ebook)
                                else -> itemView.context.getString(R.string.kind_other)
                            }
                        append(kind)
                        val d = Format.clockShort(item.duration)
                        if (d.isNotBlank()) append("  ·  ").append(d)
                    }
            }
        }

        inner class AuthorVH(view: View) : RecyclerView.ViewHolder(view) {
            private val name = view.findViewById<TextView>(R.id.name)
            private val sub = view.findViewById<TextView>(R.id.sub)

            fun bind(authorName: String) {
                name.text = authorName
                sub.text = itemView.context.getString(R.string.search_author_sub, authorName)
                itemView.setOnClickListener { onAuthor(authorName) }
            }
        }
    }
}
