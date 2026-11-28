package dev.serena.vault.prefs

import android.content.Context
import dev.serena.vault.BuildConfig
import dev.serena.vault.net.DownloadRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Tiny persistent preferences: the device identity (bookmark scope), the API
 * server address and the local downloads manifest (JSON in one pref).
 */
class Prefs(context: Context) {

    private val sp =
        context.applicationContext.getSharedPreferences("vault", Context.MODE_PRIVATE)

    /** Stable per-device id - the bookmark scope on the server. */
    val deviceId: String
        get() =
            sp.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
                sp.edit().putString(KEY_DEVICE_ID, it).apply()
            }

    /** The API base url (https://host[:port]) - user-configurable. */
    var apiBase: String
        get() = (sp.getString(KEY_API_BASE, null) ?: BuildConfig.DEFAULT_API_BASE).trimEnd('/')

        set(value) {
            sp.edit().putString(KEY_API_BASE, value.trimEnd('/')).apply()
        }

    val serverConfigured: Boolean
        get() = (sp.getString(KEY_API_BASE, null) ?: BuildConfig.DEFAULT_API_BASE).isNotBlank()

    // -- read positions (separate from listen/bookmarks) ------------------ #
    /** The EPUB chapter a book was last read at (resume reading where left off). */
    fun readChapter(fid: String): Int = sp.getInt(KEY_READ_PREFIX + fid, 0)

    fun setReadChapter(fid: String, chapter: Int) {
        sp.edit().putInt(KEY_READ_PREFIX + fid, chapter).apply()
    }

    // -- downloads manifest ------------------------------------------------ #
    suspend fun readDownloads(): MutableList<DownloadRecord> = withContext(Dispatchers.IO) {
        val raw = sp.getString(KEY_DOWNLOADS, "[]") ?: "[]"
        runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                runCatching { recordFromJson(arr.getJSONObject(i)) }.getOrNull()
            }.toMutableList()
        }.getOrDefault(mutableListOf())
    }

    suspend fun writeDownloads(records: List<DownloadRecord>) {
        withContext(Dispatchers.IO) {
            val arr = JSONArray()
            records.forEach { arr.put(recordToJson(it)) }
            sp.edit().putString(KEY_DOWNLOADS, arr.toString()).apply()
        }
    }

    private fun recordToJson(r: DownloadRecord): JSONObject =
        JSONObject()
            .put("file_unique_id", r.fileUniqueId)
            .put("title", r.title)
            .put("author", r.author)
            .put("kind", r.kind)
            .put("file_name", r.fileName)
            .put("file_size", r.fileSize)
            .put("duration", r.duration)
            .put("cover_url", r.coverUrl ?: JSONObject.NULL)
            .put("local_path", r.localPath)
            .put("status", r.status)
            .put("progress", r.progress)
            .put("updated_at", r.updatedAt)

    private fun recordFromJson(o: JSONObject): DownloadRecord =
        DownloadRecord(
            fileUniqueId = o.optString("file_unique_id"),
            title = o.optString("title"),
            author = o.optString("author"),
            kind = o.optString("kind", "audio"),
            fileName = o.optString("file_name"),
            fileSize = o.optLong("file_size"),
            duration = o.optLong("duration"),
            coverUrl = if (o.isNull("cover_url")) null else o.optString("cover_url").ifBlank { null },
            localPath = o.optString("local_path"),
            status = o.optString("status", DownloadRecord.STATUS_DONE),
            progress = o.optLong("progress"),
            updatedAt = o.optString("updated_at")
        )

    companion object {
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_API_BASE = "api_base"
        private const val KEY_DOWNLOADS = "downloads"
        private const val KEY_READ_PREFIX = "read_ch_"
    }
}
