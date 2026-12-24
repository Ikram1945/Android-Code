package com.ikram.apkbuild

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import com.ikram.apkbuild.databinding.ActivityPluginBinding
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * Menu Plugin: daftar plugin tambahan. Toolchain tidak dibundel di APK;
 * plugin C++ diimpor dari penyimpanan perangkat (zip toolchain) lalu
 * diekstrak ke filesDir/plugins/cpp-toolchain.
 */
class PluginActivity : ThemedActivity() {
    private lateinit var binding: ActivityPluginBinding

    private fun toolchainDir() = File(filesDir, "plugins/cpp-toolchain")
    private fun installed(): Boolean {
        val d = toolchainDir()
        return File(d, "bin/clang-21").exists() && File(d, "bin/lld").exists()
                && File(d, "lib/libLLVM.so").exists()
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        binding = ActivityPluginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.btnBack.setOnClickListener { finish() }
        binding.btnImportCpp.setOnClickListener { pickZip() }
        binding.btnDeleteCpp.setOnClickListener {
            thread {
                toolchainDir().deleteRecursively()
                runOnUiThread { refresh(); toast("Toolchain C++ dihapus") }
            }
        }
        refresh()
    }

    private fun refresh() {
        if (installed()) {
            val mb = toolchainDir().walkTopDown().filter { it.isFile }
                .sumOf { it.length() } / (1024 * 1024)
            binding.txtCppStatus.text =
                "Terpasang • clang 21.1.8 + lld • $mb MB\n${toolchainDir().absolutePath}"
            binding.btnImportCpp.text = "Impor ulang toolchain C++"
            binding.btnDeleteCpp.visibility = View.VISIBLE
        } else {
            binding.txtCppStatus.text =
                "Belum terpasang. Impor zip toolchain C++ dari penyimpanan perangkat."
            binding.btnImportCpp.text = "Impor toolchain C++"
            binding.btnDeleteCpp.visibility = View.GONE
        }
    }

    private fun pickZip() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
        }
        @Suppress("DEPRECATION") startActivityForResult(i, REQ_IMPORT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMPORT || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        binding.txtCppStatus.text = "Mengimpor toolchain C++…"
        binding.btnImportCpp.isEnabled = false
        thread {
            val err = try { importZip(uri); null } catch (e: Exception) { e.message }
            runOnUiThread {
                binding.btnImportCpp.isEnabled = true
                refresh()
                toast(if (err == null && installed()) "Toolchain C++ terpasang"
                      else "Impor gagal: ${err ?: "isi zip tidak dikenali"}")
            }
        }
    }

    private fun importZip(uri: Uri) {
        val dest = toolchainDir()
        val tmp = File(filesDir, "plugins/cpp-toolchain.tmp")
        tmp.deleteRecursively(); tmp.mkdirs()
        val input = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("berkas tidak bisa dibuka")
        ZipInputStream(input.buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                var name = entry.name.replace('\\', '/')
                if (name.startsWith("toolchain/")) name = name.removePrefix("toolchain/")
                if (name.isNotEmpty() && !name.contains("..")) {
                    val out = File(tmp, name)
                    if (entry.isDirectory) out.mkdirs() else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zip.copyTo(it) }
                    }
                }
                entry = zip.nextEntry
            }
        }
        if (!File(tmp, "bin/clang-21").exists())
            throw IllegalStateException("bin/clang-21 tidak ada di zip")
        dest.deleteRecursively()
        tmp.renameTo(dest)
        File(dest, "bin").listFiles()?.forEach { it.setExecutable(true, false) }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    companion object { private const val REQ_IMPORT = 41 }
}
