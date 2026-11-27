package dev.serena.vault.util

/** Human-friendly size/duration formatting. */
object Format {

    fun size(bytes: Long): String {
        if (bytes <= 0) return ""
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var i = 0
        while (value >= 1024 && i < units.size - 1) {
            value /= 1024
            i++
        }
        return if (i == 0) "${bytes} B"
        else String.format("%.1f %s", value, units[i]).replace(".0 ", " ")
    }

    /** duration in seconds → "1h 24m" or "24m". */
    fun duration(seconds: Long): String {
        if (seconds <= 0) return ""
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        return if (h > 0) "${h}h ${m}m" else "${m}m"
    }

    /** position in milliseconds → "1:24:36" (clock form). */
    fun durationMs(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSeconds = ms / 1000
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return if (h > 0) "${h}:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}"
        else "${m}:${s.toString().padStart(2, '0')}"
    }

    /** seconds → "1:24:36" (the player's clock form). */
    fun clock(seconds: Long): String = durationMs(seconds * 1000)

    /** seconds → compact "1h 24m" / "24m" for cards and badges. */
    fun clockShort(seconds: Long): String = duration(seconds)
}
