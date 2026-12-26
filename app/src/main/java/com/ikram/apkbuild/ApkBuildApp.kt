package com.ikram.apkbuild

import android.app.Application
import android.content.Intent
import android.os.Build
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Titik masuk aplikasi: mulai log penuh sejak APK dibuka dan pasang
 * penangkap crash. Saat crash, laporan disimpan dan pengguna diarahkan
 * ke menu Error Log (CrashActivity, meniru layar crash ACS).
 */
class ApkBuildApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                val report = buildString {
                    append("Android-Code crash\n")
                    append("Waktu: ")
                    append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date()))
                    append("\nPerangkat: ${Build.MANUFACTURER} ${Build.MODEL}")
                    append("\nAndroid: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    append("\nThread: ${thread.name}\n\n")
                    append(sw.toString())
                    append("\n\n--- log penuh sesi ini ---\n")
                    append(AppLog.fullText())
                }
                AppLog.writeCrash(this, report)
                startActivity(Intent(this, CrashActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                })
            } catch (_: Throwable) {
                previous?.uncaughtException(thread, error)
            }
            exitProcess(1)
        }
    }
}
