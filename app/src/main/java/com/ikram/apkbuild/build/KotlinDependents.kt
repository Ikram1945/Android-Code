package com.ikram.apkbuild.build

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * KT-MIG-V1: terjemahan Kotlin dari KotlinDependents.java (murni migrasi, perilaku identik).
 *
 * KT-DEP-V1: recompile dependent-saja (rounds) menggantikan FULL saat ABI berubah.
 *
 * Alur: compile subset dirty ke staging -> commit -> kelas yang ABI-nya berubah
 * memicu compile ulang HANYA file .kt yang bergantung padanya (deteksi dua kanal:
 * referensi constant-pool .class lama + penyebutan tekstual nama kelas di source),
 * diulang sampai fixpoint. Keselamatan data basi di atas kecepatan: keraguan apa
 * pun (mapping ambigu, scan gagal, dependent >70%, ronde >8, compile gagal)
 * mengembalikan NEED_FULL dan pemanggil melakukan FULL seperti perilaku lama.
 *
 * State TIDAK dicatat di tengah rounds: record() hanya setelah semua ronde sukses.
 * Commit parsial lalu gagal/kill -> state lama tetap berlaku, build berikutnya
 * mendeteksi dirty yang sama dari hash source dan mengulang rounds; output yang
 * tak cocok dengan state (mis. edit dibatalkan setelah commit parsial) ditangkap
 * KotlinIncremental.outputIntact() -> FULL.
 */
object KotlinDependents {

    interface SubsetCompiler {
        /** Compile [sources] ke [stagingDir]; binary classpath = output lama (diatur pemanggil). */
        fun compile(sources: @JvmSuppressWildcards List<File>, stagingDir: File): Boolean
    }

    interface Logger {
        fun log(s: String)
    }

    enum class Result { SUCCESS, NEED_FULL }

    private const val MAX_ROUNDS = 8

    /** Info satu .class: nama internal, supertype, SourceFile, referensi constant-pool. */
    private class ClassInfo {
        var internalName: String? = null
        var superName: String? = null
        val interfaces: MutableList<String> = ArrayList()
        var sourceFile: String? = null
        val references: MutableSet<String> = HashSet()
    }

    // ------------------------------------------------------------------ engine

    @JvmStatic
    fun run(kInc: KotlinIncremental, ktSources: @JvmSuppressWildcards List<File>,
            javaSources: @JvmSuppressWildcards List<File>,
            ktOutDir: File, stagingDir: File, compiler: SubsetCompiler, log: Logger): Result {
        try {
            return runInner(kInc, ktSources, javaSources, ktOutDir, stagingDir, compiler, log)
        } catch (t: Throwable) {
            log.log("[kotlin] FULL: pengecualian rounds (" + t + ")")
            return Result.NEED_FULL
        }
    }

