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

    /** Bersihkan kata yang tidak boleh tampil di log pengguna. */
    @JvmStatic
    fun sanitize(s: String): String =
        s.replace(Regex("(?i)codeassist"), "Android-Code")

    // ---- password debugger (tertanam, hanya hash-nya) ----
    private const val DEBUGGER_PW_HASH =
        "9b7f54d3ab101d4ad1977d5fcb255e83eba9c49161d2103b1f8cfebaea4b964e"

    fun checkPassword(ctx: Context, pw: String): Boolean = sha256(pw) == DEBUGGER_PW_HASH

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }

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
