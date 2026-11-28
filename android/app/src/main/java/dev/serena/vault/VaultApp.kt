package dev.serena.vault

import android.app.Application
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dev.serena.vault.download.DownloadManager
import dev.serena.vault.net.Api
import dev.serena.vault.prefs.Prefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Application entry point: builds the shared singletons.
 *
 * The app is a thin client of the Vault App API, which in turn reads the
 * SAME database the Telegram audiobook bot uses - so everything the bot has
 * indexed is immediately available here.
 */
class VaultApp : Application() {

    lateinit var prefs: Prefs
        private set
    lateinit var api: Api
        private set
    lateinit var downloads: DownloadManager
        private set
    lateinit var coilImageLoader: ImageLoader
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        api = Api(prefs)
        downloads = DownloadManager(this)
        coilImageLoader = buildCoil()
        installCrashLogger()
    }

    /**
     * Coil is configured for a 24K+ book library:
     * - a real disk cache (256 MB) so a cover is downloaded at most once;
     * - a memory cache so scrolling back is instant;
     * - crossfade for progressive feel.
     * RecyclerView only binds visible cards, so Coil never fetches covers
     * that are off-screen (lazy by construction).
     */
    private fun buildCoil(): ImageLoader =
        ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizeBytes(32 * 1024 * 1024)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "coil"))
                    .maxSizeBytes(256L * 1024 * 1024)
                    .build()
            }
            .crossfade(true)
            .build()

    /**
     * Diagnostic only (never swallows the crash - the default handler still
     * runs): the first uncaught exception's stack is written to
     * ``files/crash-<time>.log`` so a field crash can be root-caused from
     * the device instead of guesswork.
     */
    private fun installCrashLogger() {
        val default = Thread.getDefaultUncaughtExceptionHandler()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val writer =
                    Thread {
                        try {
                            val sb = StringBuilder()
                            sb.appendLine("thread: ${thread.name}")
                            sb.appendLine("time: ${stamp.format(Date())}")
                            sb.appendLine("device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} android ${android.os.Build.VERSION.RELEASE}")
                            sb.appendLine("app: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                            sb.appendLine("api_base: ${prefs.apiBase}")
                            sb.appendLine("---")
                            sb.appendLine("exception: $throwable")
                            throwable.stackTrace.forEach { element -> sb.appendLine("\tat $element") }
                            val cause = throwable.cause
                            if (cause != null) {
                                sb.appendLine("caused by: $cause")
                                cause.stackTrace.forEach { element -> sb.appendLine("\tat $element") }
                            }
                            val dir = File(filesDir, "crashlogs")
                            dir.mkdirs()
                            File(dir, "crash-${stamp.format(Date())}.log").writeText(sb.toString())
                            // keep the 5 most recent
                            dir.listFiles()
                                ?.sortedByDescending { it.lastModified() }
                                ?.drop(5)
                                ?.forEach { it.delete() }
                        } catch (_: Exception) {
                            // logging must never mask the real handler
                        }
                    }
                writer.setDaemon(true)
                writer.start()
                writer.join(TimeUnit.SECONDS.toMillis(2))
            } catch (_: Exception) {
                // fall through to the default handler
            }
            default?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        lateinit var instance: VaultApp
            private set
    }
}
