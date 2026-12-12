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

/** Home ala Android Code Studio: logo, Get started, daftar aksi.
 *  Daftar proyek dibuka sebagai bottom sheet dari aksi Open existing project. */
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

        // Lebar kolom aksi mengikuti lebar greeting, seperti constraint
        // start/end ke greetingText di fragment_main ACS.
        binding.txtSubtitle.post(() -> {
            android.view.ViewGroup.LayoutParams lp = binding.actionsContainer.getLayoutParams();
            lp.width = binding.txtSubtitle.getWidth();
            binding.actionsContainer.setLayoutParams(lp);
        });

        requestStorageIfNeeded();
        refreshList();
    }

    @Override protected void onResume() { super.onResume(); refreshList(); }

    @Override protected void onDestroy() { super.onDestroy(); binding = null; }

    private void refreshList() {
        if (adapter == null) return;
        adapter.clear();
        File[] fs = projectsRoot.listFiles();
        if (fs != null) { Arrays.sort(fs); for (File f : fs) if (f.isDirectory()) adapter.add(f); }
        adapter.notifyDataSetChanged();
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

