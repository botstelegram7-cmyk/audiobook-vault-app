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

    // -- "Continue Reading" index (fid + chapter, most-recent first) ------- #

    /** Books with a saved reading position, most-recently read first. */
    suspend fun readEntries(): List<Pair<String, Int>> =
        withContext(Dispatchers.IO) { readEntriesSync() }

    suspend fun addReadEntry(fid: String, chapter: Int) {
        withContext(Dispatchers.IO) {
            val arr = JSONArray()
            for ((fid2, ch2) in readEntriesSync()) {
                if (fid2 == fid) continue
                if (arr.length() < MAX_READ_ENTRIES) arr.put(entryToJson(fid2, ch2))
            }
            arr.put(0, entryToJson(fid, chapter))
            while (arr.length() > MAX_READ_ENTRIES) arr.remove(arr.length() - 1)
            sp.edit().putString(KEY_READ_ENTRIES, arr.toString()).apply()
        }
    }

    private fun readEntriesSync(): List<Pair<String, Int>> {
        val raw = sp.getString(KEY_READ_ENTRIES, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                o.getString("fid") to o.optInt("ch", 0)
            }.filter { it.first.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    private fun entryToJson(fid: String, chapter: Int) =
        JSONObject().put("fid", fid).put("ch", chapter)

    // -- playback & reading preferences ------------------------------------ #
    /** Default playback speed applied when a book starts. */
    var playbackSpeed: Float
        get() = sp.getFloat(KEY_PLAYBACK_SPEED, 1.0f)
        set(value) {
            sp.edit().putFloat(KEY_PLAYBACK_SPEED, value).apply()
        }

    /** Skip duration for the player's skip buttons (seconds). */
    var skipSeconds: Int
        get() = sp.getInt(KEY_SKIP_SECONDS, 15)
        set(value) {
            sp.edit().putInt(KEY_SKIP_SECONDS, value).apply()
        }

    /** Default sleep timer in minutes (0 = off). */
    var sleepDefaultMinutes: Int
        get() = sp.getInt(KEY_SLEEP_DEFAULT, 0)
        set(value) {
            sp.edit().putInt(KEY_SLEEP_DEFAULT, value).apply()
        }

    /** Reader text zoom in percent (100 = original). */
    var readerZoomPercent: Int
        get() = sp.getInt(KEY_READER_ZOOM, 100)
        set(value) {
            sp.edit().putInt(KEY_READER_ZOOM, value).apply()
        }

    // -- recent searches --------------------------------------------------- #

    /** Most-recent-first list of past search queries (capped, deduped). */
    suspend fun recentSearches(): List<String> =
        withContext(Dispatchers.IO) {
            val raw = sp.getString(KEY_RECENT_SEARCHES, "[]") ?: "[]"
            runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { i -> arr.getString(i) }.filter { it.isNotBlank() }
            }.getOrDefault(emptyList())
        }

    suspend fun addRecentSearch(query: String) {
        val q = query.trim()
        if (q.isBlank()) return
        withContext(Dispatchers.IO) {
            val arr = JSONArray()
            var inserted = false
            for (q2 in recentSearchesSync()) {
                if (q2.equals(q, ignoreCase = true)) continue
                if (!inserted) {
                    arr.put(q)
                    inserted = true
                }
                if (arr.length() < MAX_RECENT_SEARCHES) arr.put(q2)
            }
            if (!inserted && arr.length() < MAX_RECENT_SEARCHES) arr.put(q)
            sp.edit().putString(KEY_RECENT_SEARCHES, arr.toString()).apply()
        }
    }

    private fun recentSearchesSync(): List<String> {
        val raw = sp.getString(KEY_RECENT_SEARCHES, "[]") ?: "[]"
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i -> arr.getString(i) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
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
        private const val KEY_READ_ENTRIES = "read_entries"
        private const val KEY_RECENT_SEARCHES = "recent_searches"
        private const val KEY_PLAYBACK_SPEED = "playback_speed"
        private const val KEY_SKIP_SECONDS = "skip_seconds"
        private const val KEY_SLEEP_DEFAULT = "sleep_default"
        private const val KEY_READER_ZOOM = "reader_zoom"

        private const val MAX_READ_ENTRIES = 6
        private const val MAX_RECENT_SEARCHES = 8
    }
}
