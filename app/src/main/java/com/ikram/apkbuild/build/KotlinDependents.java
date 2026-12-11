package com.ikram.apkbuild.build;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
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
public final class KotlinDependents {
    private KotlinDependents() {}

    public interface SubsetCompiler {
        /** Compile [sources] ke [stagingDir]; binary classpath = output lama (diatur pemanggil). */
        boolean compile(List<File> sources, File stagingDir);
    }

    public interface Logger { void log(String s); }

    public enum Result { SUCCESS, NEED_FULL }

    private static final int MAX_ROUNDS = 8;

    /** Info satu .class: nama internal, supertype, SourceFile, referensi constant-pool. */
    static final class ClassInfo {
        String internalName;
        String superName;
        final List<String> interfaces = new ArrayList<String>();
        String sourceFile;
        final Set<String> references = new HashSet<String>();
    }

    // ------------------------------------------------------------------ engine

    public static Result run(KotlinIncremental kInc, List<File> ktSources, List<File> javaSources,
                             File ktOutDir, File stagingDir, SubsetCompiler compiler, Logger log) {
        try {
            return runInner(kInc, ktSources, javaSources, ktOutDir, stagingDir, compiler, log);
        } catch (Throwable t) {
            log.log("[kotlin] FULL: pengecualian rounds (" + t + ")");
            return Result.NEED_FULL;
        }
    }

