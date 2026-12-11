package com.ikram.apkbuild.build;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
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
public final class KotlinIncremental {
    static final boolean DIAG = true;   // diagnostik ABI: matikan (false) setelah akar masalah ketemu

    private final File stateDir;
    private final String context;
    /** Basis path relatif. Default parent output (work/); diganti lewat base(File). */
    private File base;
    private String planReason = "state tak ada";

    public KotlinIncremental(File outDir, String context) {
        this.stateDir = new File(outDir.getParentFile(), outDir.getName() + ".ic");
        this.context = context;
        this.base = stateDir.getParentFile();
    }

    public File stateDir() { return stateDir; }

    /** Root proyek: kunci state = path RELATIF thd root, bukan path absolut. */
    public KotlinIncremental base(File root) { if (root != null) this.base = root; return this; }

    /** Alasan plan() terakhir mengembalikan null (utk log FULL). */
    public String planReason() { return planReason; }

    /** Kunci stabil utk state. */
    public String keyOf(File f) {
        String b = base.getAbsolutePath().replace('\\', '/');
        String fp = f.getAbsolutePath().replace('\\', '/');
        if (fp.startsWith(b)) {
            String rel = fp.substring(b.length());
            if (rel.startsWith("/")) rel = rel.substring(1);
            if (!rel.isEmpty()) return rel;
        }
        return f.getAbsolutePath();
    }

    private static final class State {
        String ctx;
        final Map<String, String> srcHash = new LinkedHashMap<String, String>();
        final Map<String, String> abi = new LinkedHashMap<String, String>();
        final Map<String, List<String>> srcClasses = new LinkedHashMap<String, List<String>>();
        final Map<String, String> javaHash = new LinkedHashMap<String, String>();
        final Map<String, List<String>> javaClasses = new LinkedHashMap<String, List<String>>();
        final Map<String, String> classHash = new LinkedHashMap<String, String>();
        boolean hasClassMap;
        boolean hasJava;
        boolean hasClassHash;
    }

