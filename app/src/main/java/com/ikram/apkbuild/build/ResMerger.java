package com.ikram.apkbuild.build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Merge res dari BANYAK sumber (proyek user + library AAR) jadi SATU direktori res,
 * ala CodeAssist/AGP resource merger. Kunci: folder <values*>/ digabung per-ENTRY
 * (bukan timpa file), supaya resource tiap library tak saling hilang. Non-values
 * (drawable/layout/mipmap/dll) di-copy per path, source belakangan = override.
 *
 * Dua library boleh punya file "values/styles.xml"; hasilnya digabung jadi SATU
 * file gabungan per qualifier berisi SEMUA <color>/<style>/<attr>/<declare-styleable>...
 * Bila dua entry punya tag+name sama, yang source paling belakang menang (override).
 *
 * PENTING (fix icon tertukar): `File.listFiles()` TIDAK menjamin urutan. Tanpa sort, hasil merge
 * bisa beda tiap run walau sumber sama -> cache fingerprint (hashString) & isi lib.zip tak pernah
 * cocok -> aapt2 compile lib diulang -> resource icon/launcher basi/tercampur. Kini daftar anak
 * selalu di-sort by name (sumber & output deterministik).
 */
public final class ResMerger {
    private ResMerger() {}
    // compile SEKALI (bukan per-panggilan) — regex recompile mahal saat banyak values/declare-styleable.
    private static final java.util.regex.Pattern RE_TAG = java.util.regex.Pattern.compile("<([\\w:]+)([^>]*?)/?>");
    private static final java.util.regex.Pattern RE_ATTR = java.util.regex.Pattern.compile("([\\w:.-]+)=(\"[^\"]*\"|'[^']*')");

    /** Gabung daftar source dir (urut: library pertama ... user terakhir) ke out. Return out. */
    public static File merge(List<File> sources, File out) {
        if (out.exists()) deleteRecursive(out);
        out.mkdirs();

        // 1) kumpulkan semua folder values* dari semua source -> per qualifier path gabungan
        //    key qualifier dir e.g. "values", "values-v21", "values-night"
        //    value = entry map (key tag|name -> xml entry). O(n) bukan O(n^2).
        Map<String, Map<String, String>> valuesMap = new LinkedHashMap<>();
        Map<String, List<String>> xmlns = new LinkedHashMap<>(); // qualifier -> attr resources
        // 2) non-values: copy, source belakangan menang
        for (File src : sources) {
            if (src == null || !src.isDirectory()) continue;
            File[] kids = src.listFiles();
            if (kids == null) continue;
            java.util.Arrays.sort(kids, java.util.Comparator.comparing(File::getName));
            for (File sub : kids) {
                String dirName = sub.getName();
                if (sub.isDirectory() && dirName.startsWith("values")) {
                    mergeValuesDir(sub, valuesMap, xmlns);
                } else {
                    // JANGAN delete folder dst di sini: sources diproses berurutan, folder "drawable"
                    // library ke-2 akan menghapus isi "drawable" library ke-1. Cukup timpa per-file
                    // (source belakangan menang). Folder out sudah dikosongkan sekali di awal merge().
                    copyRecursive(sub, new File(out, dirName));
                }
            }
        }
        // tulis hasil gabungan values per qualifier
        for (Map.Entry<String, Map<String, String>> e : valuesMap.entrySet()) {
            String q = e.getKey();
            File vdir = new File(out, q);
            vdir.mkdirs();
            StringBuilder sb = new StringBuilder();
            sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
            sb.append("<resources");
            List<String> ns = xmlns.get(q);
            if (ns != null) for (String a : ns) sb.append(' ').append(a);
            sb.append(">\n");
            for (String entry : e.getValue().values()) sb.append(entry).append('\n');
            sb.append("</resources>\n");
            write(new File(vdir, "merged_values.xml"), sb.toString());
        }
        return out;
    }

