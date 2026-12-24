package com.ikram.apkbuild.build

import com.ikram.apkbuild.Util
import java.io.File

/**
 * Compile C/C++ (plugin C++): terpisah dari BuildPipeline.java sebagai
 * langkah migrasi ke Kotlin. Toolchain TIDAK dibundel di APK; diimpor
 * user lewat menu Plugin ke filesDir/plugins/cpp-toolchain.
 *
 * Sumber: app/src/main/cpp (file .c/.cpp) -> folder obj native (clang,
 * satu file sekali jalan demi RAM 4 GB) -> folder jniLibs native
 * arm64-v8a lib<nativeLib>.so (lld), lalu dipaket tahap package
 * lewat jniLibDirs seperti jniLibs biasa.
 * Nama library: kunci nativeLib di module.toml, default "native-lib".
 */
object NativeBuild {

    fun cppDir(projectRoot: File): File = File(projectRoot, "app/src/main/cpp")

    fun sources(projectRoot: File): List<File> {
        val dir = cppDir(projectRoot)
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".cpp") || it.name.endsWith(".c")
                    || it.name.endsWith(".cc") || it.name.endsWith(".cxx")) }
            .sortedBy { it.absolutePath }.toList()
    }

    fun toolchainDir(filesDir: File): File = File(filesDir, "plugins/cpp-toolchain")

    /** Header proyek (.h/.hpp) ikut fingerprint: ubah header = compile ulang pemakainya. */
    fun headers(projectRoot: File): List<File> {
        val dir = cppDir(projectRoot)
        if (!dir.isDirectory) return emptyList()
        return dir.walkTopDown()
            .filter { it.isFile && (it.name.endsWith(".h") || it.name.endsWith(".hpp")
                    || it.name.endsWith(".hh")) }
            .sortedBy { it.absolutePath }.toList()
    }

    private fun hashOf(files: List<File>): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        for (f in files) { md.update(f.name.toByteArray()); md.update(f.readBytes()) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun installed(filesDir: File): Boolean {
        val d = toolchainDir(filesDir)
        return File(d, "bin/clang-21").exists() && File(d, "bin/lld").exists()
    }

    private fun libName(projectRoot: File): String {
        val toml = File(projectRoot, "app/module.toml")
        if (toml.isFile) {
            val m = Regex("""nativeLib\s*=\s*"([^"]+)"""").find(toml.readText())
            if (m != null) return m.groupValues[1]
        }
        return "native-lib"
    }

    fun compile(filesDir: File, projectRoot: File, work: File,
                minApi: Int, log: Util.Log): Boolean {
        val srcs = sources(projectRoot)
        if (srcs.isEmpty()) return true
        val tc = toolchainDir(filesDir)
        if (!installed(filesDir)) {
            log.problem("[native] ada ${srcs.size} file C/C++ tapi toolchain C++ belum "
                    + "terpasang. Impor dulu di Pengaturan > Plugin > C++.")
            return false
        }
        val objDir = File(work, "native/obj").apply { mkdirs() }
        val outDir = File(work, "native/jniLibs/arm64-v8a").apply { mkdirs() }
        val clang = File(tc, "bin/clang-21").absolutePath
        val objs = ArrayList<File>()
        for (src in srcs) {
            val obj = File(objDir, src.nameWithoutExtension + ".o")
            objs.add(obj)
            // Cache ala graf tugas CodeAssist: fingerprint hash isi sumber +
            // semua header proyek, dicatat di samping .o. Cocok = lewati,
            // bukan sekadar membandingkan waktu file.
            val stamp = File(objDir, src.nameWithoutExtension + ".hash")
            val fp = hashOf(listOf(src) + headers(projectRoot))
            if (obj.isFile && stamp.isFile && stamp.readText() == fp) continue
            val cmd = arrayListOf(clang,
                    "--target=aarch64-linux-android$minApi",
                    "--sysroot=${File(tc, "sysroot").absolutePath}",
                    "-I${File(tc, "include").absolutePath}",
                    "-I${cppDir(projectRoot).absolutePath}",
                    "-fPIC", "-O2")
            if (!src.name.endsWith(".c")) cmd.add("-std=c++17")
            cmd.addAll(listOf("-c", src.absolutePath, "-o", obj.absolutePath))
            log.log("[native] clang ${src.name}")
            if (!run(cmd, tc, log)) return false
            stamp.writeText(fp)
        }
        val so = File(outDir, "lib${libName(projectRoot)}.so")
        val link = arrayListOf(clang,
                "--target=aarch64-linux-android$minApi",
                "--sysroot=${File(tc, "sysroot").absolutePath}",
                "-fuse-ld=${File(tc, "bin/lld").absolutePath}",
                "-shared", "-o", so.absolutePath)
        objs.forEach { link.add(it.absolutePath) }
        link.addAll(listOf("-llog", "-landroid", "-lm"))
        log.log("[native] lld -> lib/arm64-v8a/${so.name}")
        return run(link, tc, log)
    }

    private fun run(cmd: List<String>, tc: File, log: Util.Log): Boolean {
        return try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = File(tc, "lib").absolutePath
            val p = pb.start()
            p.inputStream.bufferedReader().forEachLine { log.log("[native] $it") }
            val code = p.waitFor()
            if (code != 0) log.problem("[native] gagal (exit=$code): ${cmd.first()}")
            code == 0
        } catch (e: Exception) {
            log.problem("[native] tidak bisa menjalankan clang: ${e.message}")
            false
        }
    }
}
