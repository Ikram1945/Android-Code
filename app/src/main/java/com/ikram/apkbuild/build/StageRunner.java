package com.ikram.apkbuild.build;

import com.ikram.apkbuild.Util;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Menjalankan daftar Stage berurutan dgn cache per-tahap (ala CodeAssist TaskExecutorImpl + BuildCache):
 *
 *   RUNNING   - tahap dijalankan
 *   UPTODATE  - inputFp + outputFp cocok dgn catatan -> di-skip (0 ms)
 *   FAILED    - run() return false -> build berhenti
 *
 * Tiap tahap punya file catatan sendiri di work/.stage-cache/<name>.fp berisi dua baris:
 *   baris 0 = inputFp, baris 1 = outputFp
 * Cocok DUA-DUANYA baru skip: kalau output hilang/berubah, cache gugur -> tahap jalan ulang.
 *
 * Yang TIDAK dilakukan (sengaja, YAGNI): DAG, dependency inference, paralel per level. Rantai tahap
 * proyek ini linear dan tetap; DAG baru berguna saat ada modul kedua.
 */
final class StageRunner {

    enum Status { RUNNING, UPTODATE, FAILED }

    /** Laporan satu tahap untuk konsol. */
    static final class Report {
        final String name;
        final Status status;
        final long ms;

        Report(String name, Status status, long ms) {
            this.name = name;
            this.status = status;
            this.ms = ms;
        }

        /** Baris konsol ringkas, mis. "[2/7] compileJava   UPTODATE      0 ms". */
        String line(int index, int total) {
            String tag = status == Status.UPTODATE ? "UPTODATE" : (status == Status.FAILED ? "FAILED" : "RUNNING");
            return "[" + index + "/" + total + "] " + pad(name, 16) + pad(tag, 10) + ms + " ms";
        }

        private static String pad(String s, int n) {
            StringBuilder sb = new StringBuilder(s);
            while (sb.length() < n) sb.append(' ');
            return sb + " ";
        }
    }

    private final Util.Log log;
    private final File cacheDir;
    /** Memo outputFp per tahap DALAM satu build: outputFp() bisa mahal (hash isi), jangan dihitung dua kali. */
    private final java.util.HashMap<String, String> outMemo = new java.util.HashMap<>();
    /** Nama tahap yang gagal terakhir (ala CodeAssist TaskEngine: failed set per-task). Null = semua sukses. */
    private String failedStage;

    StageRunner(File work, Util.Log log) {
        this.log = log;
        this.cacheDir = new File(work, ".stage-cache");
        cacheDir.mkdirs();
    }

    /**
     * Jalankan [stages] berurutan. Return true bila semua sukses (termasuk yang di-skip).
     * [t0] = waktu mulai build, dipakai untuk log ringkas di akhir.
     */
    boolean run(List<Stage> stages) {
        List<Report> reports = new ArrayList<>();
        int total = stages.size();
        int i = 0;
        for (Stage s : stages) {
            i++;
            long t = System.currentTimeMillis();
            boolean ok = runOne(s, reports, i, total, t);
            if (!ok) return false;
        }
        logSummary(reports);
        return true;
    }

    /** Satu tahap: cek cache, skip atau jalan. Return false hanya bila tahap GAGAL. */
    private boolean runOne(Stage s, List<Report> reports, int i, int total, long t) {
        File mark = new File(cacheDir, sanitize(s.name()) + ".fp");
        String inFp = null, outFp = null;
        long tFp = System.currentTimeMillis();
        try {
            // Urutan: output dulu (murah-gugur lebih cepat), baru input. Bila output tak bisa dipastikan,
            // jangan coba skip sama sekali -> langsung jalan (aman thd output yang belum ada).
            outFp = s.outputFp();
            if (outFp != null) inFp = s.inputFp();
        } catch (Throwable t2) {
            log.problem("[stage] " + s.name() + ": gagal hitung fingerprint (" + t2.getMessage()
                    + ") -> jalankan paksa");
            inFp = null;
        }

        log.log("[time] fp[" + s.name() + "]: " + (System.currentTimeMillis() - tFp) + " ms");
        if (inFp != null && outFp != null) {
            String prev = read(mark);
            if (prev != null) {
                String[] parts = prev.split("\n");
                if (parts.length >= 2 && parts[0].equals(inFp) && parts[1].equals(outFp)) {
                    long ms = System.currentTimeMillis() - t;
                    Report r = new Report(s.name(), Status.UPTODATE, ms);
                    reports.add(r);
                    log.log(r.line(i, total));
                    return true;
                }
            }
        }

        boolean ok;
        try {
            s.beforeRun(this);   // hook: buang memo hash sebelum stage ini MENULIS file yang ia hash sendiri
            ok = s.run();
        } catch (Throwable t3) {
            log.problem("[stage] " + s.name() + ": " + t3);
            reports.add(new Report(s.name(), Status.FAILED, System.currentTimeMillis() - t));
            failedStage = s.name();
            return false;
        }
        long ms = System.currentTimeMillis() - t;
        if (!ok) {
            reports.add(new Report(s.name(), Status.FAILED, ms));
            log.problem("[stage] " + s.name() + " GAGAL (" + ms + " ms)");
            failedStage = s.name();
            return false;
        }
        reports.add(new Report(s.name(), Status.RUNNING, ms));
        log.log(new Report(s.name(), Status.RUNNING, ms).line(i, total));

        // Catat HANYA setelah sukses, dan hanya bila fingerprint lengkap. Bila output tak terbaca
        // sesudah run (mis. tugas tak menghasilkan apa pun), jangan tulis catatan -> tahap jalan lagi
        // build berikutnya (lebih baik jalan ulang daripada salah-skip).
        long tFp2 = System.currentTimeMillis();
        if (inFp == null) inFp = s.inputFp();
        outFp = s.outputFp();
        log.log("[time] fp-post[" + s.name() + "]: " + (System.currentTimeMillis() - tFp2) + " ms");
        if (inFp != null && outFp != null) {
            write(mark, inFp + "\n" + outFp + "\n");
        }
        return true;
    }

    /** Ringkasan akhir: berapa dijalankan, berapa di-skip. Dipakai untuk memastikan cache benar-benar jalan. */
    private void logSummary(List<Report> reports) {
        int ran = 0, skipped = 0;
        for (Report r : reports) {
            if (r.status == Status.UPTODATE) skipped++;
            else ran++;
        }
        log.log("[stage] " + ran + " dijalankan, " + skipped + " up-to-date (dari " + reports.size() + " tahap)");
    }

    /** Nama tahap yang gagal terakhir, atau null bila semua sukses. Dipakai BuildPipeline saat build gagal:
     *  hanya catatan cache tahap ini yang dibuang — catatan tahap lain dipertahankan (ala CodeAssist). */
    String failedStage() { return failedStage; }

    /** Sanitasi nama tahap jadi nama file cache — publik agar pemanggil bisa menghitung path catatan sama. */
    String sanitizeName(String s) { return sanitize(s); }

    private String read(File f) {
        if (!f.isFile()) return null;
        return Util.readText(f);
    }

    private void write(File f, String s) {
        Util.writeText(f, s);
    }

    private static String sanitize(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) sb.append(Character.isLetterOrDigit(c) || c == '-' || c == '_' ? c : '_');
        return sb.toString();
    }
}