    private fun runInner(kInc: KotlinIncremental, ktSources: List<File>, javaSources: List<File>,
                         ktOutDir: File, stagingDir: File, compiler: SubsetCompiler, log: Logger): Result {
        val plan = kInc.plan(ktSources)
        if (plan == null) {
            log.log("[kotlin] FULL: " + kInc.planReason())
            return Result.NEED_FULL
        }
        var seedChanged: MutableSet<String> = kInc.javaChangedClasses(javaSources) ?: run {
            log.log("[kotlin] FULL: state .java tak ada/format lama/derivasi gagal")
            return Result.NEED_FULL
        }
        if (!kInc.outputIntact(ktOutDir)) {
            log.log("[kotlin] FULL: output lama tak cocok state (data basi/format lama)")
            return Result.NEED_FULL
        }
        if ((plan.isNotEmpty() || seedChanged.isNotEmpty()) && !kInc.hasClassMap()) {
            log.log("[kotlin] FULL: peta kelas per-source belum ada (format lama/tak lengkap)")
            return Result.NEED_FULL
        }
        if (plan.isEmpty() && seedChanged.isEmpty()) {
            log.log("[kotlin] tak ada .kt berubah (compile di-skip)")
            return Result.SUCCESS
        }

        val knownAbi: MutableMap<String, String> = HashMap(kInc.savedAbi())
        val knownInternal: MutableSet<String> = HashSet()
        for (rel in knownAbi.keys) knownInternal.add(internalOfRel(rel))
        val produced = kInc.savedSrcClasses()
        val compiledRound: MutableMap<String, Int> = HashMap()
        val textCache: MutableMap<String, String> = HashMap()
        var forced: MutableSet<File> = LinkedHashSet()
        var seedTokens: MutableSet<String> = LinkedHashSet()
        var toCompile: List<File> = plan
        var round = 0

        while (true) {
            if (toCompile.isEmpty()) {
                if (seedChanged.isEmpty() && forced.isEmpty()) break
                val deps = findDependents(seedChanged, seedTokens, forced, ktSources, ktOutDir,
                        compiledRound, round, textCache)
                if (deps == null) {
                    log.log("[kotlin] FULL: mapping dependent ambigu/gagal")
                    return Result.NEED_FULL
                }
                val changedCount = seedChanged.size
                seedChanged = LinkedHashSet()
                seedTokens = LinkedHashSet()
                forced = LinkedHashSet()
                if (deps.isEmpty()) break
                if (deps.size * 10 > ktSources.size * 7) {
                    log.log("[kotlin] FULL: dependent " + deps.size + " dari " + ktSources.size
                            + " file (>70%)")
                    return Result.NEED_FULL
                }
                log.log("[kotlin] ronde " + (round + 1) + ": ABI " + changedCount
                        + " kelas berubah -> compile " + deps.size + " file dependent")
                toCompile = deps
            }
            round++
            if (round > MAX_ROUNDS) {
                log.log("[kotlin] FULL: ronde dependent melebihi " + MAX_ROUNDS)
                return Result.NEED_FULL
            }
            if (round == 1 && plan.isNotEmpty())
                log.log("[kotlin] compile " + toCompile.size + " dari " + ktSources.size
                        + " file berubah")
            deleteRecursive(stagingDir)
            stagingDir.mkdirs()
            if (!compiler.compile(toCompile, stagingDir)) {
                log.log("[kotlin] FULL: compile subset ronde " + round + " gagal")
                deleteRecursive(stagingDir)
                return Result.NEED_FULL
            }
            val fresh = KotlinIncremental.abiOf(stagingDir)
            val stagingInfos = scanClasses(stagingDir)
            if (stagingInfos == null) {
                log.log("[kotlin] FULL: scan staging gagal")
                deleteRecursive(stagingDir)
                return Result.NEED_FULL
            }
            // Atribusi kelas staging ke source yang baru dicompile (utk deteksi kelas
            // terhapus & update peta produced). Gagal/ambigu -> FULL sebelum commit.
            val attribution = attributeSubset(toCompile, stagingInfos, textCache)
            if (attribution == null) {
                log.log("[kotlin] FULL: atribusi kelas staging ambigu")
                deleteRecursive(stagingDir)
                return Result.NEED_FULL
            }
            val changedInternal: MutableSet<String> = LinkedHashSet()
            for (e in fresh.entries) {
                val before = knownAbi[e.key]
                if (before == null) {
                    // Kelas baru bisa membayangi resolusi nama di file lama -> seed dependent.
                    changedInternal.add(internalOfRel(e.key))
                } else if (before != e.value) {
                    changedInternal.add(internalOfRel(e.key))
                    if (KotlinIncremental.DIAG)
                        println("[kotlin][abi-diag] BEDA " + e.key
                                + " " + before + " -> " + e.value)
                }
            }
            // Guard kelas baru: subclass/implementor baru dari kelas proyek bisa mengubah
            // makna when-sealed & resolusi di dependent supertype-nya.
            for (e in stagingInfos.entries) {
                if (knownAbi.containsKey(e.key)) continue
                val ci = e.value
                val supers = ArrayList<String>()
                if (ci.superName != null) supers.add(ci.superName!!)
                supers.addAll(ci.interfaces)
                for (sup in supers) {
                    if (!knownInternal.contains(sup)) continue
                    changedInternal.add(sup)
                    val supSrc = sourceOfInternal(sup, ktSources, ktOutDir, textCache)
                    if (supSrc == null) {
                        log.log("[kotlin] FULL: source supertype " + sup + " tak terpetakan")
                        deleteRecursive(stagingDir)
                        return Result.NEED_FULL
                    }
                    forced.add(supSrc)
                }
            }
            // Guard kelas terhapus dari file yang dicompile ulang: orphan .class dibuang,
            // dependent-nya wajib recompile (referensi ke kelas yang sudah tak ada).
            val removedRel: MutableSet<String> = LinkedHashSet()
            for (f in toCompile) {
                val prev = produced[kInc.keyOf(f)] ?: continue
                for (rel in prev) if (!fresh.containsKey(rel)) removedRel.add(rel)
            }
            for (rel in removedRel) changedInternal.add(internalOfRel(rel))
            // Kelas facade (<File>Kt) tak pernah disebut namanya di source pemanggil:
            // yang ditulis nama deklarasi top-level-nya (inline fun/const/typealias
            // dibekukan ke pemanggil). Seed token tekstual dari deklarasi file sumbernya.
            val changedRel: MutableSet<String> = LinkedHashSet(fresh.keys)
            changedRel.addAll(removedRel)
            for (rel in changedRel) {
                val internal = internalOfRel(rel)
                if (!changedInternal.contains(internal)) continue
                val simple = simpleOuterName(internal)
                var facade = simple.endsWith("Kt") && simple.length > 2
                if (!facade) {
                    // @file:JvmName: facade tak berakhiran Kt; cek anotasi di source pemilik.
                    val owner0 = ownerOfRel(rel, produced, kInc, ktSources)
                    val text0 = if (owner0 == null) null else readText(owner0, textCache)
                    val jm = if (text0 == null) null else JVM_NAME.matcher(text0)
                    facade = jm != null && jm.find() && jm.group(1) == simple
                }
                if (!facade) continue
                var owner = ownerOfRel(rel, produced, kInc, ktSources)
                if (owner == null) {
                    // Kelas facade baru: pemiliknya salah satu file ronde ini.
                    val attr = attribution
                    for (e in attr.entries)
                        if (e.value.contains(rel)) owner = e.key
                }
                val text = if (owner == null) null else readText(owner, textCache)
                if (text == null) {
                    log.log("[kotlin] FULL: source facade " + internal + " tak terpetakan")
                    deleteRecursive(stagingDir)
                    return Result.NEED_FULL
                }
                seedTokens.addAll(topLevelDeclNames(text))
            }
            // Commit ronde ini sebelum mencari dependent: binary classpath ronde
            // berikutnya harus berisi kelas baru.
            copyTreeInto(stagingDir, ktOutDir)
            for (rel in removedRel) {
                val orphan = File(ktOutDir, rel)
                if (orphan.isFile && !orphan.delete()) {
                    log.log("[kotlin] FULL: gagal hapus orphan " + rel)
                    deleteRecursive(stagingDir)
                    return Result.NEED_FULL
                }
                knownAbi.remove(rel)
                knownInternal.remove(internalOfRel(rel))
            }
            knownAbi.putAll(fresh)
            for (rel in fresh.keys) knownInternal.add(internalOfRel(rel))
            for (e in attribution.entries)
                produced[kInc.keyOf(e.key)] = e.value
            for (f in toCompile) compiledRound[pathKey(f)] = round
            seedChanged.addAll(changedInternal)
            toCompile = ArrayList()
            deleteRecursive(stagingDir)
        }
        val complete = kInc.record(ktSources, javaSources, ktOutDir)
        if (!complete)
            log.log("[kotlin] catatan: peta kelas per-source tak lengkap, build berikut FULL sekali")
        return Result.SUCCESS
    }

