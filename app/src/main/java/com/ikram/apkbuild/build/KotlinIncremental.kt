package com.ikram.apkbuild.build

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.regex.Pattern

/**
 * KT-MIG-V1: terjemahan Kotlin dari KotlinIncremental.java (murni migrasi, perilaku identik).
 *
 * KT-DEP-V1: incremental Kotlin compile (ala CodeAssist IncrementalKotlinCompiler).
 *
 * State di sidecar text di samping output dir:
 *   ctx  konteks (classpath/jvmTarget/R.jar)
 *   s    hash konten tiap .kt
 *   a    ABI tiap output .class
 *   c    kelas yang dihasilkan tiap .kt (cm = peta lengkap)
 *   j    hash + nama internal tiap .java resolution-input (jm = tercatat)
 *   h    hash isi tiap output .class (hm = tercatat; deteksi output basi/diutak-atik)
 *
 * Build berikutnya:
 *   - tak ada .kt/.java berubah -> NOOP (skip K2 total, output tetap)
 *   - sebagian .kt berubah      -> compile subset dirty; ABI berubah memicu
 *                                  recompile dependent-saja beronde (KotlinDependents),
 *                                  bukan FULL.
 *   - .java berubah             -> dependent .kt-nya dicompile ulang beronde.
 *   - konteks berubah / source terhapus / format state lama / output tak cocok
 *     state                     -> FULL.
 *
 * ABI (KotlinAbi.snapshot) mengabaikan body method & anggota private, jadi mengedit body
 * tidak memaksa dependent ikut recompile. Batas inline: lihat KotlinAbi.
 */
class KotlinIncremental(outDir: File, private val context: String) {

    private val stateDirFile: File = File(outDir.parentFile, outDir.name + ".ic")
    /** Basis path relatif. Default parent output (work/); diganti lewat base(File). */
    private var baseDir: File? = stateDirFile.parentFile
    private var planReasonText = "state tak ada"

    fun stateDir(): File = stateDirFile

    /** Root proyek: kunci state = path RELATIF thd root, bukan path absolut. */
    fun base(root: File?): KotlinIncremental {
        if (root != null) baseDir = root
        return this
    }

    /** Alasan plan() terakhir mengembalikan null (utk log FULL). */
    fun planReason(): String = planReasonText

    /** Kunci stabil utk state. */
    fun keyOf(f: File): String {
        val b = baseDir!!.absolutePath.replace('\\', '/')
        val fp = f.absolutePath.replace('\\', '/')
        if (fp.startsWith(b)) {
            var rel = fp.substring(b.length)
            if (rel.startsWith("/")) rel = rel.substring(1)
            if (rel.isNotEmpty()) return rel
        }
        return f.absolutePath
    }

    private class State {
        var ctx: String? = null
        val srcHash: MutableMap<String, String> = LinkedHashMap()
        val abi: MutableMap<String, String> = LinkedHashMap()
        val srcClasses: MutableMap<String, MutableList<String>> = LinkedHashMap()
        val javaHash: MutableMap<String, String> = LinkedHashMap()
        val javaClasses: MutableMap<String, MutableList<String>> = LinkedHashMap()
        val classHash: MutableMap<String, String> = LinkedHashMap()
        var hasClassMap = false
        var hasJava = false
        var hasClassHash = false
    }

    /** Baca state lama; null = belum ada / korup. */
    private fun read(): State? {
        val f = File(stateDirFile, "manifest.txt")
        if (!f.isFile) return null
        try {
            val st = State()
            for (line in Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                // Pattern.split == String.split(regex, limit) di Java (semantik identik).
                val p = TAB.split(line, 4)
                if (p.size >= 3 && p[0] == "s") st.srcHash[p[1]] = p[2]
                else if (p.size >= 3 && p[0] == "a") st.abi[p[1]] = p[2]
                else if (p.size >= 3 && p[0] == "c")
                    st.srcClasses[p[1]] = splitCsv(p[2])
                else if (p.size >= 2 && p[0] == "cm") st.hasClassMap = "1" == p[1]
                else if (p.size >= 3 && p[0] == "j") {
                    st.javaHash[p[1]] = p[2]
                    st.javaClasses[p[1]] = if (p.size >= 4) splitCsv(p[3]) else ArrayList()
                } else if (p.size >= 2 && p[0] == "jm") st.hasJava = "1" == p[1]
                else if (p.size >= 3 && p[0] == "h") st.classHash[p[1]] = p[2]
                else if (p.size >= 2 && p[0] == "hm") st.hasClassHash = "1" == p[1]
                else if (p.size >= 2 && p[0] == "ctx") st.ctx = p[1]
            }
            return if (st.ctx == null) null else st
        } catch (e: Exception) {
            return null
        }
    }

