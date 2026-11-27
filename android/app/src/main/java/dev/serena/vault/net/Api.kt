package dev.serena.vault.net

import dev.serena.vault.prefs.Prefs
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * The Vault App API client (OkHttp + Gson, coroutine-friendly).
 *
 * Every call carries the stable device id so the server can scope bookmarks
 * to this phone.  A blank server address raises [NoServerConfigured] - the
 * UI shows the "set your server" screen.
 */
class Api(private val prefs: Prefs) {

    class NoServerConfigured(message: String = "No server configured") : IOException(message)

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val json = com.google.gson.Gson()

    private fun base(): String {
        val base = prefs.apiBase
        if (base.isBlank()) throw NoServerConfigured()
        return base.trimEnd('/')
    }

    private suspend fun getJson(path: String, withDevice: Boolean = true): String =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url(base() + path)
            if (withDevice) builder.header("X-Device-Id", prefs.deviceId)
            execute(builder.build())
        }

    private fun execute(request: Request): String {
        http.newCall(request).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}: ${body.lineSequence().firstOrNull().orEmpty()}")
            }
            return body
        }
    }

    suspend fun files(q: String, kind: String?, order: String, limit: Int, offset: Int): PagedFiles {
        val query =
            buildList {
                if (q.isNotBlank()) add("q=" + URLEncoder.encode(q, "UTF-8"))
                if (!kind.isNullOrBlank()) add("kind=" + URLEncoder.encode(kind, "UTF-8"))
                add("order=" + order)
                add("limit=$limit")
                add("offset=$offset")
            }.joinToString("&")
        return json.fromJson(getJson("/api/v1/files?$query"), PagedFiles::class.java)
    }

    suspend fun detail(fid: String): FileDetail =
        json.fromJson(getJson("/api/v1/files/" + URLEncoder.encode(fid, "UTF-8")), FileDetail::class.java)

    suspend fun bookmarks(): List<Bookmark> =
        json.fromJson(getJson("/api/v1/bookmarks"), BookmarkList::class.java).bookmarks

    suspend fun saveBookmark(fid: String, positionMs: Long, note: String = "") {
        val payload =
            JSONObject()
                .put("position_ms", positionMs)
                .put("note", note)
                .toString()
                .toRequestBody("application/json".toMediaType())
        val request =
            Request.Builder()
                .url(base() + "/api/v1/bookmarks/" + URLEncoder.encode(fid, "UTF-8"))
                .header("X-Device-Id", prefs.deviceId)
                .put(payload)
                .build()
        withContext(Dispatchers.IO) { execute(request) }
    }

    suspend fun deleteBookmark(fid: String) {
        val request =
            Request.Builder()
                .url(base() + "/api/v1/bookmarks/" + URLEncoder.encode(fid, "UTF-8"))
                .header("X-Device-Id", prefs.deviceId)
                .delete()
                .build()
        withContext(Dispatchers.IO) { execute(request) }
    }

    suspend fun stats(): Stats = json.fromJson(getJson("/api/v1/stats", withDevice = false), Stats::class.java)

    suspend fun shelves(limit: Int = 12): Shelves =
        json.fromJson(getJson("/api/v1/shelves?limit=$limit", withDevice = false), Shelves::class.java)
}