    // ------------------------------------------------------------- dependents

    /**
     * File .kt yang bergantung pada kelas [changedInternal] (+ [forced]).
     * null = ambigu/gagal (pemanggil FULL). File yang dicompile pada ronde
     * [currentRound] dikecualikan: compile bersama melihat source terbaru.
     */
    @JvmStatic
    fun findDependents(changedInternal: Set<String>, extraTokens: Set<String>,
                       forced: Set<File>,
                       ktSources: List<File>, ktOutDir: File,
                       compiledRound: Map<String, Int>, currentRound: Int,
                       textCache: MutableMap<String, String>): MutableList<File>? {
        val out: MutableSet<File> = LinkedHashSet()
        for (f in forced) if (!compiledThisRound(f, compiledRound, currentRound)) out.add(f)
        if (changedInternal.isEmpty()) return ArrayList(out)
        // Kanal A: referensi constant-pool .class lama.
        val infos = scanClasses(ktOutDir) ?: return null
        for (ci in infos.values) {
            var hit = false
            for (ref in ci.references) {
                for (ch in changedInternal) if (sameOuter(ref, ch)) {
                    hit = true
                    break
                }
                if (hit) break
            }
            if (!hit) continue
            val src = mapClassToSource(ci, ktSources, textCache) ?: return null
            if (!compiledThisRound(src, compiledRound, currentRound)) out.add(src)
        }
        // Kanal B: penyebutan tekstual nama sederhana (typealias/inferensi/dll).
        val namePatterns = ArrayList<Pattern>()
        val simpleNames: MutableSet<String> = HashSet()
        for (ch in changedInternal) simpleNames.add(simpleOuterName(ch))
        simpleNames.addAll(extraTokens)
        for (name in simpleNames)
            if (name.isNotEmpty())
                namePatterns.add(Pattern.compile("\\b" + Pattern.quote(name) + "\\b"))
        for (f in ktSources) {
            if (compiledThisRound(f, compiledRound, currentRound) || out.contains(f)) continue
            val text = readText(f, textCache) ?: return null
            for (pat in namePatterns) {
                if (pat.matcher(text).find()) {
                    out.add(f)
                    break
                }
            }
        }
        return ArrayList(out)
    }

