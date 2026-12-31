package ai.solarity.statusline

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.time.Instant
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Optional heartbeat to an Olympus command center, as 1 more machine on its Machines page. Off until
 * the owner sets an address, a collector id and a token through adb. Sends only what a computer's
 * machines collector sends: CPU, memory, storage, battery, uptime and the Android version.
 */
internal object Olympus {
    const val EVERY_MS = 5 * 60 * 1000L
    const val VERSION = "statusline-1.2"
    private const val TIMEOUT_MS = 15_000

    data class Push(
        val observedAt: Long, val name: String, val osVersion: String, val arch: String?, val cpuCount: Int?,
        val memTotalBytes: Long?, val memUsedBytes: Long?, val uptimeSeconds: Long?, val cpuPercent: Double?,
        val diskUsedBytes: Long?, val diskTotalBytes: Long?, val onAc: Boolean?, val batteryPercent: Int?
    )

    /** The collector URL, or null unless it is https, or plain http to this device itself. */
    fun endpoint(base: String?, collector: String?): String? {
        if (base.isNullOrBlank() || collector.isNullOrBlank()) return null
        if (!collector.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return null
        val uri = runCatching { URI(base.trim()) }.getOrNull() ?: return null
        val local = uri.host in setOf("localhost", "127.0.0.1", "[::1]", "::1")
        if (uri.scheme != "https" && !(uri.scheme == "http" && local)) return null
        if (uri.host.isNullOrEmpty() || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
        return base.trim().trimEnd('/') + "/api/collect/" + collector + "/machines"
    }

    private fun quote(s: String) = buildString {
        append('"')
        s.forEach { ch ->
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch < ' ' -> Unit
                ch == '<' || ch == '>' -> Unit
                else -> append(ch)
            }
        }
        append('"')
    }

    private fun num(v: Number?) = when (v) {
        null -> "null"
        is Double -> if (v.isFinite()) "%.1f".format(java.util.Locale.ROOT, v.coerceIn(0.0, 100.0)) else "null"
        else -> v.toString()
    }

    /** The machines push. Every field the server knows; a value not read is null, never 0. */
    fun json(p: Push): String {
        val disks = if (p.diskTotalBytes != null && p.diskUsedBytes != null && p.diskUsedBytes <= p.diskTotalBytes)
            "[{\"mount\":\"/data\",\"usedBytes\":${p.diskUsedBytes},\"totalBytes\":${p.diskTotalBytes}}]" else "null"
        val power = if (p.onAc == null && p.batteryPercent == null) "null" else
            "{\"onAc\":${p.onAc ?: "null"},\"batteryPercent\":${num(p.batteryPercent?.coerceIn(0, 100))}}"
        val used = p.memUsedBytes?.takeIf { p.memTotalBytes == null || it <= p.memTotalBytes }
        return "{" + listOf(
            "collectorVersion" to quote(VERSION),
            "observedAt" to quote(Instant.ofEpochMilli(p.observedAt).toString()),
            "hostname" to quote(p.name.take(60).ifBlank { "Android phone" }),
            "os" to quote("linux"),
            "osVersion" to quote(p.osVersion.take(80)),
            "arch" to (p.arch?.take(20)?.let(::quote) ?: "null"),
            "cpuCount" to num(p.cpuCount),
            "memTotalBytes" to num(p.memTotalBytes),
            "uptimeSeconds" to num(p.uptimeSeconds),
            "cpuPercent" to num(p.cpuPercent),
            "memUsedBytes" to num(used),
            "disks" to disks,
            "power" to power,
            "rebootPending" to "null",
        ).joinToString(",") { (k, v) -> "\"$k\":$v" } + "}"
    }

    /** POSTs [body] with the bearer token; returns the HTTP status, or -1 when nothing answered. */
    fun post(endpoint: String, token: String, body: String): Int = runCatching {
        val c = URL(endpoint).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.instanceFollowRedirects = false
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Authorization", "Bearer $token")
            c.outputStream.use { it.write(body.toByteArray()) }
            c.responseCode.also { runCatching { (if (it < 400) c.inputStream else c.errorStream)?.close() } }
        } finally {
            c.disconnect()
        }
    }.getOrDefault(-1)

