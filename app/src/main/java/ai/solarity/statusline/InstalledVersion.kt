package ai.solarity.statusline

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The text beside the title: the installed version and when Android installed or last updated the app. */
object InstalledVersion {
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

    fun label(version: String?, updatedAt: Long, zone: ZoneId): String {
        val name = version?.trim()?.takeIf { it.isNotEmpty() }?.let { "v$it" } ?: "--"
        val at = if (updatedAt > 0) time.format(Instant.ofEpochMilli(updatedAt).atZone(zone)) else "--"
        return "$name · $at"
    }
}
