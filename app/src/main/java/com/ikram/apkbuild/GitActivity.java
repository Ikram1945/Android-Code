package com.ikram.apkbuild;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import com.ikram.apkbuild.git.GitAccount;
import com.ikram.apkbuild.git.GitHelper;

import org.eclipse.jgit.api.Git;

import java.io.File;
import java.util.List;

/**
 * Layar Git terpisah untuk satu proyek (meniru panel Git CodeAssist):
 * header branch + status sinkron, daftar perubahan berkelompok
 * (siap commit / belum di-stage / belum terlacak), kotak commit, dan
 * tombol Pull/Push berlabel. Semua operasi JGit jalan di thread latar;
 * tiap operasi membuka repo sendiri lalu menutupnya lagi.
 */
public class GitActivity extends ThemedActivity {

    private File proj;
    private GitAccount account;

    private View layoutNoRepo, layoutRepo;
    private EditText edtRemoteInit, edtCommit, edtRemote;
    private TextView txtBranch, txtRemote, txtStaged, txtUnstaged, txtUntracked, txtLog;
    private CheckBox chkPushAfter;
    private Button btnInit, btnStage, btnCommit, btnFetch, btnPull, btnPush, btnSaveRemote, btnSync, btnHistory;
    private boolean busy = false;
    /** Hasil operasi terakhir; ditampilkan lagi setelah refresh status selesai. */
    private String lastResult = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_git);
        GitHelper.installEnvironment(this);

        proj = new File(getIntent().getStringExtra("path"));
        account = GitAccount.load(this);

        ((TextView) findViewById(R.id.txtProject)).setText(proj.getName());
        findViewById(R.id.btnBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnAccount).setOnClickListener(v ->
                startActivity(new Intent(this, GitAccountActivity.class)));

        layoutNoRepo = findViewById(R.id.layoutNoRepo);
        layoutRepo = findViewById(R.id.layoutRepo);
        edtRemoteInit = findViewById(R.id.edtRemoteInit);
        edtCommit = findViewById(R.id.edtCommit);
        edtRemote = findViewById(R.id.edtRemote);
        txtBranch = findViewById(R.id.txtBranch);
        txtRemote = findViewById(R.id.txtRemote);
        txtStaged = findViewById(R.id.txtStaged);
        txtUnstaged = findViewById(R.id.txtUnstaged);
        txtUntracked = findViewById(R.id.txtUntracked);
        txtLog = findViewById(R.id.txtLog);
        chkPushAfter = findViewById(R.id.chkPushAfter);
        btnInit = findViewById(R.id.btnInit);
        btnStage = findViewById(R.id.btnStage);
        btnCommit = findViewById(R.id.btnCommit);
        btnFetch = findViewById(R.id.btnFetch);
        btnPull = findViewById(R.id.btnPull);
        btnPush = findViewById(R.id.btnPush);
        btnSaveRemote = findViewById(R.id.btnSaveRemote);
        btnSync = findViewById(R.id.btnSync);
        btnHistory = findViewById(R.id.btnHistory);

        btnInit.setOnClickListener(v -> doInit());
        btnStage.setOnClickListener(v -> runOp("Stage", () -> {
            try (Git git = GitHelper.open(proj)) {
                GitHelper.stageAll(git);
            }
            return "Semua perubahan di-stage";
        }));
        btnCommit.setOnClickListener(v -> doCommit());
        btnPush.setOnClickListener(v -> runOp("Push", () -> {
            try (Git git = GitHelper.open(proj)) {
                String out = GitHelper.push(git, account, null);
                return out.isEmpty() ? "Push selesai" : "Push selesai\n" + out;
            }
        }));
        btnFetch.setOnClickListener(v -> runOp("Fetch", () -> {
            try (Git git = GitHelper.open(proj)) {
                return GitHelper.fetch(git, account, null);
            }
        }));
        btnPull.setOnClickListener(v -> runOp("Pull", () -> {
            try (Git git = GitHelper.open(proj)) {
                return GitHelper.pull(git, account, null);
            }
        }));
        btnSync.setOnClickListener(v -> confirmSync());
        btnHistory.setOnClickListener(v -> {
            Intent i = new Intent(this, GitHistoryActivity.class);
            i.putExtra("path", proj.getAbsolutePath());
            startActivity(i);
        });
        btnSaveRemote.setOnClickListener(v -> runOp("Remote", () -> {
            String url = edtRemote.getText().toString().trim();
            if (url.isEmpty()) throw new IllegalArgumentException("URL remote kosong");
            try (Git git = GitHelper.open(proj)) {
                GitHelper.setRemoteOrigin(git, url);
            }
            return "Remote origin disimpan";
        }));

        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        account = GitAccount.load(this);
    }

    // ---- tampilan ------------------------------------------------------------

    private void refresh() {
        if (!GitHelper.isRepo(proj)) {
            layoutNoRepo.setVisibility(View.VISIBLE);
            layoutRepo.setVisibility(View.GONE);
            return;
        }
        layoutNoRepo.setVisibility(View.GONE);
        layoutRepo.setVisibility(View.VISIBLE);
        setBusy(true, "Memuat status…");
        new Thread(() -> {
            try (Git git = GitHelper.open(proj)) {
                GitHelper.StatusInfo st = GitHelper.status(git);
                String remote = GitHelper.remoteUrl(git);
                boolean unborn = GitHelper.isUnborn(git);
                runOnUiThread(() -> {
                    setBusy(false, null);
                    txtLog.setText(lastResult);
                    btnSync.setVisibility(unborn && remote != null && !remote.isEmpty()
                            ? View.VISIBLE : View.GONE);
                    String sync = "";
                    if (st.ahead > 0) sync += "  ↑" + st.ahead;
                    if (st.behind > 0) sync += "  ↓" + st.behind;
                    txtBranch.setText("Branch: " + st.branch + sync);
                    txtRemote.setText(remote == null || remote.isEmpty()
                            ? "Belum ada remote origin" : "origin: " + remote);
                    if (remote != null && edtRemote.getText().toString().isEmpty()) {
                        edtRemote.setText(remote);
                    }
                    txtStaged.setText(formatList(st.staged, st.conflicts));
                    txtUnstaged.setText(formatList(st.unstaged, null));
                    txtUntracked.setText(formatList(st.untracked, null));
                    btnCommit.setText(st.staged.isEmpty()
                            ? "Commit" : "Commit (" + st.staged.size() + ")");
                });
            } catch (Exception e) {
                runOnUiThread(() -> setBusy(false, "Gagal membaca status: "
                        + GitHelper.friendlyError(e)));
            }
        }).start();
    }

    private String formatList(List<String> items, List<String> extraConflicts) {
        StringBuilder sb = new StringBuilder();
        if (extraConflicts != null) {
            for (String s : extraConflicts) sb.append("! ").append(s).append('\n');
        }
        for (String s : items) sb.append("• ").append(s).append('\n');
        String out = sb.toString().trim();
        return out.isEmpty() ? "Tidak ada" : out;
    }

    // ---- operasi ---------------------------------------------------------------

    private interface Op {
        String run() throws Exception;
    }

    private void runOp(String label, Op op) {
        if (busy) return;
        setBusy(true, label + " berjalan…");
        new Thread(() -> {
            try {
                String result = op.run();
                runOnUiThread(() -> {
                    lastResult = result;
                    setBusy(false, result);
                    refresh();
                });
            } catch (Exception e) {
                runOnUiThread(() -> setBusy(false, label + " gagal: "
                        + GitHelper.friendlyError(e)));
            }
        }).start();
    }

    private void doInit() {
        if (busy) return;
        setBusy(true, "Membuat repo…");
        new Thread(() -> {
            try {
                Git git = GitHelper.init(proj);
                String url = edtRemoteInit.getText().toString().trim();
                if (!url.isEmpty()) GitHelper.setRemoteOrigin(git, url);
                git.close();
                runOnUiThread(() -> {
                    lastResult = "Repo Git dibuat";
                    setBusy(false, lastResult);
                    refresh();
                });
            } catch (Exception e) {
                runOnUiThread(() -> setBusy(false, "Init gagal: "
                        + GitHelper.friendlyError(e)));
            }
        }).start();
    }

    /**
     * Repo lokal masih kosong tapi origin sudah terhubung: tawarkan ambil
     * riwayat remote. Reset --hard mengganti file yang beda dengan versi
     * remote, jadi wajib konfirmasi dulu.
     */
    private void confirmSync() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Sinkronkan dengan remote?")
                .setMessage("Repo di HP ini belum punya riwayat commit, jadi semua file "
                        + "terlihat baru. Sinkronisasi akan mengambil riwayat dari GitHub "
                        + "dan menyamakan proyek ini dengannya.\n\n"
                        + "File yang isinya beda dari versi GitHub akan DIGANTI versi "
                        + "GitHub. File yang hanya ada di HP ini (belum ada di GitHub) "
                        + "tidak disentuh.")
                .setNegativeButton("Batal", null)
                .setPositiveButton("Sinkronkan", (d, w) -> runOp("Sinkron", () -> {
                    try (Git git = GitHelper.open(proj)) {
                        if (!GitHelper.isUnborn(git)) {
                            throw new IllegalStateException(
                                    "Repo ini sudah punya commit lokal — sinkronisasi "
                                    + "otomatis tidak aman, batalkan");
                        }
                        return GitHelper.syncToRemote(git, account, null);
                    }
                }))
                .show();
    }

    private void doCommit() {
        String msg = edtCommit.getText().toString().trim();
        if (msg.isEmpty()) {
            toast("Isi pesan commit dulu");
            return;
        }
        boolean pushAfter = chkPushAfter.isChecked();
        runOp("Commit", () -> {
            String out;
            try (Git git = GitHelper.open(proj)) {
                GitHelper.StatusInfo st = GitHelper.status(git);
                if (st.staged.isEmpty()) {
                    throw new IllegalStateException(
                            "Belum ada yang di-stage — tekan 'Stage Semua Perubahan' dulu");
                }
                GitHelper.commit(git, msg, account);
                out = "Commit dibuat: " + msg;
                if (pushAfter) {
                    String pushed = GitHelper.push(git, account, null);
                    out += "\n" + (pushed.isEmpty() ? "Push selesai" : pushed);
                }
            }
            runOnUiThread(() -> edtCommit.setText(""));
            return out;
        });
    }

    private void setBusy(boolean value, String logText) {
        busy = value;
        btnInit.setEnabled(!value);
        btnStage.setEnabled(!value);
        btnCommit.setEnabled(!value);
        btnFetch.setEnabled(!value);
        btnSync.setEnabled(!value);
        btnHistory.setEnabled(!value);
        btnPull.setEnabled(!value);
        btnPush.setEnabled(!value);
        btnSaveRemote.setEnabled(!value);
        if (logText != null) txtLog.setText(logText);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
