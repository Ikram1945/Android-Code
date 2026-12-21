package com.ikram.apkbuild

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
    }

    /** versionName dari PackageInfo; fallback "?" bila tak terbaca. */
    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}