    private fun compiledThisRound(f: File, compiledRound: Map<String, Int>, round: Int): Boolean {
        val r = compiledRound[pathKey(f)]
        return r != null && r == round
    }

    private fun pathKey(f: File): String {
        try {
            return f.canonicalPath
        } catch (e: Exception) {
            return f.absolutePath
        }
    }

    /** Referensi ke Outer$Inner dihitung mereferensi Outer, dan sebaliknya. */
    private fun sameOuter(a: String, b: String): Boolean {
        return a == b || outerOf(a) == outerOf(b)
    }

    private fun outerOf(internal: String): String {
        val slash = internal.lastIndexOf('/')
        val dollar = internal.indexOf('$', slash + 1)
        return if (dollar < 0) internal else internal.substring(0, dollar)
    }

    private fun simpleOuterName(internal: String): String {
        val outer = outerOf(internal)
        val slash = outer.lastIndexOf('/')
        return if (slash < 0) outer else outer.substring(slash + 1)
    }

    private fun internalOfRel(relPath: String): String {
        return if (relPath.endsWith(".class"))
            relPath.substring(0, relPath.length - ".class".length) else relPath
    }

    // ------------------------------------------------------------ class scan

    /** Scan semua .class di bawah [dir]; key = path relatif '/'. null bila ada yang gagal dibaca. */
    private fun scanClasses(dir: File): MutableMap<String, ClassInfo>? {
        val out: MutableMap<String, ClassInfo> = HashMap()
        if (!dir.isDirectory) return out
        val files = ArrayList<File>()
        collectClassFiles(dir, files)
        for (f in files) {
            try {
                val bytes = Files.readAllBytes(f.toPath())
                val ci = parseClass(bytes)
                if (ci == null || ci.internalName == null) return null
                val rel = dir.toURI().relativize(f.toURI()).path
                out[rel] = ci
            } catch (e: Exception) {
                return null
            }
        }
        return out
    }

    private fun collectClassFiles(dir: File, out: MutableList<File>) {
        val fs = dir.listFiles() ?: return
        for (f in fs) {
            if (f.isDirectory) collectClassFiles(f, out)
            else if (f.name.endsWith(".class")) out.add(f)
        }
    }