    /** Gabung isi SATU folder values* sumber ke map gabungan (per entry, override by last). O(n). */
    private static void mergeValuesDir(File vdir, Map<String, Map<String, String>> valuesMap, Map<String, List<String>> xmlns) {
        String q = vdir.getName();
        File[] files = vdir.listFiles();
        if (files == null) return;
        java.util.Arrays.sort(files, java.util.Comparator.comparing(File::getName));
        Map<String, String> acc = valuesMap.get(q);
        if (acc == null) { acc = new LinkedHashMap<>(); valuesMap.put(q, acc); }
        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".xml")) continue;
            String xml;
            try { xml = new String(com.ikram.apkbuild.Util.readBytes(f), "UTF-8"); } catch (Exception ex) { continue; }
            int rs = xml.indexOf("<resources");
            if (rs < 0) continue;
            int gt = xml.indexOf('>', rs);
            if (gt < 0) continue;
            String open = xml.substring(rs, gt + 1);
            List<String> ns = xmlns.get(q);
            if (ns == null) { ns = new ArrayList<>(); xmlns.put(q, ns); }
            collectXmlns(open, ns);
            int bodyStart = gt + 1;
            int bodyEnd = xml.indexOf("</resources>", bodyStart);
            if (bodyEnd < 0) bodyEnd = xml.length();
            String body = xml.substring(bodyStart, bodyEnd);
            // map.put -> override by last (source belakangan menang). Key null (teks/komentar) diabaikan.
            for (String entry : splitEntries(body)) {
                String key = entryKey(entry);
                if (key == null) continue;
                unionOrPut(acc, key, entry);
            }
        }
    }

    /** Masukkan entry ke map. Declare-styleable nama sama di-UNION (gabung child attrs, dedup by name)
     *  -> SearchView appcompat + material (isi komplementer) child-nya digabung jadi SATU definisi berisi
     *  semua attr, sehingga style tiap library resolve & tak "conflicting". Entry lain override by last. */
    private static void unionOrPut(Map<String, String> acc, String key, String entry) {
        String prev = acc.get(key);
        if (prev == null || !key.startsWith("declare-styleable|")) { acc.put(key, entry); return; }
        String merged = mergeStyleableBody(prev, entry);
        acc.put(key, merged);
    }

    /** Gabung isi dua <declare-styleable>: satukan semua child element, dedup by name (lebih kaya menang). */
    private static String mergeStyleableBody(String a, String b) {
        StringBuilder out = new StringBuilder();
        // ambil tag pembuka dari a
        int gtA = a.indexOf('>');
        if (gtA < 0) return b;
        out.append(a.substring(0, gtA + 1)).append('\n');
        Map<String, String> kids = new LinkedHashMap<>();
        // kumpulkan child a lalu b; utk nama sama pilih yg lebih kaya (format/enum), ala CodeAssist richness()
        addChildren(a, kids);
        addChildren(b, kids);
        for (String k : kids.values()) out.append("    ").append(k.trim()).append('\n');
        // tutup
        int closeA = a.lastIndexOf("</");
        if (closeA >= 0) out.append(a.substring(closeA)).append('\n');
        else out.append("</declare-styleable>\n");
        return out.toString();
    }

    /** Kumpulkan child element di dalam blok declare-styleable ke map by (tag|name). Utk nama sama,
     *  pertahankan yg LEBIH KAYA: <attr> yg punya `format` atau child enum/flag menang atas yg cuma
     *  referensi <attr name="x"/> — kalau tidak, deklarasi format bisa hilang -> aapt2 "attr not found". */
    private static void addChildren(String block, Map<String, String> kids) {
        int gt = block.indexOf('>');
        int close = block.lastIndexOf("</");
        if (gt < 0) return;
        String inner = (close > gt) ? block.substring(gt + 1, close) : "";
        for (String child : splitEntries(inner)) {
            String key = entryKey(child);
            if (key == null) { continue; }
            String prior = kids.get(key);
            if (prior == null || richness(child) > richness(prior)) kids.put(key, child);
        }
    }

    /** Skor "kekayaan" deklarasi attr: ada `format` +1, ada child enum/flag +1. Mirip CodeAssist richness(). */
    private static int richness(String attr) {
        int s = 0;
        if (attr.matches("(?s).*\\bformat\\s*=.*")) s++;
        if (attr.contains("<enum") || attr.contains("<flag")) s++;
        return s;
    }

    /** Kumpulkan atribut dari tag pembuka <resources ...> (xmlns & tools) utk dipakai di tag gabungan.
     *  Dedup by NAMA atribut; nilai terakhir menang. Hanya ambil yg prefiks xmlns: atau tools:. */
    private static void collectXmlns(String openTag, List<String> out) {
        // openTag contoh: '<resources xmlns:android="A" xmlns:tools="B" tools:locale="af">'
        int eq;
        java.util.regex.Matcher m = RE_ATTR.matcher(openTag);
        while (m.find()) {
            String name = m.group(1);
            if (!name.startsWith("xmlns") && !name.startsWith("tools:")) continue;
            String attr = name + "=" + m.group(2);
            // dedup by name: hapus yg sudah ada dgn nama sama, lalu tambah (nilai terakhir menang)
            for (int i = 0; i < out.size(); i++) {
                if (out.get(i).startsWith(name + "=")) { out.remove(i); i--; }
            }
            out.add(attr);
        }
    }
    private static boolean contains(List<String> l, String s) { for (String x : l) if (x.equals(s)) return true; return false; }

    /** Pecah isi <resources> jadi daftar elemen top-level (utuh). Handle self-closing & elemen berisi anak. */
    static List<String> splitEntries(String body) {
        List<String> out = new ArrayList<>();
        int i = 0, n = body.length();
        while (i < n) {
            while (i < n && Character.isWhitespace(body.charAt(i))) i++;
            if (i >= n) break;
            if (body.charAt(i) != '<') { i++; continue; }
            if (body.startsWith("<!--", i)) {
                int ce = body.indexOf("-->", i);
                if (ce < 0) break;
                i = ce + 3; continue;
            }
            int start = i;
            String tag = elementName(body, i);          // nama tag pembuka (tanpa '/')
            int openEnd = indexOfTagEnd(body, i);        // posisi '>' / '/>' pembuka
            if (openEnd < 0) break;
            boolean selfClose = body.charAt(openEnd - 1) == '/';
            if (selfClose) {
                out.add(body.substring(start, openEnd + 1));
                i = openEnd + 1;
                continue;
            }
            // elemen berisi: cari penutup </tag>
            int close = body.indexOf("</" + tag + ">", openEnd + 1);
            if (close < 0) break;
            out.add(body.substring(start, close + tag.length() + 3));
            i = close + tag.length() + 3;
        }
        return out;
    }

    /** Cari '>' penutup tag pembuka, hormati atribut berisi '>' di dalam tanda kutip. */
    private static int indexOfTagEnd(String s, int from) {
        int n = s.length(); boolean inQ = false; char qc = 0;
        for (int j = from; j < n; j++) {
            char c = s.charAt(j);
            if (inQ) { if (c == qc) inQ = false; }
            else if (c == '"' || c == '\'') { inQ = true; qc = c; }
            else if (c == '>') return j;
        }
        return -1;
    }

    private static String elementName(String body, int i) {
        int s = body.indexOf('<', i) + 1;
        if (s < body.length() && body.charAt(s) == '/') s++;
        StringBuilder nm = new StringBuilder();
        while (s < body.length()) { char c = body.charAt(s); if (!Character.isLetter(c) && c != '-' && c != '_' && c != ':') break; nm.append(c); s++; }
        return nm.toString();
    }

    /** Return null utk non-entry; else "tag name". Bila elemen memiliki anak (mis <declare-styleable>), 
     *  parse tetap ambil sbg satu blok utuh (key dr tag+name), utk nested attr jangan di-hitung. */
    private static String entryKey(String entry) {
        if (entry.startsWith("<")) {
            int sp = entry.indexOf(' ');
            int gt = entry.indexOf('>');
            int cut = (sp > 0 && sp < gt) ? sp : gt;
            if (cut < 0) return null;
            String tag = entry.substring(1, cut).trim();
            if (tag.isEmpty() || tag.startsWith("/") || tag.startsWith("?")) return null;
            int n = entry.indexOf("name=\"");
            if (n < 0) return null;
            n += 6;
            int ne = entry.indexOf('"', n);
            if (ne < 0) return null;
            String name = entry.substring(n, ne);
            if (name.isEmpty()) return null;
            return tag + "|" + name;
        }
        return null;
    }

    private static void copyRecursive(File src, File dst) {
        if (src.isDirectory()) {
            dst.mkdirs();
            File[] c = src.listFiles();
            if (c == null) return;
            for (File f : c) copyRecursive(f, new File(dst, f.getName()));
        } else {
            // skip bila dst sdh ada & identik (size+mtime) — hemat I/O saat merge ulang dgn banyak file tak berubah
            if (dst.exists() && dst.length() == src.length() && dst.lastModified() == src.lastModified()) return;
            try {
                dst.getParentFile().mkdirs();
                com.ikram.apkbuild.Util.copyFile(src, dst);
            } catch (Exception ignored) {}
        }
    }

    private static void deleteRecursive(File f) {
        if (f.isDirectory()) { File[] c = f.listFiles(); if (c != null) for (File x : c) deleteRecursive(x); }
        if (f.exists()) f.delete();
    }

    private static void write(File f, String s) {
        try { f.getParentFile().mkdirs(); com.ikram.apkbuild.Util.writeText(f, s); } catch (Exception ignored) {}
    }
}
