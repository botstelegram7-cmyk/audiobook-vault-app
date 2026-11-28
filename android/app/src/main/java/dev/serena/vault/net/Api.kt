package dev.serena.vault.net

import com.google.gson.JsonParseException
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

    /** Parse JSON; a malformed body must surface as a network error, never a crash. */
    private inline fun <reified T> parse(body: String): T =
        try {
            json.fromJson(body, T::class.java)
        } catch (e: JsonParseException) {
            throw IOException("malformed server response", e)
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

    /** A reader-specific failure (the bot answers with an HTML notice page). */
    class ReadError(val httpCode: Int, val message: String) : IOException("HTTP $httpCode: $message")

    /** Fetch one EPUB chapter as HTML (the backend proxies the bot's /read). */
    suspend fun readerHtml(fid: String, chapter: Int): String =
        withContext(Dispatchers.IO) {
            http.newCall(readerRequest(fid, chapter)).execute().use { response ->
                val body = response.body?.string() ?: ""
                if (!response.isSuccessful) throw ReadError(response.code, body)
                body
            }
        }

    /** Fetch the whole PDF (raw bytes) for opening in a PDF reader. */
    suspend fun readerPdfBytes(fid: String): ByteArray =
        withContext(Dispatchers.IO) {
            http.newCall(readerRequest(fid, 0)).execute().use { response ->
                val body = response.body?.bytes() ?: ByteArray(0)
                if (!response.isSuccessful) throw ReadError(response.code, response.message)
                body
            }
        }

    private fun readerRequest(fid: String, chapter: Int): Request =
        Request.Builder()
            .url(
                base() +
                    "/api/v1/files/" +
                    URLEncoder.encode(fid, "UTF-8") +
                    "/read?ch=" + chapter
            )
            .header("X-Device-Id", prefs.deviceId)
            .build()

    suspend fun files(q: String, kind: String?, order: String, limit: Int, offset: Int): PagedFiles {
        val query =
            buildList {
                if (q.isNotBlank()) add("q=" + URLEncoder.encode(q, "UTF-8"))
                if (!kind.isNullOrBlank()) add("kind=" + URLEncoder.encode(kind, "UTF-8"))
                add("order=" + order)
                add("limit=$limit")
                add("offset=$offset")
            }.joinToString("&")
        return parse(getJson("/api/v1/files?$query"))
    }

    suspend fun detail(fid: String): FileDetail =
        parse(getJson("/api/v1/files/" + URLEncoder.encode(fid, "UTF-8")))

    suspend fun bookmarks(): List<Bookmark> =
        parse<BookmarkList>(getJson("/api/v1/bookmarks")).bookmarks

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

    suspend fun stats(): Stats = parse(getJson("/api/v1/stats", withDevice = false))

    suspend fun shelves(limit: Int = 12): Shelves =
        parse(getJson("/api/v1/shelves?limit=$limit", withDevice = false))
}
