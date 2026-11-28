package dev.serena.vault.util

import android.widget.ImageView
import coil.load
import dev.serena.vault.R
import dev.serena.vault.VaultApp
import java.net.URLEncoder

/**
 * One place that knows how to load a book cover.
 *
 * The catalog is 24K+ books, so covers must be lazy + cached:
 * - if the list already carries a cached external url, load it directly;
 * - otherwise load the backend's on-demand endpoint
 *   ``/api/v1/files/{id}/cover`` (a 302 to the image).  Coil follows the
 *   redirect and disk-caches the bytes, so a cover is fetched at most once
 *   per device and never blocks a list page.
 * - a missing/failed cover falls back to the card's gradient placeholder.
 */
object Cover {

    /** The url [imageView] should load for this file. */
    fun url(fid: String, cached: String?): String {
        cached?.takeIf { it.isNotBlank() }?.let { return it }
        val base = VaultApp.instance.prefs.apiBase
        return "$base/api/v1/files/${URLEncoder.encode(fid, "UTF-8")}/cover"
    }

    /** Load a cover with placeholder + error fallback (never a blank card). */
    fun load(imageView: ImageView, fid: String, cached: String?) {
        imageView.load(url(fid, cached)) {
            placeholder(R.drawable.bg_cover_placeholder)
            error(R.drawable.bg_cover_placeholder)
        }
    }
}
