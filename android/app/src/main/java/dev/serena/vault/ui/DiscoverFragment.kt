package dev.serena.vault.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.FragmentDiscoverBinding
import dev.serena.vault.net.Api
import dev.serena.vault.net.DownloadRecord
import dev.serena.vault.net.FileItem
import dev.serena.vault.player.PlayerActivity
import dev.serena.vault.util.Format
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Discover: search the whole vault (the bot's files collection) + browse
 * with three sort modes.  Tapping an audio book opens the player; the
 * trailing button downloads it for offline playback.
 */
class DiscoverFragment : Fragment(), MainActivity.Refreshable {

    private var _binding: FragmentDiscoverBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: FileAdapter
    private var scope: CoroutineScope? = null
    private var scopeJob: kotlinx.coroutines.Job? = null
    private val handler = Handler(Looper.getMainLooper())

    private var query = ""
    private var sort = "recent"
    private var offset = 0
    private var total = 0
    private var loading = false
    private val page = 30

    private val sortLabels = arrayOf("New", "Popular", "A-Z")
    private val sortValues = arrayOf("recent", "popular", "title")
    private var sortIndex = 0

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDiscoverBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val job = SupervisorJob()
        scopeJob = job
        scope = CoroutineScope(job + Dispatchers.Main)

        adapter =
            FileAdapter(
                onClick = { file -> onFileClicked(file) },
                onAction = { file -> onActionClicked(file) }
            )
        binding.list.layoutManager = LinearLayoutManager(requireContext())
        binding.list.adapter = adapter
        binding.list.addOnScrollListener(
            object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recycler: RecyclerView, dx: Int, dy: Int) {
                    if (dy > 0) {
                        val last =
                            (binding.list.layoutManager as? LinearLayoutManager)
                                ?.findLastVisibleItemPosition() ?: 0
                        if (last >= adapter.itemCount - 5 && !loading && offset < total) {
                            loadFiles(reset = false)
                        }
                    }
                }
            }
        )

        binding.searchInput.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                v.clearFocus()
                hideKeyboard()
                runSearch()
                true
            } else false
        }
        binding.searchInput.addTextChangedListener { runSearch() }
        binding.sortButton.setOnClickListener {
            sortIndex = (sortIndex + 1) % sortValues.size
            sort = sortValues[sortIndex]
            binding.sortButton.text = sortLabels[sortIndex]
            loadFiles(reset = true)
        }
        binding.refresh.setOnRefreshListener { loadFiles(reset = true) }

        viewLifecycleOwner.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) loadFiles(reset = false)
            }
        )
        loadFiles(reset = true)
    }

    override fun refresh() {
        loadFiles(reset = true)
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(binding.searchInput.windowToken, 0)
    }

    private fun runSearch() {
        // debounce the typing
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({
            query = binding.searchInput.text.toString().trim()
            loadFiles(reset = true)
        }, 350L)
    }

    private fun loadFiles(reset: Boolean) {
        if (loading) return
        val sc = scope ?: return
        loading = true
        binding.refresh.isRefreshing = reset
        sc.launch {
            if (reset) {
                offset = 0
                binding.list.isVisible = true
                binding.emptyState.isVisible = false
            }
            try {
                val app = VaultApp.instance
                val paged = app.api.files(query, null, sort, page, offset)
                total = paged.total
                if (reset) adapter.submit(paged.files) else adapter.append(paged.files)
                offset += paged.files.size
                updateEmpty(paged.files, reset)
            } catch (e: Exception) {
                if (reset) {
                    adapter.submit(emptyList())
                    updateEmpty(emptyList(), true)
                    if (e is Api.NoServerConfigured) {
                        (activity as? MainActivity)?.showServerDialog(isOnboarding = true)
                    } else {
                        Toast.makeText(
                            requireContext(), R.string.network_error, Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } finally {
                loading = false
                binding.refresh.isRefreshing = false
            }
        }
    }

    private fun updateEmpty(currentPage: List<FileItem>, wasReset: Boolean) {
        if (wasReset && currentPage.isEmpty()) {
            binding.list.isVisible = false
            binding.emptyState.isVisible = true
            binding.emptyText.text =
                if (query.isBlank()) getString(R.string.empty_discover)
                else getString(R.string.no_results, query)
        }
    }

    private fun onFileClicked(file: FileItem) {
        val app = VaultApp.instance
        val local =
            app.downloads.manifest().firstOrNull {
                it.fileUniqueId == file.fileUniqueId &&
                    it.status == DownloadRecord.STATUS_DONE && it.localPath.isNotBlank()
            }
        PlayerActivity.open(
            requireActivity() as MainActivity,
            file.fileUniqueId,
            local?.localPath,
            file.title,
            file.author,
            file.coverUrl
        )
    }

    private fun onActionClicked(file: FileItem) {
        val app = VaultApp.instance
        val existing = app.downloads.manifest().firstOrNull { it.fileUniqueId == file.fileUniqueId }
        if (existing != null && existing.status == DownloadRecord.STATUS_DONE) {
            onFileClicked(file)
            return
        }
        if (existing != null) {
            Toast.makeText(requireContext(), R.string.download_started, Toast.LENGTH_SHORT).show()
            return
        }
        scope?.launch {
            try {
                val detail = app.api.detail(file.fileUniqueId)
                if (detail.streamable && !detail.streamUrl.isNullOrBlank()) {
                    val record =
                        DownloadRecord(
                            fileUniqueId = file.fileUniqueId,
                            title = file.title,
                            author = file.author,
                            kind = file.kind,
                            fileName = file.fileName,
                            fileSize = file.fileSize,
                            duration = file.duration,
                            coverUrl = file.coverUrl,
                            localPath = "",
                            status = DownloadRecord.STATUS_DOWNLOADING,
                            progress = 0
                        )
                    app.downloads.start(record, detail.streamUrl)
                    Toast.makeText(
                        requireContext(), R.string.download_started, Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(requireContext(), R.string.not_streamable, Toast.LENGTH_LONG)
                        .show()
                }
            } catch (e: Exception) {
                Toast.makeText(requireContext(), R.string.network_error, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        scopeJob?.cancel()
        scopeJob = null
        scope = null
        _binding = null
    }
}
