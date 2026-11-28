package dev.serena.vault.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.FragmentDownloadsBinding
import dev.serena.vault.download.DownloadManager
import dev.serena.vault.net.DownloadRecord
import dev.serena.vault.player.PlayerActivity

/**
 * Downloads: files stored on this device for offline playback, with live
 * progress and delete.
 */
class DownloadsFragment : Fragment(), MainActivity.Refreshable, DownloadManager.Listener {

    private var _binding: FragmentDownloadsBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: DownloadAdapter

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDownloadsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val app = VaultApp.instance
        adapter =
            DownloadAdapter(
                onClick = { record ->
                    if (record.status == DownloadRecord.STATUS_DONE &&
                        record.localPath.isNotBlank()
                    ) {
                        PlayerActivity.open(
                            requireActivity() as MainActivity,
                            record.fileUniqueId,
                            record.localPath,
                            record.title,
                            record.author,
                            record.coverUrl
                        )
                    } else {
                        Toast.makeText(requireContext(), R.string.download_started, Toast.LENGTH_SHORT)
                            .show()
                    }
                },
                onDelete = { record ->
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.download_delete_confirm)
                        .setMessage(record.title)
                        .setPositiveButton(R.string.delete) { _, _ ->
                            app.downloads.delete(record.fileUniqueId)
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            )
        binding.list.layoutManager = LinearLayoutManager(requireContext())
        binding.list.adapter = adapter
        binding.emptyBrowse.setOnClickListener {
            (activity as? MainActivity)?.openLibrary()
        }
        render(app.downloads.manifest())
    }

    override fun refresh() {
        render(VaultApp.instance.downloads.manifest())
    }

    override fun onProgress(records: List<DownloadRecord>) {
        view?.post { if (_binding != null) render(records) }
    }

    private fun render(records: List<DownloadRecord>) {
        adapter.submit(records)
        binding.emptyState.isVisible = records.isEmpty()
        binding.list.isVisible = records.isNotEmpty()
    }

    override fun onResume() {
        super.onResume()
        VaultApp.instance.downloads.addListener(this)
    }

    override fun onPause() {
        super.onPause()
        VaultApp.instance.downloads.removeListener(this)
    }
}
