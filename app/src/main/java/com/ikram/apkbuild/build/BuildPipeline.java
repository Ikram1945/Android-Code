package com.ikram.apkbuild.build;

import android.app.ActivityManager;
import android.content.Context;

import com.ikram.apkbuild.AppSettings;
import com.ikram.apkbuild.ProjectConfig;
import com.ikram.apkbuild.Util;
import com.ikram.apkbuild.toolchain.JvmRunner;
import com.ikram.apkbuild.toolchain.KotlinForkWorker;
import com.ikram.apkbuild.toolchain.ToolchainManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Build APK proyek user format app/ module.toml. Meniru arsitektur android-code-2:
 *   aapt2(res) -> ECJ(compile) -> jar -> D8(dex) -> package -> apksig(sign)
 * dengan INCREMENTAL + CACHE:
 *   - dexMode "auto" (default): build pertama full, berikutnya (cache ada) per-class.
 *   - dexMode "full": selalu dex semua app class.
 *   - dexMode "incremental": selalu per-class (hanya class berubah).
 *   - library (Maven) di-dex-cache per konten (libdex/<hash>) -> tak di-dex ulang.
 *   - ECJ compile hanya file .java yang berubah (hash per-file).
 *   - D8 dex hanya class yang berubah (hash per-class) + merge bucketed.
 * Tiap tahap di-timing (log "[time] <tahap>: X ms").
 */
public class BuildPipeline {
    private final Context ctx;
    private final ToolchainManager tc;
    private final Util.Log log;

    /** Tool in-process (ecj/r8/apksig static-link) — OPSIONAL. Di-muat refleksi supaya bila library
     *  belum di-dex ke APK host, host tetap build & pakai fork. Lihat inprocess-tools/InProcessTools.java. */
    private Object inproc;
    private final JvmRunner fork;          // cadangan via fork dalvikvm (selalu dipertahankan)
    private final KotlinForkWorker ktWorker; // worker Kotlin persist (kotlinExec=forkworker)
    /**
     * Bucket count — HARUS STABIL antar edit, ala CodeAssist `numBuckets`: dasarnya jumlah core, dinaikkan
     * hanya bila cakupan sangat besar (total/mergeChunk > core) supaya working set satu merge D8 tetap
     * terbatas. Stabil = class selalu jatuh ke bucket yang sama, jadi reuse inkremental tetap berlaku.
     * JANGAN pakai `classFiles.size()` sebagai basis: n berubah tiap user menambah/menghapus file ->
     * bucketOf() bergeser -> SEMUA bucket invalid & re-merge total.
     *
     * MAX_BUCKETS=8 mengikuti CodeAssist: cukup untuk paralelisme + reuse inkremental, dan dibatasi supaya
     * jumlah `classes*.dex` di APK tetap kecil — ART/Android L membatasi aplikasi native-multidex ke
     * ~100 dex file (8 bucket app + ~72 dex library sudah mendekati itu).
     */
    private static final int MAX_BUCKETS = 8;
    /** Target maksimum class-dex per bucket (ala CodeAssist `DEFAULT_MERGE_CHUNK`). Cakupan yang sangat besar
     *  dipecah ke lebih banyak bucket supaya working set satu merge D8 tetap dekat nilai ini. 0 = nonaktif. */
    private static final int MERGE_CHUNK = 6000;
    private static final int BUCKET_CACHE_VERSION = 8;   // naikkan bila logika bucket berubah (invalidasi cache rusak)
    // Bucket-lite AKTIF. Arsip kini SEMUA class sekali (nest utuh), merge per bucket.
    private static final boolean USE_BUCKET_LITE = true;
    /** Naikkan bila logika ResMerger/merge-package berubah -> invalidasi cache resflat yg lama. */
    private static final int RES_MERGE_VERSION = 9;

    // DEXRES-V1: cache statis per-proses KHUSUS jar library (artefak immutable yang ditulis sekali
    // oleh MavenResolver/AAR-extract, tak pernah ditulis ulang in-place). Kunci memuat canonical
    // path + size + mtime, jadi jar yang benar-benar diganti (stamp berubah) tak pernah kena cache
    // lama. Ini BUKAN memo untuk sumber/output .class: hashMemo per-build tetap di-clear seperti
    // semula dan sumber tetap hash isi. Tanpa cache ini, classpathFor mengenumerasi ulang semua
    // entri 64 jar 3-4x per dex stage dan libHash meng-hash ulang isi jar tiap build.
    private static final ConcurrentHashMap<String, String> LIB_HASH_MEMO = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Set<String>> CLASS_NAMES_CACHE = new ConcurrentHashMap<>();

    // FP-PAR-V1: hashing fingerprint per-file paralel, hasil gabungan tetap urutan serial persis.
    // Pool statis daemon supaya thread tak dibuat ulang tiap fingerprint; dibatasi 8 karena
    // storage/FUSE HP tak selalu untung dari konkurensi lebih tinggi dan tiap md5 memakai buffer
    // 256 KB. Tugas hanya membaca file + mengisi memo thread-safe, tak pernah memanggil
    // fingerprint lain (tak ada risiko deadlock pool bersarang).
    private static final int FP_HASH_THREADS =
            Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
    private static final ExecutorService FP_HASH_POOL =
            Executors.newFixedThreadPool(FP_HASH_THREADS, r -> {
                Thread t = new Thread(r, "apkbuild-fp-hash");
                t.setDaemon(true);
                return t;
            });

    /** Kunci cache jar library: canonical path + size + mtime (stamp = penjaga basi). */
    private static String jarCacheKey(File jar) {
        String path;
        try { path = jar.getCanonicalPath(); }
        catch (Exception e) { path = jar.getAbsolutePath(); }
        return path + "|" + jar.length() + "|" + jar.lastModified();
    }

    private File root;
    private File work;
    private ProjectConfig cfg;
    /** Fingerprint resource (lib+user+manifest+config) dari [compileResources] run ini — dipakai mengikat
     *  cache R.jar supaya tetap sah walau gen/ kosong karena link di-reuse. Null bila link gagal. */
    private String lastResFp;
    private String appPkg;
    private int javaLevel = 17;
    private int minApi = 26;
    /** Nama dir kelas di bawah [work]. Biasanya "classes"; diganti ke "classes-<ts>" bila class yatim
     *  gagal dihapus (FUSE/ART) supaya build berikutnya tak mewarisi class hantu. Di-set per build. */
    private String classesDirName = "classes";
    private File classesDir() { return new File(work, classesDirName); }

    /** State lintas-tahap saat build() dipecah jadi Stage (StageRunner). Tahap linear -> cukup
     *  bidang biasa; tak perlu graph state seperti CodeAssist. */
    private File stDexDir;        // dex/ hasil D8
    private List<File> stLibJars; // classpath library (Maven + AAR lokal + viewbinding)
    /**
     * True bila stage compileJava benar-benar MENJALANKAN ECJ di build ini (bukan "tidak ada file
     * berubah - compile di-skip"). Dipakai outputFp stage compileJava untuk memutuskan apakah hash
     * ratusan file .class (23 MB, ~1.6 s) perlu dihitung ulang.
     *
     * <p>Aman (bukan menukar kebenaran dengan kecepatan): bila ECJ tidak dipanggil, tak ada .class
     * yang bisa berubah di build ini. Satu-satunya penulis classes/ di luar ECJ adalah ekstraksi
     * R.class dari R.jar, dan itu WAJIB ditandai lewat {@link #artifactsTouched}. Hash .class memang
     * tak boleh dimemo (README 2026-09-18: mtime bisa diam di FUSE/ART) - satu-satunya cara aman
     * memangkasnya adalah tak menghitungnya saat tak ada yang menulisnya.
     */
    private boolean stEcjRan;
    /**
     * True bila ada penulis classes/ SELAIN ECJ di build ini (ekstraksi R.class dari R.jar). Membuat
     * outputFp compileJava WAJIB menghitung ulang walau ECJ skip.
     */
    private boolean artifactsTouched;
    /**
     * outputFp terakhir yang SUDAH dihitung untuk sebuah stage, per nama. Dipakai outputFp yang
     * memutuskan "tak ada yang berubah -> pakai nilai lama" tanpa menghitung ulang. Hanya diisi saat
     * nilai itu benar-benar dihitung (bukan ditebak), dan dibersihkan di awal tiap build lewat
     * {@code hashMemo.clear()} yang sudah ada di {@link #build()}.
     */
    private final java.util.HashMap<String, String> memoOutFp = new java.util.HashMap<>();
    /**
     * SATU-SATUNYA kotlin-stdlib yang dipakai build ini (null = tak ada).
     *
     * <p>D8 ABORT "Classpath type already present: kotlin.jvm.functions.Function1" bila classpath
     * memuat DUA stdlib beda versi (mis. aset toolchain Kotlin 2.4 + kotlin-stdlib-1.9.24 dari
     * dependensi Maven). Dedup per-tipe TIDAK menolong: tiap versi punya class unik sendiri,
     * jadi dua-duanya lolos dan justru bentrok di tipe yang sama.
     *
     * <p>Karena itu stdlib diperlakukan sbg SUMBER TUNGGAL: dipilih SEKALI di [resolveKotlinStdlib]
     * (dependensi proyek menang; aset hanya fallback), lalu dipakai oleh dex, kotlinc classpath,
     * DAN compiler runtime — tak ada jalur lain yang boleh menambah stdlib sendiri.
     */
    private File kotlinStdlib;


    /** Interop Java<->Kotlin ala CodeAssist: .java modul dikirim ke kotlinc sbg resolution-only input
     *  (K2 parse PSI sendiri; hanya .kt yang emit .class). Di-set di stage compileKotlin, dibaca
     *  oleh compileKotlin() di 3 jalurnya: in-process, forkworker, fork one-shot. */
    private java.util.List<File> ktJavaResolve = new java.util.ArrayList<File>();
    /** KT-WARM-V1: log "[kotlin] jalur ..." cukup sekali per build (compileKotlin bisa
     *  dipanggil berkali-kali: ronde dependent / subset lalu FULL). Di-reset di build(). */
    private boolean ktPathLogged;
    /** Plugin compiler Compose aktif untuk build ini (null = proyek bukan Compose).
     *  K2 diberi jar ini via -Xplugin (pluginClasspaths). Di-set sekali di resolveLibs(),
     *  dipakai 3 jalur compileKotlin: in-process, forkworker, fork one-shot. */
    private File composePluginJar;

    /** assets/ & jniLibs/ yang dipaket ke APK (ala CodeAssist ApkPackaging: assetsDirs + jniLibDirs).
     *  Sumber: app/src/main/assets, app/src/main/jniLibs/<abi>/ (layout <abi>/* -> lib/<abi>/*),
     *  plus tiap AAR lokal (assets/, jni/) yang di-explode. */
    private final List<File> assetsDirs = new ArrayList<>();
    private final List<File> jniLibDirs = new ArrayList<>();
    /** res/ dari AAR lokal (sudah diekstrak ke work/aars/<name>/res) -> diberi ke aapt2. */
    private final List<File> localAarResDirs = new ArrayList<>();
    /** File .aar MENTAH di app/libs/ — di-hash utuh utk fingerprint: classes.jar yang dipakai
     *  libsFp() TIDAK memuat assets/ + jni/ AAR, jadi tukar AAR dgn classes.jar identik (mis. ganti
     *  binary libtermux.so) tak terdeteksi. Hash .aar utuh menutup celah itu (ala CodeAssist
     *  PackageApkTask.inputs: dirPaths("assets") + dirPaths("jni") menyertakan punya dependency). */
    private final List<File> localAarFiles = new ArrayList<>();

    public BuildPipeline(Context ctx, ToolchainManager tc, Util.Log log) {
        this.ctx = ctx;
        this.tc = tc;
        this.log = log;
        this.inproc = loadInProcess();
        this.fork = new JvmRunner(log);
        this.ktWorker = KotlinForkWorker.get(log, new File(ctx.getCacheDir(), "kotlinc-fork"));
    }

    /** Coba muat InProcessTools (muat asset ecj/r8/apksig.dex.zip in-process). */
    private Object loadInProcess() {
        try {
            Class<?> c = Class.forName("com.ikram.apkbuild.build.InProcessTools");
            return c.getConstructor(Util.Log.class, ToolchainManager.class).newInstance(log, tc);
        } catch (Throwable t) {
            // in-process tak tersedia -> pakai fork (perilaku lama).
            return null;
        }
    }
    private boolean inProc() { return inproc != null; }

    public void setJavaLevel(int level) {
        if (level == 17 || level == 21) this.javaLevel = level;
        else this.javaLevel = 17;
    }

    /**
     * Indexing/warm-up saat buka proyek: siapkan state & cache agar build berikutnya cepat.
     *   - muat classloader ecj/r8/apksig (28s D8 load) -> cache statis (InProcessTools.warm).
     *   - resolve library ke cache disk (unduh sekali; reuse lintas build).
     * TIDAK menghasilkan APK. Dipanggil background di EditorActivity; tombol Build mati sampai selesai.
     */
    /** Pengaturan murni APK (Build Runtime) menimpa pilihan proyek bila user memaksanya. */
    private void applyAppSettings() {
        int exec = AppSettings.compilerExec(ctx);
        if (exec == AppSettings.EXEC_FORK) {
            cfg.javaExec = "fork";
            if (!"forkworker".equals(cfg.kotlinExec)) cfg.kotlinExec = "fork";
        } else if (exec == AppSettings.EXEC_INPROCESS) {
            cfg.javaExec = "inprocess";
            cfg.kotlinExec = "inprocess";
        }
        if (AppSettings.isLowMemory(ctx)) trimStaticCaches();
    }

    /** Kecilkan cache statis antar-build (mode hemat memori / app ke background). */
    public static void trimStaticCaches() {
        if (LIB_HASH_MEMO.size() > 64) LIB_HASH_MEMO.clear();
        if (CLASS_NAMES_CACHE.size() > 32) CLASS_NAMES_CACHE.clear();
    }

    public void stopWorker() {
        try { ktWorker.stop(); } catch (Throwable ignored) {}
    }

    public boolean warm(File projectRoot) {
        this.root = projectRoot;
        this.cfg = ProjectConfig.load(projectRoot);
        if (cfg == null) return false;
        applyAppSettings();
        this.appPkg = cfg.packageName;
        this.javaLevel = cfg.javaLevel;
        this.minApi = cfg.minSdk;
        this.work = new File(ProjectConfig.appDir(projectRoot), "build");
        this.classesDirName = "classes";
        try {
            if (!cfg.implementation.isEmpty()) resolveLibraries();
        } catch (Throwable t) { log.log("[index] resolve library: " + t.getMessage()); }
        if (inProc()) {
            try {
                java.lang.reflect.Method wm = inproc.getClass().getMethod("warm");
                Boolean ok = (Boolean) wm.invoke(inproc);
                log.log("[index] classloader ecj/r8/apksig " + (Boolean.TRUE.equals(ok) ? "di-hangatkan" : "gagal hangat"));
            } catch (Throwable t) {
                log.log("[index] warm classloader: " + t.getMessage());
            }
        }
        // pre-dex library (background indexing): library yg belum ter-cache di-dex SEKARANG supaya
        // build pertama (tombol Build) tak menunggu dex banyak lib. Dex sekali per konten; aman gagal.
        try {
            if (resolvedLibs != null && !resolvedLibs.isEmpty()) ensureLibraryDexCached(resolvedLibs);
        } catch (Throwable t) {
            log.log("[index] pre-dex library: " + t.getMessage());
        }
        // Warm-up fork worker Kotlin (ala CodeAssist ForkedKotlinCompiler.warmUp): start worker SEKARANG
        // (VM boot + class-load 68MB + init IntelliJ-core) supaya build pertama TIDAK bayar cold start.
        // Hanya untuk kotlinExec=forkworker; aman gagal (build fallback lazy start/one-shot).
        if (cfg != null && "forkworker".equals(cfg.kotlinExec)) {
            try {
                File compilerZip = tc.kotlinCompilerDexZip();
                int wHeapMb = cfg.kotlinWorkerHeapMb > 0 ? cfg.kotlinWorkerHeapMb : workerHeapAutoMb();
                boolean wok = compilerZip != null && compilerZip.exists()
                        && ktWorker.ensureAlive(tc.kotlincWorkerDexZip().getAbsolutePath(), compilerZip.getAbsolutePath(),
                            tc.kotlinStdlibJar().getAbsolutePath(), tc.kotlinStdlibDexZip().getAbsolutePath(),
                            tc.kotlinReflectDexZip().getAbsolutePath(), kotlinHomeDir(), wHeapMb,
                            null, null);
                log.log("[index] kotlin fork worker " + (wok ? "di-hangatkan" : "gagal hangat"));
            } catch (Throwable t) {
                log.log("[index] warm kotlin worker: " + t.getMessage());
            }
        } else if (cfg != null && "inprocess".equals(cfg.kotlinExec) && inProc()) {
            // KT-WARM-V1: mode inprocess (default; yang dipakai user) tidak punya warm-up
            // Kotlin sama sekali — compile pertama membayar class-load K2 68MB + init
            // environment + JIT. Picu dummy compile di background SEKARANG; method ini
            // return segera, tombol Build tidak ditunda. Sekali per proses & aman gagal
            // (dijaga flag + lock di InProcessTools.warmKotlinAsync).
            try {
                java.lang.reflect.Method wm = inproc.getClass().getMethod("warmKotlinAsync", File.class, String.class);
                wm.invoke(inproc, ctx.getCacheDir(), String.valueOf(cfg.javaLevel > 0 ? cfg.javaLevel : 17));
            } catch (Throwable t) {
                log.log("[index] warm kotlin in-process gagal: " + t.getMessage());
            }
        }
        return true;
    }

