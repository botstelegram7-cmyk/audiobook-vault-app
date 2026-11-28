package dev.serena.vault.player

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.PopupMenu
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.ActivityPlayerBinding
import dev.serena.vault.net.FileDetail
import dev.serena.vault.ui.ReadActivity
import dev.serena.vault.util.Cover
import dev.serena.vault.util.Format
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * The player - a page from the book, not a music player.
 *
 * Large cover, serif title, the narration line, a quiet seek bar and
 * −15s ▶/⏸ +15s with −30/+30, speed, sleep timer, bookmark and download.
 *
 * Playback itself lives in [PlayerService] (foreground, notification
 * controls) - this screen is a view bound to that MediaSession.
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private var controller: MediaController? = null
    private var detail: FileDetail? = null
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private var autoSaveRunnable: Runnable? = null
    private var tickRunnable: Runnable? = null
    private var seeking = false

    /** Mirrors the session's playback state: buffering indicator, ended, play icon, errors. */
    private val playerListener =
        object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                updatePlayIcon()
                setBuffering(state == Player.STATE_BUFFERING)
                if (state == Player.STATE_ENDED && !isFinishing) finish()
            }

            override fun onPlayerError(error: PlaybackException) {
                showError(error)
            }
        }
    private val ctrlExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            val t = Thread(r, "player-ctrl")
            t
        }

    private fun serviceComponent(): ComponentName =
        ComponentName(this, PlayerService::class.java)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.hide()

        binding.playerBack.setOnClickListener { finish() }
        // skip distance honors the user's "Skip duration" setting
        val skipMs = (VaultApp.instance.prefs.skipSeconds * 1000L).coerceIn(5_000, 120_000)
        binding.btnBack15.setOnClickListener { PlayerService.skip(this, -skipMs) }
        binding.btnFwd15.setOnClickListener { PlayerService.skip(this, skipMs) }
        binding.btnBack30.setOnClickListener { PlayerService.skip(this, -2 * skipMs) }
        binding.btnFwd30.setOnClickListener { PlayerService.skip(this, 2 * skipMs) }
        binding.btnSpeed.text = speedLabel(VaultApp.instance.prefs.playbackSpeed)
        binding.btnSpeed.setOnClickListener { showSpeedMenu() }
        binding.btnSleep.setOnClickListener { showSleepMenu() }
        binding.btnBookmark.setOnClickListener { PlayerService.saveBookmark(this) }
        binding.btnDownload.setOnClickListener { onDownload() }
        binding.btnPlay.setOnClickListener { togglePlay() }
        binding.playerRetry.setOnClickListener {
            binding.playerError.isVisible = false
            setBuffering(true)
            val pending = pendingLoad
            if (pending != null) {
                pendingLoad = null
                loadDetailAndPlay(pending.first, pending.second)
            } else {
                PlayerService.retry()
            }
        }

        // custom seek bar (no PlayerView chrome - keep it book-quiet)
        binding.playerSeek.setOnSeekBarChangeListener(
            object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    sb: android.widget.SeekBar,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    if (fromUser) {
                        binding.playerTimeCurrent.text =
                            Format.clock((progress / 1000f * totalMs()).toLong())
                    }
                }

                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {
                    seeking = true
                }

                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {
                    seeking = false
                    val target = (sb.progress / 1000f * totalMs()).toLong()
                    controller?.seekTo(target)
                }
            }
        )

        val fid = intent.getStringExtra(EXTRA_FID)
        val localPath = intent.getStringExtra(EXTRA_LOCAL_PATH)
        intent.getStringExtra(EXTRA_TITLE)?.let { binding.title.text = it }
        intent.getStringExtra(EXTRA_AUTHOR)?.let { binding.author.text = it }
        if (!fid.isNullOrBlank()) {
            Cover.load(binding.cover, fid, intent.getStringExtra(EXTRA_COVER))
            loadDetailAndPlay(fid, localPath)
        }
    }

    private fun totalMs(): Long = controller?.duration?.takeIf { it > 0 } ?: 0L

    private fun loadDetailAndPlay(fid: String, localPath: String?) {
        val act = this
        pendingLoad = fid to localPath
        binding.progressBar.isVisible = true
        uiScope.launch {
            val app = VaultApp.instance
            val d: FileDetail =
                runCatching { app.api.detail(fid) }.getOrElse {
                    // Offline: we may still have a local file.
                    val local = localPath?.let { File(it) }
                    if (local != null && local.exists()) {
                        act.startWithLocal(fid, local)
                        return@launch
                    }
                    // No local copy and no network: a designed error state
                    // with a real retry - not a toast that leaves a dead screen.
                    act.runOnUiThread {
                        if (act.isFinishing) return@runOnUiThread
                        binding.progressBar.isVisible = false
                        binding.playerErrorTitle.setText(R.string.player_error_title_offline)
                        binding.playerErrorMsg.setText(R.string.player_error_offline_msg)
                        binding.playerRetry.isVisible = true
                        binding.playerError.isVisible = true
                    }
                    return@launch
                }
            if (act.isFinishing) return@launch
            detail = d
            binding.progressBar.isVisible = false
            binding.title.text = d.title.ifBlank { act.getString(R.string.untitled) }
            binding.author.text = d.author
            Cover.load(binding.cover, d.fileUniqueId, d.coverUrl)
            val parts =
                buildList {
                    if (d.narrator.isNotBlank()) add("Narrated by ${d.narrator}")
                    if (d.series.isNotBlank()) add(d.series)
                }
            if (parts.isNotEmpty()) {
                binding.playerFooter.isVisible = true
                binding.playerFooter.text = parts.joinToString("  ·  ")
            }
            val local = localPath?.let { File(it) }
            if (local != null && local.exists()) {
                act.startWithLocal(fid, local)
            } else if (d.streamable && !d.streamUrl.isNullOrBlank()) {
                PlayerService.startPlayback(
                    act,
                    d.streamUrl,
                    d.fileUniqueId,
                    d.title,
                    d.author,
                    d.coverUrl,
                    d.resumePositionMs
                )
                act.armDefaultSleepTimer()
            } else if (d.readable) {
                // It's a book to read, not an audiobook - point to the reader.
                act.finish()
                ReadActivity.open(act, d.fileUniqueId, d.title.ifBlank { d.fileName }, d.isPdf)
            } else {
                // Honest, explained unavailable state instead of a toast.
                act.runOnUiThread {
                    binding.playerErrorTitle.setText(R.string.player_error_unplayable_title)
                    binding.playerErrorMsg.setText(R.string.player_error_unplayable_msg)
                    binding.playerRetry.isVisible = false
                    binding.playerError.isVisible = true
                }
            }
        }
    }

    /** What the error screen's retry re-runs (null = plain playback retry). */
    private var pendingLoad: Pair<String, String?>? = null

    private fun startWithLocal(fid: String, file: File) {
        // Local playback: a file:// uri ExoPlayer reads straight from disk.
        PlayerService.startPlayback(
            this,
            Uri.fromFile(file).toString(),
            fid,
            binding.title.text.toString().ifBlank { getString(R.string.untitled) },
            binding.author.text.toString(),
            null,
            0L
        )
        armDefaultSleepTimer()
    }

    /** Arms the user's default sleep timer the moment fresh playback starts. */
    private fun armDefaultSleepTimer() {
        val minutes = VaultApp.instance.prefs.sleepDefaultMinutes
        if (minutes > 0) PlayerService.sleepTimer(this, minutes)
    }

    private fun onDownload() {
        val d = detail ?: return
        val downloads = VaultApp.instance.downloads
        if (!d.streamable) {
            Toast.makeText(this, R.string.not_streamable, Toast.LENGTH_LONG).show()
            return
        }
        if (downloads.isDownloading(d.fileUniqueId)) {
            downloads.cancel(d.fileUniqueId)
            return
        }
        val url = d.streamUrl
        if (url.isNullOrBlank()) {
            Toast.makeText(this, R.string.network_error, Toast.LENGTH_LONG).show()
            return
        }
        downloads.start(
            dev.serena.vault.net.DownloadRecord(
                fileUniqueId = d.fileUniqueId,
                title = d.title,
                author = d.author,
                kind = d.kind,
                fileName = d.fileName,
                fileSize = d.fileSize,
                duration = d.duration,
                coverUrl = d.coverUrl,
                status = dev.serena.vault.net.DownloadRecord.STATUS_DOWNLOADING
            ),
            url
        )
        Toast.makeText(this, R.string.download_started, Toast.LENGTH_SHORT).show()
    }

    // ── MediaController binding ───────────────────────────────────────── #

    override fun onStart() {
        super.onStart()
        val act = this
        val token = SessionToken(act, serviceComponent())
        val future = MediaController.Builder(act, token).buildAsync()
        future.addListener(
            {
                try {
                    val built = future.get()
                    if (act.isFinishing) {
                        built.release()
                        return@addListener
                    }
                    act.runOnUiThread {
                        controller = built
                        controller?.addListener(playerListener)
                        setBuffering(built.playbackState == Player.STATE_BUFFERING)
                        updatePlayIcon()
                        startAutoSave()
                        startTick()
                    }
                } catch (e: Exception) {
                    // service not reachable yet - the player screen will retry
                }
            },
            ctrlExecutor
        )
    }

    override fun onStop() {
        stopAutoSave()
        stopTick()
        controller?.release()
        controller = null
        super.onStop()
    }

    private fun updatePlayIcon() {
        val playing = controller?.isPlaying == true
        binding.btnPlay.setIconResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun setBuffering(show: Boolean) {
        if (binding.buffering.isVisible != show) binding.buffering.isVisible = show
    }

    /** Map a raw Media3 error to a meaningful, actionable message. */
    private fun errorMessageFor(error: PlaybackException): String {
        val code = error.errorCodeName.orEmpty().uppercase()
        return when {
            code.contains("NETWORK_CONNECTION_FAILED") || code.contains("NO_ROUTE") ||
                code.contains("HOST_NOT_FOUND") ->
                getString(R.string.player_error_network)
            code.contains("TIMEOUT") || code.contains("NETWORK_CONNECTION_TIMEOUT") ->
                getString(R.string.player_error_timeout)
            code.contains("BAD_HTTP") || code.contains("NETWORK_RESPONSE") -> {
                val status = httpStatusOf(error)
                if (status != null) getString(R.string.player_error_http, status)
                else getString(R.string.player_error_generic)
            }
            // 415 / not-audio: surfaced distinctly so the user knows to Read instead.
            code.contains("BAD_DATA") || code.contains("UNABLE_TO_PLAY") ->
                getString(R.string.player_error_not_streamable)
            code.contains("DECODING") || code.contains("UNSUPPORTED") || code.contains("FORMAT") ->
                getString(R.string.player_error_unsupported)
            else -> getString(R.string.player_error_generic)
        }
    }

    /** Pull the upstream HTTP status (if any) out of the exception chain. */
    private fun httpStatusOf(error: PlaybackException): Int? {
        val re = Regex("(?i)(?:status code|response code|http)[\\s:]*?(\\d{3})")
        var t: Throwable? = error
        while (t != null) {
            val found = re.find(t.message ?: "")?.groupValues?.get(1)?.toIntOrNull()
            if (found != null) return found
            t = t.cause
        }
        return null
    }

    private fun showError(error: PlaybackException) {
        setBuffering(false)
        binding.playerErrorTitle.text = getString(R.string.player_error_title)
        binding.playerErrorMsg.text = errorMessageFor(error)
        binding.playerError.isVisible = true
    }

    private fun togglePlay() {
        val c = controller ?: return
        c.playWhenReady = !c.isPlaying
        updatePlayIcon()
    }

    /** Keeps the seek bar + times + play icon in sync with the session. */
    private fun startTick() {
        stopTick()
        val runnable =
            object : Runnable {
                override fun run() {
                    val c = controller
                    if (c != null) {
                        if (!seeking) {
                            val total = c.duration.coerceAtLeast(1)
                            val pos = c.getCurrentPosition()
                            binding.playerSeek.progress =
                                ((pos * 1000f / total).toInt()).coerceIn(0, 1000)
                        }
                        binding.playerTimeCurrent.text =
                            Format.clock(c.getCurrentPosition() / 1000)
                        binding.playerTimeTotal.text = Format.clock(c.duration / 1000)
                        updatePlayIcon()
                    }
                    handler.postDelayed(this, 500)
                }
            }
        tickRunnable = runnable
        handler.postDelayed(runnable, 300)
    }

    private fun stopTick() {
        tickRunnable?.let { handler.removeCallbacks(it) }
        tickRunnable = null
    }

    private fun startAutoSave() {
        stopAutoSave()
        val runnable =
            object : Runnable {
                override fun run() {
                    PlayerService.saveBookmarkAuto()
                    handler.postDelayed(this, 10_000L)
                }
            }
        autoSaveRunnable = runnable
        handler.postDelayed(runnable, 10_000L)
    }

    private fun stopAutoSave() {
        autoSaveRunnable?.let { handler.removeCallbacks(it) }
        autoSaveRunnable = null
    }

    // ── menus ─────────────────────────────────────────────────────────── #

    private fun showSpeedMenu() {
        val prefs = VaultApp.instance.prefs
        val popup = PopupMenu(this, binding.btnSpeed)
        val speeds = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        speeds.forEachIndexed { i, s -> popup.menu.add(0, i, i, speedLabel(s)) }
        popup.setOnMenuItemClickListener { item ->
            val speed = speeds[item.itemId]
            PlayerService.setSpeed(this, speed)
            prefs.playbackSpeed = speed // remember as the default for next time
            binding.btnSpeed.text = speedLabel(speed)
            true
        }
        popup.show()
    }

    private fun speedLabel(speed: Float): String =
        String.format("%.2f×", speed).trimEnd('0').trimEnd('.')

    private fun showSleepMenu() {
        val popup = PopupMenu(this, binding.btnSleep)
        val options =
            listOf(
                getString(R.string.sleep_off) to 0,
                getString(R.string.sleep_15) to 15,
                getString(R.string.sleep_30) to 30,
                getString(R.string.sleep_60) to 60,
                getString(R.string.sleep_90) to 90
            )
        options.forEachIndexed { i, (label, _) -> popup.menu.add(0, i, i, label) }
        popup.setOnMenuItemClickListener { item ->
            val minutes = options[item.itemId].second
            PlayerService.sleepTimer(this, minutes)
            val msg = if (minutes == 0) getString(R.string.sleep_off) else "${minutes} min"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            true
        }
        popup.show()
    }

    override fun onDestroy() {
        uiScope.cancel()
        ctrlExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_FID = "extra_fid"
        const val EXTRA_LOCAL_PATH = "extra_local_path"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_AUTHOR = "extra_author"
        const val EXTRA_COVER = "extra_cover"

        fun open(
            activity: AppCompatActivity,
            fid: String,
            localPath: String? = null,
            title: String = "",
            author: String = "",
            cover: String? = null
        ) {
            activity.startActivity(
                Intent(activity, PlayerActivity::class.java)
                    .putExtra(EXTRA_FID, fid)
                    .putExtra(EXTRA_LOCAL_PATH, localPath)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_AUTHOR, author)
                    .putExtra(EXTRA_COVER, cover)
            )
        }
    }
}
