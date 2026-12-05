package com.ikram.apkbuild;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;

import com.ikram.apkbuild.git.GitHelper;

import org.eclipse.jgit.api.Git;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Layar Riwayat Commit (meniru HistoryScreen CodeAssist): daftar commit
 * terbaru dengan hash, pesan, pembuat, waktu, dan statistik +X −Y per
 * commit. Ketuk satu commit untuk membuka rinciannya (diff). Statistik
 * dihitung di thread latar karena membaca diff tiap commit.
 */
public class GitHistoryActivity extends ThemedActivity {

    private File proj;
    private ListView list;
    private TextView txtStatus;
    private Button btnMore;
    private ArrayAdapter<GitHelper.CommitInfo> adapter;
    private int limit = 30;
    private boolean loading = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_git_history);
        GitHelper.installEnvironment(this);

        proj = new File(getIntent().getStringExtra("path"));
        ((TextView) findViewById(R.id.txtProject)).setText(proj.getName());
        findViewById(R.id.btnBack).setOnClickListener(v -> finish());

        list = findViewById(R.id.listHistory);
        txtStatus = findViewById(R.id.txtStatus);
        btnMore = findViewById(R.id.btnMore);

        adapter = new ArrayAdapter<GitHelper.CommitInfo>(
                this, android.R.layout.simple_list_item_2, android.R.id.text1,
                new ArrayList<>()) {
            private final SimpleDateFormat fmt =
                    new SimpleDateFormat("d MMM yyyy HH:mm", Locale.getDefault());

            @Override
            public View getView(int pos, View convertView, ViewGroup parent) {
                View v = super.getView(pos, convertView, parent);
                GitHelper.CommitInfo c = getItem(pos);
                TextView t1 = v.findViewById(android.R.id.text1);
                TextView t2 = v.findViewById(android.R.id.text2);
                t1.setText(c.title);
                t2.setText(c.shortHash + " • " + c.author + " • "
                        + fmt.format(new Date(c.timeSeconds * 1000L))
                        + " • +" + c.additions + " −" + c.deletions
                        + " • " + c.filesChanged + " file");
                return v;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> {
            GitHelper.CommitInfo c = adapter.getItem(i);
            Intent intent = new Intent(this, GitCommitDetailActivity.class);
            intent.putExtra("path", proj.getAbsolutePath());
            intent.putExtra("hash", c.hash);
            startActivity(intent);
        });
        btnMore.setOnClickListener(v -> {
            limit += 30;
            load();
        });

        load();
    }

    private void load() {
        if (loading) return;
        loading = true;
        txtStatus.setText("Memuat riwayat…");
        btnMore.setEnabled(false);
        new Thread(() -> {
            try (Git git = GitHelper.open(proj)) {
                List<GitHelper.CommitInfo> history = GitHelper.log(git, limit);
                runOnUiThread(() -> {
                    loading = false;
                    adapter.clear();
                    adapter.addAll(history);
                    adapter.notifyDataSetChanged();
                    txtStatus.setText(history.isEmpty()
                            ? "Belum ada commit di repo ini"
                            : history.size() + " commit");
                    btnMore.setVisibility(history.size() >= limit
                            ? View.VISIBLE : View.GONE);
                    btnMore.setEnabled(true);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    loading = false;
                    txtStatus.setText("Gagal memuat riwayat: "
                            + GitHelper.friendlyError(e));
                });
            }
        }).start();
    }
}