    /** Build proyek. Return true jika output.apk dihasilkan. */
    public boolean build(File projectRoot) {
        long t0 = System.currentTimeMillis();
        this.root = projectRoot;
        this.cfg = ProjectConfig.load(projectRoot);
        if (cfg == null) { log.problem("Tidak ada module.toml di " + projectRoot); return false; }
        applyAppSettings();
        this.appPkg = cfg.packageName;
        this.javaLevel = cfg.javaLevel;
        this.minApi = cfg.minSdk;
        this.work = new File(ProjectConfig.appDir(projectRoot), "build");
        this.classesDirName = "classes";
        this.hashMemo.clear();   // hash per-build: isi/mtime bisa berubah antar build
        this.memoOutFp.clear();  // outputFp per-build: hanya sah untuk build yang menghitungnya
        this.stEcjRan = false;   // di-set oleh stageCompile; dipakai outputFp-nya
        this.ktPathLogged = false; // KT-WARM-V1: log jalur Kotlin sekali per build
        this.artifactsTouched = false;
        File outApk = ProjectConfig.outApk(projectRoot);

        File srcDir = ProjectConfig.javaDir(projectRoot);
        File resDir = ProjectConfig.resDir(projectRoot);
        File manifest = ProjectConfig.manifestFile(projectRoot);
        File fpFile = new File(work, ".fingerprint");

        // assets/ + jniLibs/ (app sendiri) — ala CodeAssist: assetsDirs + jniLibDirs dihimpun
        // SEBELUM packaging; AAR lokal (app/libs/*.aar) menyumbang assets/ + jni/ di explodeLocalAars().
        assetsDirs.clear();
        jniLibDirs.clear();
        localAarResDirs.clear();
        localAarFiles.clear();
        File assetsSrc = new File(ProjectConfig.appDir(projectRoot), "src/main/assets");
        if (assetsSrc.isDirectory()) assetsDirs.add(assetsSrc);
        File jniSrc = new File(ProjectConfig.appDir(projectRoot), "src/main/jniLibs");
        if (jniSrc.isDirectory()) jniLibDirs.add(jniSrc);
        // Output compile C/C++ (NativeBuild.kt): work/native/jniLibs/<abi>/*.so
        jniLibDirs.add(new File(work, "native/jniLibs"));

        // library
        List<File> libJars = new ArrayList<>();
        if (!cfg.implementation.isEmpty()) {
            long tDep = System.currentTimeMillis();
            libJars = resolveLibraries();
            log.log("[time] resolve-library: " + (System.currentTimeMillis() - tDep) + " ms");
        }

        // AAR lokal app/libs/*.aar (mis. termux-shared) — TAK di-resolve Maven. Di-explode ala
        // CodeAssist AarExtractor: classes.jar -> classpath, res/ -> aapt2, assets/ + jni/ -> packaging.
        List<File> localAarJars = new ArrayList<>();
        explodeLocalAars(projectRoot, localAarJars);
        libJars.addAll(localAarJars);

        log.log("== Build " + projectRoot.getName()
                + " (java " + javaLevel + ", minSdk " + minApi + ", dexMode=" + cfg.dexMode + ") ==");
        log.log("   package " + appPkg + " | v" + cfg.versionName + " (" + cfg.versionCode + ")");

        // fingerprint sumber utk skip total
        // assets/ + jniLibs/ ikut fingerprint (ala CodeAssist PackageApkTask.inputs: dirPaths("assets")
        // + dirPaths("jni")): tanpa ini, tukar alpine-minirootfs/libproot.so tak mengubah fp -> build
        // di-skip "sudah terbaru" -> asset lama tetap di APK. assetsSrc/jniSrc null bila tak ada.
        // Config build ikut fingerprint: versionCode/Name, minSdk/targetSdk, dexMode, packageName.
        // Tanpa ini, ubah versionCode di module.toml TANPA menyentuh sumber -> fp sama -> build
        // "sudah terbaru (skip)" -> APK lama (versionCode lama) tetap dipublikasikan. Sama utk
        // targetSdk/dexMode: keduanya memengaruhi output tapi tak terwakili oleh isi sumber.
        String cfgFp = "cfg:" + cfg.packageName + ":" + cfg.versionCode + ":" + cfg.versionName
                + ":" + cfg.minSdk + ":" + cfg.targetSdk + ":" + cfg.dexMode;
        String fp = fingerprint(srcDir, resDir, manifest) + libsFp(libJars) + cfgFp
                + (assetsSrc != null ? dirFingerprint(java.util.Collections.singletonList(assetsSrc)) : "")
                + (jniSrc != null ? dirFingerprint(java.util.Collections.singletonList(jniSrc)) : "")
                + dirFingerprint(java.util.Collections.singletonList(NativeBuild.INSTANCE.cppDir(projectRoot)));
        // AAR lokal di-hash UTUH (bukan hanya classes.jar): assets/ + jni/ di dalamnya tak terwakili
        // oleh classes.jar. Pakai hash isi (hashOf, bukan mtime) sesuai ATURAN README anti "cache hantu".
        FpBuilder localAarFp = new FpBuilder();
        for (File a : localAarFiles) localAarFp.appendHashOf(a).append('|');
        fp += localAarFp.build();
        boolean hasPrevCache = outApk.exists() && outApk.length() > 0 && fpFile.exists();
        if (hasPrevCache && fp.equals(read(fpFile))) {
            log.log("[cache] tidak ada perubahan -> APK sudah terbaru (skip)");
            return true;
        }

        // lastResFp diambil dari DISK (.resap-fp), bukan dari field yang baru terisi saat stage "resource"
        // MENJALAN. Dulu field ini null saat inputFp() dihitung pada build yang resource-nya tak berubah,
        // sedangkan catatan .fp ditulis saat run (field sudah terisi) -> string fingerprint beda ->
        // stage "resource" selalu RUNNING -> R.jar/classes berubah -> compileJava/dex/sign ikut RUNNING.
        // Satu perubahan kecil jadi cascade 4 tahap. Sumber disk membuat nilai sama di kedua jalur.
        lastResFp = read(new File(work, ".resap-fp"));

        // ---- Tahap build (ala CodeAssist Task graph, versi linear) ----
        // Tiap tahap di-skip sendiri bila input+output tak berubah. Ini yang menghemat: ubah satu string
        // di layout tak perlu menjalankan D8 (biang ~55% waktu build).
        // ViewBinding interface WAJIB ada tepat SATU kali: kalau library transitif sudah menyediakan
        // androidx/viewbinding/ViewBinding, pakai itu; kalau tidak, pakai jar aset (hindari duplikat).
        // DITENTUKAN DI SINI (setup), bukan di stageResource.run(): stLibJars dipakai sebagai bagian
        // fingerprint compileJava/dex, jadi isinya harus SAMA terlepas dari tahap mana yang di-skip.
        // (Bug nyata: penambahan di dalam run() membuat stLibJars beda saat "resource" UPTODATE ->
        //  fingerprint compileJava selalu berubah -> stage itu tak pernah bisa di-skip.)
        if (!jarHasClass(libJars, "androidx/viewbinding/ViewBinding.class")) {
            File vbj = tc.viewbindingJar();
            if (vbj != null && vbj.exists() && !libJars.contains(vbj)) {
                libJars.add(vbj);
                log.log("[vb] library viewbinding.jar dari aset");
            }
        } else {
            log.log("[vb] ViewBinding dari library transitif (jar aset dilewati)");
        }
        // Kotlin: pastikan kotlin-stdlib.jar masuk classpath APK (runtime) bila proyek punya .kt.
        // Tanpa ini class Kotlin di-dex tapi stdlib tak terpaket -> NoClassDefFoundError Intrinsics
        // saat app jalan. Deteksi via listFilesRec javaDir + kotlinDir.
        boolean hasKt = false;
        for (File f : listFilesRec(ProjectConfig.javaDir(projectRoot)))
            if (f.getName().endsWith(".kt")) { hasKt = true; break; }
        if (!hasKt) for (File f : listFilesRec(ProjectConfig.kotlinDir(projectRoot)))
            if (f.getName().endsWith(".kt")) { hasKt = true; break; }
        // Kotlin stdlib: SATU sumber saja untuk seluruh build (lihat field kotlinStdlib).
        // Dihapus dulu dari libJars apa pun versinya, supaya tak ada stdlib kedua dari dependensi.
        kotlinStdlib = hasKt ? resolveKotlinStdlib(libJars) : null;
        if (kotlinStdlib != null) {
            List<File> cleaned = new ArrayList<>();
            int removed = 0;
            for (File j : libJars) {
                if (isKotlinStdlibJar(j) && !j.equals(kotlinStdlib)) { removed++; continue; }
                cleaned.add(j);
            }
            if (removed > 0) {
                libJars = cleaned;
                log.log("[kotlin] buang " + removed + " kotlin-stdlib duplikat");
            }
            if (!libJars.contains(kotlinStdlib)) libJars.add(kotlinStdlib);
        }
        // Compose: deteksi runtime Compose di classpath (ala CodeAssist ComposeCompilerPlugin:
        // androidx/compose/runtime/Composable.class ada -> module butuh plugin compiler Compose).
        // Tanpa plugin, K2 compile @Composable biasa -> bytecode tak di-rewrite -> NoClassDefFoundError
        // Composer di runtime. Plugin diberi ke K2 via -Xplugin (lihat compileKotlin).
        if (hasKt && hasComposeRuntime(libJars)) {
            File pj = tc.composeCompilerPluginJar();
            if (pj != null && pj.exists()) {
                composePluginJar = pj;
                log.log("[compose] plugin compiler Compose aktif: " + pj.getName());
            } else {
                log.problem("[compose] runtime Compose terdeteksi tapi plugin compiler tak dibundle"
                        + " -> @Composable tak akan di-rewrite");
            }
        }
        this.stLibJars = libJars;
        final boolean fullEcj = !(cfg.dexMode.equals("auto") ? hasPrevCache
                : cfg.dexMode.equals("incremental"));

        List<Stage> stages = new ArrayList<>();

        // 1. resource(aapt2): res + manifest + lib res -> resources.ap_ + R.java (+ ViewBinding).
        stages.add(new Stage() {
            public String name() { return "resource"; }
            public String inputFp() {
                measureBegin("resource.in");
                long m0 = System.currentTimeMillis();
                // HANYA fingerprint(res,manifest). JANGAN tambahkan lastResFp di sini: dulu
                // inputFp memuat .resap-fp lama, sedangkan .fingerprint (kunci skip-total build())
                // TIDAK memuatnya -> dua rumus berbeda untuk hal yang sama. Akibat nyata yang
                // dilaporkan: build-1 (tambah TextView/id) menulis .resap-fp baru; build-2 melihat
                // inputFp "cocok" (karena lastResFp dari build-1 ikut dihitung) -> stage resource
                // UPTODATE -> gen/ tak disentuh -> R.jar lama -> id baru tak ada di dex -> FC
                // NullPointerException di findViewById saat app dibuka.
                String r = fingerprint(resDir, manifest);
                log.log("[time] fp-detail[resource]: " + measureEnd("resource.in", System.currentTimeMillis() - m0));
                return r;
            }
            public String outputFp() {
                File ap_ = new File(work, "resources.ap_");
                if (!ap_.exists()) return null;
                // Binding WAJIB ada untuk tiap layout. Tanpa cek ini stage bisa UPTODATE
                // dengan gen/ berisi R.java saja (mis. catatan cache tertulis saat binding
                // belum ter-generate, atau gen/databinding terhapus) -> ViewBindingGen tak
                // pernah jalan lagi -> kotlinc "Unresolved reference 'databinding'" berulang
                // tiap build walau resource tak berubah. Hilang satu saja -> jalan ulang.
                if (missingBinding(resDir)) return null;
                // WAJIB hash gen/ juga: stageCompile membaca work/gen (R.java + *Binding.java) untuk
                // membentuk R.jar + daftar source. Kalau gen/ tak di-hash, stage ini bisa dianggap
                // UPTODATE padahal gen/ basi -> R.jar basi -> id/string baru hilang (FC findViewById).
                FpBuilder sb = new FpBuilder();
                measureBegin("resource.out"); long m0 = System.currentTimeMillis();
                sb.append("ap:").appendCachedHash(ap_);
                File rj = new File(work, "R.jar");
                if (rj.isFile()) sb.append("|rjar:").appendCachedHash(rj);
                // gen/ lewat genHash (size+mtime), bukan md5 isi: 55 MB tak perlu dibaca tiap build.
                sb.append("|gen:").append(genHash(new File(work, "gen")));
                String r = sb.hash();
                log.log("[time] fp-detail[resource.out]: " + measureEnd("resource.out", System.currentTimeMillis() - m0));
                return r;
            }
            public void beforeRun(StageRunner r) { hashMemo.clear(); }
            public boolean run() { return stageResource(resDir, manifest); }
        });

        // 1b. compileKotlin (K2) — hanya bila ada .kt. Output -> kotlin-classes/ (classpath ECJ + dex).
        final File ktOutDir = new File(work, "kotlin-classes");
        final List<File> ktSources = new ArrayList<File>();
        collectKotlin(ProjectConfig.javaDir(root), ktSources);
        collectKotlin(ProjectConfig.kotlinDir(root), ktSources);
        // Interop Java<->Kotlin ala CodeAssist: .java modul ini dikirim ke kotlinc sbg RESOLUTION-ONLY
        // input (K2 parse PSI sendiri; HANYA .kt yang emit .class). Tanpa ini, Kotlin yang memakai tipe
        // Java same-module gagal "Unresolved reference" karena compileKotlin jalan SEBELUM compileJava.
        // Jalur sebaliknya sudah ada: compileJava (ECJ) melihat kotlin-classes.
        final List<File> javaSources = new ArrayList<File>();
        for (File j : listFilesRec(ProjectConfig.javaDir(root)))
            if (j.getName().endsWith(".java")) javaSources.add(j);
        ktJavaResolve = javaSources;   // reset tiap build (hindari state tertinggal antar proyek)
        // ViewBinding: gen/*Binding.java dihasilkan aapt2/ViewBindingGen SEBELUM compileKotlin,
        // tapi bukan bagian javaDir. Tanpa dikirim ke kotlinc sbg resolution-only, Kotlin yang
        // memakai <Layout>Binding gagal "Unresolved reference" (Java/ECJ lihat gen/ langsung).
        File genDir = new File(work, "gen");
        if (genDir.isDirectory()) for (File g : listFilesRec(genDir))
            if (g.getName().endsWith(".java") && !g.getName().equals("R.java")) javaSources.add(g);
        // Foo.java + Foo.kt = dua sumber untuk class yang SAMA. ECJ dan K2 sama-sama jalan, keduanya
        // menghasilkan com.x.Foo -> D8 menolak "Type com.x.Foo is defined multiple times" dgn pesan
        // membingungkan. Gagalkan lebih awal dengan pesan yang menunjuk file persisnya.
        if (!ktSources.isEmpty()) {
            java.util.Set<String> ktNames = new java.util.HashSet<String>();
            for (File k : ktSources) ktNames.add(k.getName().substring(0, k.getName().length() - 3));
            for (File j : listFilesRec(ProjectConfig.javaDir(root))) {
                if (!j.getName().endsWith(".java")) continue;
                String base = j.getName().substring(0, j.getName().length() - 5);
                if (ktNames.contains(base)) {
                    log.problem("[sumber] duplikat: " + relPath(srcDir, j) + " (.java) dan " + base
                            + ".kt mendefinisikan class yang sama - hapus salah satunya");
                    return false;
                }
            }
        }
        if (!ktSources.isEmpty()) {
            stages.add(new Stage() {
                public String name() { return "compileKotlin"; }
                public String inputFp() {
                    FpBuilder sb = new FpBuilder();
                    for (File f : ktSources) sb.append(relPath(srcDir, f)).append(':').appendCachedHash(f).append('|');
                    // Interop: .java = resolution input kotlinc -> edit Java harus re-run Kotlin.
                    for (File f : javaSources) sb.append(relPath(srcDir, f)).append(':').appendCachedHash(f).append('|');
                    for (File l : stLibJars) sb.append("lib:").appendCachedHash(l).append('|');
                    // FIX-KT-R: R WAJIB masuk fingerprint Kotlin. .kt memakai R.id/R.layout/R.string
                    // dan Java meng-INLINE `public static final int R.id.X` jadi literal di bytecode
                    // .class Kotlin. Tanpa R di fingerprint: resource berubah (mis. tambah id radio)
                    // tapi .kt tak berubah -> stage compileKotlin di-skip -> .class Kotlin lama bawa
                    // literal R.id usang -> dex memanggil findViewById(id_lama) -> null / NPE /
                    // ClassCastException di runtime. Sumber R: R.jar (bytecode), resources.ap_ (id
                    // terkini), gen/ (R.java + ViewBinding).
                    File rjFp = new File(work, "R.jar");
                    if (rjFp.isFile()) sb.append("rjar:").appendCachedHash(rjFp).append('|');
                    // resap DI-BUANG dari fp Kotlin (R.jar sudah mewakili tabel id); lihat catatan ap_.
                    File genFp = new File(work, "gen");
                    if (genFp.isDirectory()) sb.append("gen:").append(genHash(genFp)).append('|');
                    sb.append("lv:").append(javaLevel);
                    return sb.hash();
                }
                public String outputFp() {
                    if (!ktOutDir.isDirectory()) return null;
                    FpBuilder sb = new FpBuilder();
                    for (File f : listFilesRec(ktOutDir)) if (f.getName().endsWith(".class"))
                        sb.append(relPath(ktOutDir, f)).append(':').appendCachedHash(f).append('|');
                    return sb.isEmpty() ? null : sb.hash();
                }
                public void beforeRun(StageRunner r) { hashMemo.clear(); }
                public boolean run() {
                    long t0 = System.currentTimeMillis();
                    // R.jar + gen (R.java/ViewBinding) sebagai compile-only: Kotlin bisa referensi R.
                    // R.jar dibuat oleh stageCompile; bila belum ada (build pertama, R.java di gen/),
                    // bangun dari gen/ dulu supaya Kotlin bisa resolve R.layout/R.id.
                    List<File> co = new ArrayList<File>();
                    File rj = new File(work, "R.jar");
                    File rJavaDir = new File(work, "gen");
                    File apKt = new File(work, "resources.ap_");
                    // FIX-KT-RJAR: VALIDASI R.jar sebelum dipakai sebagai classpath kotlinc.
                    // Sebelumnya Kotlin memakai R.jar apa adanya. Skenario kegagalan nyata:
                    // stageResource baru saja link ulang -> gen/R.java baru berisi id baru
                    // (mis. rg_side/rb_buy), tapi R.jar masih versi lama (belum dibangun ulang oleh
                    // stageCompile, atau .rjar-fp lama dianggap masih cocok). kotlinc lalu di-compile
                    // dengan R.jar usang -> "Unresolved reference 'rg_side'".
                    // SIDIK ISI R.java, bukan mtime/md5 resources.ap_. resources.ap_ memuat SELURUH
                    // payload resource (berubah tiap edit nilai) - memakainya di sini memaksa R.jar
                    // dibangun ulang tiap edit nilai string/warna, walau tabel id R tak bergeser, dan
                    // itu cukup untuk membatalkan cache Kotlin (ctx rjarContent) -> recompile penuh.
                    // R.java hanya berisi `name = 0xID` (stabil antar edit nilai), jadi isinya adalah
                    // satu-satunya pemicu sah. Jalur stageCompile memakai aturan setara (hash isi R.java).
                    String rJavaNow = rJavaContentHash(rJavaDir);
                    boolean rebuildRjar = !rj.isFile();
                    if (!rebuildRjar) {
                        String madeFrom = read(rjarRJavaFpFile());
                        if (!rJavaNow.equals(madeFrom)) {
                            log.problem("[kotlin] isi R.java berubah -> bangun ulang R.jar");
                            rebuildRjar = true;
                        }
                    }
                    if (rebuildRjar && rJavaDir.isDirectory()) {
                        List<File> rJavaFiles = new ArrayList<File>();
                        collectRFiles(rJavaDir, rJavaFiles);
                        if (!rJavaFiles.isEmpty()) {
                            try {
                                int rc = RBytecode.writeJar(rJavaFiles, rj);
                                // Ikat R.jar ke SIDIK ISI R.java (bukan resources.ap_) supaya cek di atas
                                // benar untuk build berikutnya.
                                if (!"-".equals(rJavaNow)) write(rjarRJavaFpFile(), rJavaNow);
                                if (apKt.isFile()) write(rjarApFpFile(), Util.md5(apKt));
                                log.log("[kotlin] R.jar dibangun dari gen (" + rc + " class)");
                            } catch (Throwable t) {
                                log.problem("[kotlin] gagal bangun R.jar: " + t.getMessage());
                            }
                        }
                    }
                    if (rj.isFile()) co.add(rj);
                    // KT-DEP-V1: incremental Kotlin beronde (KotlinDependents). Subset dirty
                    // dicompile ke staging; ABI berubah -> hanya dependent yang dicompile ulang
                    // sampai fixpoint, bukan FULL. Keraguan apa pun -> NEED_FULL di bawah.
                    // R.jar berubah (R.java baru di gen/) -> konteks berubah -> FULL (safe, jarang).
                    //
                    // BUG-FIX (R.jar id bergeser -> findViewById null): konteks dulu hash PATH tiap
                    // compile-only jar (co.toString()). R.jar path TAK berubah walau isinya berubah
                    // (link ulang menulis R.jar baru) -> ctx sama -> Kotlin di-SKIP -> .class Kotlin
                    // masih menyimpan konstanta R.id LAMA -> runtime findViewById null -> FC di
                    // SEMUA Activity Kotlin. Kini ctx memakai hash ISI R.jar (md5), jadi tiap kali
                    // tabel id berubah, Kotlin wajib recompile.
                    String rjarContent = rj.isFile() ? Util.md5(rj) : "-";
                    String ktCtx = Util.hashString(stLibJars + "|" + javaLevel + "|" + co
                            + "|rjar:" + rjarContent);
                    // javaSources dibekukan saat setup, SEBELUM stage resource men-generate
                    // *Binding.java. Segarkan dari gen/ SEKARANG supaya daftar resolution-only
                    // yang dilihat KotlinDependents/KotlinIncremental (hash + record) sama
                    // dengan yang benar-benar dikirim compileKotlin() ke kotlinc.
                    refreshGenJavaSources(javaSources);
                    final KotlinIncremental kInc = new KotlinIncremental(ktOutDir, ktCtx).base(root);
                    final List<File> co2 = new ArrayList<File>(co);
                    if (ktOutDir.isDirectory()) co2.add(ktOutDir); // binary classpath = lama
                    File ktStage = new File(work, "kotlin-staging");
                    KotlinDependents.Result depRes = KotlinDependents.run(
                            kInc, ktSources, javaSources, ktOutDir, ktStage,
                            new KotlinDependents.SubsetCompiler() {
                                public boolean compile(List<File> subset, File staging) {
                                    return compileKotlin(subset, staging, ktOutDir, stLibJars, co2, true);
                                }
                            },
                            new KotlinDependents.Logger() {
                                public void log(String msg) { log.log(msg); }
                            });
                    boolean ok;
                    if (depRes == KotlinDependents.Result.SUCCESS) {
                        ok = true;
                    } else {
                        // FULL: bersihkan .class lama dulu supaya kelas yatim dari source
                        // terhapus/rename tak ikut ter-dex (data basi).
                        KotlinDependents.cleanClasses(ktOutDir);
                        ok = compileKotlin(ktSources, ktOutDir, stLibJars, co, false);
                        if (ok) kInc.record(ktSources, javaSources, ktOutDir); else kInc.clear();
                    }
                    log.log("[time] kotlin(compile): " + (System.currentTimeMillis() - t0) + " ms");
                    return ok;
                }
            });
        }

        // 2. compileJava (ECJ) — incremental per-file di dalamnya.
        stages.add(new Stage() {
            public String name() { return "compileJava"; }
            public String inputFp() {
                measureBegin("compileJava.in"); long m0 = System.currentTimeMillis();
                FpBuilder sb = new FpBuilder();
                for (File f : listFilesRec(srcDir)) if (f.getName().endsWith(".java") || f.getName().endsWith(".kt"))
                    sb.append(relPath(srcDir, f)).append(':').appendCachedHash(f).append('|');
                File kc = new File(work, "kotlin-classes");
                if (kc.isDirectory()) for (File f : listFilesRec(kc)) if (f.getName().endsWith(".class"))
                    sb.append("kc:").append(relPath(kc, f)).append(':').appendCachedHash(f).append('|');
                // Sumber R: R.jar (bytecode R.java app + library) + gen/ bila ada (ViewBinding .java).
                // JANGAN andalkan gen/ saja: saat link di-reuse gen/ kosong, dan fingerprint jadi tak
                // stabil (berubah tiap build walau tak ada yang berubah) -> cache tak pernah cocok.
                File rj = new File(work, "R.jar");
                if (rj.isFile()) sb.append("rjar:").appendCachedHash(rj).append('|');
                sb.append("gen:").append(genHash(new File(work, "gen"))).append('|');
                for (File l : stLibJars) sb.append("lib:").appendCachedHash(l).append('|');
                sb.append("lv:").append(javaLevel);
                String r = sb.hash();
                log.log("[time] fp-detail[compileJava.in]: " + measureEnd("compileJava.in", System.currentTimeMillis() - m0));
                return r;
            }
            public String outputFp() {
                File cd = classesDir();
                if (!cd.isDirectory()) return null;
                // HEMAT (amat, README 2026-09-11 "Sisa optimasi"): ECJ TIDAK dijalankan di build ini dan
                // tak ada penulis lain (ekstraksi R.class) -> isi classes/ MUSTAHIL berubah -> hash ratusan
                // .class (23 MB, ~1.6 s di perangkat) dibuang. Nilai lama dikembalikan supaya catatan
                // .stage-cache tetap utuh & stage tetap bisa UPTODATE. Keamanan: hash .class tak pernah
                // dimemo (cachedHash -> hashOf segar), jadi yang dipangkas hanya perhitungan atas dir yang
                // tak tersentuh - bukan memo basi. Bila ada keraguan (ECJ jalan / R diekstrak) -> hitung.
                if (!stEcjRan && !artifactsTouched) {
                    String prev = memoOutFp.get("compileJava");
                    if (prev == null) prev = readStageOutFp("compileJava");
                    if (prev != null) { memoOutFp.put("compileJava", prev); return prev; }
                }
                measureBegin("compileJava.out"); long m0 = System.currentTimeMillis();
                FpBuilder sb = new FpBuilder();
                for (File f : listFilesRec(cd)) if (f.getName().endsWith(".class"))
                    sb.append(relPath(cd, f)).append(':').appendCachedHash(f).append('|');
                String r = sb.isEmpty() ? null : sb.hash();
                log.log("[time] fp-detail[compileJava.out]: " + measureEnd("compileJava.out", System.currentTimeMillis() - m0));
                if (r != null) memoOutFp.put("compileJava", r);
                return r;
            }
            public void beforeRun(StageRunner r) { hashMemo.clear(); }
            public boolean run() { return stageCompile(fullEcj); }
        });

        // 3. dex (D8) — dexApp + dexLibraries, SATU stage karena keduanya menulis folder dex yang SAMA.
        // Memisahkannya memaksa batas yang tak ada: dexLibraries menghitung appDexCount dari isi folder
        // yang baru ditulis dexApp, lalu melanjutkan penomoran. Dua outputFp atas folder yang sama akan
        // identik -> cache saling mengacaukan. Satu stage = satu output = benar.
        stages.add(new Stage() {
            public String name() { return "dex"; }
            public String inputFp() {
                File cd = classesDir();
                if (!cd.isDirectory()) return null;
                measureBegin("dex.in"); long m0 = System.currentTimeMillis();
                FpBuilder sb = new FpBuilder();
                for (File f : listFilesRec(cd)) if (f.getName().endsWith(".class"))
                    sb.append(relPath(cd, f)).append(':').appendCachedHash(f).append('|');
                File kc2 = new File(work, "kotlin-classes");
                if (kc2.isDirectory()) for (File f : listFilesRec(kc2)) if (f.getName().endsWith(".class"))
                    sb.append("kc:").append(relPath(kc2, f)).append(':').appendCachedHash(f).append('|');
                for (File l : stLibJars) sb.append("lib:").appendCachedHash(l).append('|');
                sb.append("min:").append(minApi);
                // Sisa dex lama di work/dex (belum ditulis ulang tahap ini) ikut dipertimbangkan: kalau
                // clearDexDir gagal menghapus, dir baru dipakai -> input ini harus berubah agar bukan skip.
                File old = new File(work, "dex");
                File[] ofs = old.listFiles();
                if (ofs != null) for (File f : ofs) if (f.getName().endsWith(".dex"))
                    sb.append("old:").append(f.getName()).append(':').appendCachedHash(f).append('|');
                String r = sb.hash();
                log.log("[time] fp-detail[dex.in]: " + measureEnd("dex.in", System.currentTimeMillis() - m0));
                return r;
            }
            public String outputFp() {
                // Cari dir dex yang BENAR: clearDexDir bisa memindahkan output ke work/dex-<ts> bila
                // sisa dex lama gagal dihapus. Kalau di-hardcode work/dex, cache membaca dir yang salah
                // (kosong) -> selalu dianggap berubah -> D8 jalan tiap build.
                File dd = resolveDexDir();
                if (dd == null) return null;
                measureBegin("dex.out"); long m0 = System.currentTimeMillis();
                FpBuilder sb = new FpBuilder();
                sb.append("dir:").append(dd.getName()).append('|');
                for (File f : listFilesRec(dd)) if (f.getName().endsWith(".dex"))
                    sb.append(f.getName()).append(':').appendCachedHash(f).append('|');
                String r = sb.isEmpty() ? null : sb.hash();
                log.log("[time] fp-detail[dex.out]: " + measureEnd("dex.out", System.currentTimeMillis() - m0));
                return r;
            }
            public void beforeRun(StageRunner r) { hashMemo.clear(); }
            public boolean run() {
                stDexDir = null;                       // dir dex baru ditentukan oleh dexApp() di bawah
                File dexDir = new File(work, "dex");
                dexDir.mkdirs();
                long tDex = System.currentTimeMillis();
                File used = dexApp(dexDir);
                log.log("[time] dex-app(D8): " + (System.currentTimeMillis() - tDex) + " ms");
                if (used == null) { log.problem("[FAIL] dex(D8)"); return false; }
                stDexDir = used;
                long tLib = System.currentTimeMillis();
                // Dedup jar library SEBELUM dex-library: D8 ABORT ("Classpath type already present")
                // bila dua jar menyediakan tipe sama (mis. asm dari Maven + salinan di app/libs/).
                // classpathFor membuang jar yang tipe-nya sudah disediakan jar lebih awal.
                int libCount = dexLibraries(dedupKotlinStdlib(classpathFor(stLibJars, new HashMap<File, java.util.Set<String>>())), stDexDir);
                if (libCount < 0) return false;
                log.log("[time] dex-library: " + (System.currentTimeMillis() - tLib) + " ms (" + libCount + ")");
                return true;
            }
        });

        // 5. package — sudah punya cache sendiri (.pkg-fp), tapi tetap didaftarkan supaya urutannya
        // konsisten & statusnya tampil di konsol. Handler di dalam packageApk() yang menentukan skip.
        // 5b. compileNative (C/C++, plugin) — hanya bila ada sumber di app/src/main/cpp.
        // Mekanismenya di NativeBuild.kt (migrasi Kotlin), pipeline hanya memanggilnya.
        if (!NativeBuild.INSTANCE.sources(projectRoot).isEmpty()) {
            stages.add(new Stage() {
                public String name() { return "compileNative"; }
                public String inputFp() {
                    FpBuilder sb = new FpBuilder();
                    for (File f : NativeBuild.INSTANCE.sources(projectRoot))
                        sb.append(f.getName()).append(':').appendCachedHash(f).append('|');
                    for (File f : NativeBuild.INSTANCE.headers(projectRoot))
                        sb.append(f.getName()).append(':').appendCachedHash(f).append('|');
                    sb.append("api:").append(minApi);
                    sb.append(NativeBuild.INSTANCE.fingerprintExtra(ctx.getFilesDir(), projectRoot));
                    return sb.hash();
                }
                public String outputFp() {
                    File dir = new File(work, "native/jniLibs/arm64-v8a");
                    File[] sos = dir.listFiles((d, n) -> n.endsWith(".so"));
                    if (sos == null || sos.length == 0) return null;
                    FpBuilder sb = new FpBuilder();
                    for (File f : sos) sb.append(f.getName()).append(':').appendCachedHash(f).append('|');
                    return sb.hash();
                }
                public void beforeRun(StageRunner r) { hashMemo.clear(); }
                public boolean run() {
                    return NativeBuild.INSTANCE.compile(ctx.getFilesDir(), projectRoot, work, minApi, log);
                }
            });
        }

        stages.add(new Stage() {
            public String name() { return "package"; }
            // SENG AJA tanpa fingerprint di sini. packageApk() sudah punya cache lengkap (.pkg-fp =
            // inputFp + hash unsigned.apk) yang menghitung input yg sama tapi juga menjaga incremental
            // internalnya. Menambah fingerprint kedua di lapisan Stage berarti menghitung hal yang sama
            // dua kali, DAN mudah salah: .pkg-fp menyimpan hash outApk (hasil sign), bukan unsigned.apk,
            // jadi membandingkannya dengan outputFp stage ini tak pernah cocok -> selalu RUNNING palsu.
            // Karena itu: inputFp/outputFp null -> StageRunner selalu panggil run(), dan packageApk()
            // yang memutuskan skip (dan melaporkan "[package] up-to-date"). Status stage = RUNNING, wajar.
            public String inputFp() { return null; }
            public String outputFp() { return null; }
            public void beforeRun(StageRunner r) { hashMemo.clear(); }
            public boolean run() {
                File pkgApk = new File(work, "unsigned.apk");
                // stDexDir hanya terisi bila stage "dex" MENJALAN. Kalau stage itu UPTODATE, run()-nya
                // tak dipanggil -> stDexDir null. Resolve dari disk: pakai dexDir terbaru yang berisi
                // .dex (work/dex, atau work/dex-<ts> bila penamaan ulang terjadi di clearDexDir).
                File dd = resolveDexDir();
                if (dd == null) { log.problem("[package] tidak ada direktori dex"); return false; }
                long tPkg = System.currentTimeMillis();
                if (!packageApk(dd, pkgApk)) return false;
                log.log("[time] package: " + (System.currentTimeMillis() - tPkg) + " ms");
                return true;
            }
        });

        // 6. sign (apksig).
        stages.add(new Stage() {
            public String name() { return "sign"; }
            public String inputFp() {
                File p = new File(work, "unsigned.apk");
                return p.isFile() ? cachedHash(p) : null;
            }
            public String outputFp() {
                return outApk.exists() ? cachedHash(outApk) : null;
            }
            public void beforeRun(StageRunner r) { hashMemo.clear(); }
            public boolean run() {
                File pkgApk = new File(work, "unsigned.apk");
                long tSign = System.currentTimeMillis();
                boolean ok = runSign(pkgApk, outApk);
                log.log("[time] sign(apksig): " + (System.currentTimeMillis() - tSign) + " ms");
                if (!ok) { log.problem("[FAIL] signing"); return false; }
                return true;
            }
        });

        log.log("[stage] menu: " + stages.size() + " tahap - "
                + "resource | compileJava | dex | package | sign");
        StageRunner runner = new StageRunner(work, log);
        if (!runner.run(stages)) {
            // Build GAGAL — ala CodeAssist TaskExecutorImpl: kegagalan TIDAK menghapus cache apa pun.
            // Di CodeAssist, task yang gagal hanya TIDAK menulis record BuildCache-nya (TaskEngine.kt
            // runTask: TaskResult.Failed -> return tanpa cache.put). Task yang sukses sebelumnya
            // mempertahankan record -> build berikutnya masih UP-TO-DATE, tidak diulang.
            //
            // Yang dibuang di sini HANYA:
            //   1. output.apk — APK lama tidak boleh ditinggal: build berikutnya bisa melihat
            //      output.apk + .fingerprint cocok -> "tidak ada perubahan -> skip", padahal APK itu
            //      hasil build lama/rusak.
            //   2. .fingerprint — kunci skip-total. Ini pasangan output.apk: APK sudah dibuang, jadi
            //      catatan "build sukses dengan fp ini" tidak lagi benar. (Di CodeAssist ini tak perlu
            //      karena tak ada kunci skip-total; skip dilakukan per-task.)
            //   3. .stage-cache/<tahap-yang-gagal>.fp — catatan cache tahap yang gagal saja. Tahap yang
            //      SUDAH sukses sebelum tahap gagal mempertahankan catatannya -> tetap UPTODATE.
            //      Catatan tahap gagal memang tidak ditulis (StageRunner menulis hanya setelah sukses),
            //      jadi kalau ia gagal sebelum menulis, tak ada yang perlu dibuang — delete() aman.
            //
            // SEMUA cache lain DIPERTAHANKAN (inilah bedanya dengan clean-on-failure lama):
            //   - classes/ + class-manifest.txt: syncClassManifest sudah per-file (hash SUMBER, bukan
            //     hash .class). File yang gagal di-ECJ TIDAK masuk catatan sukses -> di-ECJ ulang
            //     build berikutnya; .class basi tidak mungkin lolos. Tidak perlu hapus folder.
            //   - .stage-cache tahap lain: masing-masing divalidasi input+output sendiri.
            //   - dexcache/, kotlin-classes.ic, R.jar, gen/: divalidasi fingerprint-nya sendiri
            //     (.rjar-fp, .gen-fp, .resap-fp) — bila basi otomatis diganti, tanpa hapus manual.
            //   - flat/, user.zip, .userfp, resources.ap_, .resap-fp: hasil stage resource yang sah.
            if (outApk.exists()) outApk.delete();
            if (fpFile.exists()) fpFile.delete();
            String failedStage = runner.failedStage();
            if (failedStage != null) {
                File mark = new File(new File(work, ".stage-cache"),
                        new StageRunner(work, log).sanitizeName(failedStage) + ".fp");
                if (mark.exists()) mark.delete();
                log.problem("[clean] build gagal di \"" + failedStage
                        + "\" -> buang output.apk, .fingerprint, catatan stage itu. Cache lain DIPERTAHANKAN (ala CodeAssist).");
            } else {
                log.problem("[clean] build gagal -> buang output.apk + .fingerprint. Cache lain DIPERTAHANKAN (ala CodeAssist).");
            }
            return false;
        }

        write(fpFile, fp);
        log.log("== APK: " + outApk.getAbsolutePath() + " ==");
        log.log(measureSummary());   // PENGUKURAN: total byte & jumlah file yang di-hash per tahap
        log.log("[time] TOTAL: " + (System.currentTimeMillis() - t0) + " ms");
        return true;
    }

    // ---- isi tiap tahap (dipanggil StageRunner; dipindah apa adanya dari build() lama) ----

    /**
     * Direktori dex yang berisi hasil D8. Dipakai tahap package bila [stDexDir] null (stage dex di-skip,
     * jadi run()-nya tak dipanggil). Pilih yang berisi .dex terbanyak di antara work/dex + work/dex-*.
     */
    private File resolveDexDir() {
        if (stDexDir != null && stDexDir.isDirectory()) return stDexDir;
        File best = null;
        int bestCount = 0;
        File[] sibs = work.listFiles();
        if (sibs != null) {
            for (File d : sibs) {
                if (!d.isDirectory()) continue;
                String n = d.getName();
                if (!n.equals("dex") && !n.startsWith("dex-")) continue;
                File[] fs = d.listFiles();
                int c = 0;
                if (fs != null) for (File f : fs) if (f.getName().endsWith(".dex")) c++;
                if (c > bestCount) { bestCount = c; best = d; }
            }
        }
        return bestCount > 0 ? best : null;
    }

    /** Tahap 1: aapt2 link + ViewBinding -> gen/ (R.java, *Binding.java) + resources.ap_ + R.jar. */
    private boolean stageResource(File resDir, File manifest) {
        File rJavaDir = new File(work, "gen");
        // JANGAN hapus gen/ di sini. Hapusnya dilakukan di compileResources TEPAT sebelum aapt2
        // link sungguhan. Kalau link di-reuse (resource tak berubah) R.java lama di gen/ tetap ada
        // dan dipakai; sebelumnya gen/ dihapus lebih dulu lalu link-reuse early-return tanpa menulis
        // R.java -> gen/ kosong -> stageCompile cuma bertahan pada R.jar lama, sehingga id/string
        // BARU (mis. @+id/bar_pulse, @string/motivation_1) tak ada di R -> "cannot be resolved".
        long tRes = System.currentTimeMillis();
        boolean resOk = resDir.isDirectory()
                ? compileResources(resDir, manifest, rJavaDir)
                : generateR(rJavaDir);
        if (!resOk) { log.problem("[FAIL] resource(aapt2)"); return false; }
        log.log("[time] resource(aapt2): " + (System.currentTimeMillis() - tRes) + " ms");

        // ViewBinding: generate binding dari layout. (Penentuan ViewBinding-interface ada di setup:
        // stLibJars dipakai fingerprint, jadi tak boleh berubah bergantung stage mana yang di-skip.)
        long tVb = System.currentTimeMillis();
        File layoutDir = new File(resDir, "layout");
        if (layoutDir.isDirectory()) {
            int n = new ViewBindingGen(log).generate(layoutDir, rJavaDir, appPkg);
            if (n > 0) log.log("[vb] " + n + " binding di-generate");
        }
        if ((System.currentTimeMillis() - tVb) > 5) log.log("[time] viewbinding: " + (System.currentTimeMillis() - tVb) + " ms");
        return true;
    }

