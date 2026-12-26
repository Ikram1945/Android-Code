package com.ikram.apkbuild

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log penuh sejak APK dibuka: semua baris konsol build + kejadian aplikasi
 * dicatat bertanda waktu ke buffer dan berkas filesDir/logs/full.log.
 * Konsol biasa hanya menampilkan ringkasannya; rincian penuh hanya dibuka
 * lewat menu Debugger berpassword.
 */
object AppLog {
    private const val PREFS = "apkbuild_app"
    private const val KEY_PW_HASH = "debugger_pw_hash"
    private val buf = StringBuilder()
    private var logFile: File? = null
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)

    @Synchronized
    fun init(ctx: Context) {
        if (logFile != null) return
        val dir = File(ctx.filesDir, "logs").apply { mkdirs() }
        logFile = File(dir, "full.log")
        // Sesi baru: mulai dari awal, berkas lama diganti.
        try { logFile?.writeText("") } catch (_: Exception) {}
        add("== Android-Code dibuka ==")
    }

    /** Bersihkan kata yang tidak boleh tampil di log pengguna. */
    @JvmStatic
    fun sanitize(s: String): String =
        s.replace(Regex("(?i)codeassist"), "Android-Code")

    @Synchronized
    @JvmStatic
    fun add(msg: String) {
        val line = "[${fmt.format(Date())}] ${sanitize(msg)}\n"
        buf.append(line)
        if (buf.length > 512_000) buf.delete(0, buf.length - 512_000)
        try { logFile?.appendText(line) } catch (_: Exception) {}
    }

    @Synchronized
    fun fullText(): String = buf.toString()

    @Synchronized
    fun clear() {
        buf.setLength(0)
        try { logFile?.writeText("") } catch (_: Exception) {}
        add("== log dibersihkan ==")
    }

    // ---- password debugger (hash SHA-256, bukan teks asli) ----
    private fun hash(pw: String): String =
        MessageDigest.getInstance("SHA-256").digest(pw.toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun hasPassword(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PW_HASH, null) != null

    fun setPassword(ctx: Context, pw: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PW_HASH, hash(pw)).apply()
    }

    fun checkPassword(ctx: Context, pw: String): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PW_HASH, null) == hash(pw)

    // ---- crash ----
    fun crashFile(ctx: Context): File =
        File(File(ctx.filesDir, "crash").apply { mkdirs() }, "last-crash.txt")

    fun writeCrash(ctx: Context, text: String) {
        try { crashFile(ctx).writeText(sanitize(text)) } catch (_: Exception) {}
    }

    fun readCrash(ctx: Context): String? {
        val f = crashFile(ctx)
        return if (f.isFile && f.length() > 0) f.readText() else null
    }
}
