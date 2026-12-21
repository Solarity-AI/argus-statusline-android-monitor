package ai.solarity.statusline

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.io.Writer

/** 1 regular sample. Null means the value could not be read, never 0. */
data class Sample(
    val at: Long,
    val cpu: Double? = null, val gpu: Double? = null, val ram: Double? = null,
    val swap: Double? = null, val down: Double? = null, val up: Double? = null,
    val battery: Int? = null, val charging: Boolean? = null, val currentMa: Int? = null,
    val batteryTemp: Double? = null, val thermal: Int? = null, val storageFree: Long? = null,
    val screenOn: Boolean? = null, val front: String? = null
)

/** 1 alert episode. [end] is null while it is still going on. */
data class Alert(
    val id: Long, val metric: String, val level: Int, val start: Long, val end: Long?,
    val peak: Double?, val front: String?, val detail: String?
) {
    fun duration(now: Long) = (end ?: now) - start

    companion object {
        const val CPU = "cpu"
        const val GPU = "gpu"
        const val RAM = "ram"
        const val KILL = "kill"
        const val INFO = 0
        const val WARNING = 1
        const val CRITICAL = 2
    }
}

enum class AlertSort(val sql: String) {
    NEWEST("start DESC"), OLDEST("start ASC"), HIGHEST("peak IS NULL, peak DESC, start DESC"),
    LONGEST("(COALESCE(\"end\", strftime('%s','now') * 1000) - start) DESC")
}

/** Local SQLite only. Nothing leaves the phone except through [export]. */
class Store private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "history.db", null, 1) {

