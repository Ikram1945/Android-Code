package com.ikram.apkbuild

import android.os.Bundle
import android.widget.Button
import android.widget.TextView

/**
 * Menu "Tentang" (About) — aktivitas pertama yang ditulis Kotlin (awal migrasi
 * Java -> Kotlin). Mewarisi ThemedActivity (Java) untuk palet + mode terang/gelap.
 *
 * Sengaja TIDAK memakai ViewBinding: file *Binding.java baru di-generate stage
 * resource ke gen/, dan kotlinc yang jalan sebelum/sesudahnya bisa tak melihat
 * package databinding ("Unresolved reference 'databinding'") tergantung cache
 * gen/ builder yang terpasang. findViewById selalu aman untuk layar sekecil ini.
 */
class AboutActivity : ThemedActivity() {

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.activity_about)

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.txtVersion).text = "Versi " + appVersion()
    }

    /** versionName dari PackageInfo; fallback "?" bila tak terbaca. */
    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}