    /** Tahap 2: R.jar (bytecode) + ECJ compile -> classes/ + class-manifest + source-hash. */
    private boolean stageCompile(boolean fullEcj) {
        // Path langsung, BUKAN stRJavaDir: kalau stage "resource" UPTODATE, run()-nya tak dipanggil
        // sehingga stRJavaDir tetap null (pelajaran dari bug stDexDir). gen/ mungkin kosong saat link
        // di-reuse - itu wajar, dan stageCompile sudah menangani gen/ kosong lewat R.jar (.rjar-fp).
        File rJavaDir = new File(work, "gen");
        File classesDir = classesDir();
        classesDir.mkdirs();
        List<File> srcJava = new ArrayList<>();
        collectJava(ProjectConfig.javaDir(root), srcJava);
        List<File> compileOnlyJars = new ArrayList<>();
        List<File> rJavaFiles = new ArrayList<>();
        if (rJavaDir.isDirectory()) collectRFiles(rJavaDir, rJavaFiles);
        if (rJavaDir.isDirectory()) {
            List<File> allGen = new ArrayList<>();
            collectJava(rJavaDir, allGen);
            for (File f : allGen) if (!isRJava(f)) srcJava.add(f);   // Manifest.java / lain-lain tetap di-ECJ
        }
        if (srcJava.isEmpty() && rJavaFiles.isEmpty()) { log.problem("[FAIL] tidak ada source .java"); return false; }

        // R.jar: R.java (app + library) -> bytecode. Dibuat SEBELUM sync class-manifest supaya class R
        // yang datang sebagai bytecode bisa ditandai "keep" (bukan yatim). Cache per-konten.
        File rJar = new File(work, "R.jar");
        File rFpFile = new File(work, ".rjar-fp");
        // Fingerprint WAJIB hash ISI R.java, bukan sekadar jumlah file. Sebelumnya
        // "resFp#count" -> saat resource sama tapi isi R.java beda (field baru,
        // jumlah file sama) R.jar lama dipakai -> ECJ resolve R cacat -> runtime
        // findViewById() null (id tak ada di R.jar). Kini isi ikut di-hash.
        FpBuilder rFpB = new FpBuilder();
        rFpB.append(String.valueOf(lastResFp)).append('#').append(rJavaFiles.size());
        for (File f : rJavaFiles) rFpB.append('#').appendCachedHash(f);
        // Sertakan resources.ap_ yang SEDANG dipakai. Tanpa ini, saat R.java kosong (gen/ dihapus
        // oleh build yang gagal) rFp cuma "lastResFp#0" -> nilainya sama untuk build mana pun yang
        // resource-nya kebetulan ber-fp sama, sehingga R.jar LAMA dipertahankan walau tabel id di
        // resources.ap_ sudah berbeda. Akibatnya R.id di .dex != id di resources.arsc ->
        // findViewById() mengembalikan null -> NullPointerException saat activity dibuka.
        File apForFp = new File(work, "resources.ap_");
        if (rJavaFiles.isEmpty() && apForFp.isFile()) rFpB.append('#').appendCachedHash(apForFp);
        String rFp = rFpB.hash();
        boolean rJarCached = rJar.exists() && rFp.equals(read(rFpFile));
        // === MEKANISME TERBALIK: id null saat TAMBAH maupun HAPUS resource ===
        // Java meng-INLINE `public static final int R.id.X` menjadi LITERAL di bytecode setiap
        // .class yang memakainya. Jadi bila tabel id bergeser (tambah ATAU hapus resource) tetapi
        // .class pemakainya TIDAK dikompilasi ulang, literal id LAMA tetap tertanam -> runtime
        // findViewById(literalLama) -> null -> NPE. Karena itu, setiap kali R BERUBAH, SEMUA
        // sumber WAJIB di-ECJ ulang (bukan hanya yang berubah). rJarCached == false berarti R
        // (R.java atau resources.ap_) berbeda dari build sebelumnya -> paksa fullEcj.
        boolean rChanged = !rJarCached;
        if (rChanged) {
            // Hanya relevan pada jalur inkremental; fullEcj yang sudah true tak perlu diubah.
            if (!fullEcj) log.log("[R] R berubah -> paksa recompile SEMUA sumber (inline R.id)");
            fullEcj = true;
        }
        if (rJavaFiles.isEmpty()) {
            if (!rJar.exists()) {
                log.problem("[R] R.jar tak ada & R.java kosong (link tidak menghasilkan R)");
            } else if (!rJarHasAppR(rJar)) {
                // R.jar ada tapi tak punya class R app -> cacat (mis. sisa build yang
                // gagal di tengah). JANGAN dipakai: ECJ akan resolve id jadi salah/nol
                // dan findViewById() meledak saat runtime.
                log.problem("[R] R.jar cacat (tanpa R app) -> dibuang, jalankan link ulang");
                rJar.delete();
                File ap = new File(work, "resources.ap_");
                if (ap.exists()) ap.delete();   // paksa stage resource mengulang link
                new File(work, ".resap-fp").delete();
                return false;
            } else if (rJarCached) {
                log.log("[R] R.jar dipertahankan (link reuse, " + rJar.length() + " B)");
                // FIX-RJAR-SYNC: fingerprint cocok, TAPI saat gen/ kosong kita tak punya bukti
                // isi R.jar sinkron dengan resources.ap_ sekarang. Skenario nyata yang dilaporkan:
                // build N regenerate resources.ap_ + R.java + R.jar (tambah @+id/wave dll); build N+1
                // menghapus/mengosongkan gen/ (atau terputus setelah link) sehingga rJavaFiles kosong
                // -- lalu cabang ini memakai R.jar warisan TANPA validasi. Bila tabel id di R.jar
                // berbeda dari resources.arsc, R.id literal yang di-INLINE ke dex menunjuk id resource
                // yang di arsc milik tipe/NAMA lain -> findViewById() mengembalikan subclass salah
                // (mis. MaterialTextView) -> ClassCastException saat cast ke custom View.
                // Sinyal termurah & andal: mtime. R.jar HARUS dibangun setelah resources.ap_ terakhir
                // ditulis. Bila lebih tua, R.jar tak pernah melihat tabel id resources.ap_ yang kini
                // dipakai -> tolak, paksa link ulang (stageResource menulis R.java baru, build berikut
                // membangun R.jar yang benar).
                File apSync = new File(work, "resources.ap_");
                // Sinyal 1: mtime.
                if (apSync.isFile() && rJar.lastModified() < apSync.lastModified()) {
                    log.problem("[R] R.jar lebih tua dari resources.ap_ (gen/ kosong) -> paksa link ulang");
                    rJar.delete();
                    if (apSync.exists()) apSync.delete();
                    new File(work, ".resap-fp").delete();
                    new File(work, ".rjar-fp").delete();
                    new File(work, ".rjar-ap-fp").delete();
                    new File(work, ".rjar-rjava-fp").delete();
                    return false;
                }
                // Sinyal 2 (kuat): penanda isi resources.ap_ saat R.jar dibangun. Bila sekarang
                // berbeda -> R.jar tak pernah melihat tabel id arsc yang kini dipakai.
                String apMadeFor = read(rjarApFpFile());
                String apNowMd5 = apSync.isFile() ? Util.md5(apSync) : null;
                if (apMadeFor != null && apNowMd5 != null && !apMadeFor.equals(apNowMd5)) {
                    log.problem("[R] R.jar dibuat utk resources.ap_ lain (gen/ kosong) -> paksa link ulang");
                    rJar.delete();
                    if (apSync.exists()) apSync.delete();
                    new File(work, ".resap-fp").delete();
                    new File(work, ".rjar-fp").delete();
                    new File(work, ".rjar-ap-fp").delete();
                    new File(work, ".rjar-rjava-fp").delete();
                    return false;
                }
            } else {
                // R.java kosong TAPI R.jar tak cocok dengan resources.ap_ sekarang (tabel id
                // bisa beda) -> R.jar tak layak dipakai. Paksa link ulang agar R.java terisi lagi;
                // stageResource akan menulis R.java baru, lalu build berikutnya membuat R.jar benar.
                log.problem("[R] R.jar tak cocok resources.ap_ -> paksa link ulang");
                rJar.delete();
                File ap = new File(work, "resources.ap_");
                if (ap.exists()) ap.delete();
                new File(work, ".resap-fp").delete();
                return false;
            }
        } else if (!rJarCached) {
            long tR = System.currentTimeMillis();
            try {
                int rc = RBytecode.writeJar(rJavaFiles, rJar);
                // FIX-RJAR-SYNC: ikat R.jar ke resources.ap_ yang sedang dipakai. Apa pun
                // yang terjadi pada gen/ (dihapus/terputus), penanda ini memberi bukti
                // APA resources.ap_ saat R.jar lahir -- dipakai sebagai jaring di cabang
                // gen/-kosong di atas.
                {
                    File apNow = new File(work, "resources.ap_");
                    String apNowMd5W = apNow.isFile() ? Util.md5(apNow) : null;
                    if (apNowMd5W != null) write(rjarApFpFile(), apNowMd5W);
                }
                // Catat juga sidik ISI R.java yang melahirkan R.jar ini, agar jalur Kotlin (yang
                // menilai basi lewat sidik isi, bukan mtime resources.ap_) konsisten dgn R.jar di sini.
                String rjavaSig = rJavaContentHash(new File(work, "gen"));
                if (!"-".equals(rjavaSig)) write(rjarRJavaFpFile(), rjavaSig);
                log.log("[R] R.jar: " + rc + " class dari " + rJavaFiles.size() + " R.java");
                write(rFpFile, rFp);
            } catch (Throwable t) {
                log.problem("[FAIL] R.jar: " + t.getMessage());
                return false;
            }
            log.log("[time] R.jar: " + (System.currentTimeMillis() - tR) + " ms");
        } else {
            log.log("[R] R.jar cache (R tak berubah)");
        }
        java.util.Set<String> rKeepKeys = new java.util.HashSet<>();
        if (rJar.exists()) {
            // R.jar hanya untuk CLASSPATH ECJ, BUKAN untuk dex-library: class-nya di-ekstrak ke classes/.
            compileOnlyJars.add(rJar);
            rKeepKeys = rJarClassKeys(rJar);
        }

        File classManifest = new File(work, "class-manifest.txt");
        java.util.Set<String> changedRel = syncClassManifest(srcJava, classesDir, classManifest, rKeepKeys);
        classesDir = classesDir();
        classesDir.mkdirs();

        // Ekstrak R.class ke classes/ SEBELUM ECJ. Sebelumnya ini dilakukan SESUDAH ECJ, sehingga
        // pada compile inkremental ECJ membaca R$id/R$string LAMA dari classes/ (basi) dan menganggap
        // id/string yang baru ditambahkan ke layout "cannot be resolved" - walau R.jar/R.java sudah
        // benar. Menaruhnya di depan memastikan classpath ECJ selalu memuat R terbaru.
        if (rJar.exists()) {
            // DEXRES-V1: lewati ekstraksi bila R.jar tak berubah (md5 isi sama dgn sentinel) dan
            // set hasil ekstraksi sebelumnya utuh (semua file ada dgn ukuran persis). Dulu 510
            // class R diekstrak ulang tiap compileJava run walau R tak berubah. Keraguan apa pun
            // (sentinel hilang/beda, file hilang/ukuran beda, classesDir berganti) -> ekstrak
            // penuh seperti semula. Sentinel ditulis hanya sesudah ekstraksi sukses.
            int rx = rExtractIntactCount(rJar, classesDir);
            if (rx > 0) {
                log.log("[R] ekstrak R di-skip (R.jar tak berubah, " + rx + " class utuh)");
            } else {
                rx = extractClasses(rJar, classesDir);
                if (rx == 0) { log.problem("[R] R.jar tak berisi class"); return false; }
                log.log("[R] ekstrak " + rx + " class R ke classes/ (sebelum ECJ)");
                writeRExtractSentinel(rJar, classesDir, rx);
                // classes/ ditulis di luar ECJ -> outputFp stage ini tidak boleh memakai nilai lama.
                artifactsTouched = true;
            }
        }
        File srcHashFile = new File(work, "source-hash.txt");
        long tEcj = System.currentTimeMillis();
        // Catatan manifest DITULIS HANYA SETELAH compile SUKSES (ala CodeAssist TaskEngine: record
        // cache task gagal tidak pernah ditulis). Dulu syncClassManifest menulis manifest SEBELUM
        // ECJ: file yang gagal compile tercatat "sudah beres" padahal .class-nya tidak ada —
        // build berikutnya melihat hash sumber SAMA dgn catatan -> "tidak berubah" -> TIDAK di-ECJ
        // ulang -> .class hilang dari classes/ -> NoClassDefFoundError saat app jalan.
        // Sekarang: bila ECJ gagal, manifest tetap memuat hash LAMA -> file gagal tetap "changed"
        // -> di-ECJ ulang build berikutnya; file yang sukses tetap tercatat (inkremental).
        java.util.function.Supplier<Boolean> writeManifestAfterSuccess = () -> {
            // FP-PAR-V1: hash sumber paralel, urutan baris manifest persis srcJava.
            List<String> hashes = fpHashes(srcJava);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < srcJava.size(); i++)
                sb.append(sourceRel(srcJava.get(i), root)).append('\t').append(hashes.get(i)).append('\n');
            write(classManifest, sb.toString());
            return true;
        };
        if (fullEcj) {
            stEcjRan = true;   // outputFp stage ini WAJIB hitung ulang .class
            if (!runEcj(srcJava, classesDir, stLibJars, compileOnlyJars)) return false;
            writeManifestAfterSuccess.get();
            writeSourceHashes(srcJava, srcHashFile);
        } else {
            List<File> changed = new ArrayList<>();
            for (File f : srcJava) if (changedRel.contains(sourceRel(f, root))) changed.add(f);
            if (changed.isEmpty()) {
                log.log("[ECJ] tidak ada file berubah (compile di-skip)");
                // Compile di-skip: catat sumber SEKARANG (semua sudah ter-compile dari build lama).
                writeManifestAfterSuccess.get();
            } else {
                log.log("[ECJ] compile " + changed.size() + " dari " + srcJava.size() + " file berubah");
                stEcjRan = true;
                if (!runEcj(changed, classesDir, stLibJars, compileOnlyJars)) return false;
                writeManifestAfterSuccess.get();
                writeSourceHashes(srcJava, srcHashFile);
            }
        }
        log.log("[time] ecj(compile): " + (System.currentTimeMillis() - tEcj) + " ms");

