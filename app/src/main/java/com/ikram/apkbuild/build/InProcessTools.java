package com.ikram.apkbuild.build;

import com.ikram.apkbuild.Util;
import com.ikram.apkbuild.toolchain.ToolchainManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import dalvik.system.DexClassLoader;

/**
 * Tool build yang dijalankan IN-PROCESS dengan MEMUAT ASSET dex (ecj/r8/apksig.dex.zip)
 * lewat DexClassLoader, lalu memanggil entry NON-EXIT (`run`/`main`) — persis cara
 * android-code-2: tidak mengunduh / men-dex library ke APK host, cukup muat asset
 * yang sudah ada (yang sama dipakai fork) dan jalan dalam proses aplikasi.
 *
 *   - ecj.dex.zip  -> EcjCompilerMain.run(String[])  (compiler internal ECJ, tanpa System.exit)
 *   - r8.dex.zip   -> D8Entry.run(String[])          (API D8Command+D8.run, tanpa System.exit)
 *   - apksig.dex.zip -> ApkSignEntry.main(String[])  (API ApkSigner; throws, bukan System.exit)
 *
 * KT-WARM-V1: warm-up dummy compile Kotlin in-process di background saat indexing
 * (warmKotlinAsync) supaya compile incremental pertama tidak membayar class-load K2
 * 68MB + init environment + JIT. Semua compile Kotlin in-process diserialkan lock
 * statis KOTLINC_LOCK (warm-up vs build asli tidak pernah konkuren).
 *
 * Karena memanggil entry non-exit, TIDAK ada System.exit -> aman di proses aplikasi.
 * System.out/System.err di-redirect ke konsol build selama tool berjalan (hasil tool
 * ditulis ke stream tsb). Bila in-process gagal SISTEM, method melempar ToolRuntimeError
 * dan BuildPipeline otomatis fallback ke fork dalvikvm (JvmRunner) yang tetap dipertahankan.
 */
public class InProcessTools {