    private fun write(st: State) {
        try {
            Files.createDirectories(stateDirFile.toPath())
            val sb = StringBuilder("ctx\t").append(st.ctx).append('\n')
            val keys = ArrayList(st.srcHash.keys)
            Collections.sort(keys)
            for (k in keys) sb.append("s\t").append(k).append('\t').append(st.srcHash[k]).append('\n')
            val akeys = ArrayList(st.abi.keys)
            Collections.sort(akeys)
            for (k in akeys) sb.append("a\t").append(k).append('\t').append(st.abi[k]).append('\n')
            if (st.hasClassMap) {
                sb.append("cm\t1\n")
                val ckeys = ArrayList(st.srcClasses.keys)
                Collections.sort(ckeys)
                for (k in ckeys)
                    sb.append("c\t").append(k).append('\t').append(joinCsv(st.srcClasses[k]!!)).append('\n')
            }
            if (st.hasJava) {
                sb.append("jm\t1\n")
                val jkeys = ArrayList(st.javaHash.keys)
                Collections.sort(jkeys)
                for (k in jkeys)
                    sb.append("j\t").append(k).append('\t').append(st.javaHash[k]).append('\t')
                            .append(joinCsv(st.javaClasses[k]!!)).append('\n')
            }
            if (st.hasClassHash) {
                sb.append("hm\t1\n")
                val hkeys = ArrayList(st.classHash.keys)
                Collections.sort(hkeys)
                for (k in hkeys) sb.append("h\t").append(k).append('\t').append(st.classHash[k]).append('\n')
            }
            Files.write(File(stateDirFile, "manifest.txt").toPath(),
                    sb.toString().toByteArray(StandardCharsets.UTF_8))
        } catch (ignored: Exception) { /* non-fatal: fallback full tiap build */ }
    }

    /**
     * Bandingkan ABI [fresh] terhadap state tersimpan.
     * @return true bila ADA kelas yang sudah dikenal berubah ABI,
     *         false bila semua kelas dikenal ABI-nya sama (commit aman).
     *         Kelas BARU (belum ada di state) tidak dianggap perubahan ABI.
     */
    fun abiChanged(fresh: Map<String, String>): Boolean {
        val prev = read()
        if (prev == null) {
            println("[kotlin][abi-diag] state kosong (prev=null) -> FULL")
            return true
        }
        var n = 0
        var changed = 0
        var unknown = 0
        val prevAbi = savedAbi()
        println("[kotlin][abi-diag] fresh=" + fresh.size + " prevAbi=" + prevAbi.size
                + " prevSrc=" + prev.srcHash.size)
        for (e in fresh.entries) {
            n++
            val before = prevAbi[e.key]
            if (before == null) {
                unknown++
                continue
            }
            if (before != e.value) {
                changed++
                if (changed <= 6) println("[kotlin][abi-diag] BEDA " + e.key
                        + " " + before + " -> " + e.value)
            }
        }
        println("[kotlin][abi-diag] total=" + n + " beda=" + changed + " tanpaPembanding=" + unknown)
        return changed > 0
    }

    /** ABI tersimpan (untuk commit parsial). */
    fun savedAbi(): MutableMap<String, String> {
        val prev = read()
        return if (prev == null) HashMap() else HashMap(prev.abi)
    }

