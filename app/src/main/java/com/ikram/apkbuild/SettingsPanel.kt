package com.ikram.apkbuild

import android.app.Activity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * Halaman Pengaturan proyek di dalam drawer editor, seperti panel Git:
 * menekan ikon Pengaturan di bar bawah mengganti daftar file dengan
 * panel ini, bar navigasinya tetap terlihat. Isinya sama dengan
 * ModuleConfigActivity (yang tetap ada untuk dibuka dari tempat lain).
 */
class SettingsPanel(
    private val act: Activity,
    private val root: View,
    private val proj: File,
    onBackToFiles: Runnable
) {
    private var cfg: ProjectConfig? = null
    private var depAdapter: ArrayAdapter<String>? = null

    init {
        root.findViewById<View>(R.id.btnCfgBack).setOnClickListener { onBackToFiles.run() }
    }

    /** Panggil tiap panel ditampilkan: baca module.toml segar. */
    fun refresh() {
        val cfg = ProjectConfig.load(proj)
        this.cfg = cfg
        if (cfg == null) {
            Toast.makeText(act, "Tidak ada module.toml", Toast.LENGTH_SHORT).show()
            return
        }
        val pkg = root.findViewById<EditText>(R.id.cfgPkg)
        val vn = root.findViewById<EditText>(R.id.cfgVerName)
        val vc = root.findViewById<EditText>(R.id.cfgVerCode)
        val cs = root.findViewById<EditText>(R.id.cfgCompile)
        val mn = root.findViewById<EditText>(R.id.cfgMin)
        val tg = root.findViewById<EditText>(R.id.cfgTarget)
        val jg = root.findViewById<RadioGroup>(R.id.cfgJava)
        val dg = root.findViewById<RadioGroup>(R.id.cfgDex)
        val jeG = root.findViewById<RadioGroup>(R.id.cfgJavaExec)
        val keG = root.findViewById<RadioGroup>(R.id.cfgKotlinExec)
        val keW = root.findViewById<RadioGroup>(R.id.cfgKotlinWorker)
        val sbHeap = root.findViewById<SeekBar>(R.id.sbCfgKotlinHeap)
        val sbDex = root.findViewById<SeekBar>(R.id.sbCfgDexForks)
        val txtHeap = root.findViewById<TextView>(R.id.txtCfgKotlinHeapVal)
        val txtDex = root.findViewById<TextView>(R.id.txtCfgDexForksVal)
        val chkParallel = root.findViewById<CheckBox>(R.id.chkParallel)

        pkg.setText(cfg.packageName)
        vn.setText(cfg.versionName)
        vc.setText(cfg.versionCode.toString())
        cs.setText(cfg.compileSdk.toString())
        mn.setText(cfg.minSdk.toString())
        tg.setText(cfg.targetSdk.toString())
        jg.check(if (cfg.javaLevel == 21) R.id.cfgRadio21 else R.id.cfgRadio17)
        dg.check(
            when (cfg.dexMode) {
                "full" -> R.id.dexFull
                "incremental" -> R.id.dexInc
                else -> R.id.dexAuto
            }
        )
        chkParallel.isChecked = cfg.parallelDex
        jeG.check(if (cfg.javaExec == "fork") R.id.cfgJavaFork else R.id.cfgJavaInproc)
        keW.setOnCheckedChangeListener { _, id ->
            if (id == R.id.cfgKotlinWorkerOn) keG.check(R.id.cfgKotlinFork)
        }
        when (cfg.kotlinExec) {
            "forkworker" -> keW.check(R.id.cfgKotlinWorkerOn)
            "fork" -> keG.check(R.id.cfgKotlinFork)
            else -> keG.check(R.id.cfgKotlinInproc)
        }
        sbHeap.progress = heapPosAt(cfg.kotlinWorkerHeapMb)
        txtHeap.text = heapLabel(sbHeap.progress)
        sbDex.progress = minOf(8, cfg.dexMergeForks)
        txtDex.text = if (sbDex.progress == 0) "0 (auto, max 3)" else "${sbDex.progress} fork"
        sbHeap.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, f: Boolean) {
                txtHeap.text = heapLabel(p)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })
        sbDex.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, f: Boolean) {
                txtDex.text = if (p == 0) "0 (auto, max 3)" else "$p fork"
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {}
        })

        val depList = root.findViewById<ListView>(R.id.depList)
        val adapter = ArrayAdapter(act, android.R.layout.simple_list_item_1,
            ArrayList(cfg.implementation))
        depAdapter = adapter
        depList.adapter = adapter
        root.findViewById<View>(R.id.depPick).setOnClickListener {
            ModuleConfigActivity.promptLibraries(act, cfg, adapter, false)
        }
        depList.setOnItemLongClickListener { _, _, i, _ ->
            cfg.implementation.removeAt(i)
            adapter.notifyDataSetChanged()
            true
        }

        root.findViewById<View>(R.id.btnSaveConfig).setOnClickListener {
            cfg.packageName = pkg.text.toString().trim()
            cfg.versionName = vn.text.toString().trim()
            cfg.versionCode = intv(vc, cfg.versionCode)
            cfg.compileSdk = intv(cs, cfg.compileSdk)
            cfg.minSdk = intv(mn, cfg.minSdk)
            cfg.targetSdk = intv(tg, cfg.targetSdk)
            cfg.javaLevel = if (jg.checkedRadioButtonId == R.id.cfgRadio21) 21 else 17
            cfg.dexMode = when (dg.checkedRadioButtonId) {
                R.id.dexFull -> "full"
                R.id.dexInc -> "incremental"
                else -> "auto"
            }
            cfg.parallelDex = chkParallel.isChecked
            cfg.javaExec =
                if (jeG.checkedRadioButtonId == R.id.cfgJavaFork) "fork" else "inprocess"
            cfg.kotlinExec = when {
                keW.checkedRadioButtonId == R.id.cfgKotlinWorkerOn -> "forkworker"
                keG.checkedRadioButtonId == R.id.cfgKotlinFork -> "fork"
                else -> "inprocess"
            }
            cfg.kotlinWorkerHeapMb = heapMbAt(sbHeap.progress)
            cfg.dexMergeForks = sbDex.progress
            cfg.save()
            Toast.makeText(act, "module.toml disimpan", Toast.LENGTH_SHORT).show()
        }
    }

    private fun intv(e: EditText, def: Int): Int =
        e.text.toString().trim().toIntOrNull() ?: def

    private fun heapMbAt(pos: Int): Int =
        when (pos) { 1 -> 768; 2 -> 1024; 3 -> 1536; 4 -> 2048; else -> 0 }

    private fun heapPosAt(mb: Int): Int =
        when {
            mb >= 2048 -> 4
            mb >= 1536 -> 3
            mb >= 1024 -> 2
            mb >= 768 -> 1
            else -> 0
        }

    private fun heapLabel(pos: Int): String =
        if (pos == 0) "0 MB (auto)" else "${heapMbAt(pos)} MB"
}