    companion object {
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
        @Volatile private var instance: Store? = null
        fun get(context: Context): Store =
            instance ?: synchronized(this) { instance ?: Store(context).also { instance = it } }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE samples (at INTEGER PRIMARY KEY, cpu REAL, gpu REAL, ram REAL, swap REAL, " +
                "down REAL, up REAL, battery INTEGER, charging INTEGER, current_ma INTEGER, " +
                "battery_temp REAL, thermal INTEGER, storage_free INTEGER, screen_on INTEGER, front TEXT)"
        )
        db.execSQL(
            "CREATE TABLE alerts (id INTEGER PRIMARY KEY AUTOINCREMENT, metric TEXT NOT NULL, " +
                "level INTEGER NOT NULL, start INTEGER NOT NULL, \"end\" INTEGER, peak REAL, front TEXT, detail TEXT)"
        )
        db.execSQL("CREATE INDEX alerts_start ON alerts(start)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit

    fun add(s: Sample) {
        val v = ContentValues().apply {
            put("at", s.at); put("cpu", s.cpu); put("gpu", s.gpu); put("ram", s.ram); put("swap", s.swap)
            put("down", s.down); put("up", s.up); put("battery", s.battery)
            put("charging", s.charging?.let { if (it) 1 else 0 }); put("current_ma", s.currentMa)
            put("battery_temp", s.batteryTemp); put("thermal", s.thermal); put("storage_free", s.storageFree)
            put("screen_on", s.screenOn?.let { if (it) 1 else 0 }); put("front", s.front)
        }
        writableDatabase.insertWithOnConflict("samples", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun samples(from: Long, to: Long): List<Sample> =
        readableDatabase.rawQuery("SELECT * FROM samples WHERE at >= ? AND at <= ? ORDER BY at", arrayOf("$from", "$to"))
            .use { c -> buildList { while (c.moveToNext()) add(c.sample()) } }

    fun open(metric: String, level: Int, start: Long, peak: Double?, front: String?, detail: String?): Long =
        writableDatabase.insert("alerts", null, ContentValues().apply {
            put("metric", metric); put("level", level); put("start", start); put("peak", peak)
            put("front", front); put("detail", detail)
        })

    fun update(id: Long, level: Int, peak: Double?, end: Long?) {
        writableDatabase.update("alerts", ContentValues().apply {
            put("level", level); put("peak", peak); put("\"end\"", end)
        }, "id = ?", arrayOf("$id"))
    }

    /** Episodes left open by a stopped process are closed at the last sample that saw them. */
    fun closeOpen(at: Long) {
        writableDatabase.execSQL("UPDATE alerts SET \"end\" = ? WHERE \"end\" IS NULL", arrayOf<Any>(at))
    }

    private fun filter(query: String?, metric: String?, level: Int?) = AlertQuery.where(query, metric, level)

    fun alerts(query: String? = null, metric: String? = null, level: Int? = null,
               sort: AlertSort = AlertSort.NEWEST, offset: Int = 0, limit: Int = 50): List<Alert> {
        val (where, args) = filter(query, metric, level)
        return readableDatabase.rawQuery(
            "SELECT * FROM alerts $where ORDER BY ${sort.sql} LIMIT $limit OFFSET $offset", args
        ).use { c -> buildList { while (c.moveToNext()) add(c.alert()) } }
    }

    fun count(query: String? = null, metric: String? = null, level: Int? = null): Int {
        val (where, args) = filter(query, metric, level)
        return readableDatabase.rawQuery("SELECT COUNT(*) FROM alerts $where", args).use { it.moveToFirst(); it.getInt(0) }
    }

    fun sampleCount(): Int = DatabaseUtils.queryNumEntries(readableDatabase, "samples").toInt()

    fun prune(now: Long) {
        val before = now - KEEP_MS
        writableDatabase.delete("samples", "at < ?", arrayOf("$before"))
        writableDatabase.delete("alerts", "start < ? AND \"end\" IS NOT NULL", arrayOf("$before"))
    }

    /** Writes samples.csv, alerts.csv and statusline-export.json into [dir]; returns the files. */
    fun export(dir: File): List<File> {
        dir.mkdirs()
        val all = samples(0, Long.MAX_VALUE)
        val episodes = alerts(sort = AlertSort.OLDEST, limit = Int.MAX_VALUE)
        val csv = File(dir, "samples.csv").apply { bufferedWriter().use { Export.samplesCsv(all, it) } }
        val alertCsv = File(dir, "alerts.csv").apply { bufferedWriter().use { Export.alertsCsv(episodes, it) } }
        val json = File(dir, "statusline-export.json").apply {
            bufferedWriter().use { Export.json(all, episodes, BuildConfig.VERSION_NAME, it) }
        }
        return listOf(csv, alertCsv, json)
    }

    private fun Cursor.d(name: String) = getColumnIndexOrThrow(name).let { if (isNull(it)) null else getDouble(it) }
    private fun Cursor.l(name: String) = getColumnIndexOrThrow(name).let { if (isNull(it)) null else getLong(it) }
    private fun Cursor.s(name: String) = getColumnIndexOrThrow(name).let { if (isNull(it)) null else getString(it) }

    private fun Cursor.sample() = Sample(
        l("at")!!, d("cpu"), d("gpu"), d("ram"), d("swap"), d("down"), d("up"), l("battery")?.toInt(),
        l("charging")?.let { it == 1L }, l("current_ma")?.toInt(), d("battery_temp"), l("thermal")?.toInt(),
        l("storage_free"), l("screen_on")?.let { it == 1L }, s("front")
    )

    private fun Cursor.alert() = Alert(
        l("id")!!, s("metric")!!, l("level")!!.toInt(), l("start")!!, l("end"), d("peak"), s("front"), s("detail")
    )
}

/** The History filter as SQL, kept free of Android types so it is unit-tested. */
internal object AlertQuery {
    /** Escapes LIKE wildcards so the search finds the text as typed: "_" never matches every alert (#12). */
    fun literal(text: String) = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    fun where(query: String?, metric: String?, level: Int?): Pair<String, Array<String>> {
        val where = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!metric.isNullOrBlank()) { where += "metric = ?"; args += metric }
        if (level != null) { where += "level = ?"; args += "$level" }
        if (!query.isNullOrBlank()) {
            val like = "LIKE ? ESCAPE '\\'"
            where += "(metric $like OR IFNULL(front, '') $like OR IFNULL(detail, '') $like)"
            val q = "%${literal(query.trim())}%"
            args += listOf(q, q, q)
        }
        return (if (where.isEmpty()) "" else "WHERE " + where.joinToString(" AND ")) to args.toTypedArray()
    }
}

/** Plain text formats, kept free of Android types so they are unit-tested. */
internal object Export {
    private fun cell(v: Any?): String = when (v) {
        null -> ""
        is Boolean -> if (v) "1" else "0"
        is Double -> "%.2f".format(java.util.Locale.ROOT, v)
        // RFC 4180: a carriage return also ends a row in spreadsheets, so it needs quotes too (#10).
        is String -> if (v.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
        else -> v.toString()
    }

    private fun Sample.cells() = listOf(at, cpu, gpu, ram, swap, down, up, battery, charging, currentMa,
        batteryTemp, thermal, storageFree, screenOn, front)

    private const val SAMPLE_HEADER = "at_ms,cpu_pct,gpu_pct,ram_pct,swap_pct,down_bps,up_bps,battery_pct," +
        "charging,current_ma,battery_temp_c,thermal_status,storage_free_bytes,screen_on,front_package"

    fun samplesCsv(rows: List<Sample>, out: Writer) {
        out.write(SAMPLE_HEADER + "\n")
        rows.forEach { out.write(it.cells().joinToString(",", transform = ::cell) + "\n") }
    }

    fun alertsCsv(rows: List<Alert>, out: Writer) {
        out.write("id,metric,level,start_ms,end_ms,peak,front_package,detail\n")
        rows.forEach {
            out.write(listOf(it.id, it.metric, it.level, it.start, it.end, it.peak, it.front, it.detail)
                .joinToString(",", transform = ::cell) + "\n")
        }
    }

    private fun quote(s: String) = buildString {
        append('"')
        s.forEach { ch ->
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\n' -> append("\\n")
                ch < ' ' -> append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
        }
        append('"')
    }

    private fun value(v: Any?): String = when (v) {
        null -> "null"
        is Boolean -> v.toString()
        is Double -> if (v.isFinite()) "%.2f".format(java.util.Locale.ROOT, v) else "null"
        is Number -> v.toString()
        else -> quote(v.toString())
    }

    private val sampleKeys = SAMPLE_HEADER.split(",")

    fun json(samples: List<Sample>, alerts: List<Alert>, version: String, out: Writer) {
        out.write("{\"app\":\"StatusLine\",\"version\":${quote(version)},\"samples\":[")
        samples.forEachIndexed { i, s ->
            if (i > 0) out.write(",")
            out.write(sampleKeys.zip(s.cells()).joinToString(",", "{", "}") { (k, v) -> "${quote(k)}:${value(v)}" })
        }
        out.write("],\"alerts\":[")
        alerts.forEachIndexed { i, a ->
            if (i > 0) out.write(",")
            out.write(listOf("id" to a.id, "metric" to a.metric, "level" to a.level, "start_ms" to a.start,
                "end_ms" to a.end, "peak" to a.peak, "front_package" to a.front, "detail" to a.detail)
                .joinToString(",", "{", "}") { (k, v) -> "${quote(k)}:${value(v)}" })
        }
        out.write("]}\n")
    }
}
