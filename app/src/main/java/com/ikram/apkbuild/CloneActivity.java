package com.ikram.apkbuild;

import android.os.Bundle;
import android.os.Environment;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import com.ikram.apkbuild.git.GitAccount;
import com.ikram.apkbuild.git.GitHelper;

import java.io.File;

/**
 * Layar Clone: clone repo Git (mis. dari GitHub) ke folder proyek
 * Ikram/ di penyimpanan, meniru layar vcs.clone CodeAssist. Nama folder
 * tujuan ditebak dari URL dan berhenti ditebak begitu user mengetiknya
 * sendiri. Clone jalan di thread latar dengan laporan progres teks.
 */
public class CloneActivity extends ThemedActivity {

    private EditText edtUrl, edtFolder;
    private TextView txtProgress;
    private Button btnClone;
    private boolean folderTouched = false;
    private boolean cloning = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_clone);
        GitHelper.installEnvironment(this);

        edtUrl = findViewById(R.id.edtUrl);
        edtFolder = findViewById(R.id.edtFolder);
        txtProgress = findViewById(R.id.txtProgress);
        btnClone = findViewById(R.id.btnClone);

        findViewById(R.id.btnBack).setOnClickListener(v -> finish());

        edtFolder.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b2, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b2, int c) { }
            @Override public void afterTextChanged(Editable s) { folderTouched = true; }
        });
        edtUrl.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b2, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b2, int c) { }
            @Override public void afterTextChanged(Editable s) {
                if (!folderTouched) {
                    String guess = guessFolderName(s.toString().trim());
                    if (guess != null) {
                        folderTouched = false;
                        edtFolder.setText(guess);
                        folderTouched = false;
                    }
                }
            }
        });

        btnClone.setOnClickListener(v -> doClone());
    }

    /** Nama folder dari URL: segmen terakhir, tanpa akhiran .git. */
    private static String guessFolderName(String url) {
        if (url == null || url.isEmpty()) return null;
        String u = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        int slash = Math.max(u.lastIndexOf('/'), u.lastIndexOf(':'));
        if (slash < 0 || slash == u.length() - 1) return null;
        String name = u.substring(slash + 1);
        if (name.endsWith(".git")) name = name.substring(0, name.length() - 4);
        name = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return name.isEmpty() ? null : name;
    }

    private void doClone() {
        if (cloning) return;
        String url = edtUrl.getText().toString().trim();
        String folder = edtFolder.getText().toString().trim();
        if (url.isEmpty()) {
            toast("Isi URL repo dulu");
            return;
        }
        if (folder.isEmpty()) {
            toast("Isi nama folder tujuan dulu");
            return;
        }
        File root = new File(Environment.getExternalStorageDirectory(), "Ikram");
        File target = new File(root, folder);
        if (target.exists()) {
            toast("Folder " + folder + " sudah ada");
            return;
        }
        cloning = true;
        btnClone.setEnabled(false);
        txtProgress.setText("Menyiapkan clone…");
        GitAccount account = GitAccount.load(this);
        new Thread(() -> {
            try {
                GitHelper.cloneRepo(url, target, account, (task, done, total) ->
                        runOnUiThread(() -> txtProgress.setText(
                                total > 0 ? task + ": " + done + "/" + total
                                        : task + ": " + done)));
                runOnUiThread(() -> {
                    cloning = false;
                    toast("Clone selesai: " + folder);
                    finish();
                });
            } catch (Exception e) {
                // Clone gagal meninggalkan folder parsial; hapus agar bisa dicoba lagi.
                deleteRecursively(target);
                runOnUiThread(() -> {
                    cloning = false;
                    btnClone.setEnabled(true);
                    txtProgress.setText("Clone gagal: " + GitHelper.friendlyError(e));
                });
            }
        }).start();
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursively(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
