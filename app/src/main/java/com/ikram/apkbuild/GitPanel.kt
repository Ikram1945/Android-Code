package com.ikram.apkbuild

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import com.ikram.apkbuild.git.GitAccount
import com.ikram.apkbuild.git.GitHelper
import java.io.File
import kotlin.concurrent.thread

/**
 * Halaman Git di dalam drawer editor, seperti sidebar Git ACS: menekan
 * ikon Git di bar bawah mengganti daftar file dengan panel ini, bar
 * navigasinya tetap terlihat. Isi dan operasinya sama dengan
 * GitActivity (yang tetap ada untuk dibuka dari tempat lain).
 */
class GitPanel(
    private val act: Activity,
    private val rootView: View,
    private val proj: File,
    onBackToFiles: Runnable
) {
    private var account: GitAccount

    private val layoutNoRepo: View = rootView.findViewById(R.id.layoutNoRepo)
    private val layoutRepo: View = rootView.findViewById(R.id.layoutRepo)
    private val edtRemoteInit: EditText = rootView.findViewById(R.id.edtRemoteInit)
    private val edtCommit: EditText = rootView.findViewById(R.id.edtCommit)
    private val edtRemote: EditText = rootView.findViewById(R.id.edtRemote)
    private val txtBranch: TextView = rootView.findViewById(R.id.txtBranch)
    private val txtRemote: TextView = rootView.findViewById(R.id.txtRemote)
    private val txtStaged: TextView = rootView.findViewById(R.id.txtStaged)
    private val txtUnstaged: TextView = rootView.findViewById(R.id.txtUnstaged)
    private val txtUntracked: TextView = rootView.findViewById(R.id.txtUntracked)
    private val txtLog: TextView = rootView.findViewById(R.id.txtLog)
    private val chkPushAfter: CheckBox = rootView.findViewById(R.id.chkPushAfter)
    private val btnInit: Button = rootView.findViewById(R.id.btnInit)
    private val btnStage: Button = rootView.findViewById(R.id.btnStage)
    private val btnCommit: Button = rootView.findViewById(R.id.btnCommit)
    private val btnFetch: Button = rootView.findViewById(R.id.btnFetch)
    private val btnPull: Button = rootView.findViewById(R.id.btnPull)
    private val btnPush: Button = rootView.findViewById(R.id.btnPush)
    private val btnSaveRemote: Button = rootView.findViewById(R.id.btnSaveRemote)
    private val btnSync: Button = rootView.findViewById(R.id.btnSync)
    private val btnHistory: Button = rootView.findViewById(R.id.btnHistory)

    private var busy = false
    private var lastResult = ""

    init {
        GitHelper.installEnvironment(act)
        account = GitAccount.load(act)

        rootView.findViewById<TextView>(R.id.txtProject).text = proj.name
        rootView.findViewById<View>(R.id.btnBack).setOnClickListener { onBackToFiles.run() }
        rootView.findViewById<View>(R.id.btnAccount).setOnClickListener {
            act.startActivity(Intent(act, GitAccountActivity::class.java))
        }

        setupRail(rootView)
        rootView.findViewById<View>(R.id.btnRefresh).setOnClickListener { refresh() }
        rootView.findViewById<View>(R.id.btnDiscardAll).setOnClickListener { confirmDiscardAll() }
        btnInit.setOnClickListener { doInit() }
        btnStage.setOnClickListener {
            runOp("Stage") {
                GitHelper.open(proj).use { GitHelper.stageAll(it) }
                "Semua perubahan di-stage"
            }
        }
        btnCommit.setOnClickListener { doCommit() }
        btnPush.setOnClickListener {
            runOp("Push") {
                GitHelper.open(proj).use {
                    val out = GitHelper.push(it, account, null)
                    if (out.isEmpty()) "Push selesai" else "Push selesai\n$out"
                }
            }
        }
        btnFetch.setOnClickListener {
            runOp("Fetch") {
                GitHelper.open(proj).use { GitHelper.fetch(it, account, null) }
            }
        }
        btnPull.setOnClickListener {
            runOp("Pull") {
                GitHelper.open(proj).use { GitHelper.pull(it, account, null) }
            }
        }
        btnSync.setOnClickListener { confirmSync() }
        btnHistory.setOnClickListener {
            val i = Intent(act, GitHistoryActivity::class.java)
            i.putExtra("path", proj.absolutePath)
            act.startActivity(i)
        }
        btnSaveRemote.setOnClickListener {
            runOp("Remote") {
                val url = edtRemote.text.toString().trim()
                if (url.isEmpty()) throw IllegalArgumentException("URL remote kosong")
                GitHelper.open(proj).use { GitHelper.setRemoteOrigin(it, url) }
                "Remote origin disimpan"
            }
        }
    }

    private fun confirmDiscardAll() {
        thread {
            var untracked = 0
            var changed = 0
            try {
                GitHelper.open(proj).use {
                    val st = GitHelper.status(it)
                    untracked = st.untracked.size
                    changed = st.staged.size + st.unstaged.size
                }
            } catch (e: Exception) { }
            act.runOnUiThread {
                val msg = StringBuilder("Buang semua perubahan yang belum di-commit? Tidak bisa dibatalkan.")
                if (changed > 0) msg.append("\n\n").append(changed).append(" file berubah akan dikembalikan.")
                if (untracked > 0) msg.append("\n\n⚠ ").append(untracked)
                    .append(" file baru yang belum pernah di-commit akan terhapus PERMANEN.")
                AlertDialog.Builder(act)
                    .setTitle("Discard All")
                    .setMessage(msg.toString())
            .setPositiveButton("Discard semua") { _, _ ->
                runOp("Discard") {
                    GitHelper.open(proj).use {
                        val n = GitHelper.discardAll(it)
                        "$n file perubahan dibuang"
                    }
                }
            }
                    .setNegativeButton("Batal", null)
                    .show()
            }
        }
    }

    /** Daftar branch, yang aktif terpilih; ketuk untuk pindah. */
    private fun buildBranchList(branches: List<String>, current: String?) {
        val container = rootView.findViewById<android.widget.LinearLayout>(R.id.branchesContainer)
            ?: return
        container.removeAllViews()
        for (name in branches) {
            val btn = com.google.android.material.button.MaterialButton(act)
            btn.text = if (name == current) "✓ $name (aktif)" else name
            btn.isAllCaps = false
            btn.setOnClickListener {
                if (name != current) runOp("Branch") {
                    GitHelper.open(proj).use { "Pindah ke branch " + GitHelper.checkoutBranch(it, name) }
                }
            }
            container.addView(btn)
        }
    }

    /** Rail kiri ala ACS: Changes/History/Branches/Remotes/Settings. */
    private fun setupRail(root: View) {
        val pages = listOf(
            R.id.pageChanges, R.id.pageHistory, R.id.pageBranches,
            R.id.pageRemotes, R.id.pageSettings
        ).map { rootView.findViewById<View>(it) }
        val rails = listOf(
            R.id.railChanges, R.id.railHistory, R.id.railBranches,
            R.id.railRemotes, R.id.railSettings
        ).map { rootView.findViewById<com.google.android.material.button.MaterialButton>(it) }
        val activeBg = com.google.android.material.color.MaterialColors.getColor(
            act, com.google.android.material.R.attr.colorPrimaryContainer, 0)
        val activeFg = com.google.android.material.color.MaterialColors.getColor(
            act, com.google.android.material.R.attr.colorOnPrimaryContainer, 0)
        val idleFg = com.google.android.material.color.MaterialColors.getColor(
            act, com.google.android.material.R.attr.colorOnSurfaceVariant, 0)
        rails.forEachIndexed { idx, btn ->
            btn.setOnClickListener {
                pages.forEachIndexed { i, page ->
                    page.visibility = if (i == idx) View.VISIBLE else View.GONE
                }
                rails.forEachIndexed { i, b ->
                    b.backgroundTintList = android.content.res.ColorStateList.valueOf(
                        if (i == idx) activeBg else 0)
                    b.iconTint = android.content.res.ColorStateList.valueOf(
                        if (i == idx) activeFg else idleFg)
                    b.setTextColor(if (i == idx) activeFg else idleFg)
                }
            }
        }
    }

    /** Panggil tiap panel ditampilkan: akun bisa berubah, status segar. */
    fun refresh() {
        account = GitAccount.load(act)
        if (!GitHelper.isRepo(proj)) {
            layoutNoRepo.visibility = View.VISIBLE
            layoutRepo.visibility = View.GONE
            return
        }
        layoutNoRepo.visibility = View.GONE
        layoutRepo.visibility = View.VISIBLE
        setBusy(true, "Memuat status…")
        thread {
            try {
                GitHelper.open(proj).use { git ->
                    val st = GitHelper.status(git)
                    val remote = GitHelper.remoteUrl(git)
                    val unborn = GitHelper.isUnborn(git)
                    val branches = GitHelper.listBranches(git)
                    act.runOnUiThread {
                        setBusy(false, null)
                        txtLog.text = lastResult
                        btnSync.visibility =
                            if (unborn && !remote.isNullOrEmpty()) View.VISIBLE else View.GONE
                        var sync = ""
                        if (st.ahead > 0) sync += "  ↑${st.ahead}"
                        if (st.behind > 0) sync += "  ↓${st.behind}"
                        txtBranch.text = "Branch: ${st.branch}$sync"
                        buildBranchList(branches, st.branch)
                        txtRemote.text = if (remote.isNullOrEmpty())
                            "Belum ada remote origin" else "origin: $remote"
                        if (!remote.isNullOrEmpty() && edtRemote.text.toString().isEmpty()) {
                            edtRemote.setText(remote)
                        }
                        txtStaged.text = formatList(st.staged, st.conflicts)
                        txtUnstaged.text = formatList(st.unstaged, null)
                        txtUntracked.text = formatList(st.untracked, null)
                        btnCommit.text =
                            if (st.staged.isEmpty()) "Commit" else "Commit (${st.staged.size})"
                        buildChangeCards(st)
                    }
                }
            } catch (e: Exception) {
                act.runOnUiThread {
                    setBusy(false, "Gagal membaca status: ${GitHelper.friendlyError(e)}")
                }
            }
        }
    }

    /** Kartu per file ala item_file_change.xml ACS: badge M/A/D,
     *  nama file, tombol Stage/Unstage/Discard. */
    private fun buildChangeCards(st: GitHelper.StatusInfo) {
        val container = act.findViewById<android.widget.LinearLayout>(R.id.changesContainer)
            ?: return
        container.removeAllViews()
        val dp = act.resources.displayMetrics.density
        fun card(path: String, badge: String, badgeBg: Int, staged: Boolean) {
            val cv = com.google.android.material.card.MaterialCardView(act)
            cv.radius = 12 * dp
            cv.cardElevation = 0f
            val lp = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.topMargin = (6 * dp).toInt(); lp.bottomMargin = (6 * dp).toInt()
            cv.layoutParams = lp
            val col = android.widget.LinearLayout(act)
            col.orientation = android.widget.LinearLayout.VERTICAL
            col.setPadding((16*dp).toInt(), (16*dp).toInt(), (16*dp).toInt(), (16*dp).toInt())
            val row = android.widget.LinearLayout(act)
            row.orientation = android.widget.LinearLayout.HORIZONTAL
            row.gravity = android.view.Gravity.CENTER_VERTICAL
            val badgeView = TextView(act)
            badgeView.text = badge
            badgeView.gravity = android.view.Gravity.CENTER
            badgeView.setTextColor(android.graphics.Color.WHITE)
            badgeView.setTypeface(null, android.graphics.Typeface.BOLD)
            badgeView.textSize = 14f
            badgeView.setBackgroundResource(badgeBg)
            badgeView.layoutParams = android.widget.LinearLayout.LayoutParams(
                (32*dp).toInt(), (32*dp).toInt())
            val name = TextView(act)
            name.text = path.substringAfterLast('/')
            name.textSize = 16f
            name.setTypeface(null, android.graphics.Typeface.BOLD)
            name.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            name.setSingleLine(true)
            val nameLp = android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            nameLp.marginStart = (12*dp).toInt()
            name.layoutParams = nameLp
            row.addView(badgeView); row.addView(name)
            col.addView(row)
            val full = TextView(act)
            full.text = path
            full.textSize = 12f
            full.setTextColor(com.google.android.material.color.MaterialColors.getColor(
                act, com.google.android.material.R.attr.colorOnSurfaceVariant, 0))
            val fullLp = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            fullLp.topMargin = (4*dp).toInt()
            full.layoutParams = fullLp
            col.addView(full)
            val btns = android.widget.LinearLayout(act)
            btns.orientation = android.widget.LinearLayout.VERTICAL
            val btnsLp = android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
            btnsLp.topMargin = (12*dp).toInt()
            btns.layoutParams = btnsLp
            fun btn(label: String, tonal: Boolean, action: () -> String) {
                val b = com.google.android.material.button.MaterialButton(act)
                if (tonal) {
                    b.backgroundTintList = android.content.res.ColorStateList.valueOf(
                        com.google.android.material.color.MaterialColors.getColor(
                            act, com.google.android.material.R.attr.colorSecondaryContainer, 0))
                    b.setTextColor(com.google.android.material.color.MaterialColors.getColor(
                        act, com.google.android.material.R.attr.colorOnSecondaryContainer, 0))
                } else {
                    b.backgroundTintList = android.content.res.ColorStateList.valueOf(0)
                    b.strokeWidth = (1 * dp).toInt()
                    b.strokeColor = android.content.res.ColorStateList.valueOf(
                        com.google.android.material.color.MaterialColors.getColor(
                            act, com.google.android.material.R.attr.colorOutline, 0))
                    b.setTextColor(com.google.android.material.color.MaterialColors.getColor(
                        act, com.google.android.material.R.attr.colorPrimary, 0))
                }
                b.text = label
                b.textSize = 12f
                b.setOnClickListener { runOp(label, action) }
                val blp = android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                blp.setMargins((4*dp).toInt(), (4*dp).toInt(), (4*dp).toInt(), (4*dp).toInt())
                b.layoutParams = blp
                btns.addView(b)
            }
            if (staged) {
                btn("Unstage", false) {
                    GitHelper.open(proj).use { GitHelper.unstageFile(it, path) }
                    "Unstage: $path"
                }
            } else {
                btn("Stage", true) {
                    GitHelper.open(proj).use { GitHelper.stageFile(it, path) }
                    "Stage: $path"
                }
                btn("Discard", false) {
                    GitHelper.open(proj).use { GitHelper.discardFile(it, path) }
                    "Discard: $path"
                }
            }
            col.addView(btns)
            cv.addView(col)
            container.addView(cv)
        }
        st.staged.forEach { card(it, "A", R.drawable.badge_added, true) }
        st.unstaged.forEach { card(it, "M", R.drawable.badge_modified, false) }
        st.untracked.forEach { card(it, "A", R.drawable.badge_added, false) }
        st.conflicts.forEach { card(it, "!", R.drawable.badge_deleted, false) }
        act.findViewById<View>(R.id.txtNoChanges)?.visibility =
            if (st.isClean()) View.VISIBLE else View.GONE
    }

    private fun formatList(items: List<String>, extraConflicts: List<String>?): String {
        val sb = StringBuilder()
        extraConflicts?.forEach { sb.append("! ").append(it).append('\n') }
        items.forEach { sb.append("• ").append(it).append('\n') }
        val out = sb.toString().trim()
        return if (out.isEmpty()) "Tidak ada" else out
    }

    private fun runOp(label: String, op: () -> String) {
        if (busy) return
        setBusy(true, "$label berjalan…")
        thread {
            try {
                val result = op()
                act.runOnUiThread {
                    lastResult = result
                    setBusy(false, result)
                    refresh()
                }
            } catch (e: Exception) {
                act.runOnUiThread {
                    setBusy(false, "$label gagal: ${GitHelper.friendlyError(e)}")
                }
            }
        }
    }

    private fun doInit() {
        if (busy) return
        setBusy(true, "Membuat repo…")
        thread {
            try {
                val git = GitHelper.init(proj)
                val url = edtRemoteInit.text.toString().trim()
                if (url.isNotEmpty()) GitHelper.setRemoteOrigin(git, url)
                git.close()
                act.runOnUiThread {
                    lastResult = "Repo Git dibuat"
                    setBusy(false, lastResult)
                    refresh()
                }
            } catch (e: Exception) {
                act.runOnUiThread {
                    setBusy(false, "Init gagal: ${GitHelper.friendlyError(e)}")
                }
            }
        }
    }

    private fun confirmSync() {
        AlertDialog.Builder(act)
            .setTitle("Sinkronkan dengan remote?")
            .setMessage(
                "Repo di HP ini belum punya riwayat commit, jadi semua file " +
                    "terlihat baru. Sinkronisasi akan mengambil riwayat dari GitHub " +
                    "dan menyamakan proyek ini dengannya.\n\n" +
                    "File yang isinya beda dari versi GitHub akan DIGANTI versi " +
                    "GitHub. File yang hanya ada di HP ini (belum ada di GitHub) " +
                    "tidak disentuh."
            )
            .setNegativeButton("Batal", null)
            .setPositiveButton("Sinkronkan") { _, _ ->
                runOp("Sinkron") {
                    GitHelper.open(proj).use { git ->
                        if (!GitHelper.isUnborn(git)) {
                            throw IllegalStateException(
                                "Repo ini sudah punya commit lokal — sinkronisasi " +
                                    "otomatis tidak aman, batalkan"
                            )
                        }
                        GitHelper.syncToRemote(git, account, null)
                    }
                }
            }
            .show()
    }

    private fun doCommit() {
        val msg = edtCommit.text.toString().trim()
        if (msg.isEmpty()) {
            Toast.makeText(act, "Isi pesan commit dulu", Toast.LENGTH_SHORT).show()
            return
        }
        val pushAfter = chkPushAfter.isChecked
        runOp("Commit") {
            val out: String
            GitHelper.open(proj).use { git ->
                val st = GitHelper.status(git)
                if (st.staged.isEmpty()) {
                    throw IllegalStateException(
                        "Belum ada yang di-stage — tekan 'Stage Semua Perubahan' dulu"
                    )
                }
                GitHelper.commit(git, msg, account)
                var o = "Commit dibuat: $msg"
                if (pushAfter) {
                    val pushed = GitHelper.push(git, account, null)
                    o += "\n" + if (pushed.isEmpty()) "Push selesai" else pushed
                }
                out = o
            }
            act.runOnUiThread { edtCommit.setText("") }
            out
        }
    }

    private fun setBusy(value: Boolean, logText: String?) {
        busy = value
        btnInit.isEnabled = !value
        btnStage.isEnabled = !value
        btnCommit.isEnabled = !value
        btnFetch.isEnabled = !value
        btnSync.isEnabled = !value
        btnHistory.isEnabled = !value
        btnPull.isEnabled = !value
        btnPush.isEnabled = !value
        btnSaveRemote.isEnabled = !value
        if (logText != null) txtLog.text = logText
    }
}
