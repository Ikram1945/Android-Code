package com.ikram.apkbuild

import android.os.Bundle
import android.view.View
import android.widget.Toast
import com.ikram.apkbuild.databinding.ActivityDebuggerBinding

/**
 * Menu Debugger berpassword tertanam: hanya yang tahu password bisa
 * mengaktifkan rincian log penuh di konsol.
 */
class DebuggerActivity : ThemedActivity() {
    private lateinit var binding: ActivityDebuggerBinding

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        binding = ActivityDebuggerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.btnBack.setOnClickListener { finish() }
        binding.txtPwHint.text = "Masukkan password debugger"
        binding.btnUnlock.text = "Buka"
        binding.btnUnlock.setOnClickListener { unlock() }
        binding.switchDetailedLog.setOnCheckedChangeListener { _, checked ->
            AppSettings.setDetailedLog(this, checked)
        }
    }

    private fun unlock() {
        val pw = binding.inputPassword.text?.toString().orEmpty()
        if (!AppLog.checkPassword(this, pw)) {
            Toast.makeText(this, "Password salah", Toast.LENGTH_SHORT).show()
            return
        }
        binding.panelPassword.visibility = View.GONE
        binding.panelDebug.visibility = View.VISIBLE
        binding.switchDetailedLog.isChecked = AppSettings.detailedLog(this)
    }
}
