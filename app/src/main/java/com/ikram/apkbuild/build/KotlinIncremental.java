package com.ikram.apkbuild.build;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Incremental Kotlin compile (ala CodeAssist IncrementalKotlinCompiler).
 *
 * State di sidecar text di samping output dir: hash konten tiap .kt + konteks
 * (classpath/jvmTarget) + ABI tiap output .class.
 *
 * Build berikutnya:
 *   - tak ada .kt berubah  -> NOOP (skip K2 total, output tetap)
 *   - sebagian berubah     -> compile HANYA file dirty lawan kotlin-classes/ lama sbg BINARY
 *                             classpath (+ -Xfriend-paths), staging, cek ABI, commit.
 *                             ABI output berubah -> pemanggil WAJIB FULL (dependent bisa terpengaruh).
 *                             ABI sama           -> aman commit saja (dependent tak terpengaruh).
 *   - konteks berubah      -> FULL.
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

    public KotlinIncremental(File outDir, String context) {
        this.stateDir = new File(outDir.getParentFile(), outDir.getName() + ".ic");
        this.context = context;
        this.base = stateDir.getParentFile();
    }

    public File stateDir() { return stateDir; }

    /** Root proyek: kunci state = path RELATIF thd root, bukan path absolut. */
    public KotlinIncremental base(File root) { if (root != null) this.base = root; return this; }

    /** Kunci stabil utk state. */
    private String key(File f) {
        String b = base.getAbsolutePath().replace('\\', '/');
        String fp = f.getAbsolutePath().replace('\\', '/');
        if (fp.startsWith(b)) {
            String rel = fp.substring(b.length());
            if (rel.startsWith("/")) rel = rel.substring(1);
            if (!rel.isEmpty()) return rel;
        }
        return f.getAbsolutePath();
    }

    /** Sidecar: ctx\<context\>, s\<absPath\>\<hash\>, a\<relPath\>\<abi\>. */
    private static final class State {
        String ctx;
        final Map<String, String> srcHash = new LinkedHashMap<String, String>();
        final Map<String, String> abi = new LinkedHashMap<String, String>();
    }

    /** Baca state lama; null = belum ada / korup. */
    private State read() {
        File f = new File(stateDir, "manifest.txt");
        if (!f.isFile()) return null;
        try {
            State st = new State();
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String[] p = line.split("\t", 3);
                if (p.length >= 3 && p[0].equals("s")) st.srcHash.put(p[1], p[2]);
                else if (p.length >= 3 && p[0].equals("a")) st.abi.put(p[1], p[2]);
                else if (p.length >= 2 && p[0].equals("ctx")) st.ctx = p[1];
            }
            return st.ctx == null ? null : st;
        } catch (Exception e) { return null; }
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
            Files.write(new File(stateDir, "manifest.txt").toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { /* non-fatal: fallback full tiap build */ }
    }

    /** Hash isi file (md5) - utk sumber .kt TIDAK pakai memo mtime (bisa tak maju di FUSE/ART). */
    private static String hash(File f) {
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
     * @return true bila ADA kelas yang sudah dikenal berubah ABI (pemanggil harus FULL),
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

    /**
     * Putuskan apa yang harus dikompilasi.
     * @return null = FULL (belum ada state / konteks berubah); list kosong = NOOP (tak ada yg berubah);
     *         isi = file dirty.
     */
    public List<File> plan(List<File> kt) {
        State prev = read();
        if (prev == null) return null;
        if (!prev.ctx.equals(context)) return null;
        Map<String, String> now = new HashMap<String, String>();
        for (File f : kt) now.put(key(f), hash(f));
        List<File> dirty = new ArrayList<File>();
        for (File f : kt) {
            String k = key(f);
            String h = now.get(k);
            String old = prev.srcHash.get(k);
            if (old == null || !old.equals(h)) dirty.add(f);
        }
        return dirty;
    }

    /** Catat state baru setelah compile sukses (full maupun incremental), termasuk ABI output. */
    public void record(List<File> kt, File outDir) {
        State st = new State();
        st.ctx = context;
        for (File f : kt) st.srcHash.put(key(f), hash(f));
        // ABI hanya utk kelas yang memang berasal dari file di state ini. Kelas yatim (sisa build
        // lama / hasil subset incremental yang filenya tak tercatat) JANGAN masuk peta: ia membuat
        // abiChanged() positif palsu -> recompile SEMUA tiap build. Kelas yatim tetap dipertahankan
        // dari catatan lama supaya perbandingannya tak kehilangan pembanding.
        Map<String, String> fresh = abiOf(outDir);
        Map<String, String> keep = savedAbi();
        keep.putAll(fresh);
        st.abi.putAll(keep);
        write(st);
    }

    /** Catat state tanpa ABI (dipakai bila output tak tersedia / ABI tak bisa dibaca). */
    public void record(List<File> kt) {
        State st = new State();
        st.ctx = context;
        for (File f : kt) st.srcHash.put(key(f), hash(f));
        write(st);
    }

    /** Hapus sidecar (dipakai pemanggil saat output dihapus). */
    public void clear() {
        try { Files.deleteIfExists(new File(stateDir, "manifest.txt").toPath()); } catch (Exception ignored) {}
    }
}