    /** Parse manual constant-pool: CONSTANT_Class + descriptor L...; di Utf8. */
    private fun parseClass(b: ByteArray): ClassInfo? {
        try {
            val c = Cursor(b)
            if (c.u4() != 0xCAFEBABEL) return null
            c.u2(); c.u2() // minor, major
            val cpCount = c.u2()
            val utf8 = arrayOfNulls<String>(cpCount)
            val classNameIdx = IntArray(cpCount)
            var i = 1
            while (i < cpCount) {
                val tag = c.u1()
                when (tag) {
                    1 -> { // Utf8
                        val len = c.u2()
                        utf8[i] = String(b, c.pos, len, StandardCharsets.UTF_8)
                        c.pos += len
                    }
                    7 -> classNameIdx[i] = c.u2()           // Class
                    8, 16, 19, 20 -> c.u2()                 // String, MethodType, Module, Package
                    15 -> { c.u1(); c.u2() }                // MethodHandle
                    3, 4 -> c.u4()                          // Integer, Float
                    5, 6 -> { c.u4(); c.u4(); i++ }         // Long, Double (2 slot)
                    9, 10, 11, 12, 17, 18 -> { c.u2(); c.u2() } // ref, NameAndType, Dynamic, InvokeDynamic
                    else -> return null
                }
                i++
            }
            val ci = ClassInfo()
            for (j in 1 until cpCount) {
                if (classNameIdx[j] > 0 && classNameIdx[j] < cpCount && utf8[classNameIdx[j]] != null)
                    ci.references.add(utf8[classNameIdx[j]]!!)
                if (utf8[j] != null) collectDescriptorRefs(utf8[j]!!, ci.references)
            }
            c.u2() // access_flags
            ci.internalName = classNameAt(utf8, classNameIdx, c.u2())
            ci.superName = classNameAt(utf8, classNameIdx, c.u2())
            val ifCount = c.u2()
            for (k in 0 until ifCount) {
                val itf = classNameAt(utf8, classNameIdx, c.u2())
                if (itf != null) ci.interfaces.add(itf)
            }
            skipMembers(c) // fields
            skipMembers(c) // methods
            val attrCount = c.u2()
            for (k in 0 until attrCount) {
                val nameIdx = c.u2()
                val len = c.u4()
                val attr = if (nameIdx < cpCount) utf8[nameIdx] else null
                if ("SourceFile" == attr && len == 2L) {
                    val sfIdx = c.u2()
                    ci.sourceFile = if (sfIdx < cpCount) utf8[sfIdx] else null
                } else {
                    c.pos += len.toInt() // len sudah dibaca; jangan gabung dgn u4() (pos lama)
                }
            }
            ci.references.remove(ci.internalName)
            return ci
        } catch (e: Exception) {
            return null
        }
    }

    private val DESCRIPTOR_REF: Pattern = Pattern.compile("L([A-Za-z0-9_$/]+);")

    private fun collectDescriptorRefs(utf8: String, out: MutableSet<String>) {
        if (utf8.indexOf('L') < 0 || utf8.indexOf(';') < 0) return
        val m = DESCRIPTOR_REF.matcher(utf8)
        while (m.find()) out.add(m.group(1)!!)
    }

    private fun classNameAt(utf8: Array<String?>, classNameIdx: IntArray, idx: Int): String? {
        if (idx <= 0 || idx >= utf8.size) return null
        val nameIdx = classNameIdx[idx]
        return if (nameIdx > 0 && nameIdx < utf8.size) utf8[nameIdx] else null
    }

    private fun skipMembers(c: Cursor) {
        val count = c.u2()
        for (i in 0 until count) {
            c.u2(); c.u2(); c.u2() // access, name, descriptor
            val attrCount = c.u2()
            for (a in 0 until attrCount) {
                c.u2()
                val len = c.u4().toInt()
                c.pos += len
            }
        }
    }

    private class Cursor(val b: ByteArray) {
        var pos = 0

        fun u1(): Int = b[pos++].toInt() and 0xFF

        fun u2(): Int {
            val v = ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)
            pos += 2
            return v
        }