        // Pastikan R.class ikut ke classes/ (jalur dex app). Sudah diekstrak sebelum ECJ; ulangi
        // sebagai pemeriksaan: bila R.jar ada tapi classes/ tetap kosong, itu tanda kerusakan.
        if (rJar.exists() && countClassesIn(classesDir) == 0) {
            log.problem("[R] classes/ kosong setelah kompilasi - periksa R.jar");
            return false;
        }
        return true;
    }

    // ---- aapt2 ----
    /** Ekstensi file res yang SAH untuk aapt2. Selain ini (mis. .bak, .orig, ~, .bak-header)
     *  diabaikan: aapt2 `compile --dir` menelan SEMUA file apa pun namanya, sehingga
     *  `activity_main.xml.bak-header` ikut jadi entri res/layout/activity_main.xml.xml.bak-header
     *  di APK (dead weight + menambah ketidakstabilan cache). */
    private static boolean isResFile(String name) {
        if (name.startsWith(".")) return false;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (n.endsWith("~") || n.endsWith(".bak") || n.endsWith(".orig") || n.contains(".bak-")
                || n.endsWith(".tmp") || n.endsWith(".swp")) return false;
        return n.endsWith(".xml") || n.endsWith(".png") || n.endsWith(".webp")
                || n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".gif")
                || n.endsWith(".9.png") || n.endsWith(".svg") || n.endsWith(".json")
                || n.endsWith(".txt") || n.endsWith(".ttf") || n.endsWith(".otf");
    }

    /** Salin pohon res ke [dst] hanya untuk file res yang sah. Return jumlah file disalin,
     *  atau -1 bila tak ada yang disalin (pemanggil pakai resDir asli sebagai fallback). */
    private int stageResDir(File src, File dst) {
        int n = 0;
        java.util.ArrayDeque<File> q = new java.util.ArrayDeque<>();
        q.add(src);
        while (!q.isEmpty()) {
            File d = q.poll();
            File[] ch = d.listFiles();
            if (ch == null) continue;
            for (File f : ch) {
                if (f.isDirectory()) { q.add(f); continue; }
                if (!isResFile(f.getName())) {
                    log.log("[res] lewati non-res: " + f.getName());
                    continue;
                }
                String rel = relPath(src, f);
                File out = new File(dst, rel);
                try {
                    out.getParentFile().mkdirs();
                    Util.copyFile(f, out);
                    n++;
                } catch (Exception e) {
                    log.problem("[res] gagal salin " + rel + ": " + e.getMessage());
                }
            }
        }
        return n == 0 ? -1 : n;
    }

    private boolean compileResources(File resDir, File manifest, File rJavaDir) {
        File aapt2 = tc.aapt2();
        if (!aapt2.exists()) { log.problem("aapt2 tidak ada"); return false; }
        File flat = new File(work, "flat"); flat.mkdirs();
        ProcessRunner pr = new ProcessRunner(log, work);

        // --- SATU merged (ResMerger) SEMUA library + user (-R). ResMerger UNION declare-styleable yg
        //     sama-nama antar library (SearchView appcompat vs material) -> child digabung -> semua attr
        //     ada, style tiap library resolve, tak "conflicting". + extra-packages utk R library. ---
        File rflatRoot = new File(ctx.getFilesDir(), "resflat");
        rflatRoot.mkdirs();
        java.util.List<String[]> libs = collectLibraryRes();
        java.util.List<File> libResDirs = new ArrayList<>();
        // Daftar package untuk --extra-packages, EXACT-match (bukan substring).
        // Bug lama: extraPkgs.toString().contains(p) -> "androidx.lifecycle.runtime" dianggap
        // sudah ada karena "androidx.lifecycle.runtime.compose" memuat prefix itu -> namespace
        // androidx.lifecycle.runtime TAK pernah masuk --extra-packages -> aapt2 tak generate
        // R$id utk paket itu -> NoClassDefFoundError <ns>.R$id saat runtime.
        final java.util.List<String> extraPkgList = new ArrayList<>();
        int withRes = 0;
        for (String[] lr : libs) {
            String resAbs = lr[0];
            if (resAbs == null) continue;
            File rd = new File(resAbs);
            if (rd.listFiles() == null || rd.listFiles().length == 0) continue;
            withRes++;
            libResDirs.add(rd);
            String p = lr[1];
            addExact(extraPkgList, p);
        }
        // AAR lokal: package dari AndroidManifest-nya supaya aapt2 --extra-packages bikin R.java
        // untuk resource-nya (kalau tidak, kode yang memakai R AAR lokal tak compile).
        int localRes = 0;
        for (File rd : localAarResDirs) {
            if (rd.listFiles() == null || rd.listFiles().length == 0) continue;
            localRes++;
            String pkg = localAarPackage(rd);   // AAR sudah diekstrak: manifest = file biasa
            addExact(extraPkgList, pkg);
        }
        if (localRes > 0) log.log("[res] merge " + localRes + " AAR lokal res");
        if (withRes > 0) log.log("[res] merge " + withRes + " AAR library res");
        // URUTAN DETERMINISTIK: ResMerger memberi "source belakangan menang" untuk nama resource yang sama
        // (mis. dua AAR sama-sama punya ic_/bg_). Urutan `libResDirs` berasal dari urutan resolve library,
        // yang bisa beda antara cache libraries.json dan resolve ulang -> pemenang berganti tiap build ->
        // icon launcher/drawable TERTUKAR. Sort by path supaya pemenang selalu sama. extraPkgs ikut urut ini.
        for (File lr : localAarResDirs) libResDirs.add(lr);
        if (libResDirs.size() > 1) {
            java.util.Collections.sort(libResDirs, java.util.Comparator.comparing(File::getAbsolutePath));
            // Bangun ULANG extraPkgs mengikuti urutan libResDirs yang sudah di-sort. Blok ini HARUS
            // ikut menyertakan AAR lokal (localAarResDirs) — kalau hanya `libs` (Maven), R utk namespace
            // AAR lokal tak digenerate aapt2 -> NoClassDefFoundError com.termux.view.R$drawable.
            extraPkgList.clear();
            for (String[] lr : libs) {
                String resAbs = lr[0];
                if (resAbs == null) continue;
                File rd = new File(resAbs);
                if (rd.listFiles() == null || rd.listFiles().length == 0) continue;
                String p = lr[1];
                addExact(extraPkgList, p);
            }
            for (File rd : localAarResDirs) {
                if (rd.listFiles() == null || rd.listFiles().length == 0) continue;
                String p = localAarPackage(rd);
                addExact(extraPkgList, p);
            }
        }
        File libZip = null;
        String libResFp = null;   // fingerprint libResDirs — dihitung SEKALI, dipakai utk kunci resflat & fpRes
        if (!libResDirs.isEmpty()) {
            libResFp = dirFingerprint(libResDirs);
            StringBuilder hb = new StringBuilder("_all@").append(RES_MERGE_VERSION);
            for (File d : libResDirs) hb.append(':').append(dirFingerprint(java.util.Collections.singletonList(d)));
            String key = Util.hashString(hb.toString());
            File libDir = new File(rflatRoot, key);
            File merged = new File(libDir, "merged");
            libZip = new File(libDir, "lib.zip");
            // Sentinel berisi BUKTI, bukan tanda "pernah jadi" (tiru DexArchives.bucketVerified):
            // format versi + jumlah file merged + jumlah entri lib.zip. Kalau salah satu terpotong
            // (build dibatalkan, hapus sebagian), angkanya tak cocok -> merge & compile ulang. Tanpa
            // ini, folder korup dianggap valid selamanya -> aapt2 link pakai resource cacat.
            File doneMark = new File(libDir, ".merged-ok");
            boolean cacheOk = merged.isDirectory() && libZip.exists() && sentinelMatches(doneMark, merged, libZip);
            if (!cacheOk) {
                ResMerger.merge(libResDirs, merged);
                // Compile ke file BARU lalu ganti atomic (lihat catatan di blok user res): aapt2 `compile -o`
                // MENAMBAH entri ke zip yang masih ada, jadi lib.zip lama + baru bisa bercampur -> entri
                // resource ganda -> aapt2 link pilih yang salah -> icon/string lama ikut ke APK.
                File tmpZip = new File(libDir, "lib.zip.new-" + System.nanoTime());
                if (tmpZip.exists()) tmpZip.delete();
                List<String> cc = new ArrayList<>();
                cc.add(aapt2.getAbsolutePath()); cc.add("compile"); cc.add("--dir");
                cc.add(merged.getAbsolutePath()); cc.add("-o"); cc.add(tmpZip.getAbsolutePath());
                if (!pr.run(cc, "aapt2 compile lib")) { tmpZip.delete(); return false; }
                if (!tmpZip.isFile() || tmpZip.length() == 0) {
                    log.problem("[res] aapt2 compile lib tak menghasilkan zip");
                    tmpZip.delete(); return false;
                }
                try {
                    java.nio.file.Files.move(tmpZip.toPath(), libZip.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception mv) {
                    libZip.delete();
                    if (!tmpZip.renameTo(libZip)) {
                        log.problem("[res] gagal pasang lib.zip baru: " + mv.getMessage());
                        tmpZip.delete(); return false;
                    }
                }
                writeSentinel(doneMark, merged, libZip);
            }
        }

        // --- USER res (sering berubah) -> compiled zip kecil, cache per-proyek. ---
        boolean hasUser = resDir != null && resDir.isDirectory();
        String userResFp = hasUser ? dirFingerprint(java.util.Collections.singletonList(resDir)) : null;
        File userZip = new File(flat, "user.zip");
        if (hasUser) {
            String fpu = userResFp;
            File fpuf = new File(work, ".userfp");
            String prevU = read(fpuf);
            long tCompileUser = System.currentTimeMillis();   // DEXRES-V1: rincian waktu resource
            if (prevU != null && prevU.equals(fpu) && userZip.exists()) {
                log.log("[time] res compile user: 0 ms (cache)");
            } else {
                // Compile ke file BARU lalu ganti (atomic). JANGAN `aapt2 compile -o userZip` langsung:
                // aapt2 MENAMBAH entri ke zip tujuan bila file itu masih ada, dan delete di FUSE/ART bisa
                // gagal senyap -> zip berisi entri LAMA + BARU dengan nama sama (mis. values_strings.arsc.flat
                // memuat string lama & baru; ic_* memuat dua path). aapt2 link lalu memilih salah satu ->
                // string/icon lama muncul walau sumber sudah diubah.
                File tmpZip = new File(flat, "user.zip.new-" + System.nanoTime());
                if (tmpZip.exists()) tmpZip.delete();
                // Staging: res disalin dulu ke dir bersih (tanpa file non-res seperti .bak-header),
                // karena aapt2 `compile --dir` menelan semua file apa pun ekstensinya.
                File resStage = new File(work, "res-stage");
                deleteRecursive(resStage);
                resStage.mkdirs();
                int staged = stageResDir(resDir, resStage);
                File compileDir = staged > 0 ? resStage : resDir;
                List<String> cc = new ArrayList<>();
                cc.add(aapt2.getAbsolutePath()); cc.add("compile"); cc.add("--dir");
                cc.add(compileDir.getAbsolutePath()); cc.add("-o"); cc.add(tmpZip.getAbsolutePath());
                boolean okc = pr.run(cc, "aapt2 compile user");
                if (!okc) {
                    tmpZip.delete();
                    // Buang zip + penanda lama: kalau tidak, .userfp lama masih "cocok" pada build
                    // berikutnya bila fingerprint sempat sama (mtime FUSE basi), sehingga user.zip
                    // basi ter-link dan id/string baru tak masuk resources.arsc.
                    userZip.delete();
                    if (fpuf.exists()) fpuf.delete();
                    log.problem("[res] aapt2 compile user GAGAL -> user.zip + .userfp dibuang");
                    return false;
                }
                // Pastikan kompilasi menghasilkan zip BARU & utuh, lalu ganti userZip secara atomic.
                if (!tmpZip.isFile() || tmpZip.length() == 0) {
                    log.problem("[res] aapt2 compile user tak menghasilkan zip");
                    tmpZip.delete(); userZip.delete();
                    if (fpuf.exists()) fpuf.delete();
                    return false;
                }
                try {
                    java.nio.file.Files.move(tmpZip.toPath(), userZip.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception mv) {
                    // Storage tanpa atomic move: hapus tujuan dulu lalu move; gagal -> berhenti (jangan pakai zip ragu).
                    userZip.delete();
                    if (!tmpZip.renameTo(userZip)) {
                        log.problem("[res] gagal pasang user.zip baru: " + mv.getMessage());
                        tmpZip.delete(); return false;
                    }
                }
                write(fpuf, fpu);
                log.log("[time] res compile user: " + (System.currentTimeMillis() - tCompileUser) + " ms");
            }
        }
        if (libZip == null && !hasUser) { log.problem("tidak ada resource utk di-link"); return false; }

        // cache LINK: bila fingerprint resource (lib+user+manifest+config) SAMA dgn build sblmnya,
        // reuse resources.ap_ + R.java di gen (aapt2 link ~5s utk 26 library di-skip; sumber tak berubah
        // -> hasil arsc/R identik). Beda -> link & simpan fp.
        StringBuilder fpb = new StringBuilder();
        if (libResFp != null) fpb.append(libResFp);
        if (hasUser) fpb.append(':').append(userResFp);
        fpb.append(':').append(minApi).append(':').append(cfg.packageName)
           .append(':').append(cfg.versionCode).append(':').append(cfg.versionName);
        if (manifest.exists()) fpb.append(':').append(Util.md5(manifest));
        String fpRes = Util.hashString(fpb.toString());
        File apFpFile = new File(work, ".resap-fp");
        File ap_ = new File(work, "resources.ap_");
        // R.jar (bytecode 3MB, bukan 55MB R.java) + fp disimpan; bila fingerprint resource sama,
        // link DI-SKIP dan R.jar dipakai ulang (aapt2 link ~9.6-11.8s dihemat). TAPI gen/R.java harus
        // tetap ada agar stageCompile tak jatuh ke R.jar lama saat ada id/string baru: karena itu gen/
        // TIDAK dihapus di awal stage (lihat stageResource) melainkan tepat sebelum link di bawah, dan
        // bila gen/ ternyata kosong saat reuse, link sengaja dijalankan ulang.
        if (ap_.exists() && fpRes.equals(read(apFpFile))) {
            lastResFp = fpRes;
            // Jaring KEDUA (selain outputFp yang kini ikut hash gen/): pastikan gen/ punya R.java
            // DAN ia TIDAK LEBIH TUA dari resources.ap_. Kalau gen/R.java lebih tua, berarti gen/
            // ketinggalan (mis. build sebelumnya terputus setelah link, atau gen/ dibersihkan) ->
            // R.jar akan dibangun dari R.java basi -> id baru hilang -> FC. Paksa link ulang.
            if (!hasAnyRJava(rJavaDir)) {
                log.log("[res] link reuse DIBATALKAN (gen/R.java hilang) -> link ulang");
            } else if (newestMtime(rJavaDir) > 0 && newestMtime(rJavaDir) < ap_.lastModified()) {
                log.log("[res] link reuse DIBATALKAN (gen/ lebih tua dari resources.ap_) -> link ulang");
            } else {
                log.log("[res] link reuse (resource tak berubah)");
                log.log("[time] res link: 0 ms (reuse)");
                return true;
            }
        }

        // --- LINK SATU: library merged + user (-R); extra-packages -> R tiap package library. ---
        // Hapus gen/ hanya SEKARANG, saat link benar-benar akan dijalankan (aapt2 --java akan
        // menulis ulang R.java). Kalau dihapus di awal stage, jalur link-reuse kehilangan R.java.
        if (rJavaDir.isDirectory()) deleteRecursive(rJavaDir);
        rJavaDir.mkdirs();
        // Link ke file BARU, bukan langsung ke resources.ap_. Sama alasannya dengan user.zip: bila
        // aapt2 gagal di tengah (resource user bermasalah) ia bisa meninggalkan resources.ap_ setengah
        // jadi, sementara .resap-fp lama masih cocok -> build berikutnya "link reuse" memakai arsc cacat
        // (id tak lengkap -> findViewById null saat runtime). Ganti atomic hanya setelah link sukses.
        File apTmp = new File(work, "resources.ap_.new-" + System.nanoTime());
        if (apTmp.exists()) apTmp.delete();
        List<String> lc = new ArrayList<>();
        lc.add(aapt2.getAbsolutePath()); lc.add("link"); lc.add("-o"); lc.add(apTmp.getAbsolutePath());
        lc.add("-I"); lc.add(tc.androidJar().getAbsolutePath());
        lc.add("--manifest"); lc.add(manifest.getAbsolutePath());
        lc.add("--java"); lc.add(rJavaDir.getAbsolutePath());
        if (cfg.packageName != null && !cfg.packageName.isEmpty()) { lc.add("--custom-package"); lc.add(cfg.packageName); }
        if (!extraPkgList.isEmpty()) { lc.add("--extra-packages"); lc.add(String.join(":", extraPkgList)); }
        lc.add("--min-sdk-version"); lc.add(String.valueOf(minApi));
        lc.add("--target-sdk-version"); lc.add(String.valueOf(cfg.targetSdk));
        lc.add("--version-code"); lc.add(String.valueOf(cfg.versionCode));
        lc.add("--version-name"); lc.add(cfg.versionName);
        lc.add("--auto-add-overlay");
        if (libZip != null) lc.add(libZip.getAbsolutePath());
        if (hasUser) { lc.add("-R"); lc.add(userZip.getAbsolutePath()); }
        // DEXRES-V1: --stable-ids menjaga id resource tetap antar-build. Tanpa ini, tambah/hapus
        // satu resource bisa menggeser tabel id -> R.java/R.jar berubah -> konteks Kotlin berubah
        // -> FULL Kotlin + ECJ penuh, padahal yang berubah cuma resource. Link-nya sendiri tetap
        // penuh (tak diklaim lebih cepat); yang dipotong adalah cascade sesudahnya. File ids hanya
        // diganti SETELAH link sukses dan resources.ap_ terpasang, pola atomic yang sama.
        File stableIds = new File(work, "stable-ids.txt");
        File stableIdsNew = new File(work, "stable-ids.txt.new");
        if (stableIdsNew.exists()) stableIdsNew.delete();
        boolean hadStableIds = stableIds.isFile() && stableIds.length() > 0;
        List<String> lcIds = new ArrayList<>(lc);
        if (hadStableIds) { lcIds.add("--stable-ids"); lcIds.add(stableIds.getAbsolutePath()); }
        lcIds.add("--emit-ids"); lcIds.add(stableIdsNew.getAbsolutePath());
        log.log("[res] link: lib-merged + user(-R), extra-packages=" + String.join(":", extraPkgList)
                + ", stable-ids=" + (hadStableIds ? "ada" : "baru"));
        long tLink = System.currentTimeMillis();   // DEXRES-V1: rincian waktu resource
        boolean ok = pr.run(lcIds, "aapt2 link");
        if (!ok && hadStableIds) {
            // File ids bisa basi/korup (mis. resource dihapus massal, format tak cocok). Buang ids,
            // bersihkan gen/ + apTmp dari percobaan gagal, ulangi SEKALI tanpa --stable-ids tapi
            // tetap --emit-ids supaya ids segar tercatat untuk build berikut. Bila ini pun gagal,
            // jalur kegagalan existing di bawah yang berlaku (ap_ + .resap-fp dibuang).
            log.problem("[res] aapt2 link dgn stable-ids GAGAL -> buang stable-ids, ulangi link tanpa stable-ids");
            stableIds.delete();
            stableIdsNew.delete();
            apTmp.delete();
            if (rJavaDir.isDirectory()) deleteRecursive(rJavaDir);
            rJavaDir.mkdirs();
            apTmp = new File(work, "resources.ap_.new-" + System.nanoTime());
            List<String> lcRetry = new ArrayList<>(lc);
            lcRetry.set(3, apTmp.getAbsolutePath());   // lc[3] = nilai -o
            lcRetry.add("--emit-ids"); lcRetry.add(stableIdsNew.getAbsolutePath());
            ok = pr.run(lcRetry, "aapt2 link (tanpa stable-ids)");
        }
        log.log("[time] res link: " + (System.currentTimeMillis() - tLink) + " ms");
        if (!ok) {
            stableIdsNew.delete();
            apTmp.delete();
            // Buang hasil link lama + penandanya: kalau tidak, build berikutnya bisa "link reuse"
            // memakai resources.ap_ dari build yang berbeda/tak sinkron dengan resource sekarang.
            if (ap_.exists()) ap_.delete();
            if (apFpFile.exists()) apFpFile.delete();
            log.problem("[res] aapt2 link GAGAL -> resources.ap_ + .resap-fp dibuang (link ulang build berikutnya)");
            return false;
        }
        if (!apTmp.isFile() || apTmp.length() == 0) {
            log.problem("[res] aapt2 link tak menghasilkan resources.ap_");
            apTmp.delete(); ap_.delete(); apFpFile.delete();
            // DEXRES-V1: link "sukses" tanpa output = ids patut dicurigai; buang sekalian supaya
            // build berikut emit segar, bukan loop memakai ids yang sama.
            stableIdsNew.delete(); stableIds.delete();
            return false;
        }
        try {
            java.nio.file.Files.move(apTmp.toPath(), ap_.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception mv) {
            ap_.delete();
            if (!apTmp.renameTo(ap_)) {
                log.problem("[res] gagal pasang resources.ap_ baru: " + mv.getMessage());
                apTmp.delete(); apFpFile.delete();
                stableIdsNew.delete();   // DEXRES-V1: ids baru milik ap_ yang gagal terpasang
                return false;
            }
        }
        // DEXRES-V1: resources.ap_ baru sudah terpasang -> ids hasil emit link ini jadi ids resmi.
        // Bila emit tak menghasilkan file / gagal dipasang, buang ids lama sekalian: ids basi yang
        // tak mencatat resource baru lebih berbahaya (id bisa bergeser diam-diam build berikut)
        // daripada satu cascade FULL karena emit segar.
        if (stableIdsNew.isFile() && stableIdsNew.length() > 0) {
            boolean idsInstalled = false;
            try {
                java.nio.file.Files.move(stableIdsNew.toPath(), stableIds.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                idsInstalled = true;
            } catch (Exception mv) {
                stableIds.delete();
                idsInstalled = stableIdsNew.renameTo(stableIds);
            }
            if (!idsInstalled) {
                log.problem("[res] gagal pasang stable-ids baru -> ids dibuang (emit segar build berikut)");
                stableIds.delete(); stableIdsNew.delete();
            }
        } else {
            if (hadStableIds) log.problem("[res] link tak menghasilkan stable-ids baru -> ids lama dibuang (emit segar build berikut)");
            stableIds.delete(); stableIdsNew.delete();
        }
        write(apFpFile, fpRes); lastResFp = fpRes;
        // Catat fingerprint resource pada saat gen/R.java DITULIS. Dipakai [shouldDiscardGen] saat
        // build gagal: gen/ hanya boleh dibuang bila resource sudah berubah sejak R.java dibuat.
        write(genFpFile(), fpRes);
        return true;
    }

    /** File penanda fingerprint resource saat gen/R.java terakhir ditulis. */
    private File genFpFile() { return new File(work, ".gen-fp"); }

    /** FIX-RJAR-SYNC: md5 resources.ap_ saat R.jar terakhir dibangun. Dipakai sebagai bukti
     *  R.jar sinkron dengan tabel id arsc, terlepas dari mtime & nasib gen/. */
    private File rjarApFpFile() { return new File(work, ".rjar-ap-fp"); }

    /**
     * SIDIK ISI R.java (relPath+isi, sorted) di gen/ - satu-satunya sumber yang mengubah bytecode
     * R.jar. Dipakai jalur Kotlin: R.jar hanya perlu dibangun ulang bila ISI R.java berubah, BUKAN
     * saat resources.ap_ di-regen tanpa menggeser tabel id (edit nilai string/warna). Dengan mtime
     * resources.ap_, tiap edit nilai memaksa rebuild R.jar + ctx Kotlin (rjarContent) baru -
     * recompile Kotlin+Java penuh walau tabel id sama. "-" bila gen/ kosong / tak ada R.java.
     */
    private String rJavaContentHash(File rJavaDir) {
        if (rJavaDir == null || !rJavaDir.isDirectory()) return "-";
        java.util.List<File> rf = new java.util.ArrayList<File>();
        collectRFiles(rJavaDir, rf);
        if (rf.isEmpty()) return "-";
        FpBuilder sb = new FpBuilder();
        for (File f : rf) sb.append(relPath(rJavaDir, f)).append(':').appendCachedHash(f).append('|');
        return sb.hash();
    }

    /** Sidik isi R.java yang menghasilkan R.jar saat terakhir dibangun (pasangan rjarApFpFile). */
    private File rjarRJavaFpFile() { return new File(work, ".rjar-rjava-fp"); }

    /**
     * Bolehkah gen/ (R.java) dibuang setelah build GAGAL?
     *
     * <p>Ya HANYA bila resource sudah berubah sejak R.java terakhir ditulis — ketika itu gen/ memang basi
     * (id/string baru belum ada) dan MEMPERTAHANKANNYA akan membuat build berikutnya memakai R.jar lama
     * -> {@code R.id.xxx} salah/tak ada -> FC saat APK dipasang.
     *
     * <p>Bila resource TIDAK berubah, gen/R.java masih persis sah seperti saat ia dibuat, dan build gagal
     * di tahap LAIN (compileJava/dex/package) sama sekali tak menua-kannya. Membuangnya hanya memaksa aapt2
     * link ulang (~10 s) tanpa manfaat. Ini yang dilakukan CodeAssist: output task yang valid TIDAK
     * dihapus saat task lain gagal (lihat GenerateRJarTask: rJar hanyalah input/output task biasa).
     *
     * <p>Aman: syaratnya identik dengan jalur "link reuse" di atas (fpRes == .resap-fp), jadi gen/ yang
     * dipertahankan tak pernah lebih basi dari resources.ap_ yang juga dipertahankan.
     */
    private boolean shouldDiscardGen(String fpRes) {
        if (!hasAnyRJava(new File(work, "gen"))) return true;   // gen/ hilang/kosong -> tak ada gunanya disimpan
        String madeFor = read(genFpFile());
        if (madeFor == null) return true;                       // tak tahu dibuat utk resource apa -> buang (konservatif)
        if (!fpRes.equals(madeFor)) return true;                // resource berubah -> basi -> WAJIB buang
        return false;                                           // masih cocok -> pertahankan
    }

    /** Scan rekursif utk 'declare-styleable name="SearchView"' di semua file di dir; catat ke rep. */
    private static void scanSearchView(File dir, StringBuilder rep) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) { scanSearchView(f, rep); continue; }
            if (!f.getName().endsWith(".xml")) continue;
            String t;
            try { t = new String(Util.readBytes(f), "UTF-8"); }
            catch (Exception e) { continue; }
            String[] lines = t.split("\n", -1);
            int cnt = 0;
            for (int i = 0; i < lines.length; i++) {
                if (lines[i].contains("declare-styleable name=\"SearchView\"")) {
                    rep.append(f.getAbsolutePath()).append(":").append(i + 1).append("\n");
                    cnt++;
                }
            }
            rep.append("  [").append(f.getName()).append("] SearchView x").append(cnt).append("\n");
        }
    }

    /** Fingerprint isi daftar dir res (path + length + mtime) — utk cache merge/compile. */
    private String dirFingerprint(List<File> dirs) {
        FpBuilder sb = new FpBuilder();
        for (File d : dirs) addFp(d, sb);
        return sb.hash();
    }

    /** Sentinel isi dir res library: jumlah file + total byte. Berubah bila ekstraksi terpotong. */
    private static String resSentinel(File resDir) {
        if (resDir == null || !resDir.isDirectory()) return "0:0";
        long count = 0, bytes = 0;
        java.util.ArrayDeque<File> q = new java.util.ArrayDeque<>();
        q.add(resDir);
        while (!q.isEmpty()) {
            File[] ch = q.poll().listFiles();
            if (ch == null) continue;
            for (File f : ch) {
                if (f.isDirectory()) q.add(f);
                else { count++; bytes += f.length(); }
            }
        }
        return count + ":" + bytes;
    }

    /**
     * Per library AAR: [0]=res dir (filesDir/libres/<h>/res, null bila AAR tak punya res),
     * [1]=package library ASLI dari AndroidManifest AAR (mis. appcompat-resources -> androidx.appcompat.resources,
     * bukan group androidx.appcompat). Fallback: group path Maven. [2]=nama file AAR.
     * Compile/merge per-package dgn package asli -> aapt2 generate R yg benar (androidx.appcompat.R,
     * androidx.appcompat.resources.R dll) & resource terpisah antar-package.
     */
    private List<String[]> collectLibraryRes() {
        List<String[]> out = new ArrayList<>();
        if (resolvedLibs == null) return out;
        File libresRoot = new File(ctx.getFilesDir(), "libres");
        // FP-PAR-V1: hash isi AAR (kunci cache libres) paralel; ekstraksi/log di bawah tetap
        // serial dengan urutan resolvedLibs persis seperti semula.
        List<File> aars = new ArrayList<>();
        for (File cj : resolvedLibs) aars.add(findAar(cj));
        List<File> aarFiles = new ArrayList<>();
        for (File aar : aars) if (aar != null) aarFiles.add(aar);
        List<String> aarHashes = rawHashes(aarFiles);
        int aarHashIdx = 0;
        for (int libIdx = 0; libIdx < resolvedLibs.size(); libIdx++) {
            File cj = resolvedLibs.get(libIdx);
            File aar = aars.get(libIdx);
            if (aar == null) continue;
            String h = aarHashes.get(aarHashIdx++);
            File target = new File(libresRoot, h);
            File marker = new File(target, ".extracted");
            File rd = new File(target, "res");
            // Marker berisi sentinel (jumlah file res + byte total), bukan "1" buta. Ekstraksi yang
            // terputus (proses mati) bisa meninggalkan marker + res/ TERPOTONG; dulu marker "1" bikin
            // ekstraksi cacat dipercaya SELAMANYA -> resource library hilang/basi di APK. Sentinel
            // yang tak cocok memaksa ekstrak ulang.
            String sentinel = resSentinel(rd);
            if (!(marker.exists() && rd.isDirectory() && sentinel.equals(read(marker)))) {
                try {
                    target.mkdirs();
                    java.util.zip.ZipFile zf = new java.util.zip.ZipFile(aar);
                    java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
                    while (en.hasMoreElements()) {
                        java.util.zip.ZipEntry e = en.nextElement();
                        String n = e.getName();
                        if (!n.startsWith("res/") || e.isDirectory()) continue;
                        File dest = new File(target, n);
                        dest.getParentFile().mkdirs();
                        try (java.io.InputStream in = zf.getInputStream(e); java.io.FileOutputStream fos = new java.io.FileOutputStream(dest)) {
                            Util.copy(in, fos);
                        }
                    }
                    zf.close();
                    Util.writeText(marker, resSentinel(rd));
                } catch (Exception e) { log.log("  [res] ekstrak gagal " + aar.getName() + ": " + e.getMessage()); }
            }
            // package dari path Maven: .../libraries/<group-path...>/<artifact>/<version>/<aar>.
            // group-path bisa >1 folder (androidx.appcompat -> androidx/appcompat); gabung dgn titik.
            String pkg = readManifestPackage(aar);       // namespace asli dari AndroidManifest AAR (paling benar)
            if (pkg == null || pkg.isEmpty()) pkg = mavenPackageFromAar(aar); // fallback: group path Maven
            boolean hasRes = rd.isDirectory() && rd.listFiles() != null && rd.listFiles().length > 0;
            out.add(new String[]{ hasRes ? rd.getAbsolutePath() : null, pkg, aar.getName() });
            log.log("[res-lib] " + aar.getName() + " pkg=" + (pkg == null || pkg.isEmpty() ? "(kosong)" : pkg)
                    + " res=" + (hasRes ? "ada" : "TIDAK ADA") + " -> " + cj.getAbsolutePath());
        }
        return out;
    }

    /**
     * Package library dari path AAR Maven: `.../libraries/<group-dirs>/<artifact>/<ver>/<name>.aar`.
     * <group-dirs> bisa >1 folder (androidx.appcompat -> androidx/appcompat). Group = folder antar
     * "libraries" dan <artifact-dir> (folder yg langsung berisi <ver>), digabung '.'. "" bila tak ketemu.
     */
    private static String mavenPackageFromAar(File aar) {
        try {
            // artifactDir = folder yg berisi <ver> = aar.parent.parent
            // Android selalu '/'; path Maven dari resolver sudah pakai '/'. Tak perlu replace.
            String p = aar.getParentFile().getParentFile().getAbsolutePath();
            int idx = p.indexOf("/libraries/");
            if (idx < 0) idx = p.indexOf("/libraries");
            String after = (idx < 0) ? p : p.substring(idx + "/libraries/".length());
            String[] seg = after.split("/");
            // seg = [...group-dirs..., <artifact>]
            if (seg.length < 2) return "";
            String artifact = seg[seg.length - 1];
            // Buang suffix variant platform: namespace AndroidX = group + artifact, mis.
            // lifecycle-runtime-android -> androidx.lifecycle.runtime (BUKAN androidx.lifecycle).
            // Dulu artifact dibuang total -> namespace jatuh ke group saja -> aapt2 tak
            // generate R utk paket sebenarnya -> runtime ClassNotFoundException <ns>.R.
            for (String suf : new String[]{"-android", "-jvm", "-desktop", "-jvm-stubs"}) {
                if (artifact.endsWith(suf)) { artifact = artifact.substring(0, artifact.length() - suf.length()); break; }
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < seg.length - 1; i++) {
                if (seg[i].isEmpty()) continue;
                if (sb.length() > 0) sb.append('.');
                sb.append(seg[i].replace('-', '.'));
            }
            if (artifact != null && !artifact.isEmpty()) {
                if (sb.length() > 0) sb.append('.');
                sb.append(artifact.replace('-', '.'));
            }
            return sb.toString();
        } catch (Exception e) { return ""; }
    }


    /** Baca atribut `package` dari AndroidManifest.xml di dalam AAR. Manifest bisa text ATAU binary AXML.
     *  Coba regex text dulu (CodeAssist juga), fallback decode AXML. Return "" bila gagal. */
    private static String readManifestPackage(File aar) {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(aar)) {
            java.util.zip.ZipEntry e = zf.getEntry("AndroidManifest.xml");
            if (e == null) return "";
            byte[] d;
            try (java.io.InputStream in = zf.getInputStream(e)) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[8192]; int r;
                while ((r = in.read(b)) != -1) bos.write(b, 0, r);
                d = bos.toByteArray();
            }
            String txt = new String(d, "UTF-8");
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<manifest\\b[^>]*\\bpackage\\s*=\\s*\"([^\"]+)\"").matcher(txt);
            if (m.find()) return m.group(1);
            return decodeAxmlPackage(d);
        } catch (Exception e) { return ""; }
    }
    private static String decodeAxmlPackage(byte[] d) {
        int pos = 8; // skip header utama
        int n = d.length;
        // string pool
        while (pos + 8 <= n) {
            int type = u16(d, pos);
            int hsize = u16(d, pos + 2);
            int size = i32(d, pos + 4);
            if (type == 0x0003) {
                int strCount = i32(d, pos + 8);
                int flags = i32(d, pos + 16);
                int strStart = i32(d, pos + 20);
                boolean utf8 = (flags & 0x100) != 0;
                java.util.List<String> pool = new ArrayList<>();
                for (int i = 0; i < strCount; i++) {
                    int off = i32(d, pos + 28 + i * 4);
                    int p = pos + strStart + off;
                    if (utf8) {
                        // u8/u16 length prefix
                        int ln = d[p] & 0xFF; int adv = 1;
                        if ((ln & 0x80) != 0) { ln = ((ln & 0x7F) << 8) | (d[p + 1] & 0xFF); adv = 2; }
                        pool.add(new String(d, p + adv, ln, java.nio.charset.StandardCharsets.UTF_8));
                    } else {
                        int ln = u16(d, p);
                        StringBuilder sb = new StringBuilder();
                        for (int c = 0; c < ln; c++) sb.append((char) u16(d, p + 2 + c * 2));
                        pool.add(sb.toString());
                    }
                }
                pos += hsize;
                // cari XmlStartElement dgn attr package
                int count = 0;
                while (pos + 8 <= n && count++ < 200000) {
                    int t2 = u16(d, pos);
                    int h2 = u16(d, pos + 2);
                    int s2 = i32(d, pos + 4);
                    if (t2 == 0x0102) { // start element
                        int nameIdx = i32(d, pos + 20);
                        if (nameIdx >= 0 && nameIdx < pool.size() && "manifest".equals(pool.get(nameIdx))) {
                            int attrCount = u16(d, pos + 28);
                            int attrStartOff = u16(d, pos + 24); // dari body (pos+16) ke attributes
                            int attrBase = pos + 16 + attrStartOff;
                            for (int a = 0; a < attrCount; a++) {
                                int ap = attrBase + a * 20;
                                if (ap + 20 > n) break;
                                int aName = i32(d, ap + 4);
                                int aValType = d[ap + 15] & 0xFF;
                                int aData = i32(d, ap + 16);
                                if (aName >= 0 && aName < pool.size() && "package".equals(pool.get(aName))
                                        && aValType == 0x03 && aData >= 0 && aData < pool.size()) {
                                    return pool.get(aData);
                                }
                            }
                        }
                    }
                    if (s2 <= 0) break;
                    pos += s2;
                }
                return "";
            }
            if (size <= 0) break;
            pos += size;
        }
        return "";
    }
    private static int u16(byte[] b, int o) { return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8); }
    private static int i32(byte[] b, int o) { return (b[o] & 0xFF) | ((b[o+1] & 0xFF)<<8) | ((b[o+2]&0xFF)<<16) | ((b[o+3]&0xFF)<<24); }

    /** Cari .aar utk sebuah jar classpath (classes.jar hasil ekstrak AAR).
     *  Satu folder versi Maven bisa memuat >1 AAR (varian platform AndroidX). Dulu diambil
     *  .aar PERTAMA secara alfabetis -> kadang varian yang salah -> namespace R salah ->
     *  aapt2 tak generate R -> ClassNotFoundException <ns>.R saat runtime. Sekarang dipilih
     *  AAR yang BENAR-BENAR memuat classes.jar ini (folder cj-<nama-aar>/ <-> <nama-aar>.aar).
     *  Fallback: .aar pertama (perilaku lama). */
    private File findAar(File classesJar) {
        File dir = (classesJar == null) ? null : classesJar.getParentFile();
        String owner = null;
        if (dir != null) {
            String pn = dir.getName();
            if (pn.startsWith("cj-")) { owner = pn.substring(3); dir = dir.getParentFile(); }
        }
        if (dir == null || !dir.isDirectory()) return null;
        File[] fs = dir.listFiles();
        if (fs == null) return null;
        java.util.Arrays.sort(fs, java.util.Comparator.comparing(File::getName));
        // Cocokkan lintas folder: cj-<name>.aar/classes.jar <-> <name>.aar
        if (owner != null) for (File f : fs)
            if (f.isFile() && owner.equals(f.getName())) return f;
        for (File f : fs) if (f.isFile() && f.getName().endsWith(".aar")) return f;
        return null;

    }

    /** Tambah package ke daftar --extra-packages bila belum ada. WAJIB exact-match: cek substring
     *  ("androidx.lifecycle.runtime" vs "androidx.lifecycle.runtime.compose") membuat namespace
     *  yang lebih pendek dianggap duplikat -> ia tak pernah masuk --extra-packages -> aapt2 tak
     *  generate R-class-nya -> NoClassDefFoundError <ns>.R$id saat runtime. */
    private static void addExact(java.util.List<String> list, String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        if (!list.contains(pkg)) list.add(pkg);
    }
    /** Jalur tanpa resDir: TIDAK ADA resource untuk di-link, jadi R.java app memang kosong.
     *  Dulu method ini return true tanpa menulis apa pun - tampak "sukses" padahal gen/ kosong,
     *  sehingga stageCompile jatuh ke R.jar lama dan id baru hilang (FC). Sekarang:
     *  (1) bersihkan gen/ supaya R.jar lama tak dipakai, (2) tulis R.java kosong yang VALID
     *  (tanpa field id), dan (3) kembalikan TRUE hanya sebagai "tak ada resource", bukan klaim
     *  bahwa R terisi. R.jar tetap perlu dibangun oleh stageCompile dari R.java kosong ini. */
    private boolean generateR(File rJavaDir) {
        log.log("[res] tidak ada resDir -> R.java kosong (tanpa id resource)");
        if (rJavaDir.isDirectory()) deleteRecursive(rJavaDir);
        rJavaDir.mkdirs();
        File out = new File(rJavaDir, (appPkg == null || appPkg.isEmpty() ? "R" : appPkg) + "/R.java");
        File pkgDir = out.getParentFile();
        pkgDir.mkdirs();
        String pkg = appPkg == null ? "" : appPkg;
        try (java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(out), "UTF-8")) {
            if (!pkg.isEmpty()) w.write("package " + pkg + ";\n");
            w.write("public final class R {\n}\n");
        } catch (Exception e) {
            log.problem("[res] gagal tulis R.java kosong: " + e.getMessage());
            return false;
        }
        return true;
    }

    // ---- ECJ ----
    // Compile dgn ECJ. Mode: in-process (static-link) dulu; kalau error SISTEM
    // otomatis fallback ke fork dalvikvm. Error kompilasi user (return false tanpa
    // throw) TIDAK di-fallback.
    /** Compile Kotlin (.kt) -> kotlin-classes/ via K2 in-process. Classpath = android.jar + lib jars
     *  + R.jar + stdlib. .java module TIDAK di-compile di sini (resolution-only). Return false hanya
     *  bila kotlin wajib (ada .kt) tapi gagal. [incremental] true = [kt] hanya subset dirty, outDir
     *  lama harus ada sbg binary classpath (KotlinIncremental memastikan). */
    private boolean compileKotlin(List<File> kt, File outDir, List<File> libJars, List<File> compileOnlyJars, boolean incremental) {
        return compileKotlin(kt, outDir, null, libJars, compileOnlyJars, incremental);
    }

    /** [binDir] != null: output ke [outDir] tapi kelas lama dibaca dari [binDir] (staging/cek ABI).
     *  [binDir] == null: perilaku lama - output & binary classpath sama-sama [outDir]. */
    private boolean compileKotlin(List<File> kt, File outDir, File binDir, List<File> libJars, List<File> compileOnlyJars, boolean incremental) {
        if (kt.isEmpty()) return true;
        // Interop ala CodeAssist: gabung .kt + .java modul sbg free args kotlinc.
        // K2 parse .java (PSI) untuk RESOLUSI saja; hanya .kt yang emit .class.
        // Ini yang membuat Kotlin bisa mewarisi/memakai tipe Java same-module walau
        // compileKotlin jalan SEBELUM compileJava.
        List<File> sources = new ArrayList<File>(kt);
        if (ktJavaResolve != null) for (File f : ktJavaResolve) if (f.getName().endsWith(".java")) sources.add(f);
        // [FIX-GEN-RESCAN] ktJavaResolve dibekukan saat SETUP build - SEBELUM stage resource
        // sempat men-generate *Binding.java ke gen/. Di salinan proyek yang gen/-nya masih
        // kosong (baru clone/pull atau folder build dibersihkan), binding datang TERLAMBAT:
        // setup tak melihatnya -> kotlinc "Unresolved reference 'databinding'" walau stage
        // resource baru saja men-generate-nya di build yang sama. Scan ulang gen/ DI SINI
        // (run-time, sesudah stage resource jalan) dan tambahkan file yang belum masuk.
        File genRescan = new File(work, "gen");
        if (genRescan.isDirectory()) {
            java.util.Set<String> sudah = new java.util.HashSet<String>();
            for (File s : sources) sudah.add(s.getAbsolutePath());
            for (File g : listFilesRec(genRescan))
                if (g.getName().endsWith(".java") && !g.getName().equals("R.java")
                        && !sudah.contains(g.getAbsolutePath())) sources.add(g);
        }
        File binRoot = binDir != null ? binDir : outDir;
        // Diagnostik platform: android.jar yang TERPOTONG/tak ada membuat K2 membaca sebagian
        // class dan melaporkan override yang benar sebagai "overrides nothing". Cek di sini
        // supaya penyebabnya terlihat di konsol, bukan ditebak dari pesan override.
        File aj = tc.androidJar();
        if (aj == null || !aj.isFile() || aj.length() == 0) {
            log.problem("[kotlin] android.jar tak ada/kosong: " + (aj == null ? "null" : aj.getAbsolutePath()));
            return false;
        }
        if (aj.length() < 1000000L) {
            log.problem("[kotlin] android.jar mencurigakan kecil (" + aj.length()
                    + " B) - kemungkinan ekstrak terpotong; hapus toolchain lalu build ulang");
        }
        // KT-WARM-V1: dedupe classpath per canonical path PERSIS (urutan dipertahankan).
        // Duplikat nyata yang dibuang: kotlinStdlib ditambahkan di sini DAN sudah ada di
        // libJars (resolveKotlinStdlib), binRoot incremental juga sudah ada di
        // compileOnlyJars. Jar yang sama persis dipindai kotlinc dua kali tanpa guna.
        // JANGAN dedupe per nama/kemiripan (stdlib-common, annotation jar, dll. bisa
        // berisi kelas unik) — hanya path identik yang aman dibuang.
        StringBuilder cp = new StringBuilder();
        java.util.Set<String> cpSeen = new java.util.HashSet<String>();
        appendCp(cp, cpSeen, aj);
        if (kotlinStdlib != null && kotlinStdlib.exists()) appendCp(cp, cpSeen, kotlinStdlib);
        if (tc.coreStubsJar() != null && tc.coreStubsJar().exists()) appendCp(cp, cpSeen, tc.coreStubsJar());
        for (File l : libJars) appendCp(cp, cpSeen, l);
        for (File l : compileOnlyJars) appendCp(cp, cpSeen, l);
        // Incremental: subset dirty lihat kelas lain sbg BINARY (classpath). KotlinIncremental
        // menaruh outDir di compileOnlyJars; -Xfriend-paths menjaga internal visibility.
        if (incremental) {
            appendCp(cp, cpSeen, binRoot);
            System.setProperty("kotlinc.friendPaths", binRoot.getAbsolutePath());
        }
        // Compose: K2 diberi plugin via property kotlinc.pluginClasspaths (dibaca KotlincMain ->
        // setPluginClasspaths -> -Xplugin). Jar = service descriptor; class-nya di-dex dan
        // ditaruh di classpath loader (in-process: property kotlinc.pluginDex; worker: -D di
        // ensureAlive; fork: vmCp). Runtime Compose sudah ada di compile classpath (stLibJars).
        if (composePluginJar != null && composePluginJar.exists()) {
            System.setProperty("kotlinc.pluginClasspaths", composePluginJar.getAbsolutePath());
            File pd = tc.composeCompilerPluginDexZip();
            if (pd != null && pd.exists()) System.setProperty("kotlinc.pluginDex", pd.getAbsolutePath());
        } else {
            System.clearProperty("kotlinc.pluginClasspaths");
            System.clearProperty("kotlinc.pluginDex");
        }
        outDir.mkdirs();
        // KOTLIN IN-PROCESS (DexClassLoader parent=null) — pola CodeAssist. Terbukti sukses
        // (LoaderTest): parent null menghindari Reflection.factory app host, stdlib JAR di path
        // menyediakan resource .kotlin_builtins. Gagal sistem -> fallback fork dalvikvm.
        String exec = cfg != null ? cfg.kotlinExec : "inprocess";
        if (inProc() && "inprocess".equals(exec)) {
            try {
                java.lang.reflect.Method km = inproc.getClass().getMethod("kotlinc",
                        File.class, File.class, File.class, File.class, List.class, File.class, String.class, String.class, boolean.class);
                // stdlib ASET = milik compiler (lihat komentar worker di bawah), bukan kotlinStdlib proyek.
                Object r = km.invoke(inproc, tc.kotlinCompilerDexZip(), tc.kotlinStdlibJar(),
                        tc.kotlinStdlibDexZip(), tc.kotlinReflectDexZip(), sources, outDir, cp.toString(), String.valueOf(javaLevel), true);
                if (r != null) { logKtPath("in-process"); clearKotlinProps(); return Boolean.TRUE.equals(r); }
                log.problem("[fallback] kotlin in-process gagal -> worker");
            } catch (Throwable t) {
                log.problem("[kotlin] in-process error: " + t.getMessage() + " -> worker");
            }
        }
        // WORKER PERSISTEN (kotlinExec=forkworker atau fallback in-process): satu VM dipakai ulang,
        // environment K2 hangat + heap terpisah. Gagal start/mati -> fork one-shot.
        if ("forkworker".equals(exec) || inProc()) {
            File compilerZip = tc.kotlinCompilerDexZip();
            int wHeapMb = cfg != null && cfg.kotlinWorkerHeapMb > 0 ? cfg.kotlinWorkerHeapMb : workerHeapAutoMb();
            if (compilerZip != null && compilerZip.exists()
                    // SENGAJA pakai stdlib ASET (bukan kotlinStdlib pilihan proyek): ini stdlib milik
                    // COMPILER (K2 2.4) yg menyediakan resource .kotlin_builtins, bukan stdlib program.
                    // Mencampurnya dengan stdlib 1.9.24 milik proyek akan merusak compiler.
                    && ktWorker.ensureAlive(tc.kotlincWorkerDexZip().getAbsolutePath(), compilerZip.getAbsolutePath(),
                        tc.kotlinStdlibJar().getAbsolutePath(), tc.kotlinStdlibDexZip().getAbsolutePath(),
                        tc.kotlinReflectDexZip().getAbsolutePath(), kotlinHomeDir(), wHeapMb,
                        composePluginDexForWorker() == null ? null : composePluginDexForWorker().getAbsolutePath(),
                        composePluginJar == null ? null : composePluginJar.getAbsolutePath())) {
                List<String> srcs = new ArrayList<String>();
                for (File f : sources) srcs.add(f.getAbsolutePath());
                int wc = ktWorker.compile(outDir.getAbsolutePath(), cp.toString(),
                        String.valueOf(javaLevel), System.getProperty("kotlinc.friendPaths", ""), srcs);
                if (wc == 0) { logKtPath("forkworker"); clearKotlinProps(); return true; }
                if (wc > 0) { // error kompilasi user (bukan sistem) — jangan fallback
                    logKtPath("forkworker");
                    clearKotlinProps();
                    return false;
                }
                log.problem("[fallback] kotlin worker gagal -> fork one-shot");
            }
        }
        // Fork dalvikvm one-shot — path kompatibel (4 asset).
        File compilerZip = tc.kotlinCompilerDexZip();
        if (compilerZip == null || !compilerZip.exists()) { log.problem("[kotlin] kotlin-compiler.dex.zip tak ada"); return false; }
        StringBuilder vmCp = new StringBuilder(compilerZip.getAbsolutePath());
        File sd = tc.kotlinStdlibDexZip(); if (sd != null && sd.exists()) vmCp.append(':').append(sd.getAbsolutePath());
        File rd = tc.kotlinReflectDexZip(); if (rd != null && rd.exists()) vmCp.append(':').append(rd.getAbsolutePath());
        File sj = tc.kotlinStdlibJar();     if (sj != null && sj.exists()) vmCp.append(':').append(sj.getAbsolutePath());
        List<String> cmd = new ArrayList<String>();
        cmd.add(forkLauncher()); cmd.add("-Xmx1g");
        cmd.add("-Dkotlinc.art.home=" + kotlinHomeDir());
        cmd.add("-Dkotlinc.jvmTarget=" + javaLevel);
        cmd.add("-Dkotlinc.noJdk=true");
        cmd.add("-Dkotlinc.noStdlib=true");
        String kfp = System.getProperty("kotlinc.friendPaths", "");
        if (!kfp.isEmpty()) { cmd.add("-Dkotlinc.friendPaths=" + kfp); }
        // Plugin Compose: class dex di classpath VM + jar via -Xplugin (sama pola in-process/worker).
        File pd = tc.composeCompilerPluginDexZip();
        if (pd != null && pd.exists()) vmCp.append(':').append(pd.getAbsolutePath());
        if (composePluginJar != null && composePluginJar.exists())
            cmd.add("-Dkotlinc.pluginClasspaths=" + composePluginJar.getAbsolutePath());
        cmd.add("-cp"); cmd.add(vmCp.toString());
        cmd.add("KotlincMain");
        cmd.add(outDir.getAbsolutePath());
        cmd.add(cp.toString());
        for (File f : sources) cmd.add(f.getAbsolutePath());
        if (cmd.get(0) != null) logKtPath("fork");
        boolean ok = forkRun(cmd, "kotlin");
        System.clearProperty("kotlinc.friendPaths");
        System.clearProperty("kotlinc.pluginClasspaths");
        System.clearProperty("kotlinc.pluginDex");
        return ok;
    }

    /** Dex plugin Compose untuk classpath VM worker (null bila bukan proyek Compose). */
    private File composePluginDexForWorker() {
        if (composePluginJar == null) return null;
        File pd = tc.composeCompilerPluginDexZip();
        return (pd != null && pd.exists()) ? pd : null;
    }

    /** KT-WARM-V1: tambah entri classpath bila canonical path-nya belum ada (dedupe persis). */
    private static void appendCp(StringBuilder cp, java.util.Set<String> seen, File f) {
        if (f == null) return;
        String key;
        try { key = f.getCanonicalPath(); }
        catch (Exception e) { key = f.getAbsolutePath(); }
        if (!seen.add(key)) return;
        if (cp.length() > 0) cp.append(':');
        cp.append(f.getAbsolutePath());
    }

    /** KT-WARM-V1: log jalur eksekusi Kotlin yang BENAR-BENAR mengeksekusi compile,
     *  sekali per build. Fallback tidak ikut ter-log sebagai jalur (log fallback existing
     *  sudah menyebutnya); yang tercatat jalur akhir yang jalan. */
    private void logKtPath(String jalur) {
        if (ktPathLogged) return;
        ktPathLogged = true;
        log.log("[kotlin] jalur " + jalur);
    }

    /** Bersihkan property transport compiler (friendPaths + plugin Compose) setelah satu compile. */
    private void clearKotlinProps() {
        System.clearProperty("kotlinc.friendPaths");
        System.clearProperty("kotlinc.pluginClasspaths");
        System.clearProperty("kotlinc.pluginDex");
    }

    private String forkLauncher() {
        String[] ls = {"/apex/com.android.art/bin/dalvikvm64","/apex/com.android.art/bin/dalvikvm32","/apex/com.android.art/bin/dalvikvm","/system/bin/dalvikvm"};
        for (String l : ls) if (new File(l).exists()) return l;
        return null;
    }
    private String kotlinHomeDir() {
        File home = new File(tc.root(), "kotlin-home");
        File ver = new File(home, "META-INF/compiler.version");
        if (ver.exists()) return home.getAbsolutePath();
        home.mkdirs();
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(tc.kotlinCompilerDexZip())) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry e = en.nextElement();
                if (e.isDirectory() || !e.getName().startsWith("META-INF/")) continue;
                File out = new File(home, e.getName());
                out.getParentFile().mkdirs();
                try (InputStream in = zf.getInputStream(e); OutputStream os = new FileOutputStream(out)) {
                    Util.copy(in, os);
                }
            }
        } catch (Exception ignored) {}
        return home.getAbsolutePath();
    }
    private boolean forkRun(List<String> cmd, String tag) {
        if (cmd.get(0) == null) { log.problem("  [" + tag + "] dalvikvm tak ditemukan"); return false; }
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192]; int n;
                StringBuilder line = new StringBuilder();
                while ((n = in.read(buf)) != -1) {
                    for (int i = 0; i < n; i++) { char c = (char)(buf[i] & 0xFF); if (c == '\n') { emitLine(tag, line.toString()); line.setLength(0); } else line.append(c); }
                }
                if (line.length() > 0) emitLine(tag, line.toString());
            } catch (IOException ignored) {}
            int exit = p.waitFor();
            if (exit != 0) log.problem("  [" + tag + "] exit=" + exit);
            return exit == 0;
        } catch (Exception e) {
            log.problem("  [" + tag + "] " + e.getMessage());
            return false;
        }
    }
    private void emitLine(String tag, String s0) {
        String s = s0.trim();
        if (s.isEmpty()) return;
        String l = s.toLowerCase();
        if (l.contains("error") || l.contains("exception") || l.contains("cannot") || l.contains("unresolved") || l.contains("failed"))
            log.problem("  [" + tag + "] " + s);
        else log.log("  [" + tag + "] " + s);
    }

    private boolean runEcj(List<File> files, File classesDir, List<File> libJars, List<File> compileOnlyJars) {
        List<String> args = new ArrayList<>();
        args.add(String.valueOf(javaLevel));
        args.add(classesDir.getAbsolutePath());
        // FP-PAR-V1: dedupe classpath ECJ per canonical path persis (pola KT-WARM-V1),
        // urutan dipertahankan. JANGAN dedupe per nama/kemiripan jar.
        StringBuilder cp = new StringBuilder();
        java.util.Set<String> cpSeen = new java.util.HashSet<String>();
        appendCp(cp, cpSeen, classesDir);  // class lama utk resolve saat subset
        appendCp(cp, cpSeen, tc.androidJar());
        if (tc.coreStubsJar() != null && tc.coreStubsJar().exists()) appendCp(cp, cpSeen, tc.coreStubsJar());
        // interop Java -> Kotlin: kotlin-classes/ (hasil compileKotlin) di classpath ECJ.
        File kc = new File(work, "kotlin-classes");
        if (kc.isDirectory()) appendCp(cp, cpSeen, kc);
        for (File l : libJars) appendCp(cp, cpSeen, l);
        // Jar compile-only (mis. R.jar): ada di classpath, TIDAK di dex-library.
        for (File l : compileOnlyJars) appendCp(cp, cpSeen, l);
        args.add(cp.toString());
        for (File f : files) args.add(f.getAbsolutePath());
        boolean wantFork = cfg != null && ("fork".equals(cfg.javaExec) || "forkworker".equals(cfg.javaExec));
        if (inProc() && !wantFork) {
            Boolean r = invokeBool("ecj", new Class[]{java.util.List.class}, args);
            if (r != null) return r;             // true sukses / false error user (jangan fallback)
            log.problem("[fallback] ecj in-process gagal -> fork");
        }
        if (!fork.available()) { log.problem("  [ecj] dalvikvm tidak ditemukan"); return false; }
        return fork.ecj(tc.ecjDexZip(), args);
    }

    // ---- DEX ----
    // ---- DEX ----
    /**
     * Dex SEMUA library jar ke cache per-konten (libdex/lib/<hash>/classes.dex) bila belum ada.
     * TIDAK digabung jadi satu dex: utk set library banyak (mis. 60), satu D8 besar atas semua jar
     * lebih lambat dari per-library. Dipakai warm() (pre-dex background) & build(). Dex hanya
     * sekali per konten jar; setelahnya reuse lintas build/proyek. Return false bila ada gagal.
     */
    private boolean ensureLibraryDexCached(List<File> libJars) {
        if (libJars.isEmpty()) return true;
        File libDexRoot = new File(new File(ctx.getCacheDir(), "libdex"), "lib");
        // Dedup classpath (ala CodeAssist DexArchives.classpathFor): D8 ABORT bila dua entry classpath
        // mendefinisikan tipe yang sama. Nyata di sini: annotation.jar + annotation-jvm.jar, atau
        // kotlin-stdlib dobel. Buang jar yang class-nya sudah disediakan jar sebelumnya.
        Map<File, java.util.Set<String>> classesCache = new HashMap<>();
        List<File> universe = dedupKotlinStdlib(classpathFor(libJars, classesCache));
        // HEMAT: kunci cache lib = md5 ISI jar. Jar library adalah artefak statis di cache aplikasi
        // (filesDir/libraries) yang ditulis SEKALI oleh MavenResolver lalu tak pernah ditulis ulang,
        // jadi kunci size:mtime boleh dipakai seperti artefak apa pun yang tak berubah in-place.
        // Sebelumnya `hashOf` membaca ulang 71 jar (~30 MB) SETIAP build - itulah 1.9 s "[time]
        // dex-library" yang muncul walau semua barisnya "cache". JANGAN pakai memo untuk jar yang
        // bisa ditulis ulang (tak ada di sini); kalau suatu saat ada, hashOf segar wajib dipakai.
        long tHash = System.currentTimeMillis();
        warmLibHashes(libJars); // FP-PAR-V1: memo dingin diisi paralel, loop di bawah tinggal hit
        for (File jar : libJars) {
            String h = libHash(jar);
            File cachedDir = new File(libDexRoot, h);
            File cachedDex = new File(cachedDir, "classes.dex");
            // Marker "sudah di-dex", BUKAN keberadaan classes.dex: jar resource-only (annotation,
            // kotlin-stdlib-common) menghasilkan NOL dex dari D8 -> classes.dex tak pernah ada, sehingga
            // tanpa marker ia di-dex ulang tiap build dan dexLibraries melaporkannya "cache hilang".
            File okMark = new File(cachedDir, ".ok");
            if (!okMark.exists() && !cachedDex.exists()) {
                cachedDir.mkdirs();
                log.log("[lib-dex] dex " + jar.getName() + " (baru)");
                List<File> inputs = new ArrayList<>();
                // Pra-cek: jar korup (unduhan/ekstraksi terpotong) -> sebut namanya di sini,
                // bukan menunggu D8 mati dengan pesan "zip END header not found" tanpa konteks.
                if (!Util.isValidZip(jar)) {
                    log.problem("[lib-dex] jar korup (bukan zip utuh): " + jar.getAbsolutePath()
                            + " (" + jar.length() + " B) - hapus file ini lalu build ulang");
                    Util.deleteRecursive(cachedDir);
                    return false;
                }
                inputs.add(jar);
                // desugar lintas-library (Java 21): classpath = universe library (sudah dedup) supaya D8
                // tahu class/interface tetangga tanpa pernah melihat tipe yang sama dua kali.
                List<File> cp = new ArrayList<>();
                for (File other : universe) if (!other.equals(jar)) cp.add(other);
                if (!dexLibrary(cachedDir, inputs, cp)) return false;
                Util.writeText(okMark, "1");
            } else {
                log.log("[lib-dex] cache " + jar.getName());
            }
        }
        log.log("[time] lib-dex hash: " + (System.currentTimeMillis() - tHash) + " ms (" + libJars.size() + ")");
        return true;
    }

    /**
     * Kunci konten jar library utk cache libdex. Memo `size:mtime` - lihat alasan di pemanggilnya:
     * jar library ditulis sekali oleh MavenResolver di cache aplikasi dan tak pernah ditulis ulang
     * in-place. BUKAN untuk sumber proyek (README 2026-09-11/09-18: sumber wajib hash isi).
     */
    private String libHash(File jar) {
        // DEXRES-V1: memo statis per-proses (kunci sudah memuat size+mtime). Dulu memo ini hidup
        // di hashMemo yang di-clear tiap stage/build, jadi isi 64 jar di-hash ulang tiap build
        // walau semua cache-hit. Sentinel "!unreadable" TIDAK dimemo: kegagalan baca sesaat tak
        // boleh membekukan kunci cache yang salah untuk sisa proses.
        String key = jarCacheKey(jar);
        String v = LIB_HASH_MEMO.get(key);
        if (v != null) return v;
        String h = hashOf(jar);
        if (!h.startsWith("!unreadable")) {
            if (LIB_HASH_MEMO.size() > 1024) LIB_HASH_MEMO.clear();
            LIB_HASH_MEMO.putIfAbsent(key, h);
        }
        return h;
    }

    /** FP-PAR-V1: isi memo libHash untuk jar yang belum termemo secara paralel. Nilai hash
     *  dan aturan sentinel persis libHash(); jar yang sudah termemo tidak dibaca ulang. */
    private void warmLibHashes(List<File> jars) {
        Map<String, File> misses = new LinkedHashMap<>();
        for (File jar : jars) {
            String key = jarCacheKey(jar);
            if (!LIB_HASH_MEMO.containsKey(key)) misses.put(key, jar);
        }
        if (misses.isEmpty()) return;
        List<String> keys = new ArrayList<>(misses.keySet());
        List<String> hashes = rawHashes(new ArrayList<>(misses.values()));
        for (int i = 0; i < keys.size(); i++) {
            String h = hashes.get(i);
            if (h.startsWith("!unreadable")) continue;
            if (LIB_HASH_MEMO.size() > 1024) LIB_HASH_MEMO.clear();
            LIB_HASH_MEMO.putIfAbsent(keys.get(i), h);
        }
    }

    /**
     * outputFp yang TERCATAT di `.stage-cache/<nama>.fp` (baris 1), atau null bila belum ada.
     *
     * <p>Dipakai outputFp yang tahu dirnya tak tersentuh build ini: nilainya tak mungkin berubah,
     * jadi menghitung ulang hanya membakar I/O. Membaca satu file kecil jauh lebih murah daripada
     * meng-hash 23 MB .class. Kalau catatan tak ada (build pertama / cache dibuang) -> null ->
     * pemanggil menghitung seperti biasa (tak pernah salah-skip).
     */
    private String readStageOutFp(String stage) {
        File mark = new File(new File(work, ".stage-cache"), stage + ".fp");
        if (!mark.isFile()) return null;
        String txt = Util.readText(mark);
        if (txt == null) return null;
        String[] parts = txt.split("\n");
        return parts.length >= 2 && parts[1].length() > 0 ? parts[1] : null;
    }

    /** Nama entry `.class` yang didefinisikan [jar]. Non-zip/unreadable -> kosong.
     *  DEXRES-V1: hasil enumerasi zip di-cache statis per-proses (kunci canonical+size+mtime);
     *  dulu cache-nya per-panggilan classpathFor, jadi 64 jar dienumerasi ulang 3-4x per dex
     *  stage. Hanya hasil baca zip yang SUKSES yang masuk cache statis: jar korup/sesaat tak
     *  terbaca tak boleh membekukan set kosong untuk sisa proses. Set yang dikembalikan
     *  unmodifiable supaya pemanggil tak bisa merusak cache bersama. */
    private java.util.Set<String> classNamesOf(File jar, Map<File, java.util.Set<String>> cache) {
        java.util.Set<String> c = cache.get(jar);
        if (c != null) return c;
        String key = jarCacheKey(jar);
        c = CLASS_NAMES_CACHE.get(key);
        if (c != null) { cache.put(jar, c); return c; }
        c = new java.util.HashSet<>();
        boolean readOk = false;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar)) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (n.endsWith(".class")) c.add(n);
            }
            readOk = true;
        } catch (Exception ignored) {}
        java.util.Set<String> frozen = java.util.Collections.unmodifiableSet(c);
        if (readOk) {
            if (CLASS_NAMES_CACHE.size() > 256) CLASS_NAMES_CACHE.clear();
            java.util.Set<String> existing = CLASS_NAMES_CACHE.putIfAbsent(key, frozen);
            if (existing != null) frozen = existing;
        }
        cache.put(jar, frozen);
        return frozen;
    }

    /** Buang jar classpath yang tumpang tindih: tipe yang sudah disediakan jar lebih awal dianggap
     *  duplikat. Ala CodeAssist classpathFor. Jar tanpa class (resource-only) tetap dipertahankan. */
    private List<File> classpathFor(List<File> candidates, Map<File, java.util.Set<String>> cache) {
        long tCp = System.currentTimeMillis();   // DEXRES-V1: rincian biaya dedup classpath
        java.util.Set<String> seen = new java.util.HashSet<>();
        List<File> kept = new ArrayList<>();
        for (File jar : candidates) {
            java.util.Set<String> cs = classNamesOf(jar, cache);
            if (cs.isEmpty()) { kept.add(jar); continue; }       // resource-only: tak menambah tipe
            boolean addsNew = false;
            for (String n : cs) if (!seen.contains(n)) { addsNew = true; break; }
            if (addsNew) { kept.add(jar); seen.addAll(cs); }
        }
        int dropped = candidates.size() - kept.size();
        if (dropped > 0) log.log("[lib-dex] classpath dedup: buang " + dropped + " jar tumpang tindih");
        log.log("[time] classpathFor: " + (System.currentTimeMillis() - tCp) + " ms (" + candidates.size() + " jar)");
        return kept;
    }

    /** Dex library (pastikan cache) lalu salin ke dexDir berurutan setelah app dex. */
    private int dexLibraries(List<File> libJars, File dexDir) {
        if (libJars.isEmpty()) return 0;
        if (!ensureLibraryDexCached(libJars)) return -1;
        File libDexRoot = new File(new File(ctx.getCacheDir(), "libdex"), "lib");
        // gabung library dex ke dexDir dengan nama berurutan setelah app dex
        // app dex: classes.dex, classes2.dex, ... (satu per bucket)
        // library dex: classesN.dex, classesN+1.dex, ...
        // PENTING: baru saja selesai dexApp, jadi setiap *.dex di sini = dex APP. Hitung dari
        // nol supaya dex hantu dari build lama (bila ada) tak menggeser penomoran & tak ikut APK.
        int appDexCount = 0;
        File[] dexExisting = dexDir.listFiles();
        if (dexExisting != null) {
            java.util.Arrays.sort(dexExisting, java.util.Comparator.comparing(File::getName));
            for (File f : dexExisting) {
                if (f.getName().startsWith("classes") && f.getName().endsWith(".dex")) appDexCount++;
            }
        }
        if (appDexCount == 0) { log.problem("[lib-dex] tak ada dex app sebelum library"); return -1; }
        // Buang dex di luar rentang app (indeks > appDexCount). clearDexDir sudah mengosongkan dir, jadi ini
        // hanya jaring terakhir untuk delete yang gagal senyap (FUSE/ART) — sisa dex library build lama
        // (jumlah lib menyusut) tak boleh ikut terpaket -> class hantu -> FC.
        // Jaring terakhir: appDexCount dex app yang SAH bernomor 1..appDexCount. Apa pun di luar
        // rentang itu (nomor > appDexCount, ATAU nomor tak terbaca/0) adalah sisa build lama dan
        // HARUS dibuang. Dulu hanya "dexNumber(f) > appDexCount" -> sisa dex bernomor KECIL
        // (mis. classes2.dex basi dari lib yang menyusut, tertinggal krn clearDexDir gagal senyap
        // di FUSE) lolos -> dipaket -> class hantu -> FC. Sekarang hapus semua di luar 1..appDexCount.
        File[] stale = dexDir.listFiles();
        if (stale != null) {
            for (File f : stale) {
                String n = f.getName();
                if (!n.startsWith("classes") || !n.endsWith(".dex")) continue;
                int num = dexNumber(f);
                if (num < 1 || num > appDexCount) {
                    if (!f.delete()) log.problem("[lib-dex] gagal hapus dex basi: " + n);
                }
            }
        }
        int idx = appDexCount;
        long tCopy = System.currentTimeMillis();   // DEXRES-V1: rincian biaya salin dex library
        int copied = 0;
        for (File jar : libJars) {
            // DEXRES-V1: libHash (memo statis), bukan hashOf isi penuh 64 jar tiap build.
            // Nilai hash-nya sama persis (md5 isi), hanya tak dibaca ulang bila stamp sama.
            String h = libHash(jar);
            File cacheDir = new File(libDexRoot, h);
            File src = new File(cacheDir, "classes.dex");
            if (src.exists()) {
                idx++;
                copyFile(src, new File(dexDir, idx == 1 ? "classes.dex" : "classes" + idx + ".dex"));
                copied++;
            } else if (!new File(cacheDir, ".ok").exists()) {
                log.problem("[lib-dex] dex cache hilang utk " + jar.getName() + " -> library tak terpaket");
            }
            // .ok ada tanpa classes.dex = jar resource-only, NOL dex dari D8 -> memang tak ada yang dipaket.
        }
        log.log("[time] salin dex library: " + (System.currentTimeMillis() - tCopy) + " ms (" + copied + " dex)");
        return libJars.size();
    }

    /**
     * Sisakan HANYA SATU kotlin-stdlib di [jars] (pilihan proyek [kotlinStdlib] bila ada). Jaring
     * terakhir sebelum D8: classpathFor mempertahankan dua stdlib beda versi (tiap versi punya class
     * unik), padahal D8 ABORT "Classpath type already present" begitu melihat keduanya.
     */
    private List<File> dedupKotlinStdlib(List<File> jars) {
        File keep = kotlinStdlib != null && jars.contains(kotlinStdlib) ? kotlinStdlib : null;
        if (keep == null) for (File j : jars) if (isKotlinStdlibJar(j)) { keep = j; break; }
        if (keep == null) return jars;
        List<File> out = new ArrayList<>();
        int dropped = 0;
        for (File j : jars) {
            if (isKotlinStdlibJar(j) && !j.equals(keep)) { dropped++; continue; }
            out.add(j);
        }
        if (dropped > 0) log.log("[app-dex] buang " + dropped + " stdlib duplikat dari classpath D8");
        return out;
    }

    /** True bila [j] adalah kotlin-stdlib (inti), BUKAN kotlin-stdlib-common / kotlin-reflect. */
    private static boolean isKotlinStdlibJar(File j) {
        if (j == null) return false;
        String n = j.getName();
        return n.startsWith("kotlin-stdlib") && n.endsWith(".jar")
                && !n.startsWith("kotlin-stdlib-common");
    }

    /** Stdlib Kotlin untuk build ini. SATU sumber untuk dex + kotlinc classpath + compiler runtime.
     *
     *  <p>Selalu MENANGKAN aset toolchain (stdlib bundled, versi = compiler K2). Dulu dependensi proyek
     *  diprioritaskan; itu bikin mismatch compiler/stdlib: compiler K2 2.4.20 + stdlib 1.8.22 (transitif
     *  dari Compose) -> API yang stable di stdlib 2.4 masih @ExperimentalStdlibApi di 1.8.22 ->
     *  "This declaration needs opt-in. Its usage must be marked with '@kotlin.ExperimentalStdlibApi'"
     *  padahal kodenya sah di toolchain asli (CodeAssist pun selalu pakai bundled stdlib).
     *
     *  <p>Fallback ke dependensi HANYA bila aset tak ada (mis. toolchain dipangkas). */
    private File resolveKotlinStdlib(List<File> libs) {
        File asset = tc.kotlinStdlibJar();
        if (asset != null && asset.exists()) {
            log.log("[kotlin] stdlib dari aset toolchain: " + asset.getName());
            return asset;
        }
        for (File j : libs) if (isKotlinStdlibJar(j)) {
            log.log("[kotlin] stdlib dari dependensi (aset tak ada): " + j.getName());
            return j;
        }
        log.problem("[kotlin] tak ada kotlin-stdlib (dependensi & aset)");
        return null;
    }

    /** Dex satu library jar dengan classpath library lain (desugar lintas-library). In-process dulu; fallback fork. */
    private boolean dexLibrary(File outDir, List<File> inputs, List<File> classpath) {
        if (inProc()) {
            Boolean r = invokeBool("d8", new Class[]{int.class, File.class, java.util.List.class, java.util.List.class, File.class, boolean.class},
                    minApi, tc.androidJar(), classpath, inputs, outDir, false);
            if (r != null) return r;
            log.problem("[fallback] d8-library in-process gagal -> fork");
        }
        return fork.d8WithClasspath(tc.r8DexZip(), minApi, toStrWithAndroid(classpath), toStr(inputs), outDir);
    }
    private List<String> toStrWithAndroid(List<File> files) {
        List<String> out = new ArrayList<>();
        out.add(tc.androidJar().getAbsolutePath());
        for (File f : files) out.add(f.getAbsolutePath());
        return out;
    }

    /** Dex app -> bucket-lite (per-class archive + bucket merge). Return direktori dex yang DIPAKAI
     *  (bisa berbeda dari [dexDir] bila dex lama gagal dihapus), atau null bila gagal. */
    private File dexApp(File dexDir) {
        File classesDir = classesDir();
        File ktClasses = new File(work, "kotlin-classes");
        if ((!classesDir.exists() || classesDir.list().length == 0) && (!ktClasses.exists() || ktClasses.list().length == 0)) {
            log.log("[app-dex] classesDir kosong");
            return null;
        }

        // bersihkan dex lama agar tak menumpuk. Wajib VERIFIKASI: di storage FUSE/Android,
        // File.delete() bisa gagal senyap; sisa dex lama bikin numbering dexLibraries & packageApk
        // salah -> APK berisi dex hantu -> class lama ikut terpasang -> force close.
        dexDir = clearDexDir(dexDir);
        if (!dexDir.isDirectory() || !dexDir.canWrite()) {
            log.problem("[app-dex] GAGAL: direktori dex tak siap: " + dexDir.getAbsolutePath());
            return null;
        }

        if (inProc() && USE_BUCKET_LITE) {
            boolean ok = dexAppBuckets(classesDir, dexDir);
            if (ok) return dexDir;
            log.problem("[fallback] bucket-lite gagal -> full dex");
        }
        return dexAppFull(classesDir, dexDir) ? dexDir : null;
    }

    /** Hapus SEMUA isi dexDir (dex app + dex library lama) TANPA mengandalkan keberhasilan hapus. Kalau ada
     *  yang tersisa (FUSE/ART suka mengunci), pindahkan direktori dex dan buat yang baru — jadi build selalu
     *  mulai dari folder bersih. Pemanggil tak perlu tahu mana yang berhasil. Wajib buang SELURUH file, bukan
     *  hanya *.dex app: sisa dex library build lama (jumlah lib menyusut) ikut terpaket -> class hantu -> FC. */
    private File clearDexDir(File dexDir) {
        // Bersihkan dir dex-* dari fallback lama agar tak menumpuk. JANGAN sentuh classes-*: dir kelas
        // aktif (classesDirName) bisa "classes-<ts>" dan justru dipakai build ini — menghapusnya di sini
        // (clearDexDir jalan SETELAH syncClassManifest) akan membuang hasil kompilasi. Pembersihan classes-*
        // lama dilakukan di syncClassManifest, yang tahu mana yang aktif.
        File[] siblings = work.listFiles();
        if (siblings != null) for (File s : siblings) {
            if (s.isDirectory() && s.getName().startsWith("dex-")) deleteRecursive(s);
        }
        File[] old = dexDir.listFiles();
        if (old != null) for (File f : old) if (f.isFile()) f.delete();
        File[] left = dexDir.listFiles();
        boolean stillFiles = false;
        if (left != null) for (File f : left) if (f.isFile()) { stillFiles = true; break; }
        if (!stillFiles) return dexDir;
        // ada sisa -> pakai direktori baru, jangan pakai yang lama. Jangan pernah kembalikan dir kotor:
        // sisa dex di sana ikut terpaket -> class hantu -> FC. Bila mkdir gagal, build harus berhenti.
        File alt = new File(work, "dex-" + System.currentTimeMillis());
        if (alt.mkdirs()) {
            log.problem("[app-dex] dex lama tak terhapus -> pakai direktori dex baru");
            return alt;
        }
        log.problem("[app-dex] GAGAL: dex lama masih ada & folder baru gagal dibuat");
        return alt; // tak ada mkdirs, tapi listFiles() kosong -> dexApp akan gagal dengan pesan jelas
    }

    // ---- sentinel cache hasil merge res (tiru DexArchives.bucketVerified) ----
    private static final String SENTINEL_KIND = "res-merge-v1";

    /** Tulis bukti cache: format + jumlah file di [dir] + jumlah entri di [zip]. */
    private void writeSentinel(File mark, File dir, File zip) {
        // Tulis ke .tmp lalu ATOMIC_MOVE (ala CodeAssist markBucketVerified): pembaca tak pernah
        // melihat sentinel separuh. Kalau storage tak mendukung move atomik, fallback move biasa.
        String body = SENTINEL_KIND + "\nfiles=" + countFiles(dir) + "\nzip=" + countZipEntries(zip) + "\n";
        File tmp = new File(mark.getParentFile(), mark.getName() + ".tmp-" + System.nanoTime());
        try {
            Util.writeText(tmp, body);
            try {
                java.nio.file.Files.move(tmp.toPath(), mark.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception atomicFail) {
                java.nio.file.Files.move(tmp.toPath(), mark.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.problem("[res] gagal tulis sentinel: " + e.getMessage());
            tmp.delete();
        }
    }

    /** Apakah sentinel cocok dengan isi NYATA sekarang. Jumlah beda = cache terpotong -> jangan dipakai. */
    private boolean sentinelMatches(File mark, File dir, File zip) {
        String txt = read(mark);
        if (txt == null) return false;
        int files = -1, zipN = -1;
        for (String line : txt.split("\n")) {
            if (line.startsWith("files=")) files = parseIntOr(line.substring(6), -1);
            else if (line.startsWith("zip=")) zipN = parseIntOr(line.substring(4), -1);
        }
        if (!txt.contains(SENTINEL_KIND) || files < 0 || zipN < 0) return false;
        if (countFiles(dir) != files || countZipEntries(zip) != zipN) {
            log.log("[res] cache merge tidak cocok (terpotong?) -> merge ulang");
            return false;
        }
        return true;
    }

    private static int parseIntOr(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    /** Jumlah file reguler rekursif (0 bila bukan direktori). */
    private int countFiles(File dir) {
        if (dir == null || !dir.isDirectory()) return 0;
        File[] c = dir.listFiles();
        if (c == null) return 0;
        int n = 0;
        for (File f : c) n += f.isDirectory() ? countFiles(f) : 1;
        return n;
    }

    /** Jumlah entri (non-direktori) dalam zip; -1 bila tak bisa dibaca. */
    private int countZipEntries(File zip) {
        if (zip == null || !zip.isFile()) return -1;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zip)) {
            int n = 0;
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) if (!en.nextElement().isDirectory()) n++;
            return n;
        } catch (Exception e) { return -1; }
    }

    /** Bucket-lite: per-class intermediate dex + bucket merge. Butuh D8Entry mode archive/merge (r8.dex.zip baru). */
    private boolean dexAppBuckets(File classesDir, File dexDir) {
        List<File> classFiles = new ArrayList<>();
        collectClassFiles(classesDir, classFiles);
        // Kotlin classes (kotlin-classes/) ikut di-dex app.
        File ktClasses = new File(work, "kotlin-classes");
        if (ktClasses.isDirectory()) collectClassFiles(ktClasses, classFiles);
        if (classFiles.isEmpty()) { log.log("[app-dex] tidak ada class file"); return false; }

        // Stabil antar edit: basisnya core (di-clamp MAX_BUCKETS), dinaikkan hanya bila cakupan sangat besar.
        int cores = Runtime.getRuntime().availableProcessors();
        int chunkBound = MERGE_CHUNK > 0 ? (int) Math.ceil((double) classFiles.size() / MERGE_CHUNK) : cores;
        int numBuckets = Math.max(Math.min(cores, MAX_BUCKETS), chunkBound);
        numBuckets = Math.max(1, Math.min(numBuckets, MAX_BUCKETS));
        log.log("[app-dex] bucket-lite: " + classFiles.size() + " classes, " + numBuckets + " buckets" + (cfg.parallelDex ? " (PARALEL)" : ""));

        File bucketRoot = new File(work, "buckets"); bucketRoot.mkdirs();
        File dexCache = new File(work, "dexcache"); dexCache.mkdirs();

        File verFile = new File(bucketRoot, ".ver");
        String ver = read(verFile);
        if (!String.valueOf(BUCKET_CACHE_VERSION).equals(ver)) {
            log.log("[app-dex] bucket cache version berubah, bersihkan cache lama");
            deleteRecursive(bucketRoot); deleteRecursive(dexCache);
            bucketRoot.mkdirs(); dexCache.mkdirs();
            write(verFile, String.valueOf(BUCKET_CACHE_VERSION));
        }

        List<File> cpRaw = new ArrayList<>();
        if (tc.coreStubsJar() != null && tc.coreStubsJar().exists()) cpRaw.add(tc.coreStubsJar());
        cpRaw.addAll(resolveLibrariesCached());
        // DEDUP WAJIB: D8 ABORT ("Classpath type already present") bila dua entry classpath
        // mendefinisikan tipe sama. Nyata di proyek Kotlin: kotlin-stdlib.jar (aset toolchain)
        // + kotlin-stdlib-<ver>.jar (dependensi Maven) dua-duanya punya kotlin/jvm/functions/*.
        // classpathFor buang jar yang class-nya sudah disediakan jar sebelumnya.
        List<File> cpFiles = classpathFor(cpRaw, new HashMap<File, java.util.Set<String>>());
        cpFiles = dedupKotlinStdlib(cpFiles);   // D8: hanya boleh satu kotlin-stdlib

        Map<Integer, List<File>> bucketMap = new HashMap<>();
        Map<File, String> classRelAll = new HashMap<>();      // class -> relpath (dihitung SEKALI)
        Map<File, String> classHashAll = new HashMap<>();     // class -> hash konten (dihitung SEKALI)
        // FP-PAR-V1: hash konten class paralel; pemetaan bucket di bawah tetap urutan classFiles.
        List<String> classHashes = cachedHashes(classFiles);
        for (int classIdx = 0; classIdx < classFiles.size(); classIdx++) {
            File cf = classFiles.get(classIdx);
            // Rel path PER-ROOT: class Java relatif ke classesDir, class Kotlin relatif ke
            // kotlin-classes. Sebelumnya semua di-relativize ke classesDir -> class Kotlin dapat
            // "../kotlin-classes/..." -> path dex cache invalid -> "dex hilang setelah archive".
            String rel;
            if (ktClasses.isDirectory() && cf.getAbsolutePath().startsWith(ktClasses.getAbsolutePath()))
                rel = classRelPath(ktClasses, cf);
            else
                rel = classRelPath(classesDir, cf);
            classRelAll.put(cf, rel);
            classHashAll.put(cf, classHashes.get(classIdx));
            bucketMap.computeIfAbsent(bucketOf(rel, numBuckets), k -> new ArrayList<>()).add(cf);
        }

        List<File> bucketDexes = new ArrayList<>();
        List<Object[]> mergeJobs = new ArrayList<>(); // [bucketDir, manifest, newManifest, dexFiles, globals, b]
        boolean anyReMerged = false;                  // ada bucket yang perlu arsip/merge? (utk gerbang verifikasi)

        for (int b = 0; b < numBuckets; b++) {
            List<File> bucketClasses = bucketMap.get(b);
            if (bucketClasses == null || bucketClasses.isEmpty()) continue;
            File manifestFile = new File(bucketRoot, "b" + b + ".manifest");
            Map<String, String> oldManifest = readBucketManifest(manifestFile);
            // rel + hash konten sudah dihitung di classRelAll/classHashAll (satu walk). Pakai ulang,
            // jangan hitung ulang per bucket.
            Map<String, String> newManifest = new HashMap<>();
            for (File cf : bucketClasses) newManifest.put(classRelAll.get(cf), classHashAll.get(cf));
            File bucketDir = new File(bucketRoot, "g" + b);
            boolean manifestChanged = !oldManifest.equals(newManifest);
            boolean bucketDexMissing = !new File(bucketDir, "classes.dex").exists();
            if (!manifestChanged && !bucketDexMissing) {
                log.log("[bucket " + b + "] unchanged, reuse");
                bucketDexes.add(new File(bucketDir, "classes.dex"));
                continue;
            }
            anyReMerged = true;
            log.log("[bucket " + b + "] " + (manifestChanged ? "manifest changed" : "dex missing") + ", re-merge " + bucketClasses.size() + " classes");

            // Group nest: arsip seluruh nest yg berubah BARENG (D8 per-class butuh nest mate hadir).
            Map<String, List<File>> nestGroups = new HashMap<>();
            for (File cf : bucketClasses) nestGroups.computeIfAbsent(outerClassKey(classRelAll.get(cf)), k -> new ArrayList<>()).add(cf);
            List<File> needDex = new ArrayList<>();
            for (List<File> group : nestGroups.values()) {
                boolean anyChanged = false;
                for (File cf : group) {
                    String rel = classRelAll.get(cf);
                    File cachedDex = new File(dexCache, dexBasePath(rel) + ".dex");
                    // Bandingkan HASH KONTEN kelas, bukan mtime: di FUSE/ART mtime bisa tak naik saat file
                    // ditimpa (atau naik tanpa perubahan isi) -> dex lama dipakai utk kelas baru -> class
                    // hantu -> FC saat build ulang tanpa hapus folder. Hash menutup itu (ala CodeAssist
                    // DexArchives, relpath -> contentHash).
                    File hashFile = new File(dexCache, dexBasePath(rel) + ".dex.hash");
                    if (!cachedDex.exists() || !classHashAll.get(cf).equals(read(hashFile))) { anyChanged = true; break; }
                }
                if (anyChanged) needDex.addAll(group);
            }
            if (!needDex.isEmpty()) {
                log.log("[bucket " + b + "] archiving " + needDex.size() + " classes (" + nestGroups.size() + " nests)");
                // STRIP @kotlin.Metadata dulu. R8/D8 bundled (8.13) bawa kotlin-metadata-jvm lebih tua
                // dari compiler K2 2.4: saat tak bisa me-rewrite metadata ia melempar internal, cetak
                // WARNING, lalu KEMBALIKAN "sukses" tapi MENJATUHKAN seluruh output dex invocation itu
                // -> class Kotlin hilang diam-diam dari APK. Tanpa anotasi, D8 tak masuk jalur metadata
                // sama sekali. Ala CodeAssist DexArchives.strippedKotlinMetadata.
                List<File> dexInputs = stripMetadataForDex(needDex, dexCache);
                Boolean archiveOk = invokeBool("d8Archive",
                        new Class[]{int.class, File.class, java.util.List.class, java.util.List.class, File.class},
                        minApi, tc.androidJar(), cpFiles, dexInputs, dexCache);
                if (archiveOk == null || !archiveOk) {
                    // FALLBACK FORK: archiving adalah puncak pemakaian memori (baca seluruh nest +
                    // android.jar + library sekaligus). In-process memakai heap app host yang terbatas
                    // -> OOM/abort senyap. Fork dalvikvm beri heap sendiri (-Xmx) dan proses bersih.
                    log.problem("[app-dex] d8Archive in-process gagal -> fork");
                    List<String> cpS = new ArrayList<>();
                    for (File c : cpFiles) cpS.add(c.getAbsolutePath());
                    List<String> inS = new ArrayList<>();
                    for (File c : dexInputs) inS.add(c.getAbsolutePath());
                    if (!archiveFork(minApi, cpS, inS, dexCache.getAbsolutePath())) {
                        log.problem("[app-dex] d8Archive gagal (in-process + fork)"); return false;
                    }
                    log.log("[app-dex] archive via fork OK");
                }
            }

            List<File> dexFiles = new ArrayList<>();
            List<File> globalsFiles = new ArrayList<>();
            for (File cf : bucketClasses) {
                String rel = classRelAll.get(cf);
                File dexFile = new File(dexCache, dexBasePath(rel) + ".dex");
                if (!dexFile.exists()) { log.problem("[app-dex] dex hilang setelah archive: " + rel); return false; }
                // Catat hash kelas utk dex ini, supaya build berikut tahu dex-nya masih cocok (bukan mtime).
                write(new File(dexCache, dexBasePath(rel) + ".dex.hash"), classHashAll.get(cf));
                dexFiles.add(dexFile);
                File globalsFile = new File(dexCache, dexBasePath(rel) + ".globals");
                if (globalsFile.exists()) globalsFiles.add(globalsFile);
            }
            log.log("[bucket " + b + "] merging " + dexFiles.size() + " dex files" + (globalsFiles.isEmpty() ? "" : " + " + globalsFiles.size() + " globals"));
            mergeJobs.add(new Object[]{bucketDir, manifestFile, newManifest, dexFiles, globalsFiles, Integer.valueOf(b)});
        }

        // MERGE: paralel via fork bila diminta; fallback aman ke sequential in-process bila fork gagal.
        if (cfg.parallelDex && mergeJobs.size() > 1) {
            if (!mergeParallel(mergeJobs, cpFiles, bucketDexes)) {
                log.problem("[app-dex] merge PARALEL gagal -> fallback sequential in-process");
                if (!mergeSequential(mergeJobs, cpFiles, bucketDexes)) return false;
            }
        } else {
            if (!mergeSequential(mergeJobs, cpFiles, bucketDexes)) return false;
        }

        if (bucketDexes.isEmpty()) { log.log("[app-dex] tidak ada bucket dex dihasilkan"); return false; }

        // VERIFIKASI (ala CodeAssist DexArchives `dropped`): setiap .class yang bisa di-dex WAJIB punya .dex
        // di dexcache. D8 bisa lapor sukses tapi menjatuhkan kelas yang tak bisa diproses (metadata Kotlin
        // terlalu baru) — kelas itu lalu absen dari APK -> ClassNotFoundException saat app dibuka.
        //
        // Hemat: (a) hanya dijalankan bila ada bucket yang benar-benar di-arsip/merge (anyReMerged). Kalau
        // SEMUA bucket reuse, tak ada D8 jalan -> tak mungkin ada class dropped, jadi cek dilewati.
        // (b) pakai map yang sudah dihitung (classRelAll), tak walk ulang classes/, tak hitung rel lagi.
        if (anyReMerged) {
            List<String> dropped = new ArrayList<>();
            for (Map.Entry<File, String> e : classRelAll.entrySet()) {
                String rel = e.getValue();
                if (!dexableClass(rel)) continue;
                if (!new File(dexCache, dexBasePath(rel) + ".dex").exists()) dropped.add(rel);
            }
            if (!dropped.isEmpty()) {
                StringBuilder names = new StringBuilder();
                for (int k = 0; k < Math.min(5, dropped.size()); k++) {
                    if (k > 0) names.append(", ");
                    names.append(dropped.get(k).replace('/', '.').replace(".class", ""));
                }
                log.problem("[app-dex] " + dropped.size() + " class tak menghasilkan .dex (absen dari APK): "
                        + names + (dropped.size() > 5 ? ", …" : ""));
                return false;
            }
        }

        int i = 0;
        long tCopyApp = System.currentTimeMillis();   // DEXRES-V1: rincian biaya salin dex app
        for (File src : bucketDexes) {
            String destName = i == 0 ? "classes.dex" : "classes" + (i + 1) + ".dex";
            copyFile(src, new File(dexDir, destName));
            log.log("[app-dex] bucket " + i + " -> " + destName);
            i++;
        }
        log.log("[time] salin dex app: " + (System.currentTimeMillis() - tCopyApp) + " ms (" + bucketDexes.size() + " dex)");
        log.log("[app-dex] bucket-lite selesai: " + bucketDexes.size() + " dex files");
        return true;
    }

    /**
     * Salinan tiap class dengan @kotlin.Metadata dibuang, ditulis ke subdir "strip" di [cacheDir].
     * D8 tak bisa me-rewrite metadata Kotlin 2.4 dan MENJATUHKAN output dex-nya (tanpa exit bukan-nol),
     * jadi class Kotlin hilang diam-diam. Class tanpa anotasi dikembalikan apa adanya (tak disalin).
     */
    private List<File> stripMetadataForDex(List<File> classes, File cacheDir) {
        File stripDir = new File(cacheDir, "strip");
        stripDir.mkdirs();
        List<File> out = new ArrayList<File>();
        int stripped = 0;
        for (File cf : classes) {
            String rel = classRelPath(classesDir(), cf);
            if (cf.getAbsolutePath().startsWith(new File(work, "kotlin-classes").getAbsolutePath()))
                rel = classRelPath(new File(work, "kotlin-classes"), cf);
            File dst = new File(stripDir, rel);
            File r = KotlinMetadataStrip.strippedClass(cf, dst);
            if (r != cf) stripped++;
            out.add(r);
        }
        if (stripped > 0) log.log("[app-dex] strip @kotlin.Metadata dari " + stripped + " class");
        return out;
    }

    /** Archive via FORK dalvikvm. Xmx dinaikkan bertahap: heap besar bisa gagal dialokasi
     *  di device sempit, jadi coba naik dari 1g. */
    private boolean archiveFork(int minApi, List<String> classpath, List<String> inputs, String outDir) {
        if (!fork.available()) { log.problem("  [d8-archive] dalvikvm tidak ditemukan"); return false; }
        String[] ladder = {"1g", "2g", "3g"};
        for (String xmx : ladder) {
            if (fork.d8EntryArchive(tc.r8DexZip(), minApi, tc.androidJar(), classpath, inputs,
                    outDir, "-Xmx" + xmx)) return true;
        }
        return false;
    }

    /** Merge satu bucket in-process (D8 via refleksi). */
    private boolean mergeBucket(File bucketDir, File manifestFile, Map<String, String> newManifest,
                                List<File> dexFiles, List<File> globalsFiles, List<File> cpFiles) {
        Boolean mergeOk = invokeBool("d8Merge",
                new Class[]{int.class, File.class, java.util.List.class, java.util.List.class, java.util.List.class, File.class},
                minApi, tc.androidJar(), cpFiles, dexFiles, globalsFiles, bucketDir);
        if (mergeOk == null || !mergeOk) { log.problem("[app-dex] d8Merge gagal untuk bucket"); return false; }
        writeBucketManifest(manifestFile, newManifest);
        return true;
    }

    /**
     * Merge bucket SERENTAK via FORK dalvikvm terpisah (aman: tiap bucket proses sendiri, tak race
     * classloader in-process). Concurrency di-budget (mirip forkBudget CodeAssist): clamp(cores,1..3).
     * Setiap bucket -> D8Entry mode merge -> classes.dex di bucketDir.
     */
    private boolean mergeParallel(List<Object[]> jobs, List<File> cpFiles, List<File> bucketDexes) {
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        long availMb = availMemMb();
        int xmxMb = 768;
        // Xmx ladder ala CodeAssist: pilih tertinggi yg availMem >= 1.5*Xmx (FORK_HEADROOM_FACTOR).
        for (int x : new int[]{2048, 1536, 1024, 768}) {
            if (availMb <= 0 || availMb >= (long) (x * 1.5)) { xmxMb = x; break; }
        }
        // forkBudget ala CodeAssist: clamp(floor(availMem*0.5/xmx), 1, min(cores, MAX_CONCURRENT_FORKS=3)).
        // dexMergeForks > 0 dari module.toml -> override manual (1..16, user tanggung RAM).
        int budget;
        if (cfg != null && cfg.dexMergeForks > 0) {
            budget = Math.min(16, Math.max(1, cfg.dexMergeForks));
        } else if (availMb > 0) budget = (int) ((availMb * 0.5) / xmxMb);
        else budget = cores;
        budget = Math.min(3, Math.max(1, budget));
        log.log("[app-dex] merge PARALEL: " + jobs.size() + " bucket, budget " + budget + ", xmx " + xmxMb + "m, availRAM " + availMb + "MB");
        ExecutorService pool = Executors.newFixedThreadPool(budget);
        List<java.util.concurrent.Future<Boolean>> futures = new ArrayList<>();
        final int fxmx = xmxMb;
        for (final Object[] job : jobs) {
            futures.add(pool.submit(() -> {
                File bucketDir = (File) job[0];
                File manifestFile = (File) job[1];
                @SuppressWarnings("unchecked") Map<String, String> nm = (Map<String, String>) job[2];
                @SuppressWarnings("unchecked") List<File> df = (List<File>) job[3];
                @SuppressWarnings("unchecked") List<File> gf = (List<File>) job[4];
                List<String> cp = new ArrayList<>();
                for (File c : cpFiles) cp.add(c.getAbsolutePath());
                List<String> dFiles = new ArrayList<>();
                for (File d : df) dFiles.add(d.getAbsolutePath());
                List<String> gFiles = new ArrayList<>();
                for (File g : gf) gFiles.add(g.getAbsolutePath());
                boolean ok = fork.d8EntryMerge(tc.r8DexZip(), minApi, tc.androidJar(), cp, dFiles, gFiles,
                        bucketDir.getAbsolutePath(), "-Xmx" + fxmx + "m");
                if (ok) writeBucketManifest(manifestFile, nm);
                return Boolean.valueOf(ok);
            }));
        }
        boolean allOk = true;
        for (java.util.concurrent.Future<Boolean> f : futures) {
            try { if (!f.get().booleanValue()) allOk = false; }
            catch (Exception e) { allOk = false; log.problem("[app-dex] merge fork gagal: " + e.getMessage()); }
        }
        pool.shutdown();
        if (allOk) for (Object[] job : jobs) bucketDexes.add(new File((File) job[0], "classes.dex"));
        return allOk;
    }

    /** Merge SEMUA job bucket secara sequential in-process (perilaku lama). */
    private boolean mergeSequential(List<Object[]> jobs, List<File> cpFiles, List<File> bucketDexes) {
        for (Object[] job : jobs) {
            File bucketDir = (File) job[0];
            File manifestFile = (File) job[1];
            @SuppressWarnings("unchecked") Map<String, String> nm = (Map<String, String>) job[2];
            @SuppressWarnings("unchecked") List<File> df = (List<File>) job[3];
            @SuppressWarnings("unchecked") List<File> gf = (List<File>) job[4];
            if (!mergeBucket(bucketDir, manifestFile, nm, df, gf, cpFiles)) return false;
            bucketDexes.add(new File(bucketDir, "classes.dex"));
        }
        return true;
    }
    /** Heap worker Kotlin (MB): nilai config bila di-set; auto ladder ala CodeAssist (availMem >= 1.5*Xmx). */
    private int workerHeapAutoMb() {
        long availMb = availMemMb();
        for (int x : new int[]{2048, 1536, 1024, 768}) {
            if (availMb <= 0 || availMb >= (long) (x * 1.5)) return x;
        }
        return 1024;
    }

    private long availMemMb() {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return 0;
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return mi.availMem / (1024 * 1024);
        } catch (Throwable t) { return 0; }
    }

    /** Full dex (perilaku lama): classes.jar -> classes.dex via in-process D8 atau fork.
     *  classes.jar dibuat LAZY di sini (bucket-lite yg umum tak butuh jar). */
    private boolean dexAppFull(File classesDir, File dexDir) {
        File appDex = new File(dexDir, "classes.dex");
        long tJar = System.currentTimeMillis();
        if (!jarClasses(classesDir, new File(work, "classes.jar"))) return false;
        log.log("[time] jar: " + (System.currentTimeMillis() - tJar) + " ms");
        List<File> inputs = new ArrayList<>();
        inputs.add(new File(work, "classes.jar"));
        // Kotlin classes (kotlin-classes/) ikut di-dex app sebagai jar kedua.
        File ktClasses = new File(work, "kotlin-classes");
        if (ktClasses.isDirectory() && ktClasses.list() != null && ktClasses.list().length > 0) {
            File ktJar = new File(work, "kotlin-classes.jar");
            if (jarClasses(ktClasses, ktJar)) inputs.add(ktJar);
        }
        List<File> libs = resolveLibrariesCached();
        if (inProc()) {
            List<File> cpRaw = new ArrayList<>();
            if (tc.coreStubsJar() != null && tc.coreStubsJar().exists()) cpRaw.add(tc.coreStubsJar());
            cpRaw.addAll(libs);
            // Dedup sama seperti dexAppBuckets: hindari "Classpath type already present".
            List<File> cpFiles = classpathFor(cpRaw, new HashMap<File, java.util.Set<String>>());
        cpFiles = dedupKotlinStdlib(cpFiles);   // D8: hanya boleh satu kotlin-stdlib
                Boolean r = invokeBool("d8", new Class[]{int.class, File.class, java.util.List.class, java.util.List.class, File.class, boolean.class},
                    minApi, tc.androidJar(), cpFiles, inputs, dexDir, false);
            if (r != null) return r;
            log.problem("[fallback] d8-app in-process gagal -> fork");
        }
        List<String> cp = new ArrayList<>();
        cp.add(tc.androidJar().getAbsolutePath());
        if (tc.coreStubsJar() != null && tc.coreStubsJar().exists()) cp.add(tc.coreStubsJar().getAbsolutePath());
        for (File l : libs) cp.add(l.getAbsolutePath());
        List<String> inStrs = new ArrayList<>();
        for (File x : inputs) inStrs.add(x.getAbsolutePath());
        if (!fork.available()) { log.problem("  [d8] dalvikvm tidak ditemukan"); return false; }
        return fork.d8WithClasspath(tc.r8DexZip(), minApi, cp, inStrs, dexDir);
    }

    /** Sign APK. In-process (ApkSigner) dulu; kalau error SISTEM -> fallback fork. */
    private boolean runSign(File pkgApk, File outApk) {
        if (inProc()) {
            Boolean r = invokeBool("apksig", new Class[]{File.class, File.class, File.class, String.class, String.class},
                    pkgApk, outApk, tc.debugP12(), "androiddebugkey", "android");
            if (r != null) return r;
            log.problem("[fallback] apksig in-process gagal -> fork");
        }
        if (!fork.available()) { log.problem("  [sign] dalvikvm tidak ditemukan"); return false; }
        return fork.apksig(tc.apksigDexZip(), pkgApk, outApk, tc.debugP12());
    }

    /**
     * Panggil method Boolean pada tool in-process via refleksi. Return:
     *   true/false  = hasil method (sukses / error user) tanpa sistem-error.
     *   null        = in-process TIDAK bisa diandalkan (throw/sistem) -> pemanggil fallback fork.
     */
    private Boolean invokeBool(String method, Class<?>[] pt, Object... args) {
        try {
            java.lang.reflect.Method m = inproc.getClass().getMethod(method, pt);
            return (Boolean) m.invoke(inproc, args);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable c = ite.getCause();
            // detail lengkap sudah di-log oleh InProcessTools (logErr). Di sini cukup tanda fallback.
            log.log("  [inprocess] " + method + " gagal -> fallback fork");
            return null; // sistem error -> fallback fork
        } catch (Exception e) {
            log.log("  [inprocess] " + method + " tak bisa dipanggil: " + e.getMessage());
            return null;
        }
    }

    private List<String> toStr(List<File> files) {
        List<String> r = new ArrayList<>();
        for (File f : files) r.add(f.getAbsolutePath());
        return r;
    }

    // ---- library resolve (cache disk) ----
    private List<File> resolvedLibs = null;
    /**
     * Kumpulkan library lokal di app/libs/ (ala CodeAssist AarExtractor.explode):
     *   *.jar       -> classpath langsung ([outJars]), tanpa explode;
     *   *.aar       -> explode: classes.jar + libs/*.jar -> [outJars]; res/ -> aapt2;
     *                  assets/ -> [assetsDirs]; jni/<abi>/ -> [jniLibDirs].
     * Idempotent: pakai marker ".exploded" seperti CodeAssist (bukan cek classes.jar — itu ditulis di
     * tengah stream sehingga crash separuh jalan bisa disalah-artikan "selesai").
     */
    private void explodeLocalAars(File projectRoot, List<File> outJars) {
        File libsDir = new File(ProjectConfig.appDir(projectRoot), "libs");
        if (!libsDir.isDirectory()) return;
        File[] files = libsDir.listFiles();
        if (files == null) return;
        Arrays.sort(files, java.util.Comparator.comparing(File::getName));
        for (File f : files) {
            if (!f.isFile()) continue;
            // jar lokal di app/libs/ -> classpath langsung (tanpa explode).
            if (f.getName().endsWith(".jar")) {
                outJars.add(f);
                log.log("[lib] " + f.getName() + " -> classpath");
                continue;
            }
            if (!f.getName().endsWith(".aar")) continue;
            localAarFiles.add(f);
            try {
                File into = new File(work, "aars/" + f.getName());
                if (!new File(into, ".exploded").isFile()) unzipInto(f, into);
                File cj = new File(into, "classes.jar");
                if (cj.isFile()) outJars.add(cj);
                File innerLibs = new File(into, "libs");
                File[] il = innerLibs.listFiles();
                if (il != null) for (File j : il) if (j.getName().endsWith(".jar")) outJars.add(j);
                File r = new File(into, "res");
                if (r.isDirectory()) localAarResDirs.add(r);
                File a = new File(into, "assets");
                if (a.isDirectory()) assetsDirs.add(a);
                File j = new File(into, "jni");
                if (j.isDirectory()) jniLibDirs.add(j);
                log.log("[aar] " + f.getName() + " -> classes.jar"
                        + (a.isDirectory() ? " +assets" : "") + (j.isDirectory() ? " +jni" : ""));
            } catch (Exception e) {
                log.problem("[aar] explode gagal " + f.getName() + ": " + e.getMessage());
            }
        }
    }

    /** Ekstrak zip [aar] ke [into] lalu tulis marker ".exploded" TERAKHIR (sinyal selesai). */
    private void unzipInto(File aar, File into) throws Exception {
        Util.deleteRecursive(into);
        into.mkdirs();
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(aar)) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            String base = into.getCanonicalPath();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry e = en.nextElement();
                File target = new File(into, e.getName());
                if (!target.getCanonicalPath().startsWith(base)) continue;   // zip-slip
                if (e.isDirectory()) { target.mkdirs(); continue; }
                target.getParentFile().mkdirs();
                try (InputStream in = zf.getInputStream(e);
                     java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                    Util.copy(in, out);
                }
            }
        }
        Util.writeText(new File(into, ".exploded"), "ok");
    }

    /** Namespace AAR lokal dari AndroidManifest.xml yang sudah diekstrak (work/aars/<name>.aar/).
     *  Meniru `package` di AAR manifest. Return null bila tak terbaca. */
    private String localAarPackage(File resDir) {
        File aar = resDir.getParentFile();
        File mf = aar != null ? new File(aar, "AndroidManifest.xml") : null;
        if (mf == null || !mf.isFile()) return null;
        try {
            byte[] d = Util.readBytes(mf);
            // Manifest AAR bisa XML TEKS (bukan AXML biner) — decodeAxmlPackage hanya paham AXML,
            // jadi coba teks dulu (regex ala readManifestPackage), baru fallback ke AXML.
            String txt = new String(d, "UTF-8");
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("<manifest\\b[^>]*\\bpackage\\s*=\\s*\"([^\"]+)\"")
                    .matcher(txt);
            if (m.find()) return m.group(1);
            return decodeAxmlPackage(d);
        } catch (Exception e) { return null; }
    }

    private List<File> resolveLibraries() {
    if (resolvedLibs != null) return resolvedLibs;
    resolvedLibs = new ArrayList<>();
    if (cfg.implementation.isEmpty()) return resolvedLibs;
    File libsJson = new File(work, "libraries.json");
    String fp = libsFingerprint();
    List<File> cached = readLibsCache(libsJson, fp);
    if (cached != null) { resolvedLibs = cached; log.log("[deps] pakai cache libraries.json (" + cached.size() + ")"); return resolvedLibs; }
    com.ikram.apkbuild.deps.MavenResolver r = new com.ikram.apkbuild.deps.MavenResolver(new File(ctx.getFilesDir(), "libraries"), log);
    // resolve transitif (baca .pom): centang induk -> anak ter-tarik, newest-wins + dedup
    List<File> artifacts = r.resolve(cfg.implementation);
    for (File a : artifacts) {
     if (a.getName().endsWith(".aar")) { File cj = r.classesJarFromAar(a); if (cj != null) resolvedLibs.add(cj); }
     else resolvedLibs.add(a);
    }
    // GUARD: jangan tulis cache bila resolve menghasilkan LEBIH SEDIKIT dari jumlah deklarasi
    // langsung — artinya walk transitif gagal (jaringan/POM tak terjangkau) dan hasilnya tak
    // lengkap. Dulu cache ditulis apa adanya -> resolve gagal sekali MENGHAPUS transitive dari
    // cache -> build berikutnya "pakai cache" dgn 3 jar -> Kotlin/ECJ "Unresolved reference".
    // Cache yg sudah ada dipertahankan (tak ditimpa) supaya resolve gagal tak merusak cache baik.
    if (resolvedLibs.size() >= cfg.implementation.size()) writeLibsCache(libsJson, fp, resolvedLibs);
    else log.problem("[deps] resolve tak lengkap (" + resolvedLibs.size() + " < " + cfg.implementation.size() + " deklarasi) -> cache TIDAK ditulis");
    return resolvedLibs;
    }

    /** Fingerprint daftar dependensi yg dideklarasi (utk validasi cache libraries.json). */
    private String libsFingerprint() {
    StringBuilder sb = new StringBuilder();
    // Sertakan aturan resolusi (alignment) ke fingerprint: cache libraries.json hanya valid
    // bila aturan yg menghasilkannya sama. Naikkan angka saat ALIGNMENTS MavenResolver berubah.
    sb.append("align=2").append((char) 10);
    for (String c : cfg.implementation) sb.append(c).append('\n');
    return Util.hashString(sb.toString());
    }

    /** Baca cache libraries.json; return list path bila fingerprint cocok & semua file ada, else null. */
    private List<File> readLibsCache(File f, String fp) {
    if (!f.exists()) return null;
    String t = read(f);
    if (t == null) return null;
    String[] lines = t.split("\n");
    if (lines.length == 0 || !lines[0].equals("fp=" + fp)) return null;
    List<File> out = new ArrayList<>();
    for (int i = 1; i < lines.length; i++) {
     String p = lines[i].trim();
     if (p.isEmpty()) continue;
     File x = new File(p);
     if (!x.exists()) return null;  // artifact hilang -> resolve ulang
     out.add(x);
    }
    return out.isEmpty() ? null : out;
    }

    /** Tulis cache libraries.json (fingerprint + path tiap jar classes). */
    private void writeLibsCache(File f, String fp, List<File> libs) {
    StringBuilder sb = new StringBuilder("fp=").append(fp).append('\n');
    for (File l : libs) sb.append(l.getAbsolutePath()).append('\n');
    write(f, sb.toString());
    }
 
    /**
     * Konflik dependency "newest-wins" (meniru CodeAssist ConflictPolicy.NEWEST): untuk koordinat
     * yg SAMA group:artifact (versi beda), pertahankan SATU versi tertinggi. Tanpa resolve transitif
     * (host sederhana); berlaku utk coords yg di-list di module.toml.
     */
    private List<String> newestWins(List<String> coords) {
        java.util.LinkedHashMap<String, String> best = new java.util.LinkedHashMap<>(); // ga -> coord
        for (String c : coords) {
            String[] p = c.split(":");
            if (p.length < 3) { best.putIfAbsent(c, c); continue; }
            String ga = p[0] + ":" + p[1];
            String prev = best.get(ga);
            if (prev == null || compareVersion(p[2], prev.split(":")[2]) > 0) best.put(ga, c);
        }
        return new ArrayList<>(best.values());
    }

    /** Bandingkan 2 versi Maven sederhana (token numerik/qualifier). Return >0 bila a lebih baru. */
    private static int compareVersion(String a, String b) {
        java.util.List<String> ta = versionTokens(a), tb = versionTokens(b);
        int n = Math.max(ta.size(), tb.size());
        for (int i = 0; i < n; i++) {
            String x = i < ta.size() ? ta.get(i) : "0";
            String y = i < tb.size() ? tb.get(i) : "0";
            int cx = compareToken(x, y);
            if (cx != 0) return cx;
        }
        return 0;
    }
    private static java.util.List<String> versionTokens(String v) {
        java.util.List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        boolean num = false;
        for (int i = 0; i < v.length(); i++) {
            char ch = v.charAt(i);
            boolean d = ch >= '0' && ch <= '9';
            if (ch == '.' || ch == '-' || ch == '_') { if (sb.length() > 0) { out.add(sb.toString()); sb.setLength(0); } num = false; continue; }
            if (d != num && sb.length() > 0) { out.add(sb.toString()); sb.setLength(0); }
            sb.append(ch); num = d;
        }
        if (sb.length() > 0) out.add(sb.toString());
        return out;
    }
    private static int compareToken(String a, String b) {
        boolean an = isNum(a), bn = isNum(b);
        if (an && bn) return Long.compare(Long.parseLong(a), Long.parseLong(b));
        if (an) return 1;              // angka > qualifier
        if (bn) return -1;
        return a.compareToIgnoreCase(b);
    }
    private static boolean isNum(String s) { if (s.isEmpty()) return false; for (char c : s.toCharArray()) if (c < '0' || c > '9') return false; return true; }
    private List<File> resolveLibrariesCached() {
        if (resolvedLibs != null) return resolvedLibs;
        return resolveLibraries();
    }

    // ---- jar ----
    private boolean jarClasses(File classesDir, File outJar) {
        if (!classesDir.exists() || classesDir.list().length == 0) {
            // mungkin hanya R di gen; pastikan minimal ada
            log.log("[jar] classesDir kosong");
            return false;
        }
        try {
            outJar.getParentFile().mkdirs();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(outJar))) {
                addDirToZip(classesDir, classesDir, zos);
            }
            return true;
        } catch (Exception e) { log.problem("jar gagal: " + e.getMessage()); return false; }
    }
    /** Sort wajib: urutan zip memengaruhi byte jar. listFiles() tak terurut -> jar berubah tiap build
     *  walau isi sama -> hash jar (dipakai cache bucket/lib-dex) invalid terus. Ala CodeAssist jarClasses. */
    private void addDirToZip(File root, File f, ZipOutputStream zos) throws Exception {
        if (f.isDirectory()) {
            File[] c = f.listFiles();
            if (c != null) {
                java.util.Arrays.sort(c, java.util.Comparator.comparing(File::getName));
                for (File x : c) addDirToZip(root, x, zos);
            }
        }
        else {
            String rel = f.getPath().substring(root.getPath().length() + 1);
            zos.putNextEntry(new ZipEntry(rel));
            try (InputStream in = new FileInputStream(f)) { Util.copy(in, zos); }
            zos.closeEntry();
        }
    }

    // ---- package ----
    private boolean packageApk(File dexDir, File outApk) {
        if (dexDir == null) { log.problem("[package] direktori dex null"); return false; }
        try {
            // Cache per-tahap ala CodeAssist TaskExecutorImpl: skip bila fingerprint INPUT (ap_ +
            // dex + assets + jniLibs) DAN fingerprint OUTPUT (isi APK lama) sama seperti catatan
            // sebelumnya. Output ikut di-hash — kalau APK dihapus/dirusak, cache gugur & dibangun ulang.
            // CEK MURAH dulu (stat, bukan hash isi): kalau outApk + .pkg-fp belum ada, tak ada yg
            // bisa di-skip -> langsung bangun, JANGAN buang ~19 MB baca-hash input yg tak berguna.
            // Urutan penting: paket ini menggantikan copy+zip 2.5 s dgn stat + hash input; kalau
            // hash dijalankan walau cache mustahil cocok, biaya naik tanpa manfaat.
            File pkgFpFile = new File(work, ".pkg-fp");
            String prevFp = outApk.isFile() ? read(pkgFpFile) : null;
            String inFp = null;
            if (prevFp != null) {
                String[] parts = prevFp.split("\n");
                if (parts.length >= 2 && parts[1].equals(cachedHash(outApk))) {
                    inFp = packageInputFp(dexDir);          // output cocok -> baru hitung input
                    if (inFp != null && parts[0].equals(inFp)) {
                        log.log("[package] up-to-date (skip, " + outApk.length() + " bytes)");
                        return true;
                    }
                }
            }
            outApk.getParentFile().mkdirs();
            try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(outApk))) {
                File ap_ = new File(work, "resources.ap_");
                if (ap_.exists()) copyZipEntries(ap_, zos);
                // dex: classes.dex, classes2.dex, ... ala CodeAssist ApkPackaging: kumpulkan SEMUA .dex,
                // sort, lalu RENUMBER paksa 1..N (bukan pakai nama file). Ini bikin penomoran kebal
                // terhadap sisa dex dari build lama: tak mungkin ada lubang/duplikat nomor, sehingga ART
                // selalu memuat seluruh rentang. Pakai nama file mentah berisiko ("classes10" < "classes2").
                File[] dx = dexDir.listFiles();
                if (dx != null) {
                    java.util.List<File> dexList = new java.util.ArrayList<>();
                    for (File d : dx) if (d.getName().endsWith(".dex") && d.isFile()) dexList.add(d);
                    dexList.sort(java.util.Comparator.comparingInt(this::dexNumber));
                    int i = 0;
                    for (File d : dexList) {
                        String nm = (i == 0) ? "classes.dex" : "classes" + (i + 1) + ".dex";
                        zos.putNextEntry(new ZipEntry(nm));
                        try (InputStream in = new FileInputStream(d)) { Util.copy(in, zos); }
                        zos.closeEntry();
                        i++;
                    }
                    log.log("[package] " + dexList.size() + " dex (renumber 1.." + i + ")");
                } else {
                    log.problem("[package] direktori dex tidak terbaca: " + dexDir);
                }

                // assets/** + lib/<abi>/** — ala CodeAssist ApkPackaging.assembleApk langkah 3 & 4.
                // Dedup lewat [written]: aapt2 (manifest/arsc/res) ditulis DULUAN sehingga tak bisa
                // ditimpa. Stream 8 KB via Util.copy — native .so & rootfs tar.gz file terbesar di APK.
                Set<String> written = new HashSet<>();
                int nAssets = 0, nLibs = 0;
                for (File dir : assetsDirs) {
                    if (!dir.isDirectory()) continue;
                    for (File f : listFilesRec(dir)) {
                        String nm = "assets/" + relPath(dir, f);
                        if (!written.add(nm)) continue;
                        zos.putNextEntry(new ZipEntry(nm));
                        try (InputStream in = new FileInputStream(f)) { Util.copy(in, zos); }
                        zos.closeEntry();
                        nAssets++;
                    }
                }
                // jniLibDirs ber-layout "<abi>/*" (dari src/main/jniLibs maupun AAR jni/) -> prefix "lib/".
                // SEMUA file diambil (bukan cuma *.so): libproot-loader & libtalloc.so.2 wajib ikut.
                for (File dir : jniLibDirs) {
                    if (!dir.isDirectory()) continue;
                    for (File f : listFilesRec(dir)) {
                        String nm = "lib/" + relPath(dir, f);
                        if (!written.add(nm)) continue;
                        zos.putNextEntry(new ZipEntry(nm));
                        try (InputStream in = new FileInputStream(f)) { Util.copy(in, zos); }
                        zos.closeEntry();
                        nLibs++;
                    }
                }
                log.log("[package] assets=" + nAssets + " nativeLibs=" + nLibs);

                // Java resources dari library jar (non-.class) -> root APK, ala AGP mergeJavaResource +
                // CodeAssist ApkPackaging langkah 5. Tanpa ini, resource di dalam jar (mis. font default
                // libGDX lsans-15.fnt/.png, .properties, .glsl) HILANG -> Classpath File not found saat
                // runtime. Aturan: buang .class (sudah di-dex) + exclude default AGP (META-INF tanda tangan,
                // lisensi, metadata, file tersembunyi). First-wins lewat [written]: aapt2 ditulis duluan
                // sehingga manifest/arsc/res-nya tak bisa ditimpa.
                int nJres = 0;
                if (stLibJars != null) {
                    for (File j : stLibJars) {
                        if (!j.isFile() || !j.getName().endsWith(".jar")) continue;
                        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(j)) {
                            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
                            while (en.hasMoreElements()) {
                                java.util.zip.ZipEntry e = en.nextElement();
                                if (e.isDirectory()) continue;
                                String nm = e.getName();
                                if (nm.endsWith(".class") || javaResExcluded(nm)) continue;
                                if (!written.add(nm)) continue;   // aapt2 / jar sebelumnya menang
                                zos.putNextEntry(new java.util.zip.ZipEntry(nm));
                                try (InputStream in = zf.getInputStream(e)) { Util.copy(in, zos); }
                                zos.closeEntry();
                                nJres++;
                            }
                        } catch (Exception ee) {
                            log.problem("[jres] skip " + j.getName() + ": " + ee.getMessage());
                        }
                    }
                }
                if (nJres > 0) log.log("[package] java-resources=" + nJres);
            }
            if (inFp == null) inFp = packageInputFp(dexDir);
            if (inFp != null) write(pkgFpFile, inFp + "\n" + cachedHash(outApk) + "\n");
            return true;
        } catch (Exception e) { log.problem("package gagal: " + e.getMessage()); return false; }
    }

    /** Fingerprint INPUT tahap package: ap_ + semua dex + assets + jniLibs (isi, ala putDirContent
     *  CodeAssist). Null bila ada bagian yang tak terbaca & tak bisa di-hash dengan aman. */
    private String packageInputFp(File dexDir) {
        if (dexDir == null) return null;   // tak ada dir dex -> tak bisa di-hash -> biar path pemanggil putuskan
        FpBuilder sb = new FpBuilder();
        File ap_ = new File(work, "resources.ap_");
        if (!ap_.isFile()) return null;
        sb.append("ap:").append(ap_.length()).append(':').appendCachedHash(ap_).append('|');
        File[] dx = dexDir.listFiles();
        if (dx == null) return null;
        java.util.List<File> dexList = new ArrayList<>();
        for (File d : dx) if (d.getName().endsWith(".dex") && d.isFile()) dexList.add(d);
        dexList.sort(java.util.Comparator.comparing(File::getName));
        for (File d : dexList) sb.append("dex:").append(d.getName()).append(':').appendCachedHash(d).append('|');
        for (File dir : assetsDirs) {
            sb.append("assets-dir:").append(dir.getAbsolutePath()).append('|');
            for (File f : listFilesRec(dir)) sb.append(relPath(dir, f)).append(':').appendCachedHash(f).append('|');
        }
        for (File dir : jniLibDirs) {
            sb.append("jni-dir:").append(dir.getAbsolutePath()).append('|');
            for (File f : listFilesRec(dir)) sb.append(relPath(dir, f)).append(':').appendCachedHash(f).append('|');
        }
        // jar library ikut di-hash: resource non-.class-nya dipaket ke APK (lihat packageApk), jadi
        // tukar jar (isi resource berubah) WAJIB membatalkan cache package.
        if (stLibJars != null) {
            for (File j : stLibJars) {
                if (j == null || !j.isFile() || !j.getName().endsWith(".jar")) continue;
                sb.append("jres-jar:").append(j.getName()).append(':').appendCachedHash(j).append('|');
            }
        }
        // R.jar + classes/: kunci anti "arsc baru + dex lama". resources.ap_ memuat TABEL ID;
        // R.jar dan classes/ menentukan id yang benar-benar tertanam di dex. Bila resources.ap_
        // berubah (id baru) tapi dex tak ikut berubah, package boleh skip lama -> APK punya layout
        // baru tapi dex cari id lama -> findViewById() null -> FC. Sertakan keduanya di kunci.
        File rj = new File(work, "R.jar");
        if (rj.isFile()) sb.append("rjar:").append(rj.length()).append(':').appendCachedHash(rj).append('|');
        File cd = classesDir();
        if (cd.isDirectory()) {
            java.util.List<File> cls = new ArrayList<>();
            for (File f : listFilesRec(cd)) if (f.getName().endsWith(".class")) cls.add(f);
            cls.sort(java.util.Comparator.comparing(File::getAbsolutePath));
            for (File f : cls) sb.append("cls:").append(f.getName()).append(':').appendCachedHash(f).append('|');
        }
        return sb.hash();
    }

    /** Apakah entry jar [name] dibuang dari APK (aturan default AGP mergeJavaResource, ala
     *  AndroidFacet.DEFAULT_RESOURCE_EXCLUDES CodeAssist). .class selalu dibuang (sudah di-dex). */
    private static boolean javaResExcluded(String name) {
        if (name.endsWith("/")) return true;
        // META-INF: tanda tangan jar (invalid setelah repack), manifest per-jar, metadata tooling/lisensi.
        if (name.startsWith("META-INF/")) {
            String r = name.substring("META-INF/".length());
            if (r.indexOf('/') < 0) {   // tepat di bawah META-INF/
                String u = r.toUpperCase(java.util.Locale.ROOT);
                if (u.startsWith("LICENSE") || u.startsWith("NOTICE") || u.equals("DEPENDENCIES")
                        || u.equals("MANIFEST.MF")) return true;
                if (u.endsWith(".DSA") || u.endsWith(".EC") || u.endsWith(".SF") || u.endsWith(".RSA")
                        || u.endsWith(".KOTLIN_MODULE") || u.endsWith(".VERSION")) return true;
            }
            if (r.startsWith("maven/") || r.startsWith("proguard/") || r.startsWith("com.android.tools/")) return true;
        }
        // root: NOTICE/LICENSE + metadata Kotlin + probe coroutines debug.
        if (name.equals("NOTICE") || name.equals("NOTICE.txt") || name.equals("LICENSE") || name.equals("LICENSE.txt")
                || name.equals("DebugProbesKt.bin") || name.endsWith(".kotlin_metadata")) return true;
        // file tersembunyi (/**/.*) di komponen mana pun.
        for (String seg : name.split("/")) if (seg.startsWith(".")) return true;
        return false;
    }

    /** Semua file reguler di bawah [root], urut path (deterministik, ala ApkPackaging.allFiles). */
    private static List<File> listFilesRec(File root) {
        List<File> out = new ArrayList<>();
        File[] c = root.listFiles();
        if (c == null) return out;
        Arrays.sort(c, java.util.Comparator.comparing(File::getName));
        for (File f : c) {
            if (f.isDirectory()) out.addAll(listFilesRec(f));
            else if (f.isFile()) out.add(f);
        }
        return out;
    }

    /** Path [f] relatif terhadap [root] dengan pemisah '/'. */
    private static String relPath(File root, File f) {
        return root.toURI().relativize(f.toURI()).getPath();
    }

    /** Nomor dex dari nama file: "classes.dex"=1, "classes2.dex"=2, "classes10.dex"=10. 0 bila bukan dex. */
    private int dexNumber(File f) {
        String n = f.getName();
        if (!n.startsWith("classes") || !n.endsWith(".dex")) return 0;
        String mid = n.substring("classes".length(), n.length() - ".dex".length());
        if (mid.isEmpty()) return 1;
        try { return Integer.parseInt(mid); } catch (NumberFormatException e) { return 0; }
    }

    private void copyZipEntries(File src, ZipOutputStream zos) throws Exception {
        try (ZipFile zf = new ZipFile(src)) {
            java.util.Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                ZipEntry ne = new ZipEntry(e.getName());
                ne.setMethod(e.getMethod());
                if (e.getMethod() == ZipEntry.STORED) {
                    ne.setSize(e.getSize());
                    ne.setCompressedSize(e.getCompressedSize());
                    ne.setCrc(e.getCrc());
                }
                zos.putNextEntry(ne);
                try (InputStream in = zf.getInputStream(e)) { Util.copy(in, zos); }
                zos.closeEntry();
            }
        }
    }

    // ---- hash / fingerprint / misc ----
    /** Kumpulkan SEMUA file .kt di [dir] (rekursif) — Kotlin compile. */
    private void collectKotlin(File dir, List<File> out) {
        if (dir.isDirectory()) { File[] c = dir.listFiles(); if (c != null) for (File f : c) { if (f.isDirectory()) collectKotlin(f, out); else if (f.getName().endsWith(".kt")) out.add(f); } }
    }

    private void collectJava(File dir, List<File> out) {
        if (dir.isDirectory()) { File[] c = dir.listFiles(); if (c != null) for (File f : c) { if (f.isDirectory()) collectJava(f, out); else if (f.getName().endsWith(".java")) out.add(f); } }
    }

    /** Nama file R.java atau R$*.java (aapt2 menulis satu R.java per package; R$* hanya bila ada). */
    private static boolean isRJava(File f) {
        String n = f.getName();
        return n.equals("R.java") || (n.startsWith("R$") && n.endsWith(".java"));
    }

    /** True bila [dir] masih menyimpan minimal satu R.java (app atau library). */
    /** mtime terbaru di bawah [dir] (rekursif); 0 bila tak ada file. */
    private long newestMtime(File dir) {
        long t = 0;
        for (File f : listFilesRec(dir)) {
            long m = f.lastModified();
            if (m > t) t = m;
        }
        return t;
    }

    private boolean hasAnyRJava(File dir) {
        if (!dir.isDirectory()) return false;
        File[] c = dir.listFiles();
        if (c == null) return false;
        for (File f : c) {
            if (f.isDirectory()) { if (hasAnyRJava(f)) return true; }
            else if (isRJava(f)) return true;
        }
        return false;
    }

    /** Semua file R.java di bawah [dir] (app + library dari --extra-packages). */
    private void collectRFiles(File dir, List<File> out) {
        if (!dir.isDirectory()) return;
        File[] c = dir.listFiles();
        if (c == null) return;
        for (File f : c) {
            if (f.isDirectory()) collectRFiles(f, out);
            else if (f.getName().equals("R.java")) out.add(f);
        }
        java.util.Collections.sort(out, java.util.Comparator.comparing(File::getAbsolutePath));
    }

    /** Fingerprint isi gabungan daftar file (path + hash isi) — utk cache R.jar. */
    private String dirFingerprintOf(List<File> files) {
        FpBuilder sb = new FpBuilder();
        List<File> sorted = new ArrayList<>(files);
        java.util.Collections.sort(sorted, java.util.Comparator.comparing(File::getAbsolutePath));
        for (File f : sorted) sb.append(f.getAbsolutePath()).append(':').appendCachedHash(f).append('|');
        return sb.hash();
    }

    /** Ekstrak semua entri `.class` dari [jar] ke [outDir], timpa. Return jumlah class yang ditulis. */
    /** Hitung file .class di bawah [dir] (rekursif). Dipakai memastikan classes/ terisi. */
    private int countClassesIn(File dir) {
        int n = 0;
        File[] c = dir.listFiles();
        if (c == null) return 0;
        for (File f : c) {
            if (f.isDirectory()) n += countClassesIn(f);
            else if (f.getName().endsWith(".class")) n++;
        }
        return n;
    }

    private int extractClasses(File jar, File outDir) {
        int n = 0;
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar)) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry e = en.nextElement();
                if (e.isDirectory() || !e.getName().endsWith(".class")) continue;
                File dest = new File(outDir, e.getName());
                dest.getParentFile().mkdirs();
                try (java.io.InputStream in = zf.getInputStream(e); java.io.FileOutputStream fos = new java.io.FileOutputStream(dest)) {
                    Util.copy(in, fos);
                }
                n++;
            }
        } catch (Exception ex) {
            log.problem("[R] ekstrak R.jar gagal: " + ex.getMessage());
            return 0;
        }
        return n;
    }

    /** DEXRES-V1: sentinel ekstraksi R: md5 R.jar + path classesDir + daftar relpath\tukuran.
     *  Return jumlah class bila sentinel cocok DAN semua file hasil ekstraksi ada dgn ukuran
     *  persis; 0 bila ragu (pemanggil ekstrak penuh). Isi file tak di-hash ulang (itu meniadakan
     *  hematnya); identitas R.jar dijaga md5 isi, dan classes/ adalah artefak build yang hanya
     *  ditulis ECJ/ekstraksi ini — syncClassManifest mempertahankan class R (rKeepKeys). */
    private int rExtractIntactCount(File rJar, File classesDir) {
        try {
            String txt = read(new File(work, ".r-extract-fp"));
            if (txt == null) return 0;
            String[] lines = txt.split("\n");
            if (lines.length < 3 || !"r-extract-v1".equals(lines[0].trim())) return 0;
            if (!classesDir.getAbsolutePath().equals(lines[1].trim())) return 0;
            String jarMd5 = Util.md5(rJar);
            if (jarMd5 == null || !jarMd5.equals(lines[2].trim())) return 0;
            int n = 0;
            for (int i = 3; i < lines.length; i++) {
                String line = lines[i];
                if (line.isEmpty()) continue;
                int tab = line.lastIndexOf('\t');
                if (tab <= 0) return 0;
                long size = Long.parseLong(line.substring(tab + 1).trim());
                File f = new File(classesDir, line.substring(0, tab));
                if (!f.isFile() || f.length() != size) return 0;
                n++;
            }
            return n;
        } catch (Exception e) { return 0; }
    }

    /** DEXRES-V1: tulis sentinel ekstraksi R sesudah ekstraksi sukses (tmp + move). Gagal tulis
     *  sentinel bukan kegagalan build: build berikut cukup ekstrak ulang. */
    private void writeRExtractSentinel(File rJar, File classesDir, int extracted) {
        try {
            String jarMd5 = Util.md5(rJar);
            if (jarMd5 == null) return;
            StringBuilder sb = new StringBuilder();
            sb.append("r-extract-v1\n").append(classesDir.getAbsolutePath()).append('\n')
              .append(jarMd5).append('\n');
            int n = 0;
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(rJar)) {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    java.util.zip.ZipEntry e = en.nextElement();
                    if (e.isDirectory() || !e.getName().endsWith(".class")) continue;
                    sb.append(e.getName()).append('\t').append(e.getSize()).append('\n');
                    n++;
                }
            }
            if (n != extracted) return;   // jar berubah di tengah jalan -> jangan catat sentinel ragu
            File mark = new File(work, ".r-extract-fp");
            File tmp = new File(work, ".r-extract-fp.tmp-" + System.nanoTime());
            Util.writeText(tmp, sb.toString());
            try {
                java.nio.file.Files.move(tmp.toPath(), mark.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception mv) {
                mark.delete();
                if (!tmp.renameTo(mark)) tmp.delete();
            }
        } catch (Exception ignored) {}
    }

    /** True bila R.jar berisi class R app (package aplikasi), bukan hanya R library. */
    private boolean rJarHasAppR(File jar) {
        String pkg = appPkg;
        if (pkg == null || pkg.isEmpty()) return true;  // tak bisa dipastikan -> jangan buang
        String entry = pkg.replace('.', '/') + "/R.class";
        return jarHasClass(java.util.Collections.singletonList(jar), entry);
    }

    /** Kunci `outerClassKey` untuk setiap class di [jar] — dipakai sebagai extraKeepKeys saat sync
     *  class-manifest agar class R (bytecode, tanpa sumber .java) tidak dianggap yatim & dihapus. */
    private java.util.Set<String> rJarClassKeys(File jar) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(jar)) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                String nm = en.nextElement().getName();
                if (nm.endsWith(".class")) keys.add(outerClassKey(nm));
            }
        } catch (Exception ignored) {}
        return keys;
    }

    /**
     * Sinkronkan classes/ dengan daftar source, ala CodeAssist `DexArchives` class manifest.
     * Simpan peta `relpath .java -> hash isi` (build-manifest.txt). Bandingkan dengan build sebelumnya:
     *   - source BARU / BERUBAH  -> .class-nya dihapus supaya benar-benar di-compile ulang
     *   - source HILANG          -> .class-nya dihapus (termasuk inner `C$Inner.class` via outerClassKey)
     *   - source sama            -> .class dipertahankan (ECJ incremental tetap jalan)
     *
     * Kenapa hash source, bukan hash .class: .class bisa tertinggal stale walau .java masih ada
     * (compile parsial gagal, gen/ regenerated beda isi). Membandingkan hash SUMBER menutup celah itu —
     * sumber tak berubah berarti .class-nya memang sah. Ini yang membuat build tanpa hapus folder aman.
     *
     * @return himpunan relpath source yang BARU/BERUBAH (harus di-compile ulang)
     */
    private java.util.Set<String> syncClassManifest(List<File> srcJava, File classesDir, File manifestFile) {
        return syncClassManifest(srcJava, classesDir, manifestFile, java.util.Collections.emptySet());
    }

    /**
     * @param extraKeepKeys kunci .class yang TIDAK punya sumber .java di [srcJava] tapi wajib dipertahankan
     *   (mis. class R yang datang sebagai bytecode dari R.jar). Tanpa ini mereka dianggap yatim & dihapus.
     */
    private java.util.Set<String> syncClassManifest(List<File> srcJava, File classesDir, File manifestFile, java.util.Set<String> extraKeepKeys) {
        java.util.Set<String> changedRel = new java.util.HashSet<>();
        if (!classesDir.isDirectory()) return changedRel;
        // basis = PROJECT root: relpath unik lintas root (src/main/java vs build/gen)
        File base = this.root;
        // peta relpath -> hash sumber SEKARANG
        Map<String, String> current = new LinkedHashMap<>();
        // FP-PAR-V1: hash sumber paralel; urutan LinkedHashMap tetap urutan srcJava.
        List<String> sourceHashes = fpHashes(srcJava);
        for (int i = 0; i < srcJava.size(); i++)
            current.put(sourceRel(srcJava.get(i), base), sourceHashes.get(i));

        Map<String, String> previous = readTabMap(manifestFile);
        java.util.List<String> changed = new ArrayList<>();
        java.util.List<String> removed = new ArrayList<>();
        for (Map.Entry<String, String> e : current.entrySet()) {
            if (!e.getValue().equals(previous.get(e.getKey()))) changed.add(e.getKey());
        }
        for (String k : previous.keySet()) if (!current.containsKey(k)) removed.add(k);
        changedRel.addAll(changed);

        // hapus .class untuk source berubah/hilang. relpath source dipetakan ke relpath .class
        // (package/nama.class); inner class C$Inner.class tercakup lewat outerClassKey.
        java.util.Set<String> dropClasses = new java.util.HashSet<>();
        for (String rel : changed) dropClasses.add(outerClassKey(classKeyOfSource(rel)));
        for (String rel : removed) dropClasses.add(outerClassKey(classKeyOfSource(rel)));
        // Jaring WAJIB: kunci .class yang MASIH punya sumber. Source di luar himpunan ini = yatim —
        // class hantu dari build lama (manifest hilang, library dihapus/downgrade, gen/ R di-regenerate
        // tanpa package yang sama). Tanpa ini class hantu bisa ikut ke APK -> bentrok ID/R -> FC.
        // Dibuang lewat outerClassKey agar seluruh nest (C, C$Inner) ikut, bukan hanya outer-nya.
        java.util.Set<String> keepClasses = new java.util.HashSet<>();
        for (String rel : current.keySet()) keepClasses.add(outerClassKey(classKeyOfSource(rel)));
        keepClasses.addAll(extraKeepKeys);
        if (!dropClasses.isEmpty() || !keepClasses.isEmpty()) {
            List<File> all = new ArrayList<>();
            collectClassFiles(classesDir, all);
            int n = 0, orphan = 0, stuck = 0;
            for (File cf : all) {
                String crel = classRelPath(classesDir, cf);
                String key = outerClassKey(crel);
                if (dropClasses.contains(key)) { if (cf.delete()) n++; else stuck++; }
                else if (!keepClasses.contains(key)) { if (cf.delete()) orphan++; else stuck++; }
            }
            if (n > 0) { log.log("[clean] hapus " + n + " .class (sumber berubah/hilang: " + dropClasses.size() + ")"); artifactsTouched = true; }
            if (orphan > 0) { log.log("[clean] hapus " + orphan + " .class yatim (tanpa sumber)"); artifactsTouched = true; }
            // delete bisa gagal senyap di FUSE/ART. Sisa .class yatim akan ikut dex -> bentrok ID/R -> FC.
            // Bila ada yang tersangkut, ganti classesDir: build berikut memakai dir kosong, tak mewarisi apa pun.
            if (stuck > 0) {
                log.problem("[clean] " + stuck + " .class gagal dihapus -> classes/ diganti agar tak mewarisi");
                String altName = "classes-" + System.currentTimeMillis();
                File alt = new File(work, altName);
                if (!alt.mkdirs() || !alt.isDirectory()) {
                    // Tanpa dir bersih, sisa .class kotor akan ikut dex -> APK salah. Jangan lanjut
                    // dengan classesDirName lama (kotor): hentikan build, jangan "cuma menimpa".
                    throw new IllegalStateException("[clean] GAGAL buat " + altName
                            + " - classes/ lama kotor, build dihentikan agar tak memakai class sisa");
                }
                classesDirName = altName;
                // Buang dir kelas SISA dari fallback sebelumnya (bukan yang baru saja aktif, bukan "classes").
                // Cek hasil: delete senyap di FUSE/ART -> sisa dir menumpuk & bikin bingung build berikut.
                File[] sibs = work.listFiles();
                if (sibs != null) for (File s : sibs) {
                    if (s.isDirectory() && s.getName().startsWith("classes-") && !s.getName().equals(altName)) {
                        deleteRecursive(s);
                        if (s.exists()) log.problem("[clean] sisa " + s.getName() + " gagal dihapus (tak dipakai, aman)");
                    }
                }
            }
        }

        // tulis peta baru (hanya source yang masih ada) supaya build berikut tahu apa yang sudah beres
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : current.entrySet()) sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        write(manifestFile, sb.toString());
        return changedRel;
    }


    /** relpath pakai '/' relatif ke PROJECT root (mis. "app/src/main/java/com/x/Foo.java",
     *  "app/build/gen/com/x/R.java"). Dipakai sebagai kunci manifest: unik lintas root (src vs gen)
     *  sehingga file bernama sama di dua root tidak saling menimpa. Kelasnya dicocokkan lewat
     *  basename+package saja karena .class digabung di satu classesDir. */
    private String sourceRel(File f, File root) {
        String rp = root.getAbsolutePath().replace('\\', '/');
        String fp = f.getAbsolutePath().replace('\\', '/');
        if (fp.startsWith(rp)) {
            String rel = fp.substring(rp.length());
            if (rel.startsWith("/")) rel = rel.substring(1);
            if (!rel.isEmpty()) return rel;
        }
        return f.getName();
    }

    /** Cocokkan relpath source (.java) dengan relpath class (.class) di classesDir: class hanya
     *  menyimpan package + nama file, jadi bandingkan ekor path setelah root source terakhir. */
    private String classKeyOfSource(String sourceRelPath) {
        // buang prefix s/d segmen "java/" atau "gen/", lalu ganti akhiran .java -> .class
        String r = sourceRelPath;
        int iJava = r.lastIndexOf("/java/");
        int iGen = r.lastIndexOf("/gen/");
        int cut = Math.max(iJava >= 0 ? iJava + 6 : -1, iGen >= 0 ? iGen + 5 : -1);
        if (cut > 0 && cut < r.length()) r = r.substring(cut);
        else if (r.startsWith("java/")) r = r.substring(5);
        else if (r.startsWith("gen/")) r = r.substring(4);
        return r.endsWith(".java") ? r.substring(0, r.length() - 5) + ".class" : r;
    }

    /** Baca peta `kunci<TAB>nilai` per baris. */
    private Map<String, String> readTabMap(File f) {
        Map<String, String> m = new LinkedHashMap<>();
        String t = read(f);
        if (t == null) return m;
        for (String line : t.split("\n")) {
            int i = line.indexOf('\t');
            if (i > 0) m.put(line.substring(0, i), line.substring(i + 1));
        }
        return m;
    }

    /** Collect all .class files recursively */
    private void collectClassFiles(File dir, List<File> out) {
        if (dir.isDirectory()) { File[] c = dir.listFiles(); if (c != null) for (File f : c) { if (f.isDirectory()) collectClassFiles(f, out); else if (f.getName().endsWith(".class")) out.add(f); } }
    }

    /** Get relative path of class file from classesDir (with forward slashes) */
    private String classRelPath(File classesDir, File classFile) {
        return classesDir.toPath().relativize(classFile.toPath()).toString().replace('\\', '/');
    }

    /** Class rel path "a/b/C.class" -> dex base "a/b/C" (D8 writes <base>.dex / <base>.globals). */
    private String dexBasePath(String classRel) {
        return classRel.endsWith(".class") ? classRel.substring(0, classRel.length() - ".class".length()) : classRel;
    }

    /** Outer class key: "a/b/C$Inner$More.class" -> "a/b/C" so a whole nest stays one unit
     *  (D8 per-class intermediate must archive all nest mates together). */
    private String outerClassKey(String relPath) {
        String base = dexBasePath(relPath);
        int d = base.indexOf('$');
        return d > 0 ? base.substring(0, d) : base;
    }

    /** Apakah D8 menghasilkan .dex untuk class [rel]. `module-info`/`package-info` tak punya kode runtime
     *  (D8 tak menulis .dex), dan multi-release `META-INF/versions/` di-dex dari kelas dasarnya — jadi
     *  ketiganya TIDAK boleh diharapkan punya .dex (ala CodeAssist DexArchives.dexable). */
    private boolean dexableClass(String rel) {
        if (rel.startsWith("META-INF/")) return false;
        String name = rel.contains("/") ? rel.substring(rel.lastIndexOf('/') + 1) : rel;
        return !name.equals("module-info.class") && !name.equals("package-info.class");
    }

    /** Compute bucket index for a class (stable hash on OUTER class, keeps nests colocated) */
    private int bucketOf(String relPath, int numBuckets) {
        return Math.floorMod(outerClassKey(relPath).hashCode(), numBuckets);
    }

    /** Read bucket manifest into map: relPath -> hash */
    private Map<String, String> readBucketManifest(File manifestFile) {
        Map<String, String> m = new HashMap<>();
        if (!manifestFile.exists()) return m;
        String content = read(manifestFile);
        if (content == null) return m;
        for (String line : content.split("\n")) {
            int i = line.indexOf(' ');
            if (i > 0) m.put(line.substring(0, i), line.substring(i + 1));
        }
        return m;
    }

    /** Write bucket manifest from map */
    private void writeBucketManifest(File manifestFile, Map<String, String> map) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : map.entrySet()) {
            sb.append(e.getKey()).append(' ').append(e.getValue()).append('\n');
        }
        write(manifestFile, sb.toString());
    }
    private void copyAssetToGen(String assetPath, File dest) {
        if (dest.exists()) return;
        try (InputStream in = ctx.getAssets().open(assetPath); OutputStream out = new FileOutputStream(dest)) { Util.copy(in, out); }
        catch (Exception e) { log.problem("[vb] gagal salin aset " + assetPath + ": " + e.getMessage()); }
    }
    private void copyFile(File from, File to) { try { to.getParentFile().mkdirs(); Util.copyFile(from, to); } catch (Exception e) { log.problem("copy gagal: " + e.getMessage()); } }

    /** Hash isi (md5). Bila baca GAGAL -> sentinel unik (bukan size+mtime): nilai tak terduga
     *  memaksa cache invalid, sedangkan size+mtime bisa kebetulan sama utk file berbeda isi
     *  (dua jar beda isi panjang+mtime sama) -> cache basi dipakai -> dex/class lama masuk APK.
     *  Sentinel memuat nanoTime + panjang supaya tak pernah cocok dgn nilai tersimpan. */
    private String hashOf(File f) {
        measureNote(f);                       // PENGUKURAN saja (no-op bila measureTag null)
        String h = Util.md5(f);
        return h == null ? ("!unreadable:" + f.length() + ":" + System.nanoTime()) : h;
    }

    /**
     * SHA-256 (16 hex) dari md5 konten + panjang. Dipakai fingerprint: proyek user bisa saja berisi
     * file besar, jadi hash isi penuh boros; md5 (dibaca sekali lewat cachedHash) sudah cukup unik.
     */
    private String contentHashStrong(File f) { return Util.hashString(cachedHash(f) + ":" + f.length()); }

    /**
     * Cache hash per-file: `path -> (size+mtime) : md5`. hashOf() membaca SELURUH isi file untuk md5 —
     * untuk ~600 `.class` (18MB) itu ~2-3 dtk tiap build hanya demi membuktikan isinya masih sama. Di sini
     * size+mtime dipakai sebagai kunci: bila keduanya tak berubah, hash lama dianggap sah tanpa baca ulang
     * (ala CodeAssist `DexArchives.HashCache`). Aman karena class file dihasilkan compiler (mtime selalu
     * maju saat ditulis ulang). Bukan pengganti md5 — hanya menghindari pembacaan yang jelas mubazir.
     */
    // FP-PAR-V1: ConcurrentHashMap karena cachedHash kini dipanggil thread pool fingerprint.
    private final ConcurrentHashMap<String, String> hashMemo = new ConcurrentHashMap<>();
    /** Hash isi [gen] (R.java app + 28 R.java library) TANPA membaca isinya.
     *
     *  gen/ berisi ~55 MB R.java, dan sebelumnya ikut di-md5 tiap kali fingerprint dihitung
     *  (resource.out + compileJava.in) -> puluhan MB dibaca berulang per build hanya untuk
     *  keputusan cache. Itu pemborosan terbesar di build ini.
     *
     *  Aman pakai `path+size+mtime`: gen/ HANYA ditulis oleh aapt2 (`--java`) dan ViewBindingGen,
     *  keduanya menulis file BARU (mtime selalu maju) - bukan di-edit pengguna, jadi tak ada
     *  risiko "mtime tak maju" yang menimpa file in-place seperti pada sumber/artefak lain.
     *  Bila aapt2 gagal di tengah sehingga gen/ terpotong, ukuran file ikut berubah -> terdeteksi.
     */
    /** Tambahkan file .java di gen (selain R.java, termasuk Binding) yang belum ada di [javaSources]. */
    private void refreshGenJavaSources(List<File> javaSources) {
        File gen = new File(work, "gen");
        if (!gen.isDirectory()) return;
        java.util.Set<String> sudah = new java.util.HashSet<String>();
        for (File f : javaSources) sudah.add(f.getAbsolutePath());
        for (File g : listFilesRec(gen))
            if (g.getName().endsWith(".java") && !g.getName().equals("R.java")
                    && !sudah.contains(g.getAbsolutePath())) javaSources.add(g);
        ktJavaResolve = javaSources;
    }

    /** True bila ada layout tanpa file binding pasangannya di gen/<pkg>/databinding/. */
    private boolean missingBinding(File resDir) {
        File layoutDir = new File(resDir, "layout");
        if (!layoutDir.isDirectory() || appPkg == null || appPkg.isEmpty()) return false;
        File bindDir = new File(new File(work, "gen"),
                (appPkg + ".databinding").replace('.', '/'));
        File[] layouts = layoutDir.listFiles();
        if (layouts == null) return false;
        for (File f : layouts) {
            if (!f.getName().endsWith(".xml")) continue;
            String base = f.getName().substring(0, f.getName().length() - 4);
            StringBuilder sb = new StringBuilder();
            boolean up = true;
            for (char c : base.toCharArray()) {
                if (c == '_') up = true;
                else if (up) { sb.append(Character.toUpperCase(c)); up = false; }
                else sb.append(c);
            }
            if (!new File(bindDir, sb.toString() + "Binding.java").isFile()) return true;
        }
        return false;
    }

    private String genHash(File gen) {
        if (gen == null || !gen.isDirectory()) return "-";
        StringBuilder sb = new StringBuilder();
        java.util.List<File> gf = new ArrayList<>();
        for (File f : listFilesRec(gen)) gf.add(f);
        gf.sort(java.util.Comparator.comparing(File::getAbsolutePath));
        for (File f : gf) sb.append(relPath(gen, f)).append(':').append(f.length())
                .append(':').append(f.lastModified()).append('|');
        return Util.hashString(sb.toString());
    }

    /**
     * PENGUKURAN saja (tak memengaruhi keputusan apa pun). Saat [measureTag] di-set, setiap
     * pemanggilan cachedHash/hashOf menambah ukuran file ke [measureBytes] dan jumlah panggilan ke
     * [measureCalls]. Dipakai untuk menjawab "4.9s itu dari file mana" tanpa menebak: label di-set
     * di sekeliling blok fingerprint, lalu dibaca oleh log [time] fp[...].
     */
    // FP-PAR-V1: pengukuran thread-safe; measureNote dipanggil dari thread pool fingerprint.
    private volatile String measureTag;
    private final AtomicLong measureBytes = new AtomicLong();
    private final AtomicLong measureCalls = new AtomicLong();
    private final AtomicInteger measureParallelThreads = new AtomicInteger();
    private final ConcurrentHashMap<String, AtomicLongArray> measureTotal = new ConcurrentHashMap<>();

    private void measureBegin(String tag) {
        measureTag = tag;
        measureBytes.set(0);
        measureCalls.set(0);
        measureParallelThreads.set(0);
    }
    private void measureNote(File f) {
        String tag = measureTag;
        if (tag == null || f == null) return;
        long len = f.length();
        measureBytes.addAndGet(len);
        measureCalls.incrementAndGet();
        AtomicLongArray acc = measureTotal.computeIfAbsent(tag, k -> new AtomicLongArray(2));
        acc.addAndGet(0, len);
        acc.incrementAndGet(1);
    }
    private String measureEnd(String tag, long ms) {
        long mb = measureBytes.get() / 1024;   // KB -> hindari pembagian pecahan panjang; cukup utk diagnosis
        int par = measureParallelThreads.get();
        String r = tag + "=" + ms + "ms/" + mb + "KB/" + measureCalls.get() + "file"
                + (par > 1 ? " par" + par : "");
        measureTag = null;
        return r;
    }
    /** Rangkuman semua label yang terukur dalam build ini (dipanggil sekali di akhir build). */
    private String measureSummary() {
        if (measureTotal.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        java.util.List<String> keys = new java.util.ArrayList<>(measureTotal.keySet());
        java.util.Collections.sort(keys);
        for (String k : keys) {
            AtomicLongArray a = measureTotal.get(k);
            sb.append('\n').append("[hash-bytes] ").append(k).append(": ")
              .append(a.get(0) / 1024).append(" KB, ").append(a.get(1)).append(" file");
        }
        return sb.toString();
    }
    /**
     * Hash file dengan memo `path -> (size+mtime) : md5`. Memo menghindari baca ulang file yang
     * jelas tak berubah (mis. ~600 .class, 18MB, 2-3 dtk tiap build).
     *
     * BAHAYA yang diperbaiki: `size:mtime` TIDAK bisa dipercaya utk file yang DITULIS ULANG
     * in-place (build dir: classes/, dex/, R.jar, resources.ap_, unsigned.apk, output.apk).
     * Di /sdcard (FUSE) dan pada ART, mtime bisa TIDAK maju walau isi berubah (edit <1 dtk,
     * editor yang mempertahankan mtime, tulis ulang dgn panjang sama). Akibatnya hash LAMA
     * dikembalikan -> fingerprint "tak berubah" -> stage di-SKIP -> APK basi -> FC.
     *
     * Solusi: untuk file di bawah [work] (semua artefak build), JANGAN pakai memo mtime -
     * baca isi (md5) setiap kali. Biaya md5 hanya pada artefak build (bukan sumber), dan
     * selalu lebih murah daripada APK salah. Sumber (di luar work) tetap pakai memo utk cepat.
     */
    private String cachedHash(File f) {
        String key = f.getAbsolutePath();
        // Artefak build (di bawah work) rawan: ditulis ulang in-place, dan mtime bisa tak maju
        // (FUSE/ART) -> memo size:mtime mengembalikan hash LAMA -> fingerprint "tak berubah" ->
        // stage SKIP -> APK basi -> FC. Jadi untuk artefak build: md5 SEGAR, abaikan memo.
        //
        // KECUALI `.class`: jumlahnya ratusan (~600, 12MB) dan itu artefak yang dihasilkan
        // compiler dengan jaminan mtime selalu maju saat ditulis ulang. md5 segar atas 600
        // class ~2.5s/pass (diukur) x ~4 pass = 10s regresi -> pakai memo size:mtime utk .class.
        //
        // SUMBER (di luar work: res/, .java, manifest, assets, jni) JUGA tak boleh pakai memo
        // mtime: editor yang mempertahankan mtime/size, atau dua edit dalam detik yang sama
        // (<1 dtk) -> memo mengembalikan hash LAMA -> fingerprint sumber "tak berubah" ->
        // build() skip total / stage resource skip -> APK basi -> FC saat Activity dibuka.
        // Ini yang dilakukan CodeAssist TaskInputsImpl.putFileContent: hash dari ISI file.
        // Biaya: res/ + java proyek ini kecil (ratusan KB-ratusan file), md5-nya murah.
        boolean isBuildArtifact = work != null && key.startsWith(work.getAbsolutePath());
        if (!isBuildArtifact) return hashOf(f);                 // SUMBER: selalu hash isi
        if (!key.endsWith(".class")) return hashOf(f);          // artefak build non-class: hash isi
        String stamp = f.length() + ":" + f.lastModified();
        String v = hashMemo.get(key);
        if (v != null && v.startsWith(stamp + "|")) return v.substring(stamp.length() + 1);
        String h = hashOf(f);
        hashMemo.put(key, stamp + "|" + h);
        return h;
    }

    // ---- FP-PAR-V1: hashing fingerprint paralel, gabungan identik urutan serial ----
    private enum FpHashKind { CACHED, STRONG, RAW }

    private String hashByKind(File f, FpHashKind kind) {
        switch (kind) {
            case STRONG: return fpHash(f);
            case RAW: return hashOf(f);
            case CACHED:
            default: return cachedHash(f);
        }
    }

    /** Persis syarat memo .class di cachedHash(); hanya duplikat path ini yang boleh digabung
     *  jadi satu tugas, karena jalur serial pun mengembalikan memo yang sama untuk kemunculan
     *  berikutnya. Duplikat sumber/jar tetap di-hash per kemunculan seperti semula. */
    private boolean fpMemoEligible(File f) {
        String key = f.getAbsolutePath();
        return work != null && key.startsWith(work.getAbsolutePath()) && key.endsWith(".class");
    }

    /**
     * Hash [files] dengan hasil SEJAJAR urutan input. Eksekusi boleh paralel dan diurutkan
     * file-terbesar-dulu demi load balancing, tetapi nilai yang dikembalikan selalu dipasang
     * kembali ke posisi serial aslinya. Ambang paralel menghindari overhead pool untuk
     * fingerprint kecil; kegagalan submit/get jatuh ke hitung serial untuk tugas yang belum
     * menghasilkan nilai. Sentinel unreadable dari hashOf() dipertahankan apa adanya.
     */
    private List<String> hashFilesOrdered(List<File> files, FpHashKind kind) {
        List<String> out = new ArrayList<>(java.util.Collections.nCopies(files.size(), (String) null));
        if (files.isEmpty()) return out;

        // Kelompokkan hanya duplikat .class memo-eligible (lihat fpMemoEligible).
        Map<String, Integer> repByKey = new LinkedHashMap<>();
        List<Integer> repIndices = new ArrayList<>();
        List<List<Integer>> repPositions = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            File f = files.get(i);
            String key = (kind != FpHashKind.RAW && fpMemoEligible(f))
                    ? kind + "|" + f.getAbsolutePath()
                    : kind + "|#" + i;
            Integer rep = repByKey.get(key);
            if (rep == null) {
                rep = repIndices.size();
                repByKey.put(key, rep);
                repIndices.add(i);
                repPositions.add(new ArrayList<Integer>());
            }
            repPositions.get(rep).add(i);
        }

        int repCount = repIndices.size();
        long[] repLengths = new long[repCount];
        long totalBytes = 0;
        for (int r = 0; r < repCount; r++) {
            repLengths[r] = Math.max(0L, files.get(repIndices.get(r)).length());
            if (totalBytes < 1024L * 1024L) totalBytes += repLengths[r];
        }
        boolean parallel = FP_HASH_THREADS > 1 && repCount > 1
                && (repCount >= 32 || totalBytes >= 1024L * 1024L);
        String[] repHashes = new String[repCount];

        if (!parallel) {
            for (int r = 0; r < repCount; r++)
                repHashes[r] = hashByKind(files.get(repIndices.get(r)), kind);
        } else {
            if (measureTag != null)
                measureParallelThreads.accumulateAndGet(
                        Math.min(FP_HASH_THREADS, repCount), Math::max);
            Integer[] order = new Integer[repCount];
            for (int r = 0; r < repCount; r++) order[r] = r;
            Arrays.sort(order, (a, b) -> Long.compare(repLengths[b], repLengths[a]));
            @SuppressWarnings("unchecked")
            Future<String>[] futures = new Future[repCount];
            for (int r : order) {
                final File f = files.get(repIndices.get(r));
                try {
                    futures[r] = FP_HASH_POOL.submit(() -> hashByKind(f, kind));
                } catch (RuntimeException e) {
                    break; // sisa tugas dihitung serial di bawah
                }
            }
            boolean interrupted = false;
            for (int r = 0; r < repCount; r++) {
                Future<String> future = futures[r];
                if (future == null) continue;
                while (true) {
                    try {
                        repHashes[r] = future.get();
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true; // tetap tunggu hasil; flag dipulihkan sesudahnya
                    } catch (Exception e) {
                        break; // fallback serial di bawah
                    }
                }
            }
            for (int r = 0; r < repCount; r++) {
                if (repHashes[r] == null)
                    repHashes[r] = hashByKind(files.get(repIndices.get(r)), kind);
            }
            if (interrupted) Thread.currentThread().interrupt();
        }

        for (int r = 0; r < repCount; r++)
            for (int pos : repPositions.get(r)) out.set(pos, repHashes[r]);
        return out;
    }

    private List<String> cachedHashes(List<File> files) {
        return hashFilesOrdered(files, FpHashKind.CACHED);
    }

    private List<String> fpHashes(List<File> files) {
        return hashFilesOrdered(files, FpHashKind.STRONG);
    }

    private List<String> rawHashes(List<File> files) {
        return hashFilesOrdered(files, FpHashKind.RAW);
    }

    private static final class FpPart {
        final String literal;
        final File file;
        final FpHashKind kind;

        FpPart(String literal) {
            this.literal = literal;
            this.file = null;
            this.kind = null;
        }

        FpPart(File file, FpHashKind kind) {
            this.literal = null;
            this.file = file;
            this.kind = kind;
        }
    }

    /**
     * Pengganti StringBuilder untuk fingerprint: literal dan permintaan hash dicatat dalam
     * urutan serial persis seperti kode lama, hash-nya dihitung (mungkin paralel) saat
     * build()/hash(), lalu digabung kembali dalam urutan yang sama. Nilai fingerprint untuk
     * input yang sama tidak berubah.
     */
    private final class FpBuilder {
        private final List<FpPart> parts = new ArrayList<>();

        FpBuilder append(String s) {
            parts.add(new FpPart(s == null ? "null" : s));
            return this;
        }

        FpBuilder append(char c) { return append(String.valueOf(c)); }
        FpBuilder append(int v) { return append(String.valueOf(v)); }
        FpBuilder append(long v) { return append(String.valueOf(v)); }

        FpBuilder appendCachedHash(File f) {
            parts.add(new FpPart(f, FpHashKind.CACHED));
            return this;
        }

        FpBuilder appendFpHash(File f) {
            parts.add(new FpPart(f, FpHashKind.STRONG));
            return this;
        }

        FpBuilder appendHashOf(File f) {
            parts.add(new FpPart(f, FpHashKind.RAW));
            return this;
        }

        boolean isEmpty() { return parts.isEmpty(); }

        String build() {
            String[] hashes = new String[parts.size()];
            for (FpHashKind kind : FpHashKind.values()) {
                List<Integer> indices = new ArrayList<>();
                List<File> files = new ArrayList<>();
                for (int i = 0; i < parts.size(); i++) {
                    FpPart p = parts.get(i);
                    if (p.kind == kind) {
                        indices.add(i);
                        files.add(p.file);
                    }
                }
                if (files.isEmpty()) continue;
                List<String> hs = hashFilesOrdered(files, kind);
                for (int i = 0; i < indices.size(); i++) hashes[indices.get(i)] = hs.get(i);
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.size(); i++) {
                FpPart p = parts.get(i);
                sb.append(p.kind == null ? p.literal : hashes[i]);
            }
            return sb.toString();
        }

        String hash() { return Util.hashString(build()); }
    }

    /** Konten-hash file "bagus" (tak ditulis ulang dalam semantics normal: gambar, layout, manifest,
     *  dependency statis). SELALU bentuk sama (strong dari cachedHash) supaya fingerprint deterministik
     *  antar panggilan dalam satu build: panggilan pertama mkdir hash isi via cachedHash (size:mtime memo),
     *  panggilan berikut mengembalikan nilai memo yang sama. Cache dibuang di tiap build(). */
    private String fpHash(File f) {
        return contentHashStrong(f);
    }
    private String classHash(File classesJar) { return hashOf(classesJar); }

    /** Apakah salah satu jar dalam list berisi entri kelas (path zip) yg diminta. */
    private boolean jarHasClass(List<File> jars, String entryPath) {
        for (File j : jars) {
            if (j == null || !j.exists()) continue;
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(j)) {
                if (zf.getEntry(entryPath) != null) return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    /** True bila classpath membawa runtime Compose (penanda: Composable.class), berarti modul
     *  punya kode @Composable dan K2 harus dikasih plugin compiler Compose. */
    private boolean hasComposeRuntime(List<File> jars) {
        return jarHasClass(jars, "androidx/compose/runtime/Composable.class");
    }

    /** Catat hash sumber setelah compile sukses (dipakai fullEcj berikutnya bila class-manifest hilang). */
    private void writeSourceHashes(List<File> files, File f) {
        // FP-PAR-V1: hash paralel, urutan baris persis daftar files.
        List<String> hashes = fpHashes(files);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < files.size(); i++)
            sb.append(files.get(i).getAbsolutePath()).append('=').append(hashes.get(i)).append('\n');
        write(f, sb.toString());
    }

    private String fingerprint(File... dirs) {
        FpBuilder sb = new FpBuilder();
        for (File d : dirs) addFp(d, sb);
        return sb.hash();
    }
    /** mtime saja presisi 1 detik: dua edit dalam detik yang sama terlihat "tak berubah" -> compile/dex
     *  di-skip -> class lama ikut ke APK (mis. findViewById null saat layout baru). Pakai hash isi.
     *  Anak dir DI-SORT: `File.listFiles()` TIDAK menjamin urutan, jadi tanpa sort fingerprint bisa beda
     *  antar build walau isinya identik -> cache tak pernah cocok (aapt2 link jalan tiap build ~9.5s).
     *
     *  CATATAN cacat yang diperbaiki: dulu di sini `length + mtime`. Cukup untuk .java (compiler selalu
     *  menaikkan mtime saat tulis ulang), TAPI TIDAK untuk res/strings.xml yang diedit user lewat editor
     *  yang mempertahankan mtime/size (atau edit <1 dtk) -> fingerprint res tak berubah -> cache link
     *  (.resap-fp), cache user.zip (.userfp), dan cache library res (resflat) di-reuse dengan resources.ap_
     *  LAMA -> APK memakai string lama (mis. "%1$s" saat kode kini lewat 2 argumen) -> MissingFormatArgumentException
     *  saat Activity dibuka. Kini pakai hash ISI via fpHash (memo size:mtime, jadi tetap sekali baca/build). */
    private void addFp(File f, FpBuilder sb) {
        if (f.isDirectory()) {
            File[] c = f.listFiles();
            if (c != null) {
                java.util.Arrays.sort(c, java.util.Comparator.comparing(File::getName));
                for (File x : c) addFp(x, sb);
            }
        } else sb.append(f.getPath()).append(':').append(f.length()).append(':').appendFpHash(f).append('|');
    }
    private String read(File f) { try { return new String(Util.readBytes(f), "UTF-8"); } catch (Exception e) { return null; } }
    private void write(File f, String s) { Util.writeText(f, s); }
    /** Salin isi [src] ke [dst] (rekursif), replace per-file. Dipakai commit staging kotlin ke kotlin-classes. */
    private void copyTreeInto(File src, File dst) {
        File[] fs = src.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) { copyTreeInto(f, new File(dst, f.getName())); }
            else { File t = new File(dst, f.getName()); t.getParentFile().mkdirs(); copyFile(f, t); }
        }
    }

    private void deleteRecursive(File f) {
        if (f.isDirectory()) { File[] c = f.listFiles(); if (c != null) for (File x : c) deleteRecursive(x); }
        f.delete();
    }

    private String libsFp(java.util.List<File> libs) {
        FpBuilder sb = new FpBuilder();
        for (File l : libs) sb.appendCachedHash(l).append('|');
        return sb.build();
    }
}
