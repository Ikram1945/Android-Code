package com.ikram.apkbuild

import android.os.Bundle
import android.view.View
import android.widget.Toast
import com.ikram.apkbuild.databinding.ActivityDebuggerBinding

/**
 * Menu Debugger berpassword: hanya yang tahu password bisa mengaktifkan
 * rincian log penuh di konsol dan membaca log penuh sejak APK dibuka.
 * Pertama kali dibuka, password dibuat di sini.
 */
class DebuggerActivity : ThemedActivity() {
    private lateinit var binding: ActivityDebuggerBinding

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        binding = ActivityDebuggerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.btnBack.setOnClickListener { finish() }

        if (!AppLog.hasPassword(this)) {
            binding.txtPwHint.text = "Buat password debugger"
            binding.btnUnlock.text = "Simpan & Buka"
        }
        binding.btnUnlock.setOnClickListener { unlock() }
        binding.switchDetailedLog.setOnCheckedChangeListener { _, checked ->
            AppSettings.setDetailedLog(this, checked)
            AppLog.add("[debugger] rincian log penuh " + if (checked) "ON" else "OFF")
        }
        binding.btnRefreshLog.setOnClickListener { showLog() }
        binding.btnClearLog.setOnClickListener { AppLog.clear(); showLog() }
    }

    private fun unlock() {
        val pw = binding.inputPassword.text?.toString().orEmpty()
        if (pw.length < 4) {
            Toast.makeText(this, "Password minimal 4 karakter", Toast.LENGTH_SHORT).show()
            return
        }
        if (!AppLog.hasPassword(this)) {
            AppLog.setPassword(this, pw)
            Toast.makeText(this, "Password debugger tersimpan", Toast.LENGTH_SHORT).show()
        } else if (!AppLog.checkPassword(this, pw)) {
            Toast.makeText(this, "Password salah", Toast.LENGTH_SHORT).show()
            return
        }
        binding.panelPassword.visibility = View.GONE
        binding.panelDebug.visibility = View.VISIBLE
        binding.switchDetailedLog.isChecked = AppSettings.detailedLog(this)
        showLog()
    }

    private fun showLog() {
        binding.txtFullLog.text = AppLog.fullText()
    }
}
