package com.ikram.apkbuild

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import com.google.android.material.appbar.MaterialToolbar

/** Menu "Tentang" gaya ACS: toolbar, header ikon+judul, baris versi, kontak. */
class AboutActivity : ThemedActivity() {

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.activity_about)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        findViewById<TextView>(R.id.txtVersion).text = "Versi " + appVersion()
        findViewById<View>(R.id.rowWhatsApp).setOnClickListener {
            startActivity(Intent(Intent.ACTION_VIEW,
                Uri.parse("https://wa.me/6283897503120")))
        }
    }

    /** versionName dari PackageInfo; fallback "?" bila tak terbaca. */
    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}
