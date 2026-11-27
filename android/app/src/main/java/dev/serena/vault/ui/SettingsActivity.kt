package dev.serena.vault.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import dev.serena.vault.BuildConfig
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.ActivitySettingsBinding
import dev.serena.vault.util.Format
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Settings - deliberately small: every row that appears is a feature the
 * app actually has.  Sections are built from data, so a new capability
 * (appearance, reading, …) gets a section when it exists, not before.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** A tappable (or informational) row. */
    private data class Row(
        val key: String,
        val title: String,
        val subtitle: String? = null,
        val value: String? = null,
        val onClick: (() -> Unit)? = null
    )

    /** A titled group of rows. */
    private data class Section(val title: String, val rows: List<Row>)

    private var developerVisible = false
    private var versionPresses = 0
    private var versionPressWindow: Runnable? = null

    private val rowsById = mutableMapOf<String, Row>()
    private val rowViews = mutableMapOf<String, Pair<TextView, TextView>>()

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            renderNotifications()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.settingsBack.setOnClickListener { finish() }
        buildSettings()
        renderNotifications()
    }

    // ── building the screen ───────────────────────────────────────────── #

    private fun buildSettings() {
        val inf = LayoutInflater.from(this)
        binding.settingsContainer.removeAllViews()

        val sections =
            buildList {
                add(sectionApp())
                add(sectionDownloads())
                add(sectionNotifications())
                add(sectionPrivacy())
                if (developerVisible) add(sectionDeveloper())
            }

        for (section in sections) {
            val header = inf.inflate(R.layout.item_setting_section, binding.settingsContainer, false) as TextView
            header.text = section.title
            binding.settingsContainer.addView(header)

            for (row in section.rows) {
                val view =
                    inf.inflate(R.layout.item_setting_row, binding.settingsContainer, false)
                val title = view.findViewById<TextView>(R.id.row_title)
                val subtitle = view.findViewById<TextView>(R.id.row_subtitle)
                val value = view.findViewById<TextView>(R.id.row_value)
                title.text = row.title
                bindRow(row, subtitle, value, view)
                binding.settingsContainer.addView(view)
            }
        }

        // async enrichments that have a loading subtitle until they resolve
        loadLibraryStats()
        loadStorageUsage()
        attachVersionUnlock()
    }

    private fun bindRow(row: Row, subtitle: TextView, value: TextView, view: View) {
        rowsById[row.key] = row
        rowViews[row.key] = subtitle to value
        row.subtitle?.let { subtitle.text = it }
        subtitle.isVisible = row.subtitle != null
        value.text = row.value
        value.isVisible = !row.value.isNullOrBlank()
        if (row.onClick != null) {
            view.setOnClickListener { row.onClick?.invoke() }
        } else {
            view.isClickable = false
        }
    }

    private fun setRow(
        key: String,
        subtitle: String? = null,
        value: String? = null
    ) {
        val row = rowsById[key] ?: return
        val (subView, valView) = rowViews[key] ?: return
        val updated = row.copy(subtitle = subtitle, value = value)
        rowsById[key] = updated
        if (subtitle != null) {
            subView.text = subtitle
            subView.isVisible = true
        } else {
            subView.isVisible = false
        }
        valView.text = value
        valView.isVisible = !value.isNullOrBlank()
    }

    // ── sections (only features that exist ship) ──────────────────────── #

    private fun sectionApp() =
        Section(
            getString(R.string.settings_app),
            listOf(
                // the version row is also the (hidden) developer unlock
                Row("version", getString(R.string.settings_version), value = versionLabel()),
                Row("library", getString(R.string.settings_library),
                    subtitle = getString(R.string.settings_loading)),
            )
        )

    private fun sectionDownloads() =
        Section(
            getString(R.string.settings_downloads),
            listOf(
                Row("storage", getString(R.string.settings_storage_used),
                    subtitle = getString(R.string.settings_loading)),
                Row("manage", getString(R.string.settings_manage_downloads),
                    subtitle = getString(R.string.settings_manage_sub),
                    onClick = { openDownloadsTab() }),
            )
        )

    private fun sectionNotifications() =
        Section(
            getString(R.string.settings_notifications),
            notificationRows()
        )

    private fun notificationRows(): List<Row> {
        val base =
            listOf(Row("notif_status", getString(R.string.settings_notif_status),
                subtitle = getString(R.string.settings_loading)))
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            base + Row("notif_change", getString(R.string.settings_notif_change),
                onClick = { requestNotifications() })
        } else base
    }

    private fun sectionPrivacy() =
        Section(
            getString(R.string.settings_privacy),
            listOf(
                Row("device_id", getString(R.string.settings_device_id),
                    value = deviceIdShort(),
                    onClick = { copyDeviceId() }),
                Row("privacy_note", getString(R.string.settings_privacy_title),
                    subtitle = getString(R.string.settings_privacy_body)),
            )
        )

    private fun sectionDeveloper() =
        Section(
            getString(R.string.settings_developer),
            listOf(
                Row("server", getString(R.string.settings_server),
                    subtitle = getString(R.string.settings_server_sub),
                    value = serverShort(),
                    onClick = { MainActivity.showServerDialog(this) }),
                Row("default_server", getString(R.string.settings_default_server),
                    value = BuildConfig.DEFAULT_API_BASE),
            )
        )

    // ── async enrichments ─────────────────────────────────────────────── #

    private fun loadLibraryStats() {
        val api = VaultApp.instance.api
        uiScope.launch {
            val result = runCatching { api.stats() }
            if (result.isFailure) {
                setRow("library", getString(R.string.settings_lib_unreachable))
                return@launch
            }
            val s = result.getOrThrow()
            setRow("library", "${s.files} books · ${s.backend}")
        }
    }

    private fun loadStorageUsage() {
        val downloads = VaultApp.instance.downloads
        uiScope.launch {
            val (bytes, count) =
                withContext(Dispatchers.IO) {
                    var total = 0L
                    var n = 0
                    for (record in downloads.manifest()) {
                        val file = File(record.localPath)
                        val size = if (file.exists()) file.length() else record.progress
                        total += size.coerceAtLeast(0)
                        if (record.status == dev.serena.vault.net.DownloadRecord.STATUS_DONE) n++
                    }
                    total to n
                }
            setRow(
                "storage",
                if (count == 0 && bytes == 0L) getString(R.string.settings_storage_empty)
                else getString(R.string.settings_storage_value, Format.size(bytes), count)
            )
        }
    }

    // ── notifications ─────────────────────────────────────────────────── #

    private fun renderNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            setRow("notif_status", getString(R.string.settings_notif_auto))
            return
        }
        val granted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        setRow(
            "notif_status",
            if (granted) getString(R.string.settings_notif_granted)
            else getString(R.string.settings_notif_denied)
        )
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        if (granted) {
            // already on - open the system page where it can be changed
            openAppNotificationSettings()
            return
        }
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openAppNotificationSettings() {
        val intent =
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        runCatching { startActivity(intent) }
            .onFailure { openAppDetailsSettings() }
    }

    private fun openAppDetailsSettings() {
        val intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.fromParts("package", packageName, null))
        runCatching { startActivity(intent) }
    }

    // ── privacy ──────────────────────────────────────────────────────── #

    private fun deviceIdShort(): String {
        val id = VaultApp.instance.prefs.deviceId
        return if (id.length > 8) id.take(8) + "…" else id
    }

    private fun copyDeviceId() {
        val id = VaultApp.instance.prefs.deviceId
        val clipboard =
            getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("device_id", id))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    // ── navigation & labels ───────────────────────────────────────────── #

    private fun versionLabel(): String =
        "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

    private fun serverShort(): String {
        val s = VaultApp.instance.prefs.apiBase
        val bare = s.removePrefix("https://").removePrefix("http://").trimEnd('/')
        return if (bare.length > 24) bare.take(24) + "…" else bare
    }

    private fun openDownloadsTab() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }

    /** Long-press the version row 5 times → reveal Developer. */
    private fun attachVersionUnlock() {
        val container = binding.settingsContainer
        // find the version row's view by its title
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            val title =
                (child as? android.view.ViewGroup)?.findViewById<TextView>(R.id.row_title)
                    ?: continue
            if (title.text == getString(R.string.settings_version)) {
                child.setOnLongClickListener {
                    versionPresses++
                    vibrate()
                    versionPressWindow?.let { handler.removeCallbacks(it) }
                    if (versionPresses >= 5) {
                        versionPresses = 0
                        developerVisible = true
                        buildSettings()
                        return@setOnLongClickListener true
                    }
                    val win = Runnable { versionPresses = 0 }
                    versionPressWindow = win
                    handler.postDelayed(win, 1200)
                    return@setOnLongClickListener true
                }
                break
            }
        }
    }

    private fun vibrate() {
        runCatching {
            binding.root.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onDestroy() {
        uiScope.cancel()
        versionPressWindow?.let { handler.removeCallbacks(it) }
        super.onDestroy()
    }
}
