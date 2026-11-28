package dev.serena.vault.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.ActivityMainBinding
import dev.serena.vault.util.CrashReport

/**
 * The shell: toolbar, bottom navigation (Library / Saved / Downloads).
 *
 * There is NO onboarding wall: the server url is baked into the APK at
 * build time, so first launch goes straight into the library.  The gear
 * icon still offers the server override for self-hosters.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val home by lazy { HomeFragment() }
    private val saved by lazy { SavedFragment() }
    private val downloads by lazy { DownloadsFragment() }
    private var currentTab: Fragment? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupToolbar()
        setupBottomNav()
        showTab(home)
        binding.bottomNav.selectedItemId = R.id.tab_discover
        requestNotificationPermission()
        intent?.getStringExtra(EXTRA_OPEN_TAB)?.let { openTab(it) }
        binding.root.post(::offerCrashReport)
    }

    /**
     * If the app crashed on a previous start, show what happened - the log
     * is also copyable, so a field crash can be reported back without
     * adb/root.  Each log file is offered exactly once.
     */
    private fun offerCrashReport() {
        val log = CrashReport.nextUnshown(this) ?: return
        val text = CrashReport.readTrimmed(log)
        CrashReport.markShown(this, log)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.crash_dialog_title)
            .setMessage(text)
            .setCancelable(false)
            .setPositiveButton(R.string.crash_dialog_ok, null)
            .setNeutralButton(R.string.crash_dialog_copy) { _, _ ->
                val clip =
                    getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clip.setPrimaryClip(
                    android.content.ClipData.newPlainText("vault crash log", text)
                )
                Toast.makeText(this, R.string.crash_dialog_copied, Toast.LENGTH_LONG).show()
            }
            .show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_TAB)?.let { openTab(it) }
    }

    private fun openTab(tab: String) {
        binding.bottomNav.selectedItemId =
            when (tab) {
                TAB_SAVED -> R.id.tab_saved
                TAB_DOWNLOADS -> R.id.tab_downloads
                else -> R.id.tab_discover
            }
    }

    /** Public navigation hook for in-app actions (e.g. empty-state buttons). */
    fun openLibrary() {
        binding.bottomNav.selectedItemId = R.id.tab_discover
    }

    override fun onResume() {
        super.onResume()
        // a server change while away should refresh whatever tab is visible
        (currentTab as? Refreshable)?.refresh()
    }

    private fun setupToolbar() {
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_search -> {
                    startActivity(Intent(this, SearchActivity::class.java))
                    true
                }
                R.id.action_settings -> {
                    startActivity(Intent(this, SettingsActivity::class.java))
                    true
                }
                else -> false
            }
        }
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.tab_discover -> { showTab(home); true }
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

    /** Used by Home's "Continue Listening → see all". */
    fun showSavedTab() {
        binding.bottomNav.selectedItemId = R.id.tab_saved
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

    /** Power-user server override (the default is baked in at build time). */
    fun showServerDialog() {
        MainActivity.showServerDialog(this) { (currentTab as? Refreshable)?.refresh() }
    }

    /** Lets the activity refresh the visible tab after a server change. */
    interface Refreshable {
        fun refresh()
    }

    companion object {
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        const val TAB_SAVED = "saved"
        const val TAB_DOWNLOADS = "downloads"

        /** The server-url override dialog, shared with Settings. */
        fun showServerDialog(activity: AppCompatActivity, onSaved: () -> Unit = {}) {
            val view = activity.layoutInflater.inflate(R.layout.dialog_server, null)
            val input = view.findViewById<EditText>(R.id.server_input)
            input.setText(VaultApp.instance.prefs.apiBase)
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.server_title)
                .setMessage(R.string.server_explain)
                .setView(view)
                .setPositiveButton(R.string.save) { _, _ ->
                    val url = input.text.toString().trim()
                    if (url.isNotBlank() && url.startsWith("http")) {
                        VaultApp.instance.prefs.apiBase = url
                        onSaved()
                    } else {
                        Toast.makeText(activity, R.string.server_required, Toast.LENGTH_LONG)
                            .show()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }
}
