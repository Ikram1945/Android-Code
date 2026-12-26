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
                    || it.name.endsWith(".hh") || it.name.endsWith(".hxx")
                    || it.name.endsWith(".inl") || it.name.endsWith(".tpp")) }
            .sortedBy { it.absolutePath }.toList()
    }

    private fun hashOf(files: List<File>): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        for (f in files) { md.update(f.path.toByteArray()); md.update(f.readBytes()) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun installed(filesDir: File): Boolean {
        val d = toolchainDir(filesDir)
        return File(d, "bin/clang-21").exists() && File(d, "bin/lld").exists()
    }

    /** Bagian fingerprint di luar sumber/header: library cpp/lib, nama
     *  nativeLib, dan penanda toolchain (ukuran+mtime clang). Mengganti
     *  libfoo.a / nativeLib / toolchain harus memicu compileNative ulang. */
    fun fingerprintExtra(filesDir: File, projectRoot: File): String {
        val libDir = File(cppDir(projectRoot), "lib")
        val libs = if (libDir.isDirectory)
            libDir.walkTopDown().filter { it.isFile }
                .sortedBy { it.absolutePath }.toList() else emptyList()
        val clang = File(toolchainDir(filesDir), "bin/clang-21")
        return hashOf(libs) + "|" + libName(projectRoot) + "|O" + optLevel(projectRoot) + "|tc" +
                clang.length() + ":" + clang.lastModified()
    }

    /** Level optimasi native: kunci nativeOpt di module.toml (0/1/2/s),
     *  default 2. O0/O1 jauh lebih cepat compile untuk build harian. */
    private fun optLevel(projectRoot: File): String {
        val toml = File(projectRoot, "app/module.toml")
        if (toml.isFile) {
            val m = Regex("nativeOpt\\s*=\\s*\"(0|1|2|s)\"").find(toml.readText())
            if (m != null) return m.groupValues[1]
        }
        return "2"
    }

    private fun libName(projectRoot: File): String {
        val toml = File(projectRoot, "app/module.toml")
        if (toml.isFile) {
            val m = Regex("""nativeLib\s*=\s*"([^"]+)"""").find(toml.readText())
            if (m != null) return m.groupValues[1]
        }
        return "native-lib"
    }

    /**
     * Pemeriksaan JNI ala plugin CodeAssist: method native di Java/Kotlin
     * harus punya fungsi JNIEXPORT pasangannya di C/C++. Nama simbol JNI
     * mengikuti package+class+method, salah satu huruf saja crash saat
     * runtime, jadi dicek sebelum compile dan dilaporkan sebagai problem.
     * Mengembalikan daftar simbol yang hilang.
     */
    /** Mangling nama JNI sesuai spesifikasi: _ -> _1, ; -> _2, [ -> _3,
     *  $ (class bersarang) -> _00024, non-ASCII -> _0xxxx. */
    private fun jniMangle(s: String): String {
        val sb = StringBuilder()
        for (c in s) when {
            c == '_' -> sb.append("_1")
            c == ';' -> sb.append("_2")
            c == '[' -> sb.append("_3")
            c == '$' -> sb.append("_00024")
            c.code in 0x20..0x7e -> sb.append(c)
            else -> sb.append("_0%04x".format(c.code))
        }
        return sb.toString()
    }

    fun missingJni(projectRoot: File): List<String> {
        val cppText = (sources(projectRoot) + headers(projectRoot))
            .joinToString("\n") { it.readText() }
        // RegisterNatives: fungsi didaftarkan manual, namanya bebas.
        // Method yang namanya muncul sebagai string di C++ dianggap terdaftar.
        val registered = cppText.contains("RegisterNatives")
        val missing = ArrayList<String>()
        val javaDir = File(projectRoot, "app/src/main/java")
        if (!javaDir.isDirectory) return missing
        val nativeRe = Regex("""native\s+(?:[\w<>\[\].]+\s+)+(\w+)\s*\(""")
        val externalRe = Regex("""external\s+fun\s+(\w+)\s*\(""")
        val classRe = Regex("""(?:class|object)\s+(\w+)""")
        javaDir.walkTopDown().filter {
            it.isFile && (it.name.endsWith(".java") || it.name.endsWith(".kt"))
        }.forEach { f ->
            val text = f.readText()
            val pkg = Regex("""package\s+([\w.]+)""").find(text)?.groupValues?.get(1) ?: ""
            // Class terluar = deklarasi class pertama; class bersarang yang
            // memuat method native dikenali dari class terakhir sebelum method.
            val classes = classRe.findAll(text).map { it.range.first to it.groupValues[1] }.toList()
            val outer = classes.firstOrNull()?.second ?: f.nameWithoutExtension
            val methods = (nativeRe.findAll(text) + externalRe.findAll(text))
            for (hit in methods) {
                val m = hit.groupValues[1]
                val inner = classes.lastOrNull { it.first < hit.range.first }?.second
                val cls = if (inner == null || inner == outer) outer else "$outer\$$inner"
                val sym = "Java_" + jniMangle(pkg.replace('.', '/') + "/" + cls + "/" + m)
                        .replace('/', '_')
                val found = cppText.contains(sym) ||
                        // Overload: simbol berakhiran __<tanda tangan>
                        cppText.contains(sym + "__") ||
                        (registered && cppText.contains("\"$m\""))
                if (!found) missing.add("$sym (${cls.replace('$', '.')}.$m)")
            }
        }
        return missing
    }

    private fun baseCmd(tc: File, clang: String, projectRoot: File, minApi: Int) =
        arrayListOf(clang,
            "--target=aarch64-linux-android$minApi",
            "--sysroot=${File(tc, "sysroot").absolutePath}",
            "-I${File(tc, "include/c++/v1").absolutePath}",
            "-I${File(tc, "include").absolutePath}",
            "-I${File(tc, "include/aarch64-linux-android").absolutePath}",
            "-I${cppDir(projectRoot).absolutePath}",
            "-I${File(cppDir(projectRoot), "include").absolutePath}",
            "-fPIC", "-O${optLevel(projectRoot)}", "-std=c++17", "-Wno-nullability-completeness",
            "-resource-dir=${File(tc, "lib/clang/21").absolutePath}",
            "-fintegrated-cc1")

    /** Prakompilasi header bersama; null kalau tak ada include / gagal (fallback biasa). */
    private fun preparePch(tc: File, clang: String, projectRoot: File, tcMarker: String,
                           headerHash: String,
                           srcs: List<File>, objDir: File, minApi: Int,
                           log: Util.Log): File? {
        val includes = LinkedHashSet<String>()
        val macroIncludes = HashSet<String>()
        val re = Regex("""^\s*#\s*include\s*[<"][^>"]+[>"]""", RegexOption.MULTILINE)
        for (src in srcs) if (!src.name.endsWith(".c")) {
            // Hanya include sebelum #define/#ifdef pertama: header pola
            // implementation-macro (stb_image, fmt header-only) harus
            // ter-include bersama macro-nya, bukan dipaksa lewat PCH.
            var afterDefine = false
            var braceDepth = 0
            var inExternOrNs = false
            for (line in src.readLines()) {
                val t = line.trim()
                // Include di dalam extern "C" { } / namespace { } tidak boleh
                // dipaksa lewat PCH: deklarasinya jadi mangled C++.
                if (t.startsWith("extern") || t.startsWith("namespace"))
                    inExternOrNs = true
                if (inExternOrNs) {
                    braceDepth += t.count { it == '{' } - t.count { it == '}' }
                    if (braceDepth <= 0 && t.contains('}')) inExternOrNs = false
                }
                val directive = t.removePrefix("#").trimStart()
                if (directive.startsWith("define") || directive.startsWith("ifdef")
                        || directive.startsWith("ifndef") || directive.startsWith("if "))
                    afterDefine = true
                re.find(line)?.let {
                    // Kunci dinormalisasi jadi nama header saja:
                    // <stb_image.h> dan "stb_image.h" dianggap sama.
                    val key = it.value.substringAfter('<').substringAfter('"')
                        .substringBefore('>').substringBefore('"').trim()
                        .substringAfterLast('/')
                    if (afterDefine || inExternOrNs) macroIncludes.add(key)
                    else includes.add(it.value.trim())
                }
            }
        }
        // Include yang di file mana pun bergantung macro dikeluarkan dari
        // PCH untuk semua file (pola stb dua file).
        includes.removeAll { inc ->
            inc.substringAfter('<').substringAfter('"')
                .substringBefore('>').substringBefore('"').trim()
                .substringAfterLast('/') in macroIncludes
        }
        if (includes.isEmpty()) return null
        val pchFile = File(objDir, "pch.pch")
        val stamp = File(objDir, "pch.hash")
        val fp = headerHash + includes.joinToString() + "|api$minApi" + tcMarker
        if (pchFile.isFile && stamp.isFile && stamp.readText() == fp) return pchFile
        val header = File(objDir, "pch.h")
        header.writeText(includes.joinToString("\n") + "\n")
        val cmd = baseCmd(tc, clang, projectRoot, minApi)
        cmd.addAll(listOf("-x", "c++-header", header.absolutePath,
                "-o", pchFile.absolutePath))
        log.log("[native] prakompilasi header (PCH, ${includes.size} include)")
        if (!run(cmd, tc, log, quiet = true)) { pchFile.delete(); return null }
        stamp.writeText(fp)
        return pchFile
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
        val missing = missingJni(projectRoot)
        if (missing.isNotEmpty()) {
            for (m in missing) log.problem("[jni] fungsi JNI hilang: $m")
            log.problem("[jni] tambahkan fungsi JNIEXPORT itu di app/src/main/cpp, "
                    + "atau hapus deklarasi native-nya")
            return false
        }
        val objDir = File(work, "native/obj").apply { mkdirs() }
        val outDir = File(work, "native/jniLibs/arm64-v8a").apply { mkdirs() }
        val clang = File(tc, "bin/clang-21").absolutePath
        // PCH otomatis: semua #include dari sumber C++ dikumpulkan dan
        // diprakompilasi sekali (cache by hash). Header berat seperti Boost
        // tidak di-parse ulang di tiap file/build.
        val extra = fingerprintExtra(filesDir, projectRoot)
        val headerHash = hashOf(headers(projectRoot))
        val pch = preparePch(tc, clang, projectRoot, extra, headerHash, srcs, objDir, minApi, log)
        val objs = ArrayList<File>()
        for (src in srcs) {
            // Nama .o dari path relatif: a/util.cpp dan b/util.cpp tidak
            // saling menimpa, foo.c dan foo.cpp juga terpisah.
            val relPath = src.relativeTo(cppDir(projectRoot)).path
            val relName = relPath.replace('/', '_').replace('\\', '_') + "-" +
                    hashOf(listOf(File(relPath))).substring(0, 8)
            val obj = File(objDir, "$relName.o")
            objs.add(obj)
            // Cache ala graf tugas CodeAssist: fingerprint hash isi sumber +
            // semua header proyek, dicatat di samping .o. Cocok = lewati,
            // bukan sekadar membandingkan waktu file.
            val stamp = File(objDir, "$relName.hash")
            val fp = hashOf(listOf(src)) + headerHash + "|api$minApi" + extra
            if (obj.isFile && stamp.isFile && stamp.readText() == fp) continue
            val cmd = arrayListOf(clang,
                    "--target=aarch64-linux-android$minApi",
                    "--sysroot=${File(tc, "sysroot").absolutePath}",
                    // Urutan penting: header C++ sebelum header C, lalu
                    // header khusus aarch64 (asm/types.h dsb).
                    "-I${File(tc, "include/c++/v1").absolutePath}",
                    "-I${File(tc, "include").absolutePath}",
                    "-I${File(tc, "include/aarch64-linux-android").absolutePath}",
                    "-I${cppDir(projectRoot).absolutePath}",
                    // header library pihak ketiga: taruh di cpp/include
                    "-I${File(cppDir(projectRoot), "include").absolutePath}",
                    "-fPIC", "-O${optLevel(projectRoot)}",
                    // Dijalankan via linker64: clang tak bisa menebak folder
                    // resource dari path exe, jadi sebutkan eksplisit.
                    "-resource-dir=${File(tc, "lib/clang/21").absolutePath}",
                    // Driver clang biasanya mengeksekusi dirinya lagi untuk cc1;
                    // lewat linker64 itu gagal diam-diam. Paksa cc1 in-process.
                    "-fintegrated-cc1")
            if (!src.name.endsWith(".c")) {
                cmd.add("-std=c++17")
                cmd.add("-Wno-nullability-completeness")
                // clang maunya dua argumen terpisah; bentuk -include-pch=<path>
                // dibaca sebagai -include file bernama -pch=<path>.
                if (pch != null) { cmd.add("-include-pch"); cmd.add(pch.absolutePath) }
            }
            val objTmp = File(objDir, "$relName.o.tmp")
            cmd.addAll(listOf("-c", src.absolutePath, "-o", objTmp.absolutePath))
            log.log("[native] clang ${src.name}")
            // Percobaan dengan PCH senyap: problem hanya dicatat kalau
            // hasil akhir gagal, error asli tidak tercetak dua kali.
            if (!run(cmd, tc, log, quiet = cmd.contains("-include-pch"))) {
                // PCH tidak boleh menggagalkan build: ulangi sekali tanpa PCH.
                val i = cmd.indexOf("-include-pch")
                if (i < 0) { objTmp.delete(); return false }
                log.log("[native] compile dengan PCH gagal, ulangi tanpa PCH")
                cmd.removeAt(i + 1); cmd.removeAt(i)
                if (!run(cmd, tc, log)) { objTmp.delete(); return false }
            }
            // Rename atomik: .o setengah jadi tak pernah dianggap cache sah.
            obj.delete(); objTmp.renameTo(obj)
            stamp.writeText(fp)
        }
        val so = File(outDir, "lib${libName(projectRoot)}.so")
        // Tautkan dengan lld langsung (dijalankan run() via linker64).
        // Lewat driver clang, clang mengeksekusi lld sendiri dan ditolak W^X.
        // Baris tautan meniru persis yang driver clang NDK hasilkan
        // (diperiksa dengan clang++ -###): crtbegin/crtend, libc++,
        // compiler-rt builtins, libunwind.
        val sysLib = File(tc, "sysroot/usr/lib/aarch64-linux-android/$minApi")
        val builtins = File(tc,
            "lib/clang/21/lib/linux/libclang_rt.builtins-aarch64-android.a").absolutePath
        val link = arrayListOf(File(tc, "bin/lld").absolutePath,
                "-flavor", "gnu", "-EL", "--fix-cortex-a53-843419",
                "-z", "now", "-z", "relro", "-z", "max-page-size=16384",
                "--hash-style=gnu", "--eh-frame-hdr", "-m", "aarch64linux",
                "--strip-all",
                "-shared", "-o", so.absolutePath,
                File(sysLib, "crtbegin_so.o").absolutePath,
                "-L${sysLib.absolutePath}",
                "-L${File(tc, "sysroot/usr/lib/aarch64-linux-android").absolutePath}",
                "-L${File(tc, "lib").absolutePath}")
        objs.forEach { link.add(it.absolutePath) }
        // Library pihak ketiga di cpp/lib: .a ditautkan statis,
        // .so ditautkan dan ikut dipaketkan ke APK.
        val libDir = File(cppDir(projectRoot), "lib")
        libDir.listFiles()?.sortedBy { it.name }?.forEach { f ->
            if (f.name.endsWith(".a") || f.name.endsWith(".so")) link.add(f.absolutePath)
        }
        link.addAll(listOf("-llog", "-landroid", "-lc++", "-lm",
                builtins, "-l:libunwind.a", "-ldl", "-lc",
                builtins, "-l:libunwind.a", "-ldl",
                File(sysLib, "crtend_so.o").absolutePath,
                "--no-undefined"))
        log.log("[native] lld -> lib/arm64-v8a/${so.name}")
        if (!run(link, tc, log)) return false
        // libnative-lib.so bergantung libc++_shared.so saat runtime:
        // salin ke jniLibs supaya ikut terpaket ke APK.
        val shared = File(tc, "sysroot/usr/lib/aarch64-linux-android/libc++_shared.so")
        if (shared.isFile) shared.copyTo(File(outDir, "libc++_shared.so"), overwrite = true)
        File(cppDir(projectRoot), "lib").listFiles()?.forEach { f ->
            if (f.name.endsWith(".so")) f.copyTo(File(outDir, f.name), overwrite = true)
        }
        // Buang .so basi (nativeLib diganti / library dihapus) supaya
        // tidak ikut terpaket ke APK.
        val expected = HashSet<String>()
        expected.add(so.name); expected.add("libc++_shared.so")
        File(cppDir(projectRoot), "lib").listFiles()?.forEach {
            if (it.name.endsWith(".so")) expected.add(it.name) }
        outDir.listFiles()?.forEach {
            if (it.name.endsWith(".so") && it.name !in expected) it.delete() }
        return true
    }

    private fun run(cmd: List<String>, tc: File, log: Util.Log,
                    quiet: Boolean = false): Boolean {
        return try {
            // Android menolak exec berkas di filesDir (W^X, error=13).
            // Jalankan lewat linker sistem: /system/bin/linker64 <clang> ...
            val full = if (cmd.first().startsWith("/system/")) cmd
                    else listOf("/system/bin/linker64") + cmd
            val pb = ProcessBuilder(full).redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = File(tc, "lib").absolutePath
            val p = pb.start()
            p.inputStream.bufferedReader().forEachLine {
                if (!quiet) log.log("[native] $it") }
            val code = p.waitFor()
            if (code != 0 && !quiet) log.problem("[native] gagal (exit=$code): "
                    + full.joinToString(" "))
            code == 0
        } catch (e: Exception) {
            if (!quiet) log.problem("[native] tidak bisa menjalankan clang: ${e.message}")
            false
        }
    }
}
