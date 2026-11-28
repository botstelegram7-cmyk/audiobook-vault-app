package dev.serena.vault.net

import com.google.gson.annotations.SerializedName

/** A catalog entry (what the app lists). */
data class FileItem(
    @SerializedName("file_unique_id") val fileUniqueId: String,
    val title: String = "",
    val author: String = "",
    val narrator: String = "",
    val kind: String = "other",
    @SerializedName("file_name") val fileName: String = "",
    @SerializedName("file_size") val fileSize: Long = 0,
    val duration: Long = 0, // seconds
    val language: String = "",
    val year: Int? = null,
    val series: String = "",
    @SerializedName("series_index") val seriesIndex: String = "",
    val tags: List<String> = emptyList(),
    val description: String = "",
    val downloads: Int = 0,
    val streamable: Boolean = false,
    @SerializedName("readable") val readable: Boolean = false,
    @SerializedName("cover_url") val coverUrl: String? = null,
    @SerializedName("stream_url") val streamUrl: String? = null,
    @SerializedName("created_at") val createdAt: String = ""
) {
    val isAudio: Boolean get() = kind == "audio" || kind == "video" || kind == "archive"
    val isEbook: Boolean get() = kind == "ebook"
    val ext: String get() = fileName.substringAfterLast('.', "")
}

/** One file with a fresh stream url + resume position. */
data class FileDetail(
    @SerializedName("file_unique_id") val fileUniqueId: String,
    val title: String = "",
    val author: String = "",
    val narrator: String = "",
    val kind: String = "other",
    @SerializedName("file_name") val fileName: String = "",
    @SerializedName("file_size") val fileSize: Long = 0,
    val duration: Long = 0,
    val language: String = "",
    val year: Int? = null,
    val series: String = "",
    @SerializedName("series_index") val seriesIndex: String = "",
    val tags: List<String> = emptyList(),
    val description: String = "",
    val downloads: Int = 0,
    val streamable: Boolean = false,
    @SerializedName("readable") val readable: Boolean = false,
    @SerializedName("cover_url") val coverUrl: String? = null,
    @SerializedName("stream_url") val streamUrl: String? = null,
    @SerializedName("resume_position_ms") val resumePositionMs: Long = 0
) {
    val isPdf: Boolean get() = fileName.lowercase().endsWith(".pdf")
    val isEpub: Boolean get() = fileName.lowercase().endsWith(".epub")
}

/** A saved playback position (a bookmark). */
data class Bookmark(
    @SerializedName("file_unique_id") val fileUniqueId: String,
    @SerializedName("position_ms") val positionMs: Long = 0,
    val note: String = "",
    val title: String = "",
    val author: String = "",
    val kind: String = "",
    val duration: Long = 0,
    @SerializedName("file_size") val fileSize: Long = 0,
    @SerializedName("cover_url") val coverUrl: String? = null,
    val streamable: Boolean = false,
    @SerializedName("updated_at") val updatedAt: String = ""
)

data class PagedFiles(
    val total: Int = 0,
    val limit: Int = 30,
    val offset: Int = 0,
    val files: List<FileItem> = emptyList()
)

data class BookmarkList(val bookmarks: List<Bookmark> = emptyList())

data class Stats(
    val files: Int = 0,
    val kinds: Map<String, Int> = emptyMap(),
    val downloads: Int = 0,
    val backend: String = ""
)

/** A named shelf (series), author, or genre with a book count. */
data class ShelfItem(
    val name: String = "",
    val count: Int = 0
)

/** The home-page feeds: top series, authors, genres. */
data class Shelves(
    val series: List<ShelfItem> = emptyList(),
    val authors: List<ShelfItem> = emptyList(),
    val genres: List<ShelfItem> = emptyList()
)

/** A file the user has downloaded to this device (for offline playback). */
data class DownloadRecord(
    @SerializedName("file_unique_id") val fileUniqueId: String,
    val title: String = "",
    val author: String = "",
    val kind: String = "audio",
    @SerializedName("file_name") val fileName: String = "",
    @SerializedName("file_size") val fileSize: Long = 0,
    val duration: Long = 0,
    @SerializedName("cover_url") val coverUrl: String? = null,
    @SerializedName("local_path") val localPath: String = "",
    @SerializedName("status") val status: String = STATUS_DONE, // downloading|done
    @SerializedName("progress") val progress: Long = 0,
    @SerializedName("updated_at") val updatedAt: String = ""
) {
    companion object {
        const val STATUS_DOWNLOADING = "downloading"
        const val STATUS_DONE = "done"
    }
}