        fun u4(): Long {
            val v = ((b[pos].toInt() and 0xFF).toLong() shl 24) or
                    ((b[pos + 1].toInt() and 0xFF).toLong() shl 16) or
                    ((b[pos + 2].toInt() and 0xFF).toLong() shl 8) or
                    (b[pos + 3].toInt() and 0xFF).toLong()
            pos += 4
            return v
        }
    }

    /** File source pemilik kelas [rel] menurut peta produced state. */
    private fun ownerOfRel(rel: String, produced: Map<String, List<String>>,
                           kInc: KotlinIncremental, ktSources: List<File>): File? {
        for (f in ktSources) {
            val rels = produced[kInc.keyOf(f)]
            if (rels != null && rels.contains(rel)) return f
        }
        return null
    }

    private val TOP_DECL: Pattern = Pattern.compile(
            "(?m)^[ \t]*(?:(?:public|private|internal|protected|open|final|abstract|sealed|data|"
                    + "enum|annotation|value|inner|lateinit|const|inline|noinline|crossinline|suspend|"
                    + "operator|infix|tailrec|external|expect|actual|override)\\s+)*"
                    + "(?:fun\\s+(?:<[^>]*>\\s*)?(?:[A-Za-z_][\\w<>?, ]*\\.)?([A-Za-z_]\\w*)\\s*\\("
                    + "|(?:val|var)\\s+(?:<[^>]*>\\s*)?(?:[A-Za-z_][\\w<>?, ]*\\.)?([A-Za-z_]\\w*)"
                    + "|typealias\\s+([A-Za-z_]\\w*)"
                    + "|(?:class|object|interface)\\s+([A-Za-z_]\\w*))")

    /** Nama deklarasi top-level (perkiraan aman: deklarasi bersarang ikut tercatat). */
    private fun topLevelDeclNames(text: String): MutableSet<String> {
        val names: MutableSet<String> = LinkedHashSet()
        val m = TOP_DECL.matcher(text)
        while (m.find())
            for (g in 1..4) {
                val grp = m.group(g)
                if (grp != null) names.add(grp)
            }
        return names
    }

    // --------------------------------------------------------------- mapping

    /**
     * Petakan .class ke file .kt sumbernya. Kandidat digabung dari beberapa kanal:
     * nama SourceFile, deklarasi tipe di source, facade <File>Kt, @file:JvmName.
     * null bila tak ada kandidat / lebih dari satu (ambigu -> pemanggil FULL).
     */
    private val TYPE_DECL: Pattern = Pattern.compile(
            "(?m)^[ \t]*(?:(?:public|private|internal|protected|open|final|abstract|sealed|data|"
                    + "enum|annotation|value|inner|lateinit|const|fun|expect|actual)\\s+)*"
                    + "(?:class|object|interface)\\s+([A-Za-z_]\\w*)")
    private val JVM_NAME: Pattern =
            Pattern.compile("@file:JvmName\\(\\s*\"([^\"]+)\"\\s*\\)")

    private fun mapClassToSource(ci: ClassInfo, ktSources: List<File>,
                                 textCache: MutableMap<String, String>): File? {
        val pkg = packageOf(ci.internalName!!)
        val simple = simpleOuterName(ci.internalName!!)
        val candidates: MutableSet<File> = LinkedHashSet()
        for (f in ktSources) {
            val text = readText(f, textCache) ?: return null
            if (pkg != declaredPackage(text)) continue
            var hit = false
            if (ci.sourceFile != null && f.name == ci.sourceFile) hit = true
            if (!hit) {
                val m = TYPE_DECL.matcher(text)
                while (m.find()) if (m.group(1) == simple) {
                    hit = true
                    break
                }
            }
            if (!hit && simple.endsWith("Kt") && simple.length > 2
                    && f.name == simple.substring(0, simple.length - 2) + ".kt") hit = true
            if (!hit) {
                val m = JVM_NAME.matcher(text)
                if (m.find() && m.group(1) == simple) hit = true
            }
            if (hit) candidates.add(f)
        }
        return if (candidates.size == 1) candidates.iterator().next() else null
    }

    private fun sourceOfInternal(internal: String, ktSources: List<File>, ktOutDir: File,
                                 textCache: MutableMap<String, String>): File? {
        val infos = scanClasses(ktOutDir) ?: return null
        for (ci in infos.values)
            if (internal == ci.internalName) return mapClassToSource(ci, ktSources, textCache)
        return null
    }

    private fun packageOf(internal: String): String {
        val slash = internal.lastIndexOf('/')
        return if (slash < 0) "" else internal.substring(0, slash).replace('/', '.')
    }

    private val PACKAGE_DECL: Pattern =
            Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_][\\w.]*)")

    private fun declaredPackage(text: String): String {
        val m = PACKAGE_DECL.matcher(text)
        return if (m.find()) m.group(1)!! else ""
    }

    private fun readText(f: File, cache: MutableMap<String, String>): String? {
        val key = pathKey(f)
        val cached = cache[key]
        if (cached != null) return cached
        try {
            val text = String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)
            cache[key] = text
            return text
        } catch (e: Exception) {
            return null
        }
    }

    /**
     * Atribusi kelas hasil compile subset ke source-nya.
     * null bila ada kelas yang tak terpetakan ke salah satu [subset] (ambigu).
     * Subset 1 file: semua kelas staging milik file itu.
     */
    private fun attributeSubset(subset: List<File>,
                                stagingInfos: Map<String, ClassInfo>,
                                textCache: MutableMap<String, String>): MutableMap<File, MutableList<String>>? {
        val out: MutableMap<File, MutableList<String>> = HashMap()
        for (f in subset) out[f] = ArrayList()
        for (e in stagingInfos.entries) {
            val owner: File
            if (subset.size == 1) {
                owner = subset[0]
            } else {
                owner = mapClassToSource(e.value, subset, textCache) ?: return null
            }
            out[owner]!!.add(e.key)
        }
        return out
    }

    /**
     * Atribusi SEMUA kelas di [outDir] ke ktSources (utk record()).
     * null bila ada kelas tak terpetakan/ambigu atau scan gagal.
     */
    @JvmStatic
    fun attributeAll(ktSources: List<File>, outDir: File): MutableMap<File, MutableList<String>>? {
        val infos = scanClasses(outDir) ?: return null
        val textCache: MutableMap<String, String> = HashMap()
        val out: MutableMap<File, MutableList<String>> = HashMap()
        for (f in ktSources) out[f] = ArrayList()
        for (e in infos.entries) {
            val owner = mapClassToSource(e.value, ktSources, textCache) ?: return null
            out[owner]!!.add(e.key)
        }
        return out
    }

    // ------------------------------------------------------------------ java

    private val JAVA_TYPE_DECL: Pattern =
            Pattern.compile("\\b(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)")

    /**
     * Nama internal semua tipe top-level yang dideklarasikan file .java
     * (perkiraan aman: tipe bersarang ikut tercatat sbg pkg/Nama).
     * null bila file tak terbaca.
     */
    @JvmStatic
    fun javaInternalNames(javaFile: File): MutableList<String>? {
        val text: String
        try {
            text = String(Files.readAllBytes(javaFile.toPath()), StandardCharsets.UTF_8)
        } catch (e: Exception) {
            return null
        }
        val pkg = declaredPackage(text)
        val names: MutableSet<String> = LinkedHashSet()
        val m: Matcher = JAVA_TYPE_DECL.matcher(text)
        while (m.find()) names.add(if (pkg.isEmpty()) m.group(1)!! else pkg.replace('.', '/') + "/" + m.group(1))
        return ArrayList(names)
    }

    // ------------------------------------------------------------------- fs

    /** Hapus semua .class di bawah [dir] (dir dipertahankan). Utk FULL compile. */
    @JvmStatic
    fun cleanClasses(dir: File): Boolean {
        if (!dir.isDirectory) return true
        val files = ArrayList<File>()
        collectClassFiles(dir, files)
        var ok = true
        for (f in files) if (!f.delete()) ok = false
        return ok
    }

    private fun copyTreeInto(src: File, dst: File) {
        val fs = src.listFiles() ?: return
        dst.mkdirs()
        for (f in fs) {
            val target = File(dst, f.name)
            if (f.isDirectory) {
                copyTreeInto(f, target)
            } else {
                try {
                    Files.copy(f.toPath(), target.toPath(),
                            StandardCopyOption.REPLACE_EXISTING)
                } catch (e: Exception) {
                    throw IllegalStateException("gagal commit " + f + " -> " + target, e)
                }
            }
        }
    }

    @JvmStatic
    fun deleteRecursive(f: File) {
        if (f.isDirectory) {
            val fs = f.listFiles()
            if (fs != null) for (child in fs) deleteRecursive(child)
        }
        f.delete()
    }
}
