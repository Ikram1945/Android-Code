package com.ikram.apkbuild.preview

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.Bundle
import android.util.AttributeSet
import android.util.Xml
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream

/**
 * Preview layout XML statis (ala B2 riset fitur) — [MARKER: LAYOUT-PREVIEW-V1]
 *
 * Cara kerja:
 *  - XML sumber di-inflate langsung dari file (XmlPullParser), BUKAN dari R proyek,
 *    jadi tidak butuh id resource apa pun.
 *  - Bila ada resources.ap_ hasil aapt2 link (di <modul>/build/), file itu dimuat
 *    lewat AssetManager.addAssetPath sehingga @color/@drawable/@string dan ?attr
 *    milik PROYEK ikut ter-resolve. Tanpa itu preview jatuh ke resource ApkBuild
 *    sendiri (widget framework tetap tampil, referensi proyek jadi peringatan).
 *  - Tag yang tak bisa dibuat (view kustom proyek, library yang tak ada di
 *    classpath ApkBuild seperti ConstraintLayout) diganti placeholder berlabel
 *    oleh PlaceholderFactory — satu view rusak tidak membunuh seluruh preview.
 *
 * BATASAN v1 (sengaja): tanpa kelas proyek (custom view selalu placeholder),
 * tanpa data-binding (<layout>), root <merge> gagal, tema dipatok Material
 * DayNight, inflate di thread UI (layout besar bisa terasa berat sesaat).
 *
 * ATURAN KOTLIN: file ini TIDAK mereferensikan kelas Java proyek sama sekali
 * (hanya framework + library + stdlib) — Java yang memanggil Kotlin lewat
 * LayoutPreviewActivity.intent(...) berisi String polos. Aman utk urutan
 * kompilasi Kotlin-sebelum-Java.
 */
class LayoutPreviewActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_LAYOUT = "layout"
        private const val EXTRA_RES_APK = "resApk"
        private const val EXTRA_TITLE = "title"

        /** Dipanggil sisi Java (EditorActivity). Semua parameter String polos. */
        @JvmStatic
        fun intent(context: Context, layoutPath: String, resApkPath: String?, title: String): Intent {
            return Intent(context, LayoutPreviewActivity::class.java).apply {
                putExtra(EXTRA_LAYOUT, layoutPath)
                putExtra(EXTRA_RES_APK, resApkPath ?: "")
                putExtra(EXTRA_TITLE, title)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layoutPath = intent.getStringExtra(EXTRA_LAYOUT) ?: ""
        val resApkPath = intent.getStringExtra(EXTRA_RES_APK) ?: ""
        val name = intent.getStringExtra(EXTRA_TITLE) ?: File(layoutPath).name
        title = "Preview: $name"

        val pad = dp(12)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val header = TextView(this).apply {
            text = name + if (resApkPath.isNotEmpty()) "\nresource: resources.ap_ proyek" else "\nresource: bawaan ApkBuild (proyek belum di-build?)"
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

        val result = PreviewEngine(this).inflate(
                File(layoutPath),
                if (resApkPath.isEmpty()) null else File(resApkPath))
        if (result.view != null) {
            previewBox.addView(result.view)
        }
        val sb = StringBuilder()
        if (result.fatal != null) sb.append("GAGAL: ").append(result.fatal).append('\n')
        for (w in result.warnings) sb.append("• ").append(w).append('\n')
        warningsView.text = if (sb.isEmpty()) "Semua view berhasil dibuat." else sb.toString().trim()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

/** Mesin inflate: konteks ber-resource proyek + factory placeholder. */
internal class PreviewEngine(private val base: Context) {

    class Result(val view: View?, val warnings: List<String>, val fatal: String?)

    fun inflate(layoutFile: File, resApk: File?): Result {
        val warnings = linkedSetOf<String>()
        if (!layoutFile.isFile) return Result(null, emptyList(), "file tidak ditemukan: ${layoutFile.path}")
        val ctx = projectContext(resApk, warnings)
        val inflater = LayoutInflater.from(ctx).cloneInContext(ctx)
        inflater.factory2 = PlaceholderFactory(inflater, warnings)
        return try {
            val parser = Xml.newPullParser()
            FileInputStream(layoutFile).use { input ->
                parser.setInput(input, "UTF-8")
                var ev = parser.eventType
                while (ev != XmlPullParser.START_TAG && ev != XmlPullParser.END_DOCUMENT) {
                    ev = parser.next()
                }
                if (ev != XmlPullParser.START_TAG) {
                    return Result(null, warnings.toList(), "tidak ada elemen root di XML")
                }
                if (parser.name == "layout") {
                    warnings += "file data-binding (<layout>) belum didukung v1 - yang di-inflate isinya saja bila bisa"
                }
                val host = FrameLayout(ctx)
                val view = inflater.inflate(parser, host, false)
                Result(view, warnings.toList(), null)
            }
        } catch (t: Throwable) {
            Result(null, warnings.toList(), "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Bungkus konteks: resource proyek (resources.ap_) bila ada, tema Material di atasnya. */
    @Suppress("DEPRECATION")
    private fun projectContext(resApk: File?, warnings: MutableSet<String>): Context {
        if (resApk == null || !resApk.isFile) {
            warnings += "resources.ap_ tidak ditemukan - bangun proyek sekali agar warna/drawable/string proyek ikut tampil"
            return themed(base)
        }
        return try {
            val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
            val cookie = AssetManager::class.java
                    .getMethod("addAssetPath", String::class.java)
                    .invoke(am, resApk.absolutePath) as Int
            if (cookie == 0) throw IllegalStateException("addAssetPath menolak resources.ap_")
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
            warnings += "gagal memuat resource proyek (${t.message}) - memakai resource ApkBuild"
            themed(base)
        }
    }

    private fun themed(ctx: Context): Context {
        return try {
            android.view.ContextThemeWrapper(ctx,
                    com.google.android.material.R.style.Theme_MaterialComponents_DayNight_NoActionBar)
        } catch (t: Throwable) {
            android.view.ContextThemeWrapper(ctx,
                    androidx.appcompat.R.style.Theme_AppCompat_DayNight_NoActionBar)
        }
    }
}

/**
 * Factory yang mencoba membuat SETIAP tag lebih dulu (prefix widget/view/webkit
 * atau nama kelas penuh). Yang gagal -> placeholder berlabel + peringatan, supaya
 * satu view tak dikenal tidak menggugurkan seluruh preview.
 */
internal class PlaceholderFactory(
    private val inflater: LayoutInflater,
    private val warnings: MutableSet<String>
) : LayoutInflater.Factory2 {

    override fun onCreateView(parent: View?, name: String, context: Context, attrs: AttributeSet): View? {
        val prefixes: Array<String?> =
                if (name.contains('.')) arrayOf(null)
                else arrayOf("android.widget.", "android.view.", "android.webkit.")
        for (p in prefixes) {
            try {
                return inflater.createView(name, p, attrs)
            } catch (t: Throwable) {
                // coba prefix berikutnya; kegagalan total ditangani di bawah
            }
        }
        warnings += "tidak dikenal: $name (diganti placeholder)"
        return placeholder(context, name)
    }

    override fun onCreateView(name: String, context: Context, attrs: AttributeSet): View? {
        return onCreateView(null, name, context, attrs)
    }

    private fun placeholder(context: Context, name: String): View {
        val short = name.substringAfterLast('.')
        return TextView(context).apply {
            text = "⚠ $short"
            textSize = 11f
            setTextColor(0xFFFFCC80.toInt())
            setBackgroundColor(0xFF37474F.toInt())
            val p = (6 * context.resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
            layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }
}