    private static Result runInner(KotlinIncremental kInc, List<File> ktSources, List<File> javaSources,
                                   File ktOutDir, File stagingDir, SubsetCompiler compiler, Logger log) {
        List<File> plan = kInc.plan(ktSources);
        if (plan == null) {
            log.log("[kotlin] FULL: " + kInc.planReason());
            return Result.NEED_FULL;
        }
        Set<String> seedChanged = kInc.javaChangedClasses(javaSources);
        if (seedChanged == null) {
            log.log("[kotlin] FULL: state .java tak ada/format lama/derivasi gagal");
            return Result.NEED_FULL;
        }
        if (!kInc.outputIntact(ktOutDir)) {
            log.log("[kotlin] FULL: output lama tak cocok state (data basi/format lama)");
            return Result.NEED_FULL;
        }
        if ((!plan.isEmpty() || !seedChanged.isEmpty()) && !kInc.hasClassMap()) {
            log.log("[kotlin] FULL: peta kelas per-source belum ada (format lama/tak lengkap)");
            return Result.NEED_FULL;
        }
        if (plan.isEmpty() && seedChanged.isEmpty()) {
            log.log("[kotlin] tak ada .kt berubah (compile di-skip)");
            return Result.SUCCESS;
        }

        Map<String, String> knownAbi = new HashMap<String, String>(kInc.savedAbi());
        Set<String> knownInternal = new HashSet<String>();
        for (String rel : knownAbi.keySet()) knownInternal.add(internalOfRel(rel));
        Map<String, List<String>> produced = kInc.savedSrcClasses();
        Map<String, Integer> compiledRound = new HashMap<String, Integer>();
        Map<String, String> textCache = new HashMap<String, String>();
        Set<File> forced = new LinkedHashSet<File>();
        Set<String> seedTokens = new LinkedHashSet<String>();
        List<File> toCompile = plan;
        int round = 0;

        while (true) {
            if (toCompile.isEmpty()) {
                if (seedChanged.isEmpty() && forced.isEmpty()) break;
                List<File> deps = findDependents(seedChanged, seedTokens, forced, ktSources, ktOutDir,
                        compiledRound, round, textCache);
                if (deps == null) {
                    log.log("[kotlin] FULL: mapping dependent ambigu/gagal");
                    return Result.NEED_FULL;
                }
                int changedCount = seedChanged.size();
                seedChanged = new LinkedHashSet<String>();
                seedTokens = new LinkedHashSet<String>();
                forced = new LinkedHashSet<File>();
                if (deps.isEmpty()) break;
                if (deps.size() * 10 > ktSources.size() * 7) {
                    log.log("[kotlin] FULL: dependent " + deps.size() + " dari " + ktSources.size()
                            + " file (>70%)");
                    return Result.NEED_FULL;
                }
                log.log("[kotlin] ronde " + (round + 1) + ": ABI " + changedCount
                        + " kelas berubah -> compile " + deps.size() + " file dependent");
                toCompile = deps;
            }
            round++;
            if (round > MAX_ROUNDS) {
                log.log("[kotlin] FULL: ronde dependent melebihi " + MAX_ROUNDS);
                return Result.NEED_FULL;
            }
            if (round == 1 && !plan.isEmpty())
                log.log("[kotlin] compile " + toCompile.size() + " dari " + ktSources.size()
                        + " file berubah");
            deleteRecursive(stagingDir);
            stagingDir.mkdirs();
            if (!compiler.compile(toCompile, stagingDir)) {
                log.log("[kotlin] FULL: compile subset ronde " + round + " gagal");
                deleteRecursive(stagingDir);
                return Result.NEED_FULL;
            }
            Map<String, String> fresh = KotlinIncremental.abiOf(stagingDir);
            Map<String, ClassInfo> stagingInfos = scanClasses(stagingDir);
            if (stagingInfos == null) {
                log.log("[kotlin] FULL: scan staging gagal");
                deleteRecursive(stagingDir);
                return Result.NEED_FULL;
            }
            // Atribusi kelas staging ke source yang baru dicompile (utk deteksi kelas
            // terhapus & update peta produced). Gagal/ambigu -> FULL sebelum commit.
            Map<File, List<String>> attribution = attributeSubset(toCompile, stagingInfos, textCache);
            if (attribution == null) {
                log.log("[kotlin] FULL: atribusi kelas staging ambigu");
                deleteRecursive(stagingDir);
                return Result.NEED_FULL;
            }
            Set<String> changedInternal = new LinkedHashSet<String>();
            for (Map.Entry<String, String> e : fresh.entrySet()) {
                String before = knownAbi.get(e.getKey());
                if (before == null) {
                    // Kelas baru bisa membayangi resolusi nama di file lama -> seed dependent.
                    changedInternal.add(internalOfRel(e.getKey()));
                } else if (!before.equals(e.getValue())) {
                    changedInternal.add(internalOfRel(e.getKey()));
                    if (KotlinIncremental.DIAG)
                        System.out.println("[kotlin][abi-diag] BEDA " + e.getKey()
                                + " " + before + " -> " + e.getValue());
                }
            }
            // Guard kelas baru: subclass/implementor baru dari kelas proyek bisa mengubah
            // makna when-sealed & resolusi di dependent supertype-nya.
            for (Map.Entry<String, ClassInfo> e : stagingInfos.entrySet()) {
                if (knownAbi.containsKey(e.getKey())) continue;
                ClassInfo ci = e.getValue();
                List<String> supers = new ArrayList<String>();
                if (ci.superName != null) supers.add(ci.superName);
                supers.addAll(ci.interfaces);
                for (String sup : supers) {
                    if (!knownInternal.contains(sup)) continue;
                    changedInternal.add(sup);
                    File supSrc = sourceOfInternal(sup, ktSources, ktOutDir, textCache);
                    if (supSrc == null) {
                        log.log("[kotlin] FULL: source supertype " + sup + " tak terpetakan");
                        deleteRecursive(stagingDir);
                        return Result.NEED_FULL;
                    }
                    forced.add(supSrc);
                }
            }
            // Guard kelas terhapus dari file yang dicompile ulang: orphan .class dibuang,
            // dependent-nya wajib recompile (referensi ke kelas yang sudah tak ada).
            Set<String> removedRel = new LinkedHashSet<String>();
            for (File f : toCompile) {
                List<String> prev = produced.get(kInc.keyOf(f));
                if (prev == null) continue;
                for (String rel : prev) if (!fresh.containsKey(rel)) removedRel.add(rel);
            }
            for (String rel : removedRel) changedInternal.add(internalOfRel(rel));
            // Kelas facade (<File>Kt) tak pernah disebut namanya di source pemanggil:
            // yang ditulis nama deklarasi top-level-nya (inline fun/const/typealias
            // dibekukan ke pemanggil). Seed token tekstual dari deklarasi file sumbernya.
            Set<String> changedRel = new LinkedHashSet<String>(fresh.keySet());
            changedRel.addAll(removedRel);
            for (String rel : changedRel) {
                String internal = internalOfRel(rel);
                if (!changedInternal.contains(internal)) continue;
                String simple = simpleOuterName(internal);
                boolean facade = simple.endsWith("Kt") && simple.length() > 2;
                if (!facade) {
                    // @file:JvmName: facade tak berakhiran Kt; cek anotasi di source pemilik.
                    File owner0 = ownerOfRel(rel, produced, kInc, ktSources);
                    String text0 = owner0 == null ? null : readText(owner0, textCache);
                    Matcher jm = text0 == null ? null : JVM_NAME.matcher(text0);
                    facade = jm != null && jm.find() && jm.group(1).equals(simple);
                }
                if (!facade) continue;
                File owner = ownerOfRel(rel, produced, kInc, ktSources);
                if (owner == null) {
                    // Kelas facade baru: pemiliknya salah satu file ronde ini.
                    Map<File, List<String>> attr = attribution;
                    for (Map.Entry<File, List<String>> e : attr.entrySet())
                        if (e.getValue().contains(rel)) owner = e.getKey();
                }
                String text = owner == null ? null : readText(owner, textCache);
                if (text == null) {
                    log.log("[kotlin] FULL: source facade " + internal + " tak terpetakan");
                    deleteRecursive(stagingDir);
                    return Result.NEED_FULL;
                }
                seedTokens.addAll(topLevelDeclNames(text));
            }
            // Commit ronde ini sebelum mencari dependent: binary classpath ronde
            // berikutnya harus berisi kelas baru.
            copyTreeInto(stagingDir, ktOutDir);
            for (String rel : removedRel) {
                File orphan = new File(ktOutDir, rel);
                if (orphan.isFile() && !orphan.delete()) {
                    log.log("[kotlin] FULL: gagal hapus orphan " + rel);
                    deleteRecursive(stagingDir);
                    return Result.NEED_FULL;
                }
                knownAbi.remove(rel);
                knownInternal.remove(internalOfRel(rel));
            }
            knownAbi.putAll(fresh);
            for (String rel : fresh.keySet()) knownInternal.add(internalOfRel(rel));
            for (Map.Entry<File, List<String>> e : attribution.entrySet())
                produced.put(kInc.keyOf(e.getKey()), e.getValue());
            for (File f : toCompile) compiledRound.put(pathKey(f), round);
            seedChanged.addAll(changedInternal);
            toCompile = new ArrayList<File>();
            deleteRecursive(stagingDir);
        }
        boolean complete = kInc.record(ktSources, javaSources, ktOutDir);
        if (!complete)
            log.log("[kotlin] catatan: peta kelas per-source tak lengkap, build berikut FULL sekali");
        return Result.SUCCESS;
    }

