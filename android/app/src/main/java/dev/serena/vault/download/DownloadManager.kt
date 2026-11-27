package dev.serena.vault.download

import android.content.Context
import android.os.Environment
import dev.serena.vault.net.Api
import dev.serena.vault.net.DownloadRecord
import dev.serena.vault.prefs.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Whole-file downloads for offline playback.
 *
 * A download fetches the bot's /stream url byte-by-byte into
 * ``getExternalFilesDir(MUSIC)/downloads/<fid>.<ext>`` (falling back to the
 * internal dir), updates the progress in the local manifest and flips the
 * record to "done" when complete.  Restarting a partial download resumes
 * from where it stopped (the bot's /stream honours Range headers).
 */
class DownloadManager(context: Context) {

    interface Listener {
        fun onProgress(records: List<DownloadRecord>)
    }

    private val appContext = context.applicationContext
    private val prefs = Prefs(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http: OkHttpClientHolder = OkHttpClientHolder()
    private val listeners = mutableListOf<Listener>()
    private val jobs = HashMap<String, Job>()
    @Volatile
    private var records: MutableList<DownloadRecord> =
        kotlinx.coroutines.runBlocking { prefs.readDownloads() }

    private class OkHttpClientHolder {
        val client =
            okhttp3.OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .build()
    }

    fun addListener(l: Listener) = synchronized(listeners) { listeners.add(l) }
    fun removeListener(l: Listener) = synchronized(listeners) { listeners.remove(l) }

    fun manifest(): List<DownloadRecord> = synchronized(records) { records.toList() }

    /** The on-disk path of a finished download for [fid], if present. */
    fun localPathFor(fid: String): String? {
        val rec = synchronized(records) { records.firstOrNull { it.fileUniqueId == fid } } ?: return null
        if (rec.status != DownloadRecord.STATUS_DONE) return null
        val file = fileFor(rec)
        return if (file.exists() && file.length() > 0) file.absolutePath else null
    }

    private fun notifyListeners() {
        val snapshot = manifest()
        val copy = synchronized(listeners) { listeners.toList() }
        copy.forEach { it.onProgress(snapshot) }
    }

    private fun downloadsDir(): File =
        appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            ?: File(appContext.filesDir, "downloads").apply { mkdirs() }

    private fun extensionOf(record: DownloadRecord): String {
        val ext = record.fileName.substringAfterLast('.', "")
        return if (ext.isBlank() || ext.length > 5) "m4a" else ext
    }

    private fun fileFor(record: DownloadRecord): File =
        File(downloadsDir(), "${record.fileUniqueId}.${extensionOf(record)}")

    fun start(record: DownloadRecord, streamUrl: String) {
        if (jobs.containsKey(record.fileUniqueId)) return
        val file = fileFor(record)
        jobs[record.fileUniqueId] =
            scope.launch {
                try {
                    if (record.fileSize > 0 && file.exists() && file.length() >= record.fileSize) {
                        finish(record, file)
                        return@launch
                    }
                    val startBytes = if (file.exists()) file.length() else 0L
                    val request =
                        okhttp3.Request.Builder()
                            .url(streamUrl)
                            .apply { if (startBytes > 0) header("Range", "bytes=$startBytes-") }
                            .build()
                    http.client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful && response.code != 206) {
                            throw java.io.IOException("HTTP ${response.code}")
                        }
                        val resumed = response.code == 206
                        val target = if (resumed) file else file.let { it.delete(); it }
                        val total =
                            if (resumed) record.fileSize
                            else response.header("Content-Length")?.toLongOrNull()
                                ?: record.fileSize
                        val body = response.body ?: throw java.io.IOException("empty body")
                        target.outputStream().use { out ->
                            body.byteStream().use { input ->
                                val buffer = ByteArray(256 * 1024)
                                var written = if (resumed) startBytes else 0L
                                var lastReport = 0L
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    out.write(buffer, 0, read)
                                    written += read
                                    if (written - lastReport >= 1L * 1024 * 1024 || read < buffer.size) {
                                        lastReport = written
                                        updateProgress(record.fileUniqueId, written, total)
                                    }
                                }
                            }
                        }
                        finish(record, target)
                    }
                } catch (e: Exception) {
                    // partial file stays on disk - the next start resumes it
                    updateProgress(record.fileUniqueId, file.length().coerceAtLeast(0),
                        record.fileSize)
                } finally {
                    jobs.remove(record.fileUniqueId)
                }
            }
    }

    fun cancel(fid: String) {
        jobs.remove(fid)?.cancel()
    }

    fun isDownloading(fid: String): Boolean = jobs.containsKey(fid)

    private fun updateProgress(fid: String, bytes: Long, total: Long) {
        synchronized(records) {
            val idx = records.indexOfFirst { it.fileUniqueId == fid }
            if (idx >= 0) {
                records[idx] =
                    records[idx].copy(
                        progress = bytes,
                        fileSize = if (total > 0) total else records[idx].fileSize,
                        updatedAt = Instant.now().toString()
                    )
                persist()
            }
        }
        notifyListeners()
    }

    private fun finish(record: DownloadRecord, file: File) {
        synchronized(records) {
            val idx = records.indexOfFirst { it.fileUniqueId == record.fileUniqueId }
            val done =
                record.copy(
                    status = DownloadRecord.STATUS_DONE,
                    progress = file.length(),
                    fileSize = file.length().coerceAtLeast(record.fileSize),
                    localPath = file.absolutePath,
                    updatedAt = Instant.now().toString()
                )
            if (idx >= 0) records[idx] = done else records.add(done)
            persist()
        }
        notifyListeners()
    }

    fun delete(fid: String): Boolean {
        cancel(fid)
        val record =
            synchronized(records) {
                val idx = records.indexOfFirst { it.fileUniqueId == fid }
                if (idx < 0) null else records.removeAt(idx)
            } ?: return false
        runCatching { File(record.localPath).delete() }
        synchronized(records) { persist() }
        notifyListeners()
        return true
    }

    private fun persist() {
        val snapshot = records.toList()
        scope.launch { prefs.writeDownloads(snapshot) }
    }
}
