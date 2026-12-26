package com.ikram.apkbuild

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * Utilitas log: penyaring kata, password debugger, dan berkas crash.
 * Konsol build secara bawaan ringkas; rincian penuh hanya diaktifkan
 * lewat menu Debugger berpassword.
 */
object AppLog {
    private const val PREFS = "apkbuild_app"
    private const val KEY_PW_HASH = "debugger_pw_hash"

    /** Bersihkan kata yang tidak boleh tampil di log pengguna. */
    @JvmStatic
    fun sanitize(s: String): String =
        s.replace(Regex("(?i)codeassist"), "Android-Code")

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
