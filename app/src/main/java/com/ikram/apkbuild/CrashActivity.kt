package com.ikram.apkbuild

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.ikram.apkbuild.databinding.ActivityCrashBinding
import java.net.URLEncoder

/**
 * Menu Error Log (meniru layar crash ACS): menampilkan laporan crash
 * terakhir dan tombol laporkan yang membuka WhatsApp pengembang
 * dengan laporan terisi otomatis.
 */
class CrashActivity : ThemedActivity() {
    private lateinit var binding: ActivityCrashBinding

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        binding = ActivityCrashBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val report = AppLog.readCrash(this)
        if (report == null) {
            binding.crashTitle.text = "Error Log"
            binding.txtCrashLog.text = "Belum ada crash tercatat. Semoga tetap begitu."
            binding.btnReport.isEnabled = false
        } else {
            binding.txtCrashLog.text = report
        }
        binding.btnClose.setOnClickListener { finish() }
        binding.btnReport.setOnClickListener {
            val text = URLEncoder.encode(
                "Halo, Android-Code crash. Ini laporannya:\n\n" +
                        (report ?: "").take(3000), "UTF-8")
            try {
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://wa.me/6283897503120?text=$text")))
            } catch (_: Exception) {
                Toast.makeText(this, "WhatsApp tidak terpasang", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
