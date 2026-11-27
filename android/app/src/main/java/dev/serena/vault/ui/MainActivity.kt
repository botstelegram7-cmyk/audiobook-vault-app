package dev.serena.vault.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.ActivityMainBinding

/**
 * The shell: toolbar, bottom navigation (Discover / Saved / Downloads) and
 * the server-connection onboarding dialog.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val discover by lazy { DiscoverFragment() }
    private val saved by lazy { SavedFragment() }
    private val downloads by lazy { DownloadsFragment() }
    private var currentTab: Fragment? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupBottomNav()
        showTab(discover)
        requestNotificationPermission()

        if (!VaultApp.instance.prefs.serverConfigured) {
            showServerDialog(isOnboarding = true)
        }
    }

    override fun onResume() {
        super.onResume()
        // a server change while away should refresh whatever tab is visible
        (currentTab as? Refreshable)?.refresh()
    }

    private fun setupBottomNav() {
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_settings) {
                showServerDialog(isOnboarding = false)
                true
            } else false
        }
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.tab_discover -> { showTab(discover); true }
                R.id.tab_saved -> { showTab(saved); true }
                R.id.tab_downloads -> { showTab(downloads); true }
                else -> false
            }
        }
    }

    private fun showTab(fragment: Fragment) {
        currentTab = fragment
        if (supportFragmentManager.findFragmentById(R.id.fragment_container) !== fragment) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragment_container, fragment)
                .commit()
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun showServerDialog(isOnboarding: Boolean) {
        val view = layoutInflater.inflate(R.layout.dialog_server, null)
        val input = view.findViewById<EditText>(R.id.server_input)
        input.setText(VaultApp.instance.prefs.apiBase)
        val dialog =
            MaterialAlertDialogBuilder(this)
                .setTitle(if (isOnboarding) R.string.server_required else R.string.server_title)
                .setView(view)
                .setPositiveButton(R.string.save) { _, _ ->
                    val url = input.text.toString().trim()
                    if (url.isNotBlank() && url.startsWith("http")) {
                        VaultApp.instance.prefs.apiBase = url
                        (currentTab as? Refreshable)?.refresh()
                    } else {
                        Toast.makeText(this, R.string.server_required, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(R.string.cancel) { _, _ ->
                    if (isOnboarding) finish()
                }
                .setCancelable(!isOnboarding)
                .create()
        dialog.show()
    }

    /** Lets the activity refresh the visible tab after a server change. */
    interface Refreshable {
        fun refresh()
    }
}
