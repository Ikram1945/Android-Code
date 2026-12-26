package com.ikram.apkbuild

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.TextView

/** Menu "Tentang" (About). */
class AboutActivity : ThemedActivity() {

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.activity_about)

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<TextView>(R.id.txtVersion).text = "Versi " + appVersion()
        findViewById<Button>(R.id.btnWhatsApp).setOnClickListener {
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
