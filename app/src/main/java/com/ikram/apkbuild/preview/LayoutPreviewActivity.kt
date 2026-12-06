package com.ikram.apkbuild.preview

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Bundle
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.File

/**
 * Preview layout XML statis — [MARKER: LAYOUT-PREVIEW-V5]
 *
 * v1 gagal: LayoutInflater.inflate(XmlPullParser) MENOLAK parser XML teks —
 * di dalamnya parser di-cast ke XmlBlock$Parser (XML biner). "android.util.
 * XmlPullAttributes cannot be cast to android.content.res.XmlBlock$Parser"
 * adalah bukti persisnya; XML sumber mentah memang tak bisa di-inflate langsung.
 *
 * v2 meniru cara Android Studio: layout (dan seluruh res proyek) di-compile
 * dulu dengan aapt2 toolchain ApkBuild sendiri menjadi APK temp kecil, lalu
 * APK itu dimuat lewat AssetManager.addAssetPath dan di-inflate dari resource
 * id-nya — XML biner asli, atribut/tema/referensi proyek ter-resolve penuh,
 * dan isinya SELALU versi sumber terkini (bukan sisa build terakhir).
 * Hasil compile di-cache: kunci = mtime layout + mtime terbaru di res/ +
 * mtime manifest; tak berubah -> APK temp lama dipakai lagi (instan).
 *
 * v3: res disalin dulu ke folder temp yang DIBERSIHKAN dari file non-resource
 * (activity_editor.xml.bak, .bak-console, .bak-tabicon, dst.) — aapt2 compile
 * --dir membaca SEMUA file di folder res sebagai resource, jadi file cadangan
 * bertitik ganda itu terbaca sebagai resource layout yang sama dan link gagal
 * "conflicting value". Build normal ApkBuild menyaringnya; preview kini juga.
 * File proyek asli TIDAK disentuh — yang dibersihkan hanya salinan temp.
 *
 * v4: link kini menyertakan resource LIBRARY (lib.zip hasil merge AAR di
 * cache resflat ApkBuild, filesDir/resflat/<kunci>/lib.zip — artefak build
 * normal proyek). Tanpa itu tema proyek yang mewarisi Theme.MaterialComponents
 * / AppCompat gagal link ("style attribute attr/colorPrimary not found",
 * parent theme not found). Kunci folder resflat adalah hash daftar library
 * yang hanya diketahui BuildPipeline, jadi mesin MEMINDAI semua lib.zip di
 * resflat (terbaru dulu, maks 4) dan mencoba link satu per satu sampai ada
 * yang lolos; proyek tanpa library di-link tanpa lib.zip seperti sebelumnya.
 *
 * v5 (anti force-close): link lolos membuat layout sungguhan ter-inflate, dan
 * di situlah FC terjadi — activity_editor.xml memuat CodeEditor Sora yang
 * kelasnya ADA di classpath ApkBuild, jadi factory v4 membuatnya SUNGGUHAN
 * dengan konteks asing; editor berat itu lalu crash saat attach/measure di
 * luar jangkauan try/catch. Kini: (1) view yang dibuat sungguhan DIBATASI ke
 * framework/androidx/material saja — kelas lain (io.github.*, proyek sendiri,
 * WebView) selalu placeholder; (2) placeholder berupa FrameLayout agar anak
 * dari tag kontainer yang diganti tetap bisa menempel tanpa ClassCast;
 * (3) sesudah inflate ada lulus measure+layout paksa di dalam try/catch —
 * crash di tahap itu berubah jadi pesan error di layar, bukan FC.
 *
 * Tag yang tak bisa dibuat (view kustom proyek, library yang tak ada di
 * classpath ApkBuild seperti ConstraintLayout) diganti placeholder berlabel
 * oleh PlaceholderFactory — satu view rusak tidak membunuh seluruh preview.
 *
 * Semua pekerjaan berat jalan di thread latar; UI hanya memasang hasil.
 *
 * BATASAN v2: data-binding (<layout>) tetap tak didukung; inflate biner bisa
 * gagal bila layout mereferensikan resource yang belum ada (pesan aapt2 /
 * InflateException ditampilkan apa adanya).
 *
 * ATURAN KOTLIN: file ini TIDAK mereferensikan kelas Java proyek sama sekali
 * (hanya framework + library + stdlib). Sisi Java (EditorActivity) menyerahkan
 * jalur aapt2/android.jar/res/manifest + package + sdk sebagai String/int
 * polos lewat intent(...).
 */
class LayoutPreviewActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_LAYOUT = "layout"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_AAPT2 = "aapt2"
        private const val EXTRA_ANDROID_JAR = "androidJar"
        private const val EXTRA_RES_DIR = "resDir"
        private const val EXTRA_MANIFEST = "manifest"
        private const val EXTRA_PKG = "pkg"
        private const val EXTRA_MIN_SDK = "minSdk"
        private const val EXTRA_TARGET_SDK = "targetSdk"
        private const val EXTRA_RESFLAT = "resflat"

        /** Dipanggil sisi Java (EditorActivity). Semua parameter String/int polos. */
        @JvmStatic
        fun intent(
            context: Context, layoutPath: String, title: String,
            aapt2Path: String, androidJarPath: String,
            resDirPath: String, manifestPath: String,
            packageName: String, minSdk: Int, targetSdk: Int,
            resflatPath: String
        ): Intent {
            return Intent(context, LayoutPreviewActivity::class.java).apply {
                putExtra(EXTRA_LAYOUT, layoutPath)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_AAPT2, aapt2Path)
                putExtra(EXTRA_ANDROID_JAR, androidJarPath)
                putExtra(EXTRA_RES_DIR, resDirPath)
                putExtra(EXTRA_MANIFEST, manifestPath)
                putExtra(EXTRA_PKG, packageName)
                putExtra(EXTRA_MIN_SDK, minSdk)
                putExtra(EXTRA_TARGET_SDK, targetSdk)
                putExtra(EXTRA_RESFLAT, resflatPath)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layoutPath = intent.getStringExtra(EXTRA_LAYOUT) ?: ""
        val name = intent.getStringExtra(EXTRA_TITLE) ?: File(layoutPath).name
        title = "Preview: $name"

        val pad = dp(12)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val header = TextView(this).apply {
            text = "$name\nmenyusun preview (aapt2)…"
            textSize = 12f
        }
        root.addView(header)
        val previewBox = FrameLayout(this)
        val warningsView = TextView(this).apply {
            textSize = 12f
            setPadding(0, dp(10), 0, 0)
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(previewBox, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(warningsView)
        }
        val scroll = ScrollView(this).apply { addView(inner) }
        root.addView(scroll, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        val req = PreviewEngine.Request(
                layoutFile = File(layoutPath),
                aapt2 = intent.getStringExtra(EXTRA_AAPT2) ?: "",
                androidJar = intent.getStringExtra(EXTRA_ANDROID_JAR) ?: "",
                resDir = File(intent.getStringExtra(EXTRA_RES_DIR) ?: ""),
                manifest = File(intent.getStringExtra(EXTRA_MANIFEST) ?: ""),
                packageName = intent.getStringExtra(EXTRA_PKG) ?: "",
                minSdk = intent.getIntExtra(EXTRA_MIN_SDK, 26),
                targetSdk = intent.getIntExtra(EXTRA_TARGET_SDK, 34),
                resflatDir = File(intent.getStringExtra(EXTRA_RESFLAT) ?: ""))
        Thread {
            val result = PreviewEngine(this).inflate(req)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                header.text = "$name\nsumber: XML proyek, di-compile aapt2 saat preview"
                if (result.view != null) previewBox.addView(result.view)
                val sb = StringBuilder()
                if (result.fatal != null) sb.append("GAGAL: ").append(result.fatal).append('\n')
                for (w in result.warnings) sb.append("• ").append(w).append('\n')
                warningsView.text = if (sb.isEmpty()) "Semua view berhasil dibuat." else sb.toString().trim()
            }
        }.start()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

/** Mesin preview: compile res proyek via aapt2 -> APK temp -> inflate biner. */
internal class PreviewEngine(private val base: Context) {

    class Request(
        val layoutFile: File, val aapt2: String, val androidJar: String,
        val resDir: File, val manifest: File, val packageName: String,
        val minSdk: Int, val targetSdk: Int, val resflatDir: File
    )

    class Result(val view: View?, val warnings: List<String>, val fatal: String?)

    fun inflate(req: Request): Result {
        val warnings = linkedSetOf<String>()
        if (!req.layoutFile.isFile) return Result(null, emptyList(), "file tidak ditemukan: ${req.layoutFile.path}")
        if (req.aapt2.isEmpty() || !File(req.aapt2).isFile) {
            return Result(null, emptyList(), "aapt2 toolchain tidak ditemukan - buka editor sampai toolchain SIAP dulu")
        }
        val apk = try {
            buildTempApk(req, warnings) ?: return Result(null, warnings.toList(), "aapt2 gagal (lihat peringatan)")
        } catch (t: Throwable) {
            return Result(null, warnings.toList(), "aapt2: ${t.javaClass.simpleName}: ${t.message}")
        }
        val ctx = loadContext(apk, warnings)
        val res = ctx.resources
        val baseName = req.layoutFile.name.removeSuffix(".xml")
        val resId = if (req.packageName.isEmpty()) 0 else res.getIdentifier(baseName, "layout", req.packageName)
        if (resId == 0) {
            return Result(null, warnings.toList(), "layout '$baseName' tidak ditemukan di hasil link aapt2")
        }
        val inflater = LayoutInflater.from(ctx).cloneInContext(ctx)
        inflater.factory2 = PlaceholderFactory(inflater, warnings)
        return try {
            val host = FrameLayout(ctx)
            val view = inflater.inflate(resId, host, false)
            // Perisai FC: paksa measure+layout SEKARANG di dalam try/catch. View yang
            // meledak saat diukur/di-layout tertangkap di sini sebagai pesan error;
            // tanpa ini ledakannya terjadi di traversal frame berikutnya (di luar
            // catch mana pun) dan aplikasi force-close.
            val density = base.resources.displayMetrics.density
            val wSpec = View.MeasureSpec.makeMeasureSpec((360 * density).toInt(), View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec((640 * density).toInt(), View.MeasureSpec.AT_MOST)
            view.measure(wSpec, hSpec)
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            Result(view, warnings.toList(), null)
        } catch (t: Throwable) {
            Result(null, warnings.toList(), "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Compile + link res proyek menjadi APK temp; cache berdasarkan mtime. */
    private fun buildTempApk(req: Request, warnings: MutableSet<String>): File? {
        val dir = File(base.cacheDir, "layout-preview").apply { mkdirs() }
        val apk = File(dir, "preview.apk")
        val keyFile = File(dir, "key.txt")
        val key = req.layoutFile.absolutePath + "|" + req.layoutFile.lastModified() +
                "|" + newestMtime(req.resDir) + "|" + req.manifest.lastModified()
        // Cache juga mencatat lib.zip pemenang: format "<key>|<path lib.zip>".
        if (apk.isFile && keyFile.isFile) {
            val parts = keyFile.readText().split("|", limit = 6)
            if (parts.size == 6 && (parts[0] + "|" + parts[1] + "|" + parts[2] + "|" + parts[3]) == key
                    && (parts[5].isEmpty() || File(parts[5]).isFile)) return apk
        }

        // Salin res ke folder bersih: buang file non-resource (nama bertitik ganda
        // seperti *.xml.bak / *.xml.bak-console) yang oleh aapt2 --dir akan terbaca
        // sebagai resource duplikat. File *.9.png (nine-patch) tetap sah.
        val cleanRes = File(dir, "res-clean")
        if (cleanRes.exists()) cleanRes.deleteRecursively()
        req.resDir.copyRecursively(cleanRes, overwrite = true)
        cleanRes.walkTopDown().forEach { f ->
            if (f.isFile && !isValidResFile(f.name)) f.delete()
        }

        val zip = File(dir, "res.zip")
        val outCompile = runTool(listOf(req.aapt2, "compile", "--dir", cleanRes.absolutePath,
                "-o", zip.absolutePath), dir)
        if (outCompile != null) { warnings += "aapt2 compile: " + outCompile; return null }

        // Link: sertakan lib.zip library (tema Material/AppCompat tinggal di sana).
        // Urutan meniru build asli: lib.zip sbg basis, res user sbg overlay (-R).
        val candidates = findLibZips(req.resflatDir)
        val attempts: List<File?> = if (candidates.isEmpty()) listOf(null) else candidates
        var firstErr: String? = null
        for (lib in attempts) {
            val args = mutableListOf(req.aapt2, "link", "-o", apk.absolutePath,
                    "-I", req.androidJar,
                    "--manifest", req.manifest.absolutePath,
                    "--min-sdk-version", req.minSdk.toString(),
                    "--target-sdk-version", req.targetSdk.toString(),
                    "--auto-add-overlay")
            if (lib != null) {
                args += lib.absolutePath
                args += "-R"
            }
            args += zip.absolutePath
            val err = runTool(args, dir)
            if (err == null) {
                keyFile.writeText(key + "||" + (lib?.absolutePath ?: ""))
                return apk
            }
            if (firstErr == null) firstErr = err
        }
        warnings += "aapt2 link: " + firstErr
        return null
    }

    /** Semua lib.zip di cache resflat (filesDir/resflat/<kunci>/lib.zip), terbaru dulu, maks 4. */
    private fun findLibZips(resflat: File): List<File> {
        if (!resflat.isDirectory) return emptyList()
        val found = mutableListOf<File>()
        resflat.listFiles()?.forEach { sub ->
            if (sub.isDirectory) {
                val z = File(sub, "lib.zip")
                if (z.isFile) found += z
            }
        }
        return found.sortedByDescending { it.lastModified() }.take(4)
    }

    /** Jalan satu tool; null = sukses, selain itu potongan output utk laporan. */
    private fun runTool(args: List<String>, dir: File): String? {
        val logFile = File(dir, "tool.log")
        val pb = ProcessBuilder(args).redirectErrorStream(true).redirectOutput(logFile)
        val proc = pb.start()
        val code = proc.waitFor()
        if (code == 0) return null
        val text = if (logFile.isFile) logFile.readText() else ""
        return "exit $code - " + text.takeLast(600).trim()
    }

    /** File resource sah: maksimal satu titik pada nama (nama.ekstensi); nine-patch pengecualian. */
    private fun isValidResFile(name: String): Boolean {
        if (name.startsWith(".")) return false
        if (name.endsWith(".9.png")) return true
        return name.count { it == '.' } <= 1
    }

    private fun newestMtime(dir: File): Long {
        var best = 0L
        dir.walkTopDown().forEach { f -> if (f.isFile && f.lastModified() > best) best = f.lastModified() }
        return best
    }

    /** Muat APK temp sebagai resource konteks ini, tema Material di atasnya. */
    @Suppress("DEPRECATION")
    private fun loadContext(apk: File, warnings: MutableSet<String>): Context {
        return try {
            val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
            val cookie = AssetManager::class.java
                    .getMethod("addAssetPath", String::class.java)
                    .invoke(am, apk.absolutePath) as Int
            if (cookie == 0) throw IllegalStateException("addAssetPath menolak APK preview")
            val res = Resources(am, base.resources.displayMetrics, base.resources.configuration)
            val themeId = com.google.android.material.R.style.Theme_MaterialComponents_DayNight_NoActionBar
            object : ContextWrapper(base) {
                private var cachedTheme: Resources.Theme? = null
                override fun getResources(): Resources = res
                override fun getAssets(): AssetManager = am
                override fun getTheme(): Resources.Theme {
                    if (cachedTheme == null) {
                        cachedTheme = res.newTheme().apply { applyStyle(themeId, true) }
                    }
                    return cachedTheme!!
                }
            }
        } catch (t: Throwable) {
            warnings += "gagal memuat APK preview (${t.message}) - memakai resource ApkBuild"
            try {
                android.view.ContextThemeWrapper(base,
                        com.google.android.material.R.style.Theme_MaterialComponents_DayNight_NoActionBar)
            } catch (t2: Throwable) {
                android.view.ContextThemeWrapper(base,
                        androidx.appcompat.R.style.Theme_AppCompat_DayNight_NoActionBar)
            }
        }
    }
}

/**
 * Factory pembuat view. Yang dibuat SUNGGUHAN hanya kelas framework
 * (android.*), androidx.*, dan material — kelas library lain / view kustom
 * proyek (mis. CodeEditor Sora) selalu jadi placeholder: membuatnya betulan
 * dengan konteks asing bisa crash di luar try/catch (force-close). Nama tanpa
 * paket dicoba dengan prefix android.widget. / android.view. seperti biasa.
 * Placeholder berupa FrameLayout berlabel agar anak-anak dari tag kontainer
 * yang diganti tetap punya tempat menempel.
 */
internal class PlaceholderFactory(
    private val inflater: LayoutInflater,
    private val warnings: MutableSet<String>
) : LayoutInflater.Factory2 {

    override fun onCreateView(parent: View?, name: String, context: Context, attrs: AttributeSet): View? {
        if (name.contains('.')) {
            if (!bolehSungguhan(name)) {
                warnings += "view kustom/library: $name (diganti placeholder)"
                return placeholder(context, name)
            }
            try {
                return inflater.createView(name, null, attrs)
            } catch (t: Throwable) {
                warnings += "gagal dibuat: $name (diganti placeholder)"
                return placeholder(context, name)
            }
        }
        for (p in arrayOf("android.widget.", "android.view.")) {
            try {
                return inflater.createView(name, p, attrs)
            } catch (t: Throwable) {
                // coba prefix berikutnya
            }
        }
        warnings += "tidak dikenal: $name (diganti placeholder)"
        return placeholder(context, name)
    }

    override fun onCreateView(name: String, context: Context, attrs: AttributeSet): View? {
        return onCreateView(null, name, context, attrs)
    }

    /** Hanya kelas yang aman di-inflate di konteks asing yang boleh sungguhan. */
    private fun bolehSungguhan(name: String): Boolean {
        if (name.startsWith("android.webkit.")) return false   // WebView: berat & rapuh di preview
        return name.startsWith("android.") || name.startsWith("androidx.") ||
                name.startsWith("com.google.android.material.")
    }

    private fun placeholder(context: Context, name: String): View {
        val short = name.substringAfterLast('.')
        val density = context.resources.displayMetrics.density
        val label = TextView(context).apply {
            text = "⚠ $short"
            textSize = 11f
            setTextColor(0xFFFFCC80.toInt())
            val p = (6 * density).toInt()
            setPadding(p, p, p, p)
        }
        return FrameLayout(context).apply {
            setBackgroundColor(0xFF37474F.toInt())
            minimumHeight = (36 * density).toInt()
            addView(label)
            layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }
}