    // ------------------------------------------------------------- dependents

    /**
     * File .kt yang bergantung pada kelas [changedInternal] (+ [forced]).
     * null = ambigu/gagal (pemanggil FULL). File yang dicompile pada ronde
     * [currentRound] dikecualikan: compile bersama melihat source terbaru.
     */
    static List<File> findDependents(Set<String> changedInternal, Set<String> extraTokens,
                                     Set<File> forced,
                                     List<File> ktSources, File ktOutDir,
                                     Map<String, Integer> compiledRound, int currentRound,
                                     Map<String, String> textCache) {
        Set<File> out = new LinkedHashSet<File>();
        for (File f : forced) if (!compiledThisRound(f, compiledRound, currentRound)) out.add(f);
        if (changedInternal.isEmpty()) return new ArrayList<File>(out);
        // Kanal A: referensi constant-pool .class lama.
        Map<String, ClassInfo> infos = scanClasses(ktOutDir);
        if (infos == null) return null;
        for (ClassInfo ci : infos.values()) {
            boolean hit = false;
            for (String ref : ci.references) {
                for (String ch : changedInternal) if (sameOuter(ref, ch)) { hit = true; break; }
                if (hit) break;
            }
            if (!hit) continue;
            File src = mapClassToSource(ci, ktSources, textCache);
            if (src == null) return null;
            if (!compiledThisRound(src, compiledRound, currentRound)) out.add(src);
        }
        // Kanal B: penyebutan tekstual nama sederhana (typealias/inferensi/dll).
        List<Pattern> namePatterns = new ArrayList<Pattern>();
        Set<String> simpleNames = new HashSet<String>();
        for (String ch : changedInternal) simpleNames.add(simpleOuterName(ch));
        simpleNames.addAll(extraTokens);
        for (String name : simpleNames)
            if (!name.isEmpty())
                namePatterns.add(Pattern.compile("\\b" + Pattern.quote(name) + "\\b"));
        for (File f : ktSources) {
            if (compiledThisRound(f, compiledRound, currentRound) || out.contains(f)) continue;
            String text = readText(f, textCache);
            if (text == null) return null;
            for (Pattern pat : namePatterns) {
                if (pat.matcher(text).find()) {
                    out.add(f);
                    break;
                }
            }
        }
        return new ArrayList<File>(out);
    }