    /** State punya peta kelas per-source lengkap? (subset aman jalan) */
    fun hasClassMap(): Boolean {
        val prev = read()
        return prev != null && prev.hasClassMap
    }

    /** Peta source -> kelas yang dihasilkan, dari state (kosong bila format lama). */
    fun savedSrcClasses(): MutableMap<String, MutableList<String>> {
        val prev = read()
        val out: MutableMap<String, MutableList<String>> = LinkedHashMap()
        if (prev != null)
            for (e in prev.srcClasses.entries)
                out[e.key] = ArrayList(e.value)
        return out
    }

    /**
     * Putuskan apa yang harus dikompilasi.
     * @return null = FULL (belum ada state / konteks berubah / source terhapus /
     *         format state lama); list kosong = tak ada .kt berubah; isi = file dirty.
     */
    fun plan(kt: List<File>): MutableList<File>? {
        val prev = read()
        if (prev == null) {
            planReasonText = "state tak ada"
            return null
        }
        if (prev.ctx != context) {
            planReasonText = "konteks berubah"
            return null
        }
        val nowKeys: MutableSet<String> = LinkedHashSet()
        val now: MutableMap<String, String> = HashMap()
        for (f in kt) {
            nowKeys.add(keyOf(f))
            now[keyOf(f)] = hash(f)
        }
        // Source terhapus/rename: .class-nya yatim di output -> FULL (output dibersihkan).
        for (oldKey in prev.srcHash.keys) {
            if (!nowKeys.contains(oldKey)) {
                planReasonText = "source terhapus/rename: " + oldKey
                return null
            }
        }
        val dirty = ArrayList<File>()
        for (f in kt) {
            val k = keyOf(f)
            val old = prev.srcHash[k]
            if (old == null || old != now[k]) dirty.add(f)
        }
        if (dirty.isNotEmpty() && !prev.hasClassMap) {
            planReasonText = "format state lama (peta kelas belum ada)"
            return null
        }
        planReasonText = ""
        return dirty
    }

    /**
     * Nama internal kelas .java yang berubah/bertambah/terhapus vs state.
     * null = FULL (state tak ada / konteks berubah / format lama / derivasi gagal).
     * List kosong = tak ada .java berubah.
     */
    fun javaChangedClasses(javaSources: List<File>): MutableSet<String>? {
        val prev = read()
        if (prev == null || prev.ctx != context || !prev.hasJava) return null
        val changed: MutableSet<String> = LinkedHashSet()
        val nowKeys: MutableSet<String> = LinkedHashSet()
        for (f in javaSources) {
            val k = keyOf(f)
            nowKeys.add(k)
            val old = prev.javaHash[k]
            if (old == null || old != hash(f)) {
                val names = KotlinDependents.javaInternalNames(f) ?: return null
                changed.addAll(names)
                val oldNames = prev.javaClasses[k]
                if (oldNames != null) changed.addAll(oldNames)
            }
        }
        for (e in prev.javaClasses.entries)
            if (!nowKeys.contains(e.key)) changed.addAll(e.value)
        return changed
    }

    /**
     * Output lama persis cocok dengan state? (set .class + hash isinya)
     * Menangkap commit parsial yang tak tercatat, edit yang dibatalkan, dan
     * output yang diutak-atik di luar build. false -> pemanggil FULL.
     */
    fun outputIntact(outDir: File): Boolean {
        val prev = read()
        if (prev == null || !prev.hasClassHash) return false
        val now: MutableMap<String, String> = HashMap()
        collectClassHashes(outDir, outDir, now)
        return now == prev.classHash
    }

