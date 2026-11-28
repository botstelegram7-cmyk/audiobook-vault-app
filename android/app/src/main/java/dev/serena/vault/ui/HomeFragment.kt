package dev.serena.vault.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.FragmentHomeBinding
import dev.serena.vault.net.Bookmark
import dev.serena.vault.net.FileItem
import dev.serena.vault.net.PagedFiles
import dev.serena.vault.net.Shelves
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The Library home: greeting, Continue Listening, Recently Added,
 * Your Shelves (series), Authors, Genres and the full browse list -
 * with skeleton loading and one tap-to-filter per row.
 */
class HomeFragment : Fragment(), MainActivity.Refreshable {

    /** The home screen's four first-load fetches (null = that one failed). */
    private data class HomeLoad(
        val shelves: Shelves?,
        val files: PagedFiles?,
        val marks: List<Bookmark>?,
        val audio: PagedFiles?
    )

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: HomeAdapter
    private var scope: CoroutineScope? = null

    private val marks = mutableListOf<Bookmark>()
    private var recent: List<FileItem> = emptyList()
    /** The home "Audiobooks" feed: most-played audio, always visible. */
    private var featuredAudio: List<FileItem> = emptyList()
    private var shelvesData = Shelves()
    private val browse = mutableListOf<FileItem>()
    private var browseTotal = 0
    private var browseOffset = 0
    private var browsing = false
    private var filter: Filter = Filter.None
    private var firstLoadDone = false