    private static boolean compiledThisRound(File f, Map<String, Integer> compiledRound, int round) {
        Integer r = compiledRound.get(pathKey(f));
        return r != null && r.intValue() == round;
    }

    private static String pathKey(File f) {
        try { return f.getCanonicalPath(); } catch (Exception e) { return f.getAbsolutePath(); }
    }

    /** Referensi ke Outer$Inner dihitung mereferensi Outer, dan sebaliknya. */
    static boolean sameOuter(String a, String b) {
        return a.equals(b) || outerOf(a).equals(outerOf(b));
    }

    static String outerOf(String internal) {
        int slash = internal.lastIndexOf('/');
        int dollar = internal.indexOf('$', slash + 1);
        return dollar < 0 ? internal : internal.substring(0, dollar);
    }

    static String simpleOuterName(String internal) {
        String outer = outerOf(internal);
        int slash = outer.lastIndexOf('/');
        return slash < 0 ? outer : outer.substring(slash + 1);
    }

    static String internalOfRel(String relPath) {
        return relPath.endsWith(".class")
                ? relPath.substring(0, relPath.length() - ".class".length()) : relPath;
    }

    // ------------------------------------------------------------ class scan

    /** Scan semua .class di bawah [dir]; key = path relatif '/'. null bila ada yang gagal dibaca. */
    static Map<String, ClassInfo> scanClasses(File dir) {
        Map<String, ClassInfo> out = new HashMap<String, ClassInfo>();
        if (!dir.isDirectory()) return out;
        List<File> files = new ArrayList<File>();
        collectClassFiles(dir, files);
        for (File f : files) {
            try {
                byte[] bytes = Files.readAllBytes(f.toPath());
                ClassInfo ci = parseClass(bytes);
                if (ci == null || ci.internalName == null) return null;
                String rel = dir.toURI().relativize(f.toURI()).getPath();
                out.put(rel, ci);
            } catch (Exception e) {
                return null;
            }
        }
        return out;
    }

