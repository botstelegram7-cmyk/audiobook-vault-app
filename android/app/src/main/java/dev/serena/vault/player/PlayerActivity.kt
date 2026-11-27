package dev.serena.vault.player

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import coil.load
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.databinding.ActivityPlayerBinding
import dev.serena.vault.net.FileDetail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * The full-screen player: cover, title/author, Media3 PlayerView (seek,
 * scrub, standard controls) plus the vault extras - skip ±30 s, speed,
 * sleep timer and "save bookmark".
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

    private fun serviceComponent(): ComponentName =
        ComponentName(this, PlayerService::class.java)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.hide()

        binding.btnClose.setOnClickListener { finish() }
        binding.btnBack30.setOnClickListener { PlayerService.skip(this, -30_000) }
        binding.btnFwd30.setOnClickListener { PlayerService.skip(this, 30_000) }
        binding.btnSpeed.setOnClickListener { showSpeedMenu() }
        binding.btnSleep.setOnClickListener { showSleepMenu() }
        binding.btnBookmark.setOnClickListener { PlayerService.saveBookmark(this) }

        binding.playerView.setUseController(true)
        binding.playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)

        val fid = intent.getStringExtra(EXTRA_FID)
        val localPath = intent.getStringExtra(EXTRA_LOCAL_PATH)
        intent.getStringExtra(EXTRA_TITLE)?.let { binding.title.text = it }
        intent.getStringExtra(EXTRA_AUTHOR)?.let { binding.author.text = it }
        intent.getStringExtra(EXTRA_COVER)?.let { binding.cover.load(it) }
        if (!fid.isNullOrBlank()) loadDetailAndPlay(fid, localPath)
    }

    private fun loadDetailAndPlay(fid: String, localPath: String?) {
        val act = this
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
                    Toast.makeText(act, R.string.network_error, Toast.LENGTH_LONG).show()
                    act.finish()
                    return@launch
                }
            if (act.isFinishing) return@launch
            detail = d
            binding.progressBar.isVisible = false
            binding.title.text = d.title.ifBlank { act.getString(R.string.untitled) }
            binding.author.text = d.author
            d.coverUrl?.let { url -> binding.cover.load(url) }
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
            } else {
                Toast.makeText(act, R.string.not_streamable, Toast.LENGTH_LONG).show()
            }
        }
    }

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
    }

    override fun onStart() {
        super.onStart()
        val act = this
        val token = SessionToken(act, serviceComponent())
        val future = MediaController.Builder(act, token).buildAsync()
        val executor =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                val t = Thread(r, "player-ctrl")
                t
            }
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
                        binding.playerView.player = built
                        startAutoSave()
                    }
                } catch (e: Exception) {
                    // service not reachable yet - the player screen will retry
                }
            },
            executor
        )
    }

    override fun onStop() {
        stopAutoSave()
        binding.playerView.player = null
        controller?.release()
        controller = null
        super.onStop()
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

    private fun showSpeedMenu() {
        val popup = PopupMenu(this, binding.btnSpeed)
        val speeds = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        speeds.forEachIndexed { i, s -> popup.menu.add(0, i, i, "${s}x") }
        popup.setOnMenuItemClickListener { item ->
            val speed = speeds[item.itemId]
            PlayerService.setSpeed(this, speed)
            binding.btnSpeed.text = "${speed}x"
            true
        }
        popup.show()
    }

    private fun showSleepMenu() {
        val popup = PopupMenu(this, binding.btnSleep)
        val options = listOf(
            getString(R.string.sleep_off) to 0,
            "15 min" to 15,
            "30 min" to 30,
            "60 min" to 60
        )
        options.forEachIndexed { i, (label, _) -> popup.menu.add(0, i, i, label) }
        popup.setOnMenuItemClickListener { item ->
            PlayerService.sleepTimer(this, options[item.itemId].second)
            binding.btnSleep.text =
                if (options[item.itemId].second == 0) "😴" else "😴 ${options[item.itemId].second}m"
            true
        }
        popup.show()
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
