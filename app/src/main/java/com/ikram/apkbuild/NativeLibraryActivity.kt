package com.ikram.apkbuild

import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * Menu Library C++: unduh & pasang library header-only otomatis ke
 * app/src/main/cpp/include proyek yang sedang dibuka.
 */
class NativeLibraryActivity : ThemedActivity() {

    private data class Lib(
        val name: String, val desc: String, val marker: String,
        val downloads: List<Pair<String, String>> // url -> prefix folder di zip yg diambil ("" = file tunggal)
    )

    private val catalog = listOf(
        Lib("Boost Multiprecision (cpp_int)",
            "Bilangan bulat raksasa, digit tak terbatas. #include <boost/multiprecision/cpp_int.hpp>",
            "boost/multiprecision/cpp_int.hpp",
            listOf("config", "multiprecision", "predef", "assert", "static_assert",
                "throw_exception", "core", "integer").map {
                "https://github.com/boostorg/$it/archive/refs/heads/develop.zip" to "$it-develop/include/"
            }),
        Lib("nlohmann/json",
            "JSON modern satu header. #include <nlohmann/json.hpp>",
            "nlohmann/json.hpp",
            listOf("https://raw.githubusercontent.com/nlohmann/json/develop/single_include/nlohmann/json.hpp"
                to "nlohmann/json.hpp")),
        Lib("stb_image",
            "Muat gambar PNG/JPG. #include <stb_image.h>",
            "stb_image.h",
            listOf("https://raw.githubusercontent.com/nothings/stb/master/stb_image.h" to "stb_image.h")),
        Lib("fmt",
            "Format teks modern. #include <fmt/format.h> (header-only: definisikan FMT_HEADER_ONLY)",
            "fmt/format.h",
            listOf("https://github.com/fmtlib/fmt/archive/refs/heads/master.zip" to "fmt-master/include/"))
    )

    private lateinit var projectRoot: File
    private lateinit var listBox: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        projectRoot = File(intent.getStringExtra("project") ?: "")
        val pad = (16 * resources.displayMetrics.density).toInt()
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad)
        }
        listBox.addView(TextView(this).apply {
            text = "Library C++\nDipasang ke ${File(projectRoot, "app/src/main/cpp/include").absolutePath}"
            textSize = 16f
        })
        setContentView(ScrollView(this).apply { addView(listBox) })
        refresh()
    }

    private fun includeDir() = File(projectRoot, "app/src/main/cpp/include")

    private fun refresh() {
        while (listBox.childCount > 1) listBox.removeViewAt(1)
        for (lib in catalog) {
            val installed = File(includeDir(), lib.marker).exists()
            listBox.addView(TextView(this).apply {
                text = "\n${lib.name}\n${lib.desc}\n" +
                    if (installed) "Status: terpasang" else "Status: belum terpasang"
            })
            listBox.addView(Button(this).apply {
                text = if (installed) "Unduh ulang ${lib.name}" else "Unduh & pasang ${lib.name}"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setOnClickListener { install(lib, this) }
            })
        }
    }

    private fun install(lib: Lib, btn: Button) {
        btn.isEnabled = false; btn.text = "Mengunduh ${lib.name}..."
        thread {
            try {
                includeDir().mkdirs()
                for ((url, dest) in lib.downloads) {
                    if (url.endsWith(".zip")) downloadZip(url, dest)
                    else downloadFile(url, File(includeDir(), dest))
                }
                runOnUiThread { refresh(); toast("${lib.name} terpasang") }
            } catch (e: Exception) {
                runOnUiThread { btn.isEnabled = true; refresh(); toast("Gagal: ${e.message}") }
            }
        }
    }

    private fun open(url: String): HttpURLConnection {
        var u = url
        repeat(5) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 30000; c.readTimeout = 60000
            val code = c.responseCode
            if (code in 300..399) { u = c.getHeaderField("Location"); c.disconnect() }
            else return c
        }
        throw Exception("redirect terlalu banyak")
    }

    private fun downloadFile(url: String, target: File) {
        target.parentFile?.mkdirs()
        open(url).inputStream.use { input ->
            target.outputStream().use { input.copyTo(it) }
        }
    }

    /** Ambil hanya isi [prefix] dari zip, tulis ke cpp/include. */
    private fun downloadZip(url: String, prefix: String) {
        open(url).inputStream.use { raw ->
            ZipInputStream(raw.buffered()).use { zip ->
                var e = zip.nextEntry
                while (e != null) {
                    if (!e.isDirectory && e.name.startsWith(prefix)) {
                        val rel = e.name.removePrefix(prefix)
                        if (!rel.contains("..")) {
                            val out = File(includeDir(), rel)
                            out.parentFile?.mkdirs()
                            out.outputStream().use { zip.copyTo(it) }
                        }
                    }
                    e = zip.nextEntry
                }
            }
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