    /**
     * Catat state baru setelah compile sukses (full maupun rounds).
     * @return true bila peta kelas per-source lengkap (subset boleh jalan build berikut);
     *         false bila atribusi tak lengkap (build berikut FULL sekali, NOOP tetap boleh).
     */
    fun record(kt: @JvmSuppressWildcards List<File>,
               javaSources: @JvmSuppressWildcards List<File>, outDir: File): Boolean {
        val st = State()
        st.ctx = context
        for (f in kt) st.srcHash[keyOf(f)] = hash(f)
        // .java resolution-input: hash + nama internal (utk seed dependent saat berubah).
        st.hasJava = true
        for (f in javaSources) {
            val names = KotlinDependents.javaInternalNames(f)
            if (names == null) {
                st.hasJava = false
                break
            }
            st.javaHash[keyOf(f)] = hash(f)
            st.javaClasses[keyOf(f)] = names
        }
        if (!st.hasJava) {
            st.javaHash.clear()
            st.javaClasses.clear()
        }
        st.abi.putAll(abiOf(outDir))
        collectClassHashes(outDir, outDir, st.classHash)
        st.hasClassHash = true
        // Peta kelas per-source via SourceFile; tak lengkap -> subset dimatikan
        // sampai FULL berikutnya berhasil mengatribusi (aman, bukan basi).
        val attribution = KotlinDependents.attributeAll(kt, outDir)
        if (attribution != null) {
            st.hasClassMap = true
            for (e in attribution.entries) {
                val rels = ArrayList(e.value)
                Collections.sort(rels)
                st.srcClasses[keyOf(e.key)] = rels
            }
        }
        write(st)
        return st.hasClassMap
    }

    /** Hapus sidecar (dipakai pemanggil saat output dihapus). */
    fun clear() {
        try {
            Files.deleteIfExists(File(stateDirFile, "manifest.txt").toPath())
        } catch (ignored: Exception) {
        }
    }

    companion object {
        const val DIAG = true   // diagnostik ABI: matikan (false) setelah akar masalah ketemu

        private val TAB: Pattern = Pattern.compile("\t")
        private val COMMA: Pattern = Pattern.compile(",")

        private fun splitCsv(s: String?): MutableList<String> {
            val out = ArrayList<String>()
            if (s == null || s.isEmpty()) return out
            for (part in COMMA.split(s)) if (part.isNotEmpty()) out.add(part)
            return out
        }

        private fun joinCsv(items: List<String>): String {
            val sb = StringBuilder()
            for (s in items) {
                if (sb.length > 0) sb.append(',')
                sb.append(s)
            }
            return sb.toString()
        }

        /** Hash isi file (md5) - utk sumber .kt TIDAK pakai memo mtime (bisa tak maju di FUSE/ART). */
        private fun hash(f: File): String {
            try {
                val b = Files.readAllBytes(f.toPath())
                try {
                    val md = MessageDigest.getInstance("MD5")
                    val d = md.digest(b)
                    val sb = StringBuilder(32)
                    for (x in d) sb.append(String.format("%02x", x.toInt() and 0xFF))
                    return sb.toString()
                } catch (e: Exception) {
                    return b.size.toString()
                }
            } catch (e: Exception) {
                return ""
            }
        }

        /** Snapshot ABI semua .class di bawah [dir], key = path relatif (pakai '/'). */
        @JvmStatic
        fun abiOf(dir: File): MutableMap<String, String> {
            val out: MutableMap<String, String> = HashMap()
            collectAbi(dir, dir, out)
            return out
        }

        private fun collectAbi(root: File, dir: File, out: MutableMap<String, String>) {
            val fs = dir.listFiles() ?: return
            for (f in fs) {
                if (f.isDirectory) {
                    collectAbi(root, f, out)
                    continue
                }
                if (!f.name.endsWith(".class")) continue
                try {
                    val rel = root.toURI().relativize(f.toURI()).path
                    out[rel] = KotlinAbi.snapshot(Files.readAllBytes(f.toPath()))
                    if (DIAG) {
                        val v = out[rel]
                        println("[kotlin][abi-diag] self " + rel + " " + v)
                    }
                } catch (ignored: Exception) {
                }
            }
        }

        private fun collectClassHashes(root: File, dir: File, out: MutableMap<String, String>) {
            val fs = dir.listFiles() ?: return
            for (f in fs) {
                if (f.isDirectory) {
                    collectClassHashes(root, f, out)
                    continue
                }
                if (!f.name.endsWith(".class")) continue
                val rel = root.toURI().relativize(f.toURI()).path
                out[rel] = hash(f)
            }
        }
    }
}
