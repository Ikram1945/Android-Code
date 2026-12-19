package com.ikram.apkbuild

import android.os.Bundle
import android.widget.Button
import android.widget.TextView

/**
 * Menu "Tentang" (About) — aktivitas pertama yang ditulis Kotlin (awal migrasi
 * Java -> Kotlin). Mewarisi ThemedActivity (Java) untuk palet + mode terang/gelap.
 *
 * Sengaja TIDAK memakai ViewBinding maupun R: keduanya file hasil generate
 * stage resource (gen/), dan kotlinc di builder terpasang bisa tak melihatnya
 * ("Unresolved reference 'databinding'" / "'R'") tergantung cache gen/.
 * Id dicari lewat resources.getIdentifier supaya tak ada dependensi compile
 * ke file generate sama sekali. Layar sekecil ini tak rugi apa-apa.
 */
class AboutActivity : ThemedActivity() {

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(resources.getIdentifier("activity_about", "layout", packageName))

        findViewById<Button>(resources.getIdentifier("btnBack", "id", packageName))
            .setOnClickListener { finish() }
        findViewById<TextView>(resources.getIdentifier("txtVersion", "id", packageName))
            .text = "Versi " + appVersion()
    }

    /** versionName dari PackageInfo; fallback "?" bila tak terbaca. */
    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}