    /** Baca state lama; null = belum ada / korup. */
    private State read() {
        File f = new File(stateDir, "manifest.txt");
        if (!f.isFile()) return null;
        try {
            State st = new State();
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String[] p = line.split("\t", 4);
                if (p.length >= 3 && p[0].equals("s")) st.srcHash.put(p[1], p[2]);
                else if (p.length >= 3 && p[0].equals("a")) st.abi.put(p[1], p[2]);
                else if (p.length >= 3 && p[0].equals("c"))
                    st.srcClasses.put(p[1], splitCsv(p[2]));
                else if (p.length >= 2 && p[0].equals("cm")) st.hasClassMap = "1".equals(p[1]);
                else if (p.length >= 3 && p[0].equals("j")) {
                    st.javaHash.put(p[1], p[2]);
                    st.javaClasses.put(p[1], p.length >= 4 ? splitCsv(p[3]) : new ArrayList<String>());
                }
                else if (p.length >= 2 && p[0].equals("jm")) st.hasJava = "1".equals(p[1]);
                else if (p.length >= 3 && p[0].equals("h")) st.classHash.put(p[1], p[2]);
                else if (p.length >= 2 && p[0].equals("hm")) st.hasClassHash = "1".equals(p[1]);
                else if (p.length >= 2 && p[0].equals("ctx")) st.ctx = p[1];
            }
            return st.ctx == null ? null : st;
        } catch (Exception e) { return null; }
    }

    private static List<String> splitCsv(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null || s.isEmpty()) return out;
        for (String part : s.split(",")) if (!part.isEmpty()) out.add(part);
        return out;
    }

    private static String joinCsv(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        return sb.toString();
    }

    private void write(State st) {
        try {
            Files.createDirectories(stateDir.toPath());
            StringBuilder sb = new StringBuilder("ctx\t").append(st.ctx).append('\n');
            List<String> keys = new ArrayList<String>(st.srcHash.keySet());
            java.util.Collections.sort(keys);
            for (String k : keys) sb.append("s\t").append(k).append('\t').append(st.srcHash.get(k)).append('\n');
            List<String> akeys = new ArrayList<String>(st.abi.keySet());
            java.util.Collections.sort(akeys);
            for (String k : akeys) sb.append("a\t").append(k).append('\t').append(st.abi.get(k)).append('\n');
            if (st.hasClassMap) {
                sb.append("cm\t1\n");
                List<String> ckeys = new ArrayList<String>(st.srcClasses.keySet());
                java.util.Collections.sort(ckeys);
                for (String k : ckeys)
                    sb.append("c\t").append(k).append('\t').append(joinCsv(st.srcClasses.get(k))).append('\n');
            }
            if (st.hasJava) {
                sb.append("jm\t1\n");
                List<String> jkeys = new ArrayList<String>(st.javaHash.keySet());
                java.util.Collections.sort(jkeys);
                for (String k : jkeys)
                    sb.append("j\t").append(k).append('\t').append(st.javaHash.get(k)).append('\t')
                            .append(joinCsv(st.javaClasses.get(k))).append('\n');
            }
            if (st.hasClassHash) {
                sb.append("hm\t1\n");
                List<String> hkeys = new ArrayList<String>(st.classHash.keySet());
                java.util.Collections.sort(hkeys);
                for (String k : hkeys) sb.append("h\t").append(k).append('\t').append(st.classHash.get(k)).append('\n');
            }
            Files.write(new File(stateDir, "manifest.txt").toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { /* non-fatal: fallback full tiap build */ }
    }

    /** Hash isi file (md5) - utk sumber .kt TIDAK pakai memo mtime (bisa tak maju di FUSE/ART). */
    static String hash(File f) {
        try {
            byte[] b = Files.readAllBytes(f.toPath());
            try {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
                byte[] d = md.digest(b);
                StringBuilder sb = new StringBuilder(32);
                for (byte x : d) sb.append(String.format("%02x", x & 0xFF));
                return sb.toString();
            } catch (Exception e) { return String.valueOf(b.length); }
        } catch (Exception e) { return ""; }
    }

    /** Snapshot ABI semua .class di bawah [dir], key = path relatif (pakai '/'). */
    public static Map<String, String> abiOf(File dir) {
        Map<String, String> out = new HashMap<String, String>();
        collectAbi(dir, dir, out);
        return out;
    }

    private static void collectAbi(File root, File dir, Map<String, String> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) { collectAbi(root, f, out); continue; }
            if (!f.getName().endsWith(".class")) continue;
            try {
                String rel = root.toURI().relativize(f.toURI()).getPath();
                out.put(rel, KotlinAbi.snapshot(Files.readAllBytes(f.toPath())));
                if (DIAG) { String __v = out.get(rel); System.out.println("[kotlin][abi-diag] self " + rel + " " + __v); }
            } catch (Exception ignored) {}
        }
    }

    /**
     * Bandingkan ABI [fresh] terhadap state tersimpan.
     * @return true bila ADA kelas yang sudah dikenal berubah ABI,
     *         false bila semua kelas dikenal ABI-nya sama (commit aman).
     *         Kelas BARU (belum ada di state) tidak dianggap perubahan ABI.
     */
    public boolean abiChanged(Map<String, String> fresh) {
        State prev = read();
        if (prev == null) {
            System.out.println("[kotlin][abi-diag] state kosong (prev=null) -> FULL");
            return true;
        }
        int n = 0, changed = 0, unknown = 0;
        Map<String, String> prevAbi = savedAbi();
        System.out.println("[kotlin][abi-diag] fresh=" + fresh.size() + " prevAbi=" + prevAbi.size()
                + " prevSrc=" + prev.srcHash.size());
        for (Map.Entry<String, String> e : fresh.entrySet()) {
            n++;
            String before = prevAbi.get(e.getKey());
            if (before == null) { unknown++; continue; }
            if (!before.equals(e.getValue())) {
                changed++;
                if (changed <= 6) System.out.println("[kotlin][abi-diag] BEDA " + e.getKey()
                        + " " + before + " -> " + e.getValue());
            }
        }
        System.out.println("[kotlin][abi-diag] total=" + n + " beda=" + changed + " tanpaPembanding=" + unknown);
        return changed > 0;
    }

    /** ABI tersimpan (untuk commit parsial). */
    public Map<String, String> savedAbi() {
        State prev = read();
        return prev == null ? new HashMap<String, String>() : new HashMap<String, String>(prev.abi);
    }

    /** State punya peta kelas per-source lengkap? (subset aman jalan) */
    public boolean hasClassMap() {
        State prev = read();
        return prev != null && prev.hasClassMap;
    }

    /** Peta source -> kelas yang dihasilkan, dari state (kosong bila format lama). */
    public Map<String, List<String>> savedSrcClasses() {
        State prev = read();
        Map<String, List<String>> out = new LinkedHashMap<String, List<String>>();
        if (prev != null)
            for (Map.Entry<String, List<String>> e : prev.srcClasses.entrySet())
                out.put(e.getKey(), new ArrayList<String>(e.getValue()));
        return out;
    }

    /**
     * Putuskan apa yang harus dikompilasi.
     * @return null = FULL (belum ada state / konteks berubah / source terhapus /
     *         format state lama); list kosong = tak ada .kt berubah; isi = file dirty.
     */
    public List<File> plan(List<File> kt) {
        State prev = read();
        if (prev == null) { planReason = "state tak ada"; return null; }
        if (!prev.ctx.equals(context)) { planReason = "konteks berubah"; return null; }
        Set<String> nowKeys = new LinkedHashSet<String>();
        Map<String, String> now = new HashMap<String, String>();
        for (File f : kt) { nowKeys.add(keyOf(f)); now.put(keyOf(f), hash(f)); }
        // Source terhapus/rename: .class-nya yatim di output -> FULL (output dibersihkan).
        for (String oldKey : prev.srcHash.keySet()) {
            if (!nowKeys.contains(oldKey)) {
                planReason = "source terhapus/rename: " + oldKey;
                return null;
            }
        }
        List<File> dirty = new ArrayList<File>();
        for (File f : kt) {
            String k = keyOf(f);
            String old = prev.srcHash.get(k);
            if (old == null || !old.equals(now.get(k))) dirty.add(f);
        }
        if (!dirty.isEmpty() && !prev.hasClassMap) {
            planReason = "format state lama (peta kelas belum ada)";
            return null;
        }
        planReason = "";
        return dirty;
    }

    /**
     * Nama internal kelas .java yang berubah/bertambah/terhapus vs state.
     * null = FULL (state tak ada / konteks berubah / format lama / derivasi gagal).
     * List kosong = tak ada .java berubah.
     */
    public Set<String> javaChangedClasses(List<File> javaSources) {
        State prev = read();
        if (prev == null || !prev.ctx.equals(context) || !prev.hasJava) return null;
        Set<String> changed = new LinkedHashSet<String>();
        Set<String> nowKeys = new LinkedHashSet<String>();
        for (File f : javaSources) {
            String k = keyOf(f);
            nowKeys.add(k);
            String old = prev.javaHash.get(k);
            if (old == null || !old.equals(hash(f))) {
                List<String> names = KotlinDependents.javaInternalNames(f);
                if (names == null) return null;
                changed.addAll(names);
                List<String> oldNames = prev.javaClasses.get(k);
                if (oldNames != null) changed.addAll(oldNames);
            }
        }
        for (Map.Entry<String, List<String>> e : prev.javaClasses.entrySet())
            if (!nowKeys.contains(e.getKey())) changed.addAll(e.getValue());
        return changed;
    }

    /**
     * Output lama persis cocok dengan state? (set .class + hash isinya)
     * Menangkap commit parsial yang tak tercatat, edit yang dibatalkan, dan
     * output yang diutak-atik di luar build. false -> pemanggil FULL.
     */
    public boolean outputIntact(File outDir) {
        State prev = read();
        if (prev == null || !prev.hasClassHash) return false;
        Map<String, String> now = new HashMap<String, String>();
        collectClassHashes(outDir, outDir, now);
        return now.equals(prev.classHash);
    }

    private static void collectClassHashes(File root, File dir, Map<String, String> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) { collectClassHashes(root, f, out); continue; }
            if (!f.getName().endsWith(".class")) continue;
            String rel = root.toURI().relativize(f.toURI()).getPath();
            out.put(rel, hash(f));
        }
    }

    /**
     * Catat state baru setelah compile sukses (full maupun rounds).
     * @return true bila peta kelas per-source lengkap (subset boleh jalan build berikut);
     *         false bila atribusi tak lengkap (build berikut FULL sekali, NOOP tetap boleh).
     */
    public boolean record(List<File> kt, List<File> javaSources, File outDir) {
        State st = new State();
        st.ctx = context;
        for (File f : kt) st.srcHash.put(keyOf(f), hash(f));
        // .java resolution-input: hash + nama internal (utk seed dependent saat berubah).
        st.hasJava = true;
        for (File f : javaSources) {
            List<String> names = KotlinDependents.javaInternalNames(f);
            if (names == null) { st.hasJava = false; break; }
            st.javaHash.put(keyOf(f), hash(f));
            st.javaClasses.put(keyOf(f), names);
        }
        if (!st.hasJava) { st.javaHash.clear(); st.javaClasses.clear(); }
        st.abi.putAll(abiOf(outDir));
        collectClassHashes(outDir, outDir, st.classHash);
        st.hasClassHash = true;
        // Peta kelas per-source via SourceFile; tak lengkap -> subset dimatikan
        // sampai FULL berikutnya berhasil mengatribusi (aman, bukan basi).
        Map<File, List<String>> attribution = KotlinDependents.attributeAll(kt, outDir);
        if (attribution != null) {
            st.hasClassMap = true;
            for (Map.Entry<File, List<String>> e : attribution.entrySet()) {
                List<String> rels = new ArrayList<String>(e.getValue());
                java.util.Collections.sort(rels);
                st.srcClasses.put(keyOf(e.getKey()), rels);
            }
        }
        write(st);
        return st.hasClassMap;
    }

    /** Hapus sidecar (dipakai pemanggil saat output dihapus). */
    public void clear() {
        try { Files.deleteIfExists(new File(stateDir, "manifest.txt").toPath()); } catch (Exception ignored) {}
    }
}