    private static void collectClassFiles(File dir, List<File> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) collectClassFiles(f, out);
            else if (f.getName().endsWith(".class")) out.add(f);
        }
    }

    /** Parse manual constant-pool: CONSTANT_Class + descriptor L...; di Utf8. */
    static ClassInfo parseClass(byte[] b) {
        try {
            Cursor c = new Cursor(b);
            if (c.u4() != 0xCAFEBABEL) return null;
            c.u2(); c.u2(); // minor, major
            int cpCount = c.u2();
            String[] utf8 = new String[cpCount];
            int[] classNameIdx = new int[cpCount];
            for (int i = 1; i < cpCount; i++) {
                int tag = c.u1();
                switch (tag) {
                    case 1: { // Utf8
                        int len = c.u2();
                        utf8[i] = new String(b, c.pos, len, StandardCharsets.UTF_8);
                        c.pos += len;
                        break;
                    }
                    case 7: classNameIdx[i] = c.u2(); break;          // Class
                    case 8: case 16: case 19: case 20: c.u2(); break; // String, MethodType, Module, Package
                    case 15: c.u1(); c.u2(); break;                   // MethodHandle
                    case 3: case 4: c.u4(); break;                    // Integer, Float
                    case 5: case 6: c.u4(); c.u4(); i++; break;       // Long, Double (2 slot)
                    case 9: case 10: case 11: case 12:
                    case 17: case 18: c.u2(); c.u2(); break;          // ref, NameAndType, Dynamic, InvokeDynamic
                    default: return null;
                }
            }
            ClassInfo ci = new ClassInfo();
            for (int i = 1; i < cpCount; i++) {
                if (classNameIdx[i] > 0 && classNameIdx[i] < cpCount && utf8[classNameIdx[i]] != null)
                    ci.references.add(utf8[classNameIdx[i]]);
                if (utf8[i] != null) collectDescriptorRefs(utf8[i], ci.references);
            }
            c.u2(); // access_flags
            ci.internalName = classNameAt(utf8, classNameIdx, c.u2());
            ci.superName = classNameAt(utf8, classNameIdx, c.u2());
            int ifCount = c.u2();
            for (int i = 0; i < ifCount; i++) {
                String itf = classNameAt(utf8, classNameIdx, c.u2());
                if (itf != null) ci.interfaces.add(itf);
            }
            skipMembers(c); // fields
            skipMembers(c); // methods
            int attrCount = c.u2();
            for (int i = 0; i < attrCount; i++) {
                int nameIdx = c.u2();
                long len = c.u4();
                String attr = nameIdx < cpCount ? utf8[nameIdx] : null;
                if ("SourceFile".equals(attr) && len == 2) {
                    int sfIdx = c.u2();
                    ci.sourceFile = sfIdx < cpCount ? utf8[sfIdx] : null;
                } else {
                    c.pos += (int) len; // len sudah dibaca; jangan gabung dgn u4() (pos lama)
                }
            }
            ci.references.remove(ci.internalName);
            return ci;
        } catch (Exception e) {
            return null;
        }
    }

    private static final Pattern DESCRIPTOR_REF = Pattern.compile("L([A-Za-z0-9_$/]+);");

    private static void collectDescriptorRefs(String utf8, Set<String> out) {
        if (utf8.indexOf('L') < 0 || utf8.indexOf(';') < 0) return;
        Matcher m = DESCRIPTOR_REF.matcher(utf8);
        while (m.find()) out.add(m.group(1));
    }

    private static String classNameAt(String[] utf8, int[] classNameIdx, int idx) {
        if (idx <= 0 || idx >= utf8.length) return null;
        int nameIdx = classNameIdx[idx];
        return nameIdx > 0 && nameIdx < utf8.length ? utf8[nameIdx] : null;
    }

    private static void skipMembers(Cursor c) {
        int count = c.u2();
        for (int i = 0; i < count; i++) {
            c.u2(); c.u2(); c.u2(); // access, name, descriptor
            int attrCount = c.u2();
            for (int a = 0; a < attrCount; a++) {
                c.u2();
                int len = (int) c.u4();
                c.pos += len;
            }
        }
    }

    private static final class Cursor {
        final byte[] b;
        int pos;
        Cursor(byte[] b) { this.b = b; }
        int u1() { return b[pos++] & 0xFF; }
        int u2() { int v = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF); pos += 2; return v; }
        long u4() {
            long v = ((long) (b[pos] & 0xFF) << 24) | ((b[pos + 1] & 0xFF) << 16)
                    | ((b[pos + 2] & 0xFF) << 8) | (b[pos + 3] & 0xFF);
            pos += 4;
            return v;
        }
    }

    /** File source pemilik kelas [rel] menurut peta produced state. */
    private static File ownerOfRel(String rel, Map<String, List<String>> produced,
                                   KotlinIncremental kInc, List<File> ktSources) {
        for (File f : ktSources) {
            List<String> rels = produced.get(kInc.keyOf(f));
            if (rels != null && rels.contains(rel)) return f;
        }
        return null;
    }

    private static final Pattern TOP_DECL = Pattern.compile(
            "(?m)^[ \t]*(?:(?:public|private|internal|protected|open|final|abstract|sealed|data|"
            + "enum|annotation|value|inner|lateinit|const|inline|noinline|crossinline|suspend|"
            + "operator|infix|tailrec|external|expect|actual|override)\\s+)*"
            + "(?:fun\\s+(?:<[^>]*>\\s*)?(?:[A-Za-z_][\\w<>?, ]*\\.)?([A-Za-z_]\\w*)\\s*\\("
            + "|(?:val|var)\\s+(?:<[^>]*>\\s*)?(?:[A-Za-z_][\\w<>?, ]*\\.)?([A-Za-z_]\\w*)"
            + "|typealias\\s+([A-Za-z_]\\w*)"
            + "|(?:class|object|interface)\\s+([A-Za-z_]\\w*))");

    /** Nama deklarasi top-level (perkiraan aman: deklarasi bersarang ikut tercatat). */
    static Set<String> topLevelDeclNames(String text) {
        Set<String> names = new LinkedHashSet<String>();
        Matcher m = TOP_DECL.matcher(text);
        while (m.find())
            for (int g = 1; g <= 4; g++)
                if (m.group(g) != null) names.add(m.group(g));
        return names;
    }

    // --------------------------------------------------------------- mapping

    /**
     * Petakan .class ke file .kt sumbernya. Kandidat digabung dari beberapa kanal:
     * nama SourceFile, deklarasi tipe di source, facade <File>Kt, @file:JvmName.
     * null bila tak ada kandidat / lebih dari satu (ambigu -> pemanggil FULL).
     */
    private static final Pattern TYPE_DECL = Pattern.compile(
            "(?m)^[ \t]*(?:(?:public|private|internal|protected|open|final|abstract|sealed|data|"
            + "enum|annotation|value|inner|lateinit|const|fun|expect|actual)\\s+)*"
            + "(?:class|object|interface)\\s+([A-Za-z_]\\w*)");
    private static final Pattern JVM_NAME =
            Pattern.compile("@file:JvmName\\(\\s*\"([^\"]+)\"\\s*\\)");

    static File mapClassToSource(ClassInfo ci, List<File> ktSources, Map<String, String> textCache) {
        String pkg = packageOf(ci.internalName);
        String simple = simpleOuterName(ci.internalName);
        Set<File> candidates = new LinkedHashSet<File>();
        for (File f : ktSources) {
            String text = readText(f, textCache);
            if (text == null) return null;
            if (!pkg.equals(declaredPackage(text))) continue;
            boolean hit = false;
            if (ci.sourceFile != null && f.getName().equals(ci.sourceFile)) hit = true;
            if (!hit) {
                Matcher m = TYPE_DECL.matcher(text);
                while (m.find()) if (m.group(1).equals(simple)) { hit = true; break; }
            }
            if (!hit && simple.endsWith("Kt") && simple.length() > 2
                    && f.getName().equals(simple.substring(0, simple.length() - 2) + ".kt")) hit = true;
            if (!hit) {
                Matcher m = JVM_NAME.matcher(text);
                if (m.find() && m.group(1).equals(simple)) hit = true;
            }
            if (hit) candidates.add(f);
        }
        return candidates.size() == 1 ? candidates.iterator().next() : null;
    }

    private static File sourceOfInternal(String internal, List<File> ktSources, File ktOutDir,
                                         Map<String, String> textCache) {
        Map<String, ClassInfo> infos = scanClasses(ktOutDir);
        if (infos == null) return null;
        for (ClassInfo ci : infos.values())
            if (internal.equals(ci.internalName)) return mapClassToSource(ci, ktSources, textCache);
        return null;
    }

    static String packageOf(String internal) {
        int slash = internal.lastIndexOf('/');
        return slash < 0 ? "" : internal.substring(0, slash).replace('/', '.');
    }

    private static final Pattern PACKAGE_DECL =
            Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_][\\w.]*)");

    static String declaredPackage(String text) {
        Matcher m = PACKAGE_DECL.matcher(text);
        return m.find() ? m.group(1) : "";
    }

    static String readText(File f, Map<String, String> cache) {
        String key = pathKey(f);
        String cached = cache.get(key);
        if (cached != null) return cached;
        try {
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            cache.put(key, text);
            return text;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Atribusi kelas hasil compile subset ke source-nya.
     * null bila ada kelas yang tak terpetakan ke salah satu [subset] (ambigu).
     * Subset 1 file: semua kelas staging milik file itu.
     */
    static Map<File, List<String>> attributeSubset(List<File> subset,
                                                   Map<String, ClassInfo> stagingInfos,
                                                   Map<String, String> textCache) {
        Map<File, List<String>> out = new HashMap<File, List<String>>();
        for (File f : subset) out.put(f, new ArrayList<String>());
        for (Map.Entry<String, ClassInfo> e : stagingInfos.entrySet()) {
            File owner;
            if (subset.size() == 1) {
                owner = subset.get(0);
            } else {
                owner = mapClassToSource(e.getValue(), subset, textCache);
                if (owner == null) return null;
            }
            out.get(owner).add(e.getKey());
        }
        return out;
    }

    /**
     * Atribusi SEMUA kelas di [outDir] ke ktSources (utk record()).
     * null bila ada kelas tak terpetakan/ambigu atau scan gagal.
     */
    static Map<File, List<String>> attributeAll(List<File> ktSources, File outDir) {
        Map<String, ClassInfo> infos = scanClasses(outDir);
        if (infos == null) return null;
        Map<String, String> textCache = new HashMap<String, String>();
        Map<File, List<String>> out = new HashMap<File, List<String>>();
        for (File f : ktSources) out.put(f, new ArrayList<String>());
        for (Map.Entry<String, ClassInfo> e : infos.entrySet()) {
            File owner = mapClassToSource(e.getValue(), ktSources, textCache);
            if (owner == null) return null;
            out.get(owner).add(e.getKey());
        }
        return out;
    }

    // ------------------------------------------------------------------ java

    private static final Pattern JAVA_TYPE_DECL =
            Pattern.compile("\\b(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)");

    /**
     * Nama internal semua tipe top-level yang dideklarasikan file .java
     * (perkiraan aman: tipe bersarang ikut tercatat sbg pkg/Nama).
     * null bila file tak terbaca.
     */
    static List<String> javaInternalNames(File javaFile) {
        String text;
        try {
            text = new String(Files.readAllBytes(javaFile.toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
        String pkg = declaredPackage(text);
        Set<String> names = new LinkedHashSet<String>();
        Matcher m = JAVA_TYPE_DECL.matcher(text);
        while (m.find()) names.add(pkg.isEmpty() ? m.group(1) : pkg.replace('.', '/') + "/" + m.group(1));
        return new ArrayList<String>(names);
    }

    // ------------------------------------------------------------------- fs

    /** Hapus semua .class di bawah [dir] (dir dipertahankan). Utk FULL compile. */
    public static boolean cleanClasses(File dir) {
        if (!dir.isDirectory()) return true;
        List<File> files = new ArrayList<File>();
        collectClassFiles(dir, files);
        boolean ok = true;
        for (File f : files) if (!f.delete()) ok = false;
        return ok;
    }

    static void copyTreeInto(File src, File dst) {
        File[] fs = src.listFiles();
        if (fs == null) return;
        dst.mkdirs();
        for (File f : fs) {
            File target = new File(dst, f.getName());
            if (f.isDirectory()) {
                copyTreeInto(f, target);
            } else {
                try {
                    Files.copy(f.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception e) {
                    throw new IllegalStateException("gagal commit " + f + " -> " + target, e);
                }
            }
        }
    }

    static void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) for (File child : fs) deleteRecursive(child);
        }
        f.delete();
    }
}
