package dev.serena.vault.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.FragmentSavedBinding
import dev.serena.vault.net.Api
import dev.serena.vault.net.Bookmark
import dev.serena.vault.player.PlayerActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Saved: this device's bookmarks (saved playback positions), synced through
 * the shared database.  Tap to resume, cross to remove.
 */
class SavedFragment : Fragment(), MainActivity.Refreshable {

    private var _binding: FragmentSavedBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: BookmarkAdapter
    private var scope: CoroutineScope? = null
    private var scopeJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSavedBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val job = SupervisorJob()
        scopeJob = job
        scope = CoroutineScope(job + Dispatchers.Main)
        adapter =
            BookmarkAdapter(
                onClick = { mark -> open(mark) },
                onDelete = { mark -> confirmDelete(mark) }
            )
        binding.list.layoutManager = LinearLayoutManager(requireContext())
        binding.list.adapter = adapter
        binding.refresh.setOnRefreshListener { load() }
        viewLifecycleOwner.lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_START) load()
            }
        )
        load()
    }

    override fun refresh() {
        load()
    }

    private fun load() {
        val sc = scope ?: return
        binding.refresh.isRefreshing = true
        sc.launch {
            val marks: List<Bookmark> =
                runCatching { VaultApp.instance.api.bookmarks() }.getOrElse {
                    if (it is Api.NoServerConfigured) {
                        (activity as? MainActivity)?.showServerDialog(isOnboarding = true)
                    }
                    emptyList()
                }
            adapter.submit(marks)
            binding.emptyState.isVisible = marks.isEmpty()
            binding.list.isVisible = marks.isNotEmpty()
            binding.refresh.isRefreshing = false
        }
    }

    private fun open(mark: Bookmark) {
        PlayerActivity.open(
            requireActivity() as MainActivity,
            mark.fileUniqueId,
            null,
            mark.title,
            mark.author,
            mark.coverUrl
        )
    }

    private fun confirmDelete(mark: Bookmark) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.delete_bookmark)
            .setMessage(mark.title.ifBlank { getString(R.string.untitled) })
            .setPositiveButton(R.string.delete) { _, _ -> delete(mark) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun delete(mark: Bookmark) {
        scope?.launch {
            runCatching { VaultApp.instance.api.deleteBookmark(mark.fileUniqueId) }
                .onSuccess { load() }
                .onFailure {
                    Toast.makeText(requireContext(), R.string.network_error, Toast.LENGTH_SHORT)
                        .show()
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