    // The phone side: settings, the encrypted token and the 5-minute schedule.

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Olympus").apply { isDaemon = true } }
    @Volatile private var lastTry = 0L

    private fun prefs(c: Context) = c.getSharedPreferences("olympus", Context.MODE_PRIVATE)

    fun configure(c: Context, url: String?, collector: String?, name: String?, on: Boolean?) {
        prefs(c).edit().apply {
            url?.let { putString("url", it.trim()) }
            collector?.let { putString("collector", it.trim()) }
            name?.let { putString("name", it.trim().take(60)) }
            on?.let { putBoolean("on", it) }
        }.apply()
    }

    fun forget(c: Context) {
        prefs(c).edit().clear().apply()
        Secret.clear()
    }

    fun storeToken(c: Context, input: InputStream) {
        val token = input.bufferedReader().use { it.readText() }.trim()
        if (token.isEmpty() || token.length > 512 || token.any { it.isWhitespace() }) return
        prefs(c).edit().putString("token", Secret.seal(token)).apply()
    }

    fun on(c: Context) = prefs(c).getBoolean("on", false)

    private fun token(c: Context) = prefs(c).getString("token", null)?.let { Secret.open(it) }

    /** What adb may see: never the token itself. */
    fun state(c: Context): Map<String, Any?> = prefs(c).let { p ->
        mapOf(
            "on" to p.getBoolean("on", false),
            "address_ok" to (endpoint(p.getString("url", null), p.getString("collector", null)) != null),
            "token_set" to (p.getString("token", null) != null),
            "token_readable" to (token(c) != null),
            "last_status" to p.getInt("last_status", 0),
            "last_at" to p.getLong("last_at", 0L),
        )
    }

    /** Called with every recorder sample; sends at most once per [EVERY_MS]. */
    fun maybeSend(c: Context, sample: Sample?, now: Long) {
        val p = prefs(c)
        if (!p.getBoolean("on", false) || now - lastTry < EVERY_MS) return
        lastTry = now
        worker.execute { send(c, sample) }
    }

    /** Sends now and returns the HTTP status: 0 when off or not set up, -1 when nothing answered. */
    fun send(c: Context, sample: Sample?): Int {
        val p = prefs(c)
        val url = endpoint(p.getString("url", null), p.getString("collector", null)) ?: return 0
        val token = token(c) ?: return 0
        lastTry = System.currentTimeMillis()
        val status = post(url, token, json(push(c, sample)))
        p.edit().putInt("last_status", status).putLong("last_at", System.currentTimeMillis()).apply()
        return status
    }

    private fun push(c: Context, s: Sample?): Push {
        val memory = runCatching {
            ActivityManager.MemoryInfo().also { c.getSystemService(ActivityManager::class.java)!!.getMemoryInfo(it) }
        }.getOrNull()
        val disk = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        return Push(
            observedAt = s?.at ?: System.currentTimeMillis(),
            name = prefs(c).getString("name", null) ?: "Android phone",
            osVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            arch = Build.SUPPORTED_ABIS.firstOrNull(),
            cpuCount = Runtime.getRuntime().availableProcessors().takeIf { it > 0 },
            memTotalBytes = memory?.totalMem?.takeIf { it > 0 },
            memUsedBytes = memory?.takeIf { it.totalMem > 0 }?.let { it.totalMem - it.availMem },
            uptimeSeconds = SystemClock.elapsedRealtime() / 1000,
            cpuPercent = s?.cpu,
            diskUsedBytes = disk?.let { it.totalBytes - it.availableBytes },
            diskTotalBytes = disk?.totalBytes?.takeIf { it > 0 },
            onAc = s?.charging,
            batteryPercent = s?.battery,
        )
    }
}

/** A token sealed with an Android Keystore AES key that never leaves the device's secure hardware. */
internal object Secret {
    private const val ALIAS = "statusline-olympus"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    fun seal(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val sealed = cipher.iv + cipher.doFinal(plain.toByteArray())
        return Base64.encodeToString(sealed, Base64.NO_WRAP)
    }

    fun open(sealed: String): String? = runCatching {
        val bytes = Base64.decode(sealed, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        String(cipher.doFinal(bytes, 12, bytes.size - 12))
    }.getOrNull()

    fun clear() {
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS) }
    }
}
