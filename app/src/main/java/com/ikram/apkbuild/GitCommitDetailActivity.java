package com.ikram.apkbuild;

import android.os.Bundle;
import android.widget.TextView;

import com.ikram.apkbuild.git.GitHelper;

import org.eclipse.jgit.api.Git;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Layar Detail Commit (meniru CommitDetailScreen CodeAssist): pesan
 * lengkap, pembuat, waktu, statistik +X −Y dan jumlah file, lalu teks
 * diff unified commit itu terhadap induk pertamanya. Diff raksasa
 * dipotong oleh GitHelper agar layar tetap ringan.
 */
public class GitCommitDetailActivity extends ThemedActivity {

    private File proj;
    private String hash;
    private TextView txtHeader, txtDiff;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_git_commit_detail);
        GitHelper.installEnvironment(this);

        proj = new File(getIntent().getStringExtra("path"));
        hash = getIntent().getStringExtra("hash");
        txtHeader = findViewById(R.id.txtHeader);
        txtDiff = findViewById(R.id.txtDiff);
        findViewById(R.id.btnBack).setOnClickListener(v -> finish());

        txtHeader.setText("Memuat…");
        new Thread(() -> {
            try (Git git = GitHelper.open(proj)) {
                GitHelper.CommitDetail detail = GitHelper.commitDetail(git, hash);
                runOnUiThread(() -> {
                    SimpleDateFormat fmt = new SimpleDateFormat(
                            "d MMM yyyy HH:mm", Locale.getDefault());
                    GitHelper.CommitInfo c = detail.info;
                    txtHeader.setText(detail.fullMessage.trim()
                            + "\n\n" + c.shortHash
                            + " • " + c.author
                            + " • " + fmt.format(new Date(c.timeSeconds * 1000L))
                            + "\n+" + c.additions + " −" + c.deletions
                            + " • " + c.filesChanged + " file berubah");
                    txtDiff.setText(detail.diff.isEmpty()
                            ? "(tidak ada diff teks)" : detail.diff);
                });
            } catch (Exception e) {
                runOnUiThread(() -> txtHeader.setText("Gagal memuat detail: "
                        + GitHelper.friendlyError(e)));
            }
        }).start();
    }
}
