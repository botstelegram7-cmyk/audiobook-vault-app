package dev.serena.vault

import android.app.Application
import coil.ImageLoader
import dev.serena.vault.download.DownloadManager
import dev.serena.vault.net.Api
import dev.serena.vault.prefs.Prefs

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
        coilImageLoader = ImageLoader.Builder(this).crossfade(true).build()
    }

    companion object {
        lateinit var instance: VaultApp
            private set
    }
}
