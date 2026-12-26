package com.ikram.apkbuild;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import com.ikram.apkbuild.adapter.ProjectListAdapter;
import com.ikram.apkbuild.databinding.ActivityMainBinding;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;

/** Home v2 ala android-acs (706412584): header brand + sapaan, hero
 *  lanjutkan proyek terakhir, 3 kartu cepat, Library, proyek terbaru.
 *  Daftar semua proyek tetap bottom sheet dari Buka/Semua. */
public class MainActivity extends ThemedActivity {
    private File projectsRoot;
    private ProjectListAdapter adapter;
    private ActivityMainBinding binding;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        projectsRoot = new File(Environment.getExternalStorageDirectory(), "Ikram");
        if (!projectsRoot.exists()) projectsRoot.mkdirs();

        adapter = new ProjectListAdapter(this, new ArrayList<>());
        // Daftar aksi ala Android Code Studio, urutan sama seperti ACS.
        binding.btnCreateTop.setOnClickListener(v -> openCreate());
        binding.btnOpenProject.setOnClickListener(v -> showProjectsBottomSheet());
        binding.btnClone.setOnClickListener(v -> startActivity(new Intent(this, CloneActivity.class)));
        binding.btnLibrary.setOnClickListener(v -> startActivity(new Intent(this, LibraryActivity.class)));
        binding.btnSettings.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        binding.btnAbout.setOnClickListener(v -> startActivity(new Intent(this, AboutActivity.class)));
        binding.btnAllProjects.setOnClickListener(v -> showProjectsBottomSheet());

        int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        binding.txtGreeting.setText(hour < 11 ? "Selamat pagi" : hour < 15 ? "Selamat siang"
                : hour < 19 ? "Selamat sore" : "Selamat malam");

