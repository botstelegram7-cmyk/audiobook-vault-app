package dev.serena.vault.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.content.res.ResourcesCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import coil.request.ImageRequest
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import dev.serena.vault.net.Api
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Foreground playback service.
 *
 * Owns the ExoPlayer + MediaSession so audio survives the player screen
 * closing - notification transport controls, lock screen and hardware
 * media buttons all drive this session.  The player screen binds a
 * MediaController to it.
 */
class PlayerService : MediaSessionService() {

    private var exo: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null
    private var fid: String? = null
    private var title = ""
    private var author = ""
    private var coverUrl: String? = null
    /** The item currently loaded (kept so a retry can re-open the same stream). */
    private var mediaItem: MediaItem? = null
    /** Position to resume from after a failed attempt. */
    @Volatile
    private var retryPositionMs = 0L
    /** Raw Media3 error code name of the last failure (for diagnostics). */
    @Volatile
    var lastErrorName: String? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    private var session: MediaSession? = null

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        ensureSession()
        return session
    }

    private fun ensureSession() {
        if (session != null) return
        val player = ExoPlayer.Builder(this).build()
        exo = player
        player.addListener(
            object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    updateNotification()
                }

                override fun onPlayerError(error: PlaybackException) {
                    // Record it so the player screen can show a meaningful,
                    // retry-able state (and so a crash report could carry it).
                    lastErrorName = error.errorCodeName
                    retryPositionMs = exo?.currentPosition?.coerceAtLeast(0L) ?: 0L
                }
            }
        )
        session =
            MediaSession.Builder(this, player)
                .setSessionActivity(
                    PendingIntent.getActivity(
                        this,
                        1,
                        Intent(this, PlayerActivity::class.java).putExtra(
                            PlayerActivity.EXTRA_FID, fid
                        ),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
                .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                fid = intent.getStringExtra(EX_FID)
                title = intent.getStringExtra(EX_TITLE) ?: ""
                author = intent.getStringExtra(EX_AUTHOR) ?: ""
                coverUrl = intent.getStringExtra(EX_COVER)
                val streamUrl = intent.getStringExtra(EX_STREAM_URL) ?: ""
                val resumeMs = intent.getLongExtra(EX_RESUME_MS, 0L)
                if (streamUrl.isBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensureSession()
                startStream(streamUrl, resumeMs)
                loadCover()
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SKIP -> {
                val delta = intent.getLongExtra(EX_DELTA_MS, 0L)
                exo?.seekTo((exo?.currentPosition ?: 0L) + delta)
            }
            ACTION_SLEEP -> setSleepTimer(intent.getIntExtra(EX_SLEEP_MINUTES, 0))
            ACTION_SAVE -> saveBookmarkNow()
            ACTION_SPEED -> exo?.setPlaybackSpeed(intent.getFloatExtra(EX_SPEED, 1.0f))
        }
        try {
            startForeground(NOTIF_ID, buildNotification())
        } catch (e: Exception) {
            // foreground-start restriction - the service still runs bound
        }
        return START_NOT_STICKY
    }

    /** Open the stream and start playing from [resumeMs]. */
    private fun startStream(streamUrl: String, resumeMs: Long) {
        val item = MediaItem.fromUri(streamUrl)
        mediaItem = item
        retryPositionMs = resumeMs.coerceAtLeast(0)
        lastErrorName = null
        exo?.apply {
            setMediaItem(item)
            seekTo(retryPositionMs)
            prepare()
            play()
        }
    }

    /** Re-open the same stream from the last position after a failure. */
    fun retry() {
        val item = mediaItem ?: return
        lastErrorName = null
        exo?.apply {
            setMediaItem(item)
            seekTo(retryPositionMs)
            prepare()
            play()
        }
    }

    fun setSleepTimer(minutes: Int) {
        sleepRunnable?.let { handler.removeCallbacks(it) }
        sleepRunnable = null
        if (minutes <= 0) return
        val runnable =
            Runnable {
                exo?.pause()
                Toast.makeText(this, R.string.sleep_done, Toast.LENGTH_LONG).show()
            }
        sleepRunnable = runnable
        handler.postDelayed(runnable, minutes * 60_000L)
    }

    fun currentPositionMs(): Long = exo?.currentPosition ?: 0L

    fun saveBookmarkNow() {
        val id = fid ?: return
        val position = exo?.currentPosition ?: return
        val api = VaultApp.instance.api
        scope.launch {
            runCatching { api.saveBookmark(id, position) }
                .onSuccess {
                    Toast.makeText(this@PlayerService, R.string.bookmark_saved, Toast.LENGTH_SHORT)
                        .show()
                }
                .onFailure {
                    Toast.makeText(
                        this@PlayerService, R.string.bookmark_failed, Toast.LENGTH_SHORT
                    ).show()
                }
        }
    }

    /** Quiet periodic save so "continue listening" is always fresh. */
    fun autoSave() {
        val id = fid ?: return
        val position = exo?.currentPosition ?: return
        val api = VaultApp.instance.api
        scope.launch { runCatching { api.saveBookmark(id, position) } }
    }

    private fun loadCover() {
        val url = coverUrl ?: return
        val loader = VaultApp.instance.coilImageLoader
        // coil 2.6's execute() is BLOCKING - never run it on the main thread
        scope.launch(Dispatchers.IO) {
            runCatching {
                val request = ImageRequest.Builder(this@PlayerService).data(url).build()
                val result = loader.execute(request)
                val cover = result.drawable?.mutate() ?: return@runCatching
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIF_ID, buildNotification(largeIcon = cover.toBitmap()))
            }
        }
    }

    private fun buildNotification(largeIcon: android.graphics.Bitmap? = null): Notification {
        ensureChannel()
        val openIntent =
            PendingIntent.getActivity(
                this,
                1,
                Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_FID, fid),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        val stopIntent =
            PendingIntent.getService(
                this,
                2,
                Intent(this, PlayerService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        val style = androidx.media.app.NotificationCompat.MediaStyle()
        // Bridge media3's SessionToken into the legacy compat token.
        session?.token?.let { t ->
            style.setMediaSession(android.support.v4.media.session.MediaSessionCompat.Token.fromToken(t))
        }
        val builder =
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(title.ifBlank { getString(R.string.app_name) })
                .setContentText(author)
                .setSmallIcon(R.drawable.ic_headphones)
                .setOngoing(true)
                .setContentIntent(openIntent)
                .addAction(R.drawable.ic_stop, getString(R.string.stop), stopIntent)
                .setStyle(style)
        largeIcon?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun updateNotification() {
        try {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID, buildNotification())
        } catch (e: Exception) {
            // channel hiccup - ignore
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        getString(R.string.playback_channel),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply { setShowBadge(false) }
                )
            }
        }
    }

    override fun onDestroy() {
        sleepRunnable?.let { handler.removeCallbacks(it) }
        mediaItem = null
        exo?.release()
        exo = null
        session?.release()
        session = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_PLAY = "dev.serena.vault.PLAY"
        const val ACTION_STOP = "dev.serena.vault.STOP"
        const val ACTION_SKIP = "dev.serena.vault.SKIP"
        const val ACTION_SLEEP = "dev.serena.vault.SLEEP"
        const val ACTION_SAVE = "dev.serena.vault.SAVE"
        const val ACTION_SPEED = "dev.serena.vault.SPEED"
        const val EX_FID = "fid"
        const val EX_TITLE = "title"
        const val EX_AUTHOR = "author"
        const val EX_COVER = "cover"
        const val EX_STREAM_URL = "stream_url"
        const val EX_RESUME_MS = "resume_ms"
        const val EX_DELTA_MS = "delta_ms"
        const val EX_SLEEP_MINUTES = "sleep_minutes"
        const val EX_SPEED = "speed"

        private const val CHANNEL_ID = "vault_playback"
        private const val NOTIF_ID = 42

        @Volatile
        private var instance: PlayerService? = null

        fun saveBookmarkAuto() {
            instance?.autoSave()
        }

        /** The file currently playing in this process, if any. */
        fun currentFid(): String? = instance?.fid

        fun startPlayback(
            context: Context,
            streamUrl: String,
            fid: String,
            title: String,
            author: String,
            cover: String?,
            resumeMs: Long
        ) {
            val intent =
                Intent(context, PlayerService::class.java)
                    .setAction(ACTION_PLAY)
                    .putExtra(EX_FID, fid)
                    .putExtra(EX_TITLE, title)
                    .putExtra(EX_AUTHOR, author)
                    .putExtra(EX_COVER, cover)
                    .putExtra(EX_STREAM_URL, streamUrl)
                    .putExtra(EX_RESUME_MS, resumeMs)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopPlayback(context: Context) {
            context.stopService(Intent(context, PlayerService::class.java))
        }

        fun skip(context: Context, deltaMs: Long) {
            context.startService(
                Intent(context, PlayerService::class.java)
                    .setAction(ACTION_SKIP).putExtra(EX_DELTA_MS, deltaMs)
            )
        }

        fun sleepTimer(context: Context, minutes: Int) {
            context.startService(
                Intent(context, PlayerService::class.java)
                    .setAction(ACTION_SLEEP).putExtra(EX_SLEEP_MINUTES, minutes)
            )
        }

        fun saveBookmark(context: Context) {
            context.startService(
                Intent(context, PlayerService::class.java).setAction(ACTION_SAVE)
            )
        }

        fun setSpeed(context: Context, speed: Float) {
            context.startService(
                Intent(context, PlayerService::class.java)
                    .setAction(ACTION_SPEED).putExtra(EX_SPEED, speed)
            )
        }

        /** Re-open the current stream after a playback failure. */
        fun retry() {
            instance?.retry()
        }
    }
}