    private val debouncer = Handler(Looper.getMainLooper())
    private var searchRunnable: Runnable? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        adapter =
            HomeAdapter(
                onBook = { openBook(it) },
                onRowBook = { openBookByRow(it) },
                onChip = { shelf, kind ->
                    when (kind) {
                        HomeRow.CHIP_SHELF -> applyFilter(Filter.Series(shelf.name))
                        else -> applyFilter(Filter.Genre(shelf.name))
                    }
                },
                onMore = { f -> if (f == null) openSavedTab() else applyFilter(f) },
                onSeeAll = { f -> if (f == null) openSavedTab() else applyFilter(f) },
                onLoadMore = { loadBrowse(reset = false) }
            )
        binding.homeList.layoutManager = LinearLayoutManager(requireContext())
        binding.homeList.adapter = adapter
        binding.homeList.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recycler: RecyclerView, dx: Int, dy: Int) {
                    val lm = recycler.layoutManager as? LinearLayoutManager ?: return
                    val last = lm.findLastVisibleItemPosition()
                    val footer = adapter.footerPosition
                    if (footer >= 0 && last >= footer - 2) loadBrowse(reset = false)
                }
            }
        )

        // search bar
        binding.searchInput.setOnEditorActionListener { _, _, _ ->
            applySearch(binding.searchInput.text.toString())
            true
        }
        binding.searchInput.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    searchRunnable?.let { debouncer.removeCallbacks(it) }
                    val text = s?.toString().orEmpty()
                    val r =
                        Runnable {
                            // The view may be gone by the time this runs (the user
                            // opened a book / navigated away) - never touch a dead
                            // binding (this was the HomeFragment NPE crash).
                            if (_binding == null) return@Runnable
                            if (binding.searchBar.isVisible) applySearch(text)
                        }
                    searchRunnable = r
                    debouncer.postDelayed(r, 450)
                }
            }
        )
        binding.searchClose.setOnClickListener { clearSearch() }

        binding.homeRetry.setOnClickListener {
            firstLoadDone = false
            loadAll()
        }

        viewLifecycleOwner.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) loadAll()
            }
        )
        loadAll()
    }

    override fun refresh() {
        loadAll()
    }

    /** Asked by the toolbar search icon. */
    fun enterSearch() {
        binding.searchBar.isVisible = true
        syncSearchPadding()
        binding.searchInput.requestFocus()
        val imm =
            requireContext()
                .getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(
            binding.searchInput,
            android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT
        )
    }

    /**
     * Search is a *state*, not an overlay: while the bar is visible the list
     * content is pushed below it (top padding = bar height + its margin) so
     * results and the keyboard never overlap the home UI.  Restored when the
     * bar hides.
     */
    private fun syncSearchPadding() {
        val bar = binding.searchBar
        val list = binding.homeList
        val density = resources.displayMetrics.density
        if (bar.isVisible) {
            bar.post {
                val topMargin =
                    (bar.layoutParams as? android.view.ViewGroup.MarginLayoutParams)
                        ?.topMargin ?: 0
                list.setPadding(
                    list.paddingLeft,
                    bar.height + topMargin + (4 * density).toInt(),
                    list.paddingRight,
                    list.paddingBottom
                )
            }
        } else {
            list.setPadding(list.paddingLeft, (14 * density).toInt(), list.paddingRight, list.paddingBottom)
        }
    }

    private fun applySearch(q: String) {
        applyFilter(if (q.isBlank()) Filter.None else Filter.Search(q))
    }

    private fun clearSearch() {
        debouncer.removeCallbacksAndMessages(null)
        binding.searchInput.setText("")
        binding.searchBar.isVisible = false
        syncSearchPadding()
        applyFilter(Filter.None)
    }

    private fun applyFilter(f: Filter) {
        if (filter == f) return
        filter = f
        loadBrowse(reset = true)
    }

    // ── data ──────────────────────────────────────────────────────────── #

    private fun loadAll() {
        val sc = scope ?: return
        if (!firstLoadDone) binding.homeSkeleton.isVisible = true
        sc.launch {
            val api = VaultApp.instance.api
            val (shelvesRes, filesRes, marksRes, audioRes) =
                kotlinx.coroutines.coroutineScope {
                    val shelvesP = async { runCatching { api.shelves() }.getOrNull() }
                    val filesP =
                        async { runCatching { api.files("", null, "recent", 30, 0) }.getOrNull() }
                    val marksP = async { runCatching { api.bookmarks() }.getOrNull() }
                    // The home "Audiobooks" feed: most-played audio, so the
                    // catalog's audiobooks are one glance away even when the
                    // newest uploads happen to be ebooks.
                    val audioP =
                        async { runCatching { api.files("", "audio", "popular", 6, 0) }.getOrNull() }
                    HomeLoad(
                        shelvesP.await(), filesP.await(), marksP.await(), audioP.await()
                    )
                }

            shelvesData = shelvesRes ?: shelvesData
            marks.clear()
            marksRes?.let { marks.addAll(it.filter { m -> m.positionMs > 0 }) }
            if (filesRes != null) {
                recent = filesRes.files.take(6)
                if (filter is Filter.None || filter is Filter.Search) {
                    browse.clear()
                    browse.addAll(filesRes.files)
                    browseTotal = filesRes.total
                    browseOffset = filesRes.files.size
                }
            }
            audioRes?.let { featuredAudio = it.files.take(6) }

            firstLoadDone = true
            binding.homeSkeleton.isVisible = false

            // The catalog (files) is the heart of this screen: if it failed
            // there is nothing to show, so say so instead of rendering an
            // empty library.  Shelves/bookmarks failing alone is cosmetic.
            val catalogMissing = filesRes == null && recent.isEmpty() && browse.isEmpty()
            if (catalogMissing) {
                binding.homeErrorText.setText(R.string.connection_failed)
                binding.homeRetry.isVisible = true
                binding.homeError.isVisible = true
                binding.homeList.isVisible = false
            } else {
                binding.homeError.isVisible = false
                binding.homeList.isVisible = true
                render()
            }
        }
    }

    private fun loadBrowse(reset: Boolean) {
        val sc = scope ?: return
        if (browsing) return
        if (!reset && browseOffset >= browseTotal) return
        browsing = true
        sc.launch {
            val res =
                runCatching {
                    VaultApp.instance.api.files(
                        filter.query(),
                        filter.kind(),
                        "recent",
                        30,
                        if (reset) 0 else browseOffset
                    )
                }.getOrNull()
            browsing = false
            if (res != null) {
                if (reset) {
                    browse.clear()
                    browseTotal = res.total
                    browseOffset = res.files.size
                    browse.addAll(res.files)
                    if (filter is Filter.None) {
                        binding.homeList.scrollToPosition(0)
                    }
                } else {
                    browse.addAll(res.files)
                    browseOffset = res.offset + res.files.size
                }
            }
            render()
        }
    }

    // ── rendering ─────────────────────────────────────────────────────── #

    private fun render() {
        try {
            renderRows()
        } catch (t: Throwable) {
            // A data anomaly must never take the app down with it: show the
            // in-screen error (retry reloads) instead of an uncaught crash.
            android.util.Log.e("HomeFragment", "render failed", t)
            binding.homeList.isVisible = false
            binding.homeErrorText.setText(R.string.render_failed)
            binding.homeRetry.isVisible = true
            binding.homeError.isVisible = true
        }
    }

    private fun renderRows() {
        val rows = buildList {
            if (filter is Filter.None) {
                add(HomeRow.Header)
                if (marks.isNotEmpty()) {
                    add(HomeRow.Section(getString(R.string.section_continue), showAll = true))
                    add(
                        HomeRow.RowCards(
                            marks.take(3).map { m ->
                                RowBook(
                                    m.fileUniqueId,
                                    m.title,
                                    m.author,
                                    m.coverUrl,
                                    m.duration,
                                    progressMs = m.positionMs,
                                    kind = m.kind
                                )
                            },
                            showMore = true
                        )
                    )
                }
                if (recent.isNotEmpty()) {
                    add(HomeRow.Section(getString(R.string.section_recent)))
                    add(
                        HomeRow.RowCards(
                            recent.map { it.toRowBook() },
                            showMore = false
                        )
                    )
                }
                if (featuredAudio.isNotEmpty()) {
                    add(
                        HomeRow.Section(
                            getString(R.string.section_audiobooks),
                            showAll = true,
                            filter = Filter.AudioOnly
                        )
                    )
                    add(
                        HomeRow.RowCards(
                            featuredAudio.map { it.toRowBook() },
                            showMore = true,
                            filter = Filter.AudioOnly
                        )
                    )
                }
                if (shelvesData.series.isNotEmpty()) {
                    add(HomeRow.Section(getString(R.string.section_shelves)))
                    add(HomeRow.Chips(shelvesData.series, HomeRow.CHIP_SHELF))
                }
                if (shelvesData.authors.isNotEmpty()) {
                    add(HomeRow.Section(getString(R.string.section_authors)))
                    add(HomeRow.Chips(shelvesData.authors, HomeRow.CHIP_PLAIN))
                }
                if (shelvesData.genres.isNotEmpty()) {
                    add(HomeRow.Section(getString(R.string.section_genres)))
                    add(HomeRow.Chips(shelvesData.genres, HomeRow.CHIP_PLAIN))
                }
                add(
                    HomeRow.Section(
                        getString(R.string.section_all) + "  ·  ${browseTotal}"
                    )
                )
            } else {
                add(HomeRow.Section(filter.title(requireContext())))
            }
            if (browse.isNotEmpty()) browse.forEach { add(HomeRow.BookCard(it)) }
            if (browse.isNotEmpty() || filter is Filter.None) add(HomeRow.Footer)
        }
        adapter.submit(rows)
        val filteredEmpty = filter !is Filter.None && browse.isEmpty()
        binding.homeList.isVisible = !filteredEmpty
        if (filteredEmpty) {
            binding.homeErrorText.text = getString(R.string.no_results, filter.query())
            binding.homeRetry.isVisible = false
            binding.homeError.isVisible = true
        }
    }

    // ── navigation ────────────────────────────────────────────────────── #

    private fun openBook(item: FileItem) {
        BookActivity.open(requireContext(), item)
    }

    private fun openBookByRow(row: RowBook) {
        BookActivity.openByFid(requireContext(), row.fid)
    }

    private fun openSavedTab() {
        (activity as? MainActivity)?.showSavedTab()
    }

    private fun FileItem.toRowBook() =
        RowBook(
            fileUniqueId,
            title,
            author,
            coverUrl,
            duration,
            kind = kind
        )

    override fun onDestroyView() {
        super.onDestroyView()
        scope?.cancel()
        scope = null
        // Drop any pending debounced search so it can't fire on a dead view.
        debouncer.removeCallbacksAndMessages(null)
        searchRunnable = null
        _binding = null
    }
}