        requestStorageIfNeeded();
        refreshList();
    }

    @Override protected void onResume() {
        super.onResume();
        // Perangkat baru: folder Ikram dibuat otomatis; diulang di onResume
        // karena izin penyimpanan baru diberikan setelah kembali dari Settings.
        if (projectsRoot != null && !projectsRoot.exists()) projectsRoot.mkdirs();
        refreshList();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_UI_HIDDEN && AppSettings.isLowMemory(this)) {
            com.ikram.apkbuild.build.BuildPipeline.trimStaticCaches();
            com.ikram.apkbuild.build.InProcessTools.clearCache();
        }
    }

    @Override protected void onDestroy() { super.onDestroy(); binding = null; }

    private void refreshList() {
        if (adapter == null || binding == null) return;
        adapter.clear();
        java.util.List<File> dirs = new ArrayList<>();
        File[] fs = projectsRoot.listFiles();
        if (fs != null) { Arrays.sort(fs); for (File f : fs) if (f.isDirectory()) { adapter.add(f); dirs.add(f); } }
        adapter.notifyDataSetChanged();
        // Proyek terbaru = folder proyek (ada module.toml) paling baru diubah.
        java.util.List<File> projects = new ArrayList<>();
        for (File f : dirs) if (hasConfig(f)) projects.add(f);
        projects.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        updateHero(projects.isEmpty() ? null : projects.get(0), projects.size());
        updateRecent(projects);
    }

    private void updateHero(File proj, int total) {
        if (proj == null) {
            binding.txtContinueLabel.setText("Mulai");
            binding.txtContinueAvatar.setText("A");
            binding.txtContinueName.setText("Proyek baru");
            binding.txtContinueMeta.setText("Mulai proyek pertamamu");
            binding.btnContinue.setText("Buat proyek");
            binding.txtContinueMore.setText("");
            View.OnClickListener create = v -> openCreate();
            binding.homeContinue.setOnClickListener(create);
            binding.btnContinue.setOnClickListener(create);
            return;
        }
        binding.txtContinueLabel.setText("Lanjutkan proyek");
        binding.txtContinueAvatar.setText(proj.getName().substring(0, 1).toUpperCase());
        binding.txtContinueName.setText(proj.getName());
        binding.txtContinueMeta.setText(relativeTime(proj.lastModified()) + " · " + projectsRoot.getName());
        binding.btnContinue.setText("Lanjut edit");
        binding.txtContinueMore.setText(total > 1 ? (total - 1) + " proyek lain" : "");
        View.OnClickListener open = v -> openEditor(proj);
        binding.homeContinue.setOnClickListener(open);
        binding.btnContinue.setOnClickListener(open);
    }

    private void updateRecent(java.util.List<File> projects) {
        binding.recentContainer.removeAllViews();
        binding.txtRecentEmpty.setVisibility(projects.isEmpty() ? View.VISIBLE : View.GONE);
        int n = Math.min(3, projects.size());
        for (int i = 0; i < n; i++) {
            File proj = projects.get(i);
            View row = getLayoutInflater().inflate(R.layout.item_home_recent, binding.recentContainer, false);
            ((TextView) row.findViewById(R.id.txtRecentInitial))
                    .setText(proj.getName().substring(0, 1).toUpperCase());
            ((TextView) row.findViewById(R.id.txtRecentName)).setText(proj.getName());
            ((TextView) row.findViewById(R.id.txtRecentPath)).setText(proj.getAbsolutePath());
            ((TextView) row.findViewById(R.id.txtRecentTime)).setText(relativeTime(proj.lastModified()));
            row.setOnClickListener(v -> openEditor(proj));
            row.setOnLongClickListener(v -> { openConfig(proj); return true; });
            binding.recentContainer.addView(row);
        }
    }

    private String relativeTime(long t) {
        long diff = System.currentTimeMillis() - t;
        long min = diff / 60000;
        if (min < 1) return "baru saja";
        if (min < 60) return min + " mnt lalu";
        long hour = min / 60;
        if (hour < 24) return hour + " jam lalu";
        long day = hour / 24;
        if (day < 30) return day + " hari lalu";
        return new java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.getDefault())
                .format(new java.util.Date(t));
    }
    private boolean hasConfig(File proj) { return ProjectConfig.moduleTomlFile(proj).exists(); }
    private void openEditor(File proj) { Intent i = new Intent(this, EditorActivity.class); i.putExtra("path", proj.getAbsolutePath()); startActivity(i); }
    private void openCreate() { startActivity(new Intent(this, CreateProjectActivity.class)); }

    /** Bottom sheet daftar proyek, meniru bottomsheet_project_list ACS. */
    private void showProjectsBottomSheet() {
        refreshList();
        com.google.android.material.bottomsheet.BottomSheetDialog sheet =
                new com.google.android.material.bottomsheet.BottomSheetDialog(this);
        View view = getLayoutInflater().inflate(R.layout.bottomsheet_project_list, null);
        ListView list = view.findViewById(R.id.listProjects);
        TextView empty = view.findViewById(R.id.txtEmpty);
        list.setEmptyView(empty);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> {
            File proj = adapter.getItem(i);
            if (hasConfig(proj)) { sheet.dismiss(); openEditor(proj); }
            else toast(proj.getName() + " bukan proyek (tidak ada app/module.toml)");
        });
        list.setOnItemLongClickListener((p, v, i, id) -> {
            File proj = adapter.getItem(i);
            if (hasConfig(proj)) { sheet.dismiss(); openConfig(proj); } else toast("Bukan proyek");
            return true;
        });
        EditText search = view.findViewById(R.id.searchEditText);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {
                adapter.getFilter().filter(c);
            }
            @Override public void afterTextChanged(Editable e) {}
        });
        view.findViewById(R.id.btnBrowse).setOnClickListener(v -> {
            sheet.dismiss();
            startActivity(new Intent(this, CloneActivity.class));
        });
        sheet.setContentView(view);
        sheet.show();
    }
    private void openConfig(File proj) { Intent i = new Intent(this, ModuleConfigActivity.class); i.putExtra("path", proj.getAbsolutePath()); startActivity(i); }

    private void requestStorageIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            if (!Environment.isExternalStorageManager()) {
                startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            }
        } else if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        }
    }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}