    /** Dilempar saat in-process gagal berjalan karena masalah SISTEM (bukan error konten user). */
    public static class ToolRuntimeError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public ToolRuntimeError(String m, Throwable c) { super(m, c); }
    }

    private final Util.Log log;
    private final ToolchainManager tc;
    private final File dexCache;

    /** Cache classloader STATIS lintas build (meniru android-code-2 cachedEcj/cachedD8):
     *  muat ecj/r8/apksig.dex.zip ~28s SEKALI per proses, bukan tiap build.
     *  Key = path+ukuran+modtime (asset berubah -> reload otomatis). Lepas via clearCache() di onDestroy. */
    private static final Map<String, ClassLoader> CACHED = new HashMap<>();

    /** KT-WARM-V1: serialisasi SEMUA compile Kotlin in-process (warm-up dummy + build asli).
     *  K2/KotlincMain membaca System property kotlinc.* dan me-redirect System.out/err,
     *  jadi dua compile konkuren bisa saling mengotori property & log. Statis: instance
     *  InProcessTools bisa dibuat ulang, lock-nya harus tetap satu per proses. */
    private static final Object KOTLINC_LOCK = new Object();
    /** Warm-up dummy sudah dipicu di proses ini (sekali saja, sukses maupun gagal). */
    private static final AtomicBoolean KOTLIN_WARM_STARTED = new AtomicBoolean(false);
    /** Compile Kotlin ASLI sudah pernah jalan di proses ini -> compiler sudah hangat,
     *  warm-up dummy tidak ada gunanya lagi. Di-set di dalam KOTLINC_LOCK. */
    private static final AtomicBoolean KOTLIN_COMPILE_RAN = new AtomicBoolean(false);

    public InProcessTools(Util.Log log, ToolchainManager tc) {
        this.log = log;
        this.tc = tc;
        this.dexCache = new File(tc.root(), "inproc");
        this.dexCache.mkdirs();
    }

    /** Lepas cache classloader (muat ulang ecj/r8/apksig saat berikutnya). Panggil di onDestroy activity. */
    public static void clearCache() {
        synchronized (CACHED) { CACHED.clear(); }
    }

    private boolean inProc() { return tc.ecjDexZip().exists() && tc.r8DexZip().exists() && tc.apksigDexZip().exists(); }

    /**
     * Warm-up: muat & cache classloader ecj/r8/apksig SEKALI (muat r8 ~28s, ecj lambat).
     * Dipanggil saat indexing/buka proyek supaya build pertama tidak kena biaya muat.
     * TIDAK menjalankan tool; hanya memicu pemuatan kelas dex ke cache statis.
     */
    public boolean warm() {
        if (!inProc()) return false;
        try {
            loaderFor(tc.ecjDexZip());
            loaderFor(tc.r8DexZip());
            loaderFor(tc.apksigDexZip());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---- ECJ (muat ecj.dex.zip -> EcjCompilerMain.run) ----
    public boolean ecj(List<String> args) {
        if (!inProc()) return false;
        StringBuilder msg = new StringBuilder();
        Redirect redir = redirect(msg);
        try {
            ClassLoader cl = loaderFor(tc.ecjDexZip());
            Class<?> ecj = Class.forName("EcjCompilerMain", true, cl);
            Method run = ecj.getMethod("run", String[].class);
            int code = (Integer) run.invoke(null, (Object) args.toArray(new String[0]));
            emit(msg.toString());
            if (code != 0) log.problem("  [ecj] compile error (exit=" + code + ")");
            return code == 0;
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable c = ite.getCause();
            emit(msg.toString());
            logErr("ecj", c != null ? c : ite);
            throw new ToolRuntimeError(describe("ecj in-process", c != null ? c : ite), c);
        } catch (Throwable t) {
            emit(msg.toString());
            logErr("ecj", t);
            throw new ToolRuntimeError(describe("ecj in-process", t), t);
        } finally {
            redir.restore();
        }
    }

    // ---- D8 (muat r8.dex.zip -> D8Entry.run) ----
    public boolean d8(int minApi, File androidJar, List<File> classpathFiles, List<File> inputs, File outDir, boolean archivePerClass) {
        if (!inProc()) return false;
        List<String> args = new ArrayList<>();
        args.add("--release");
        args.add("--min-api"); args.add(String.valueOf(minApi));
                if (androidJar != null && androidJar.exists()) { args.add("--lib"); args.add(androidJar.getAbsolutePath()); }
        for (File c : classpathFiles) if (c.exists()) { args.add("--classpath"); args.add(c.getAbsolutePath()); }
        for (File i : inputs) args.add(i.getAbsolutePath());
        args.add("--output"); args.add(outDir.getAbsolutePath());
        StringBuilder msg = new StringBuilder();
        Redirect redir = redirect(msg);
        try {
            ClassLoader cl = loaderFor(tc.r8DexZip());
            Class<?> entry = Class.forName("D8Entry", true, cl);
            Method run = entry.getMethod("run", String[].class);
            int code = (Integer) run.invoke(null, (Object) args.toArray(new String[0]));
            emit(msg.toString(), true);
            if (code != 0) log.problem("  [d8] D8 gagal (exit=" + code + ")");
            return code == 0;
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable c = ite.getCause();
            emit(msg.toString(), true);
            logErr("d8", c != null ? c : ite);
            throw new ToolRuntimeError(describe("d8 in-process", c != null ? c : ite), c);
        } catch (Throwable t) {
            emit(msg.toString(), true);
            logErr("d8", t);
            throw new ToolRuntimeError(describe("d8 in-process", t), t);
        } finally {
            redir.restore();
        }
    }

    /** D8 archive: per-class intermediate dex + globals output */
    public boolean d8Archive(int minApi, File androidJar, List<File> classpathFiles, List<File> inputs, File outDir) {
        if (!inProc()) return false;
        List<String> args = new ArrayList<>();
        args.add("--release");
        args.add("--min-api"); args.add(String.valueOf(minApi));
                args.add("--intermediate");
        args.add("--file-per-class");
        args.add("--globals-output"); args.add(outDir.getAbsolutePath());
        if (androidJar != null && androidJar.exists()) { args.add("--lib"); args.add(androidJar.getAbsolutePath()); }
        for (File c : classpathFiles) if (c.exists()) { args.add("--classpath"); args.add(c.getAbsolutePath()); }
        for (File i : inputs) args.add(i.getAbsolutePath());
        args.add("--output"); args.add(outDir.getAbsolutePath());
        StringBuilder msg = new StringBuilder();
        Redirect redir = redirect(msg);
        try {
            ClassLoader cl = loaderFor(tc.r8DexZip());
            Class<?> entry = Class.forName("D8Entry", true, cl);
            Method run = entry.getMethod("run", String[].class);
            int code = (Integer) run.invoke(null, (Object) args.toArray(new String[0]));
            emit(msg.toString(), true);
            if (code != 0) log.problem("  [d8-archive] D8 archive gagal (exit=" + code + ")");
            return code == 0;
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable c = ite.getCause();
            emit(msg.toString(), true);
            logErr("d8-archive", c != null ? c : ite);
            // JANGAN throw: caller (dexAppBuckets) memakai false sbg sinyal fallback ke fork
            // dalvikvm, yang punya heap sendiri. Throw dulu membatalkan build hanya krn heap
            // in-process habis (OOM) walau fork bisa sukses.
            return false;
        } catch (Throwable t) {
            emit(msg.toString(), true);
            logErr("d8-archive", t);
            return false;
        } finally {
            redir.restore();
        }
    }

    /** D8 merge: merge intermediate dex files + global synthetics into final dex */
    public boolean d8Merge(int minApi, File androidJar, List<File> classpathFiles, List<File> dexFiles, List<File> globalsFiles, File outDex) {
        if (!inProc()) return false;
        List<String> args = new ArrayList<>();
        args.add("--release");
        args.add("--min-api"); args.add(String.valueOf(minApi));
                if (androidJar != null && androidJar.exists()) { args.add("--lib"); args.add(androidJar.getAbsolutePath()); }
        for (File c : classpathFiles) if (c.exists()) { args.add("--classpath"); args.add(c.getAbsolutePath()); }
        for (File d : dexFiles) args.add(d.getAbsolutePath());
        if (!globalsFiles.isEmpty()) {
            args.add("--globals");
            for (File g : globalsFiles) args.add(g.getAbsolutePath());
        }
        // D8 9.5: --output harus direktori yang SUDAH ada atau file zip.
        // outDex di sini direktori bucket (mis. buckets/g3) -> buat dulu.
        if (outDex.getName().endsWith(".dex")) {
            File outDir = outDex.getParentFile();
            if (outDir != null) outDir.mkdirs();
        } else outDex.mkdirs();
        args.add("--output"); args.add(outDex.getAbsolutePath());
        StringBuilder msg = new StringBuilder();
        Redirect redir = redirect(msg);
        try {
            ClassLoader cl = loaderFor(tc.r8DexZip());
            Class<?> entry = Class.forName("D8Entry", true, cl);
            Method run = entry.getMethod("run", String[].class);
            int code = (Integer) run.invoke(null, (Object) args.toArray(new String[0]));
            emit(msg.toString(), true);
            if (code != 0) log.problem("  [d8-merge] D8 merge gagal (exit=" + code + ")");
            return code == 0;
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable c = ite.getCause();
            emit(msg.toString(), true);
            logErr("d8-merge", c != null ? c : ite);
            throw new ToolRuntimeError(describe("d8-merge in-process", c != null ? c : ite), c);
        } catch (Throwable t) {
            emit(msg.toString(), true);
            logErr("d8-merge", t);
            throw new ToolRuntimeError(describe("d8-merge in-process", t), t);
        } finally {
            redir.restore();
        }
    }

    // ---- KOTLIN (in-process via DexClassLoader parent=null) ----
    // Compiler K2 2.4 dexed (kotlin-compiler.dex.zip) + kotlin-reflect penuh + stdlib dex + stdlib
    // JAR, dimuat lewat SATU DexClassLoader dengan PARENT = NULL (bukan app host classloader!).
    // Kunci keberhasilan (dibuktikan LoaderTest di dalvikvm):
    //   - parent null: menghindari Reflection.factory milik app host (stdlib 1.6.10 "no reflection")
    //     yang MENGACAUKAN kotlin-reflect penuh -> error "Kotlin reflection is not available".
    //   - stdlib JAR di path: DexClassLoader membaca resource .kotlin_builtins dari JAR (bukan dex),
    //     yang wajib untuk built-in class kotlin.Any saat compiler init.
    //   - properti kotlinc.* (jvmTarget/noJdk/noStdlib/noReflect) + kotlinc.art.home di-set
    //     (resource META-INF/compiler.version & extension XML dibaca dari filesystem home).
    // Pemanggil (BuildPipeline) menangkap ToolRuntimeError -> fallback fork dalvikvm bila gagal.
    public boolean kotlinc(File compilerDexZip, File stdlibJar, File stdlibDex, File reflectDex,
                           List<File> sourceFiles, File outDir, String classpath, String jvmTarget, boolean noJdk) {
        // KT-WARM-V1: antre di lock yang sama dengan warm-up dummy. Bila user menekan Build
        // saat warm-up masih jalan, compile asli menunggu dummy selesai lalu langsung
        // memakai compiler yang sudah hangat (bukan jalan konkuren / rebutan property).
        synchronized (KOTLINC_LOCK) {
            KOTLIN_COMPILE_RAN.set(true);
            return kotlincLocked(compilerDexZip, stdlibJar, stdlibDex, reflectDex,
                    sourceFiles, outDir, classpath, jvmTarget, noJdk, false);
        }
    }

    /**
     * KT-WARM-V1: pemanasan compiler Kotlin in-process ala CodeAssist, khusus mode
     * kotlinExec=inprocess (mode forkworker sudah punya warm-up worker sendiri).
     * Dummy compile kecil di thread background supaya compile incremental PERTAMA
     * tidak membayar class-load K2 68MB + init environment + JIT.
     *
     * Dipicu BuildPipeline.warm() saat indexing; return SEGERA (tidak menunda tombol
     * Build). Sekali per proses; dilewati bila compile Kotlin asli sudah pernah jalan.
     * Gagal = aman total: hanya log, tidak pernah mengganggu build. Dummy tidak
     * menyentuh output proyek / state incremental (semua di [cacheDir]/kotlin-warm).
     */
    public void warmKotlinAsync(final File cacheDir, final String javaLevel) {
        if (KOTLIN_COMPILE_RAN.get()) return; // sudah hangat oleh compile asli
        if (!KOTLIN_WARM_STARTED.compareAndSet(false, true)) return; // sekali per proses
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    warmKotlin(cacheDir, javaLevel);
                } catch (Throwable e) {
                    log.log("[index] warm kotlin in-process gagal: " + e.getMessage());
                }
            }
        }, "apkbuild-kotlin-warm");
        t.setDaemon(true);
        t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        t.start();
    }

    /** Isi warm-up dummy; jalan di thread background, compile-nya di dalam KOTLINC_LOCK. */
    private void warmKotlin(File cacheDir, String javaLevel) throws Exception {
        File compilerZip = tc.kotlinCompilerDexZip();
        File androidJar = tc.androidJar();
        File stdlibJar = tc.kotlinStdlibJar();
        if (compilerZip == null || !compilerZip.exists())
            throw new IllegalStateException("kotlin-compiler.dex.zip tak ada");
        if (androidJar == null || !androidJar.exists())
            throw new IllegalStateException("android.jar tak ada");
        if (stdlibJar == null || !stdlibJar.exists())
            throw new IllegalStateException("kotlin-stdlib.jar aset tak ada");
        // Dummy trivial yang menyentuh stdlib (listOf/map/sum) + satu kelas android.jar
        // (Build.VERSION) supaya stdlib & android.jar ikut terindeks environment K2.
        File warmDir = new File(cacheDir, "kotlin-warm");
        File outDir = new File(warmDir, "out");
        warmDir.mkdirs();
        File src = new File(warmDir, "Warm.kt");
        String code = "package apkbuild.warm\n\n"
                + "object Warm {\n"
                + "    fun f(): Int {\n"
                + "        val xs = listOf(1, 2, 3)\n"
                + "        return xs.map { it * 2 }.sum() + android.os.Build.VERSION.SDK_INT\n"
                + "    }\n"
                + "}\n";
        try (FileOutputStream fos = new FileOutputStream(src)) {
            fos.write(code.getBytes("UTF-8"));
        }
        deleteRec(outDir);
        outDir.mkdirs();
        String cp = androidJar.getAbsolutePath() + ":" + stdlibJar.getAbsolutePath();
        String target = (javaLevel == null || javaLevel.isEmpty()) ? "17" : javaLevel;
        synchronized (KOTLINC_LOCK) {
            // Compile asli keburu jalan duluan (user cepat menekan Build) -> sudah hangat.
            if (KOTLIN_COMPILE_RAN.get()) return;
            // Jaga kebersihan property transport build asli: dummy TIDAK boleh memakai
            // friendPaths/plugin Compose milik proyek, dan tidak boleh menghapusnya.
            String savedFriend = System.getProperty("kotlinc.friendPaths");
            String savedPluginCp = System.getProperty("kotlinc.pluginClasspaths");
            String savedPluginDex = System.getProperty("kotlinc.pluginDex");
            System.clearProperty("kotlinc.friendPaths");
            System.clearProperty("kotlinc.pluginClasspaths");
            System.clearProperty("kotlinc.pluginDex");
            try {
                long t0 = System.currentTimeMillis();
                boolean ok = kotlincLocked(compilerZip, stdlibJar, tc.kotlinStdlibDexZip(),
                        tc.kotlinReflectDexZip(), Collections.singletonList(src), outDir, cp,
                        target, true, true);
                long ms = System.currentTimeMillis() - t0;
                if (ok) log.log("[index] kotlin in-process di-hangatkan (" + ms + " ms)");
                else log.log("[index] warm kotlin in-process gagal: dummy compile exit != 0");
            } finally {
                restoreProp("kotlinc.friendPaths", savedFriend);
                restoreProp("kotlinc.pluginClasspaths", savedPluginCp);
                restoreProp("kotlinc.pluginDex", savedPluginDex);
            }
        }
    }

    /** Pulihkan property hanya bila tak ada yang menyentuhnya selama dummy compile.
     *  Bila build asli sempat meng-set property-nya saat dummy jalan (lalu antre di
     *  KOTLINC_LOCK), nilai build asli yang menang — jangan ditimpa nilai lama. */
    private static void restoreProp(String key, String saved) {
        if (System.getProperty(key) == null && saved != null)
            System.setProperty(key, saved);
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }

    /** Badan compile Kotlin in-process; pemanggil WAJIB memegang KOTLINC_LOCK.
     *  [quiet]=true untuk dummy warm-up: output compiler tidak di-emit ke konsol. */
    private boolean kotlincLocked(File compilerDexZip, File stdlibJar, File stdlibDex, File reflectDex,
                           List<File> sourceFiles, File outDir, String classpath, String jvmTarget, boolean noJdk,
                           boolean quiet) {
        // KeepAlive ala CodeAssist: set SEKALI sebelum environment compiler pertama dibuat.
        // Menjaga jar FS/parser/android.jar/stdlib WARM antar build -> compile berikutnya
        // tak bayar biaya init (~1-2s). Aman di-dex ART (properti dibaca sekali saat env dibangun).
        try { if (System.getProperty("kotlin.environment.keepalive") == null)
                  System.setProperty("kotlin.environment.keepalive", "true"); } catch (Throwable ignored) {}
        StringBuilder msg = new StringBuilder();
        Redirect redir = redirect(msg);
        try {
            // Path gabung persis LoaderTest: compiler:reflect:stdlibDex:stdlibJar.
            // Plugin Compose di-dex (class jar tak bisa didefinisikan saat runtime di ART) ->
            // harus di classpath loader KotlincMain; bukan compile classpath (lihat BuildPipeline).
            StringBuilder path = new StringBuilder(compilerDexZip.getAbsolutePath());
            if (reflectDex != null && reflectDex.exists()) path.append(':').append(reflectDex.getAbsolutePath());
            if (stdlibDex != null && stdlibDex.exists()) path.append(':').append(stdlibDex.getAbsolutePath());
            if (stdlibJar != null && stdlibJar.exists()) path.append(':').append(stdlibJar.getAbsolutePath());
            String pluginDex = System.getProperty("kotlinc.pluginDex");
            if (pluginDex != null && new java.io.File(pluginDex).exists()
                    && path.indexOf(pluginDex) < 0) path.append(':').append(pluginDex);
            String key = "kotlinc#" + path + "#" + compilerDexZip.length() + ":" + compilerDexZip.lastModified();
            ClassLoader cl;
            synchronized (CACHED) {
                cl = CACHED.get(key);
                if (cl == null) {
                    cl = new DexClassLoader(path.toString(), dexCache.getAbsolutePath(), null, null);
                    CACHED.put(key, cl);
                }
            }
            // Set properti compiler (dibaca KotlincMain).
            System.setProperty("kotlinc.jvmTarget", jvmTarget);
            System.setProperty("kotlinc.noJdk", String.valueOf(noJdk));
            System.setProperty("kotlinc.noStdlib", "true");
            System.setProperty("kotlinc.noReflect", "true");
            System.setProperty("kotlinc.art.home", kotlinHome());
            // Incremental: friend path dibaca KotlincMain langsung dari System property
            // (kotlinc.friendPaths) — property di-set BuildPipeline.compileKotlin.
            Class<?> main = Class.forName("KotlincMain", true, cl);
            Method run = main.getMethod("run", String[].class);
            List<String> args = new ArrayList<String>();
            args.add(outDir.getAbsolutePath());
            args.add(classpath);
            // Incremental: transport friend path via System property kotlinc.friendPaths
            // (dibaca KotlincMain -> setFriendPaths). JANGAN lewatkan sbg arg: args[2..]
            // di KotlincMain adalah SOURCE files, flag di sini malah jadi "file tak ditemukan".
            for (File f : sourceFiles) args.add(f.getAbsolutePath());
            int code = (Integer) run.invoke(null, (Object) args.toArray(new String[0]));
            if (!quiet) emit(msg.toString());
            if (code != 0 && !quiet) log.problem("  [kotlin] compile error (exit=" + code + ")");
            return code == 0;
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable c = ite.getCause();
            if (!quiet) { emit(msg.toString()); logErr("kotlin", c != null ? c : ite); }
            throw new ToolRuntimeError(describe("kotlin in-process", c != null ? c : ite), c);
        } catch (Throwable t) {
            if (!quiet) { emit(msg.toString()); logErr("kotlin", t); }
            throw new ToolRuntimeError(describe("kotlin in-process", t), t);
        } finally {
            redir.restore();
        }
    }

    /** Direktori home compiler (kotlinc.art.home): extract resource /META-INF dari dex zip ke cache
     *  SEKALI (KotlinCompilerVersion baca /META-INF/compiler.version via getResourceAsStream; dex
     *  tak punya resource). */
    private String kotlinHome() {
        File home = new File(tc.kotlinCompilerDexZip().getParentFile(), "kotlin-home");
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
            return home.getAbsolutePath();
        } catch (Exception e) {
            log.problem("  [kotlin] gagal ekstrak kotlin-home: " + e.getMessage());
            return home.getAbsolutePath();
        }
    }

    private ClassLoader loaderFor(File dexZip) {
        return loaderFor(dexZip, null);
    }
    private ClassLoader loaderFor(File dexZip, File dexZip2) {
        return loaderFor(dexZip, dexZip2, null, null);
    }
    private ClassLoader loaderFor(File dexZip, File dexZip2, File dexZip3, File jar4) {
        StringBuilder path = new StringBuilder(dexZip.getAbsolutePath());
        StringBuilder key = new StringBuilder(dexZip.getAbsolutePath() + "#" + dexZip.length() + ":" + dexZip.lastModified());
        File[] more = { dexZip2, dexZip3, jar4 };
        for (File m : more) {
            if (m != null && m.exists()) { path.append(':').append(m.getAbsolutePath()); key.append('#').append(m.length()).append(':').append(m.lastModified()); }
        }
        synchronized (CACHED) {
            ClassLoader cl = CACHED.get(key.toString());
            if (cl != null) return cl;
            // optimized dir writable app cache; parent = host classloader. Dex + jar hybrid.
            ClassLoader n = new DexClassLoader(path.toString(), dexCache.getAbsolutePath(), null, getClass().getClassLoader());
            CACHED.put(key.toString(), n);
            return n;
        }
    }

    private void emit(String all) { emit(all, false); }

    /** [raw]=true (tool exit!=0): JANGAN buang "noise" D8/R8. Baris yg saat sukses cuma warning
     *  metadata Kotlin, saat GAGAL justru penyebabnya - memfilternya bikin "[d8] D8 gagal (exit=1)"
     *  muncul tanpa sebab. Raw = tampilkan apa adanya. */
    private void emit(String all, boolean raw) {
        if (all == null || all.isEmpty()) return;
        String[] lines = all.split("\n");
        boolean afterNoise = false;   // frame stack yg mengikuti baris noise D8 ikut dibuang
        for (int i = 0; i < lines.length; i++) {
            String s = lines[i].trim();
            if (s.isEmpty()) { afterNoise = false; continue; }
            // Noise internal D8/R8: metadata Kotlin 2.4 terlalu baru utk R8 8.13 (info+warning+
            // stacktrace "Should never be called"). Non-fatal: class tetap di-dex. Sembunyikan
            // dari konsol (CodeAssist pun tak menampilkannya di panel error). Frame "at ..."
            // yang mengikuti baris noise ikut dibuang (header sudah hilang, frame yatim).
            if (!raw && d8MetadataNoise(s)) { afterNoise = true; continue; }
            if (!raw && afterNoise && s.startsWith("at ")) { continue; }
            afterNoise = false;
            // Ringkas log compiler Kotlin seperti ECJ: buang blok "Output: <path>" +
            // "Sources: <path>" (K2 cetak per file .kt, 4 baris/file) dan WARN VM internal.
            if (s.equalsIgnoreCase("output:") || s.equalsIgnoreCase("sources:")) {
                if (i + 1 < lines.length) i++; // skip path di baris berikutnya
                continue;
            }
            String ls = s.toLowerCase();
            if (ls.contains("unable to init debugattachdetector")) continue;
            String l = s.toLowerCase();
            if (l.contains("error") || l.contains("exception") || l.contains("cannot")
                    || l.contains("unresolved") || l.contains("failed") || s.startsWith("----------"))
                log.problem("  [tool] " + s);
            else log.log("  [tool] " + s);
        }
    }

    /** Baris noise D8 internal: metadata Kotlin terlalu baru (2.4 vs maks didukung 2.3) —
     *  non-fatal, class tetap di-dex. Sembunyikan dari konsol (bukan error user). */
    private static boolean d8MetadataNoise(String s) {
        String l = s.toLowerCase();
        return l.contains("malformed kotlin.metadata")
                || l.contains("unexpected error during rewriting of kotlin metadata")
                || l.contains("provided metadata instance has version")
                || l.contains("maximum supported version is")
                || l.contains("update the kotlin-metadata-jvm library")
                || l.contains("should never be called")
                || l.contains("com.android.tools.r8.internal")
                || l.startsWith("at com.android.tools.r8.")
                // Ekor stacktrace async D8 (ForkJoin worker) yg ikut header noise di atas.
                || (l.startsWith("at ") && l.contains("forkjoin"))
                || (l.startsWith("at ") && l.contains("executorservice"));
    }

    /** Log error in-process lengkap: pesan + class + seluruh stack trace (utk diagnosa, bukan cuma getMessage). */
    private void logErr(String tag, Throwable t) {
        if (t == null) { log.problem("  [" + tag + "] in-process gagal (tanpa cause)"); return; }
        log.problem("  [" + tag + "] " + t.getClass().getName() + ": " + t.getMessage());
        for (StackTraceElement e : t.getStackTrace()) {
            if (e == null) break;
            log.log("  [" + tag + "]     at " + e);
        }
    }

    /** Pesan ringkas + detail stack utk dilempar sbg ToolRuntimeError. */
    private static String describe(String tag, Throwable t) {
        if (t == null) return tag + ": in-process gagal (tanpa cause)";
        StringBuilder sb = new StringBuilder(tag + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
        // potong: cukup 6 frame utk lokasi
        StackTraceElement[] st = t.getStackTrace();
        int n = Math.min(st.length, 6);
        for (int i = 0; i < n; i++) sb.append("\n    at ").append(st[i]);
        return sb.toString();
    }

    /** Redirect System.out/System.err ke buffer selama tool berjalan; restore setelah. */
    private Redirect redirect(StringBuilder buf) {
        return new Redirect(buf);
    }

    private static class Redirect {
        private final PrintStream oldOut;
        private final PrintStream oldErr;
        private final PrintStream cap;
        Redirect(StringBuilder buf) {
            this.oldOut = System.out;
            this.oldErr = System.err;
            this.cap = new PrintStream(new OutputStream() {
                public void write(int b) { buf.append((char) (b & 0xFF)); }
                public void write(byte[] d, int o, int n) { for (int i = 0; i < n; i++) buf.append((char) (d[o + i] & 0xFF)); }
            });
            System.setOut(cap);
            System.setErr(cap);
        }
        void restore() {
            // KT-WARM-V1: hanya pulihkan bila stream ini masih yang terpasang. Warm-up
            // dummy jalan di background; bila tool lain (ecj/d8) sempat memasang redirect
            // sendiri, jangan ditimpa. Kasus normal (satu tool) perilakunya sama seperti dulu.
            if (System.out == cap) System.setOut(oldOut);
            if (System.err == cap) System.setErr(oldErr);
        }
    }
}
