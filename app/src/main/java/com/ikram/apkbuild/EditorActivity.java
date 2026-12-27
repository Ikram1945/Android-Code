package com.ikram.apkbuild;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ActivityNotFoundException;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.SeekBar;
import android.widget.ListView;
import com.ikram.apkbuild.adapter.FileTreeAdapter;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.tabs.TabLayout;
import com.ikram.apkbuild.build.BuildPipeline;
import com.ikram.apkbuild.build.InProcessTools;
import com.ikram.apkbuild.databinding.ActivityEditorBinding;
import com.ikram.apkbuild.toolchain.ToolchainManager;
import androidx.core.content.FileProvider;

import io.github.rosemoe.sora.lang.EmptyLanguage;
import io.github.rosemoe.sora.lang.Language;
import io.github.rosemoe.sora.langs.java.JavaLanguage;
import com.ikram.apkbuild.build.TextMateLanguages;
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme;
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry;
import io.github.rosemoe.sora.langs.textmate.registry.model.ThemeModel;
import io.github.rosemoe.sora.widget.CodeEditor;
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme;
import io.github.rosemoe.sora.widget.schemes.SchemeDarcula;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Editor proyek. Drawer kiri = daftar file, strip tab = file terbuka, tengah = sora-editor,
 * bawah = konsol build (LOG / PROBLEM). Pola UX ditiru CodeAssist (FileNavigator + TabsStrip +
 * EditorCenter), tapi View/XML + sora-editor, bukan Compose.
 */
public class EditorActivity extends ThemedActivity implements Util.Log {
    private File proj;
    private android.view.View buildBtn;
    private ToolchainManager tc;
    private ActivityEditorBinding binding;

    private final StringBuilder logBuf = new StringBuilder();
    private final StringBuilder errBuf = new StringBuilder();
    private int errorCount = 0;
    private boolean showingErr = false;
    /** panel konsol build: bottom sheet ala ACS, geser naik/turun. */
    private boolean consoleOpen = false;
    private BottomSheetBehavior<View> consoleBehavior;
    private volatile boolean indexing = false;
    private Thread indexingThread;
    /** BuildPipeline terakhir yang dibuat (warm/build), untuk menghentikan fork worker saat keluar. */
    private volatile BuildPipeline lastPipeline;
    /** [INSTALL-BG-V1] Penjaga anti-tumpuk: true selama satu pemasangan APK berjalan di thread latar. */
    private volatile boolean installing = false;

    // ---- state editor ----
    private CodeEditor editor;
    private TabLayout tabLayout;
    private GitPanel gitPanel;
    private SettingsPanel settingsPanel;
    private boolean syncingTabs = false;
    private DrawerLayout drawer;
    /** daftar path relatif yang sedang terbuka, sejajar dengan tab di tabLayout. */
    private final List<String> openPaths = new ArrayList<>();
    /** adapter tree drawer (folder expand/collapse). */
    private FileTreeAdapter fileAdapter;
    private int activeIndex = -1;
    /** tanda file punya perubahan belum disimpan (per index tab). */
    private final java.util.Set<Integer> dirtyTabs = new java.util.HashSet<>();
    /** cegah dirty-flag terpasang saat loadFile mengisi teks programatik. */
    private boolean loadingFile = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        binding = ActivityEditorBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());
        proj = new File(getIntent().getStringExtra("path"));
        binding.txtProjName.setText(proj.getName());
        buildBtn = binding.btnBuild;

        drawer = binding.drawer;
        tabLayout = binding.tabLayout;
        setupTabs();
        editor = binding.editor;

        // Grammar TextMate dimuat di latar: parse grammar di UI thread membuat
        // proyek terasa lag beberapa detik sebelum terbuka. Editor tampil dulu
        // dengan skema biasa, warna TextMate menyusul begitu grammar siap.
        setupEditor();
        new Thread(() -> {
            TextMateLanguages.ensure(this);
            runOnUiThread(() -> {
                if (binding == null) return;
                try {
                    ThemeModel tm = TextMateLanguages.currentTheme();
                    if (tm != null) editor.setColorScheme(
                            TextMateColorScheme.create(ThemeRegistry.getInstance(), tm));
                } catch (Throwable ignored) {}
                if (activeIndex >= 0 && activeIndex < openPaths.size())
                    editor.setEditorLanguage(languageFor(openPaths.get(activeIndex)));
            });
        }).start();

        binding.tabLog.setOnClickListener(v -> selectTab(false));
        binding.tabProblem.setOnClickListener(v -> selectTab(true));
        binding.btnMenu.setOnClickListener(v -> drawer.openDrawer(GravityCompat.START));

        fileAdapter = new FileTreeAdapter(this, f -> {
            openFile(rel(ProjectConfig.appDir(proj), f));
            drawer.closeDrawer(GravityCompat.START);
        });
        binding.listFiles.setAdapter(fileAdapter);
        // ExpandableListView tidak dipakai lagi: folder boleh di kedalaman berapa pun.
        // Klik folder = toggle di adapter (rebuild), klik file = buka.
        fileAdapter.setOnFileLongClick((f, isDir, depth) -> promptFileMenu(f, isDir));
        // Daftar berkas + tab dipulihkan setelah frame pertama tampil.
        binding.getRoot().post(() -> {
            if (binding == null) return;
            refreshFileList();
        });

        binding.btnFolder.setOnClickListener(v -> openFolderBrowser());
        binding.btnTreeSearch.setOnClickListener(v -> {
            boolean show = binding.treeSearchBar.getVisibility() != View.VISIBLE;
            binding.treeSearchBar.setVisibility(show ? View.VISIBLE : View.GONE);
            if (!show) {
                binding.treeSearchInput.setText("");
                fileAdapter.setFilter("");
            } else {
                binding.treeSearchInput.requestFocus();
            }
        });
        binding.treeSearchInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                fileAdapter.setFilter(s.toString());
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        binding.btnProjSettings.setOnClickListener(v -> showDrawerPage(2));
        binding.btnGit.setOnClickListener(v -> showDrawerPage(1));
        binding.btnNavFiles.setOnClickListener(v -> showDrawerPage(0));
        binding.btnOverflow.setOnClickListener(this::showOverflowMenu);
        // (btnFont dihapus; ukuran font kini lewat menu Pengaturan editor & APK)
        binding.btnSave.setOnClickListener(v -> saveTab());
        binding.btnCopy.setOnClickListener(v -> copyLog());
        subscribeDirty();
        buildBtn.setOnClickListener(v -> startBuild());
        // Build tidak bisa dimulai sebelum toolchain + pemanasan cache selesai.
        buildBtn.setEnabled(false);
        buildBtn.setAlpha(0.4f);
        spinBuildIcon(true);
        binding.editorProgress.setVisibility(View.VISIBLE);

        showEmpty(true);
        binding.getRoot().post(() -> {
            if (binding == null) return;
            restoreTabs();
        });

        setupConsoleSheet();

        tc = new ToolchainManager(this, this);
        new Thread(() -> {
            tc.ensure();
            runOnUiThread(() -> {
                if (binding == null) return;
                appendLog("[status] toolchain " + (tc.ready() ? "SIAP" : "BELUM siap"));
                if (tc.ready()) startIndexing();
                else {
                    // Toolchain belum siap: jelaskan, tombol jadi coba lagi.
                    binding.editorProgress.setVisibility(View.GONE);
spinBuildIcon(false);
                    problem("[status] toolchain BELUM siap — ketuk tombol Build "
                            + "untuk mencoba ekstrak ulang");
                    buildBtn.setEnabled(true);
                    buildBtn.setAlpha(1f);
                    buildBtn.setOnClickListener(v -> retryToolchain());
                }
            });
        }).start();
    }

    /** Konfigurasi awal sora-editor: font mono, skema warna, wordwrap, undo, nomor baris. */
    private void setupEditor() {
        try {
            editor.setTypefaceText(Typeface.createFromAsset(getAssets(), "JetBrainsMono-Regular.ttf"));
        } catch (Exception e) {
            editor.setTypefaceText(Typeface.MONOSPACE);
        }
        editor.setLineSpacing(2f, 1.1f);
        // AKAR FIX: urutan wajib ini. TextMateLanguages.ensure() (panggil SEBELUM setupEditor
        // di onCreate) sudah menjamin theme ter-load. Skema TextMate punya warna id token
        // (foreground+255); pakai skema biasa (SchemeDarcula/Eclipse) -> getColor(id>255)=0
        // -> semua teks TRANSPARAN. TextMateColorScheme fallback otomatis ke TEXT_NORMAL.
        EditorColorScheme scheme = chooseScheme();
        // TextMate menulis span warna berdasar theme model (TextMateColorScheme), bukan
        // SchemeDarcula/Eclipse. Kalau grammar TextMate aktif (ada theme), pakai itu supaya
        // warna token terbaca; kalau tidak, skema biasa (fallback aman).
        try {
            ThemeModel tm = TextMateLanguages.currentTheme();
            if (tm != null) scheme = TextMateColorScheme.create(ThemeRegistry.getInstance(), tm);
        } catch (Throwable ignored) {}
        editor.setColorScheme(scheme);
        // Pola ACS (IDEEditor.initEditor): warna latar solid dari theme, bukan transparan -
        // tanpa ini CodeEditor tembus warna activity & teks ikut pudar.
        editor.setBackgroundColor(0xFF1E1B19);
        editor.setWordwrap(true);
        editor.setUndoEnabled(true);
        editor.setEditable(true);
        editor.setTextSizePx(dp(fontSizeSp()));
    }

    /** Skema warna editor. Pakai SchemeDarcula pada mode gelap, SchemeEclipse saat terang. */
    private EditorColorScheme chooseScheme() {
        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        return night
                ? new SchemeDarcula()
                : new io.github.rosemoe.sora.widget.schemes.SchemeEclipse();
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    private int fontSizeSp() { return prefs().getInt("editor_font_size_sp", 12); }

    /** dialog atur ukuran font editor, tersimpan permanen. */
    private void promptFontSize() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding((int) dp(20), (int) dp(12), (int) dp(20), (int) dp(4));
        SeekBar sb = new SeekBar(this);
        sb.setMax(40);
        sb.setProgress(fontSizeSp() - 6);
        TextView label = new TextView(this);
        label.setText("Ukuran font: " + fontSizeSp() + " sp");
        label.setTextColor(getColor(android.R.color.darker_gray));
        label.setPadding(0, 8, 0, 4);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) { label.setText("Ukuran font: " + (p + 6) + " sp"); }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        box.addView(label);
        box.addView(sb);
        new AlertDialog.Builder(this)
                .setTitle("Ukuran font editor")
                .setView(box)
                .setPositiveButton("Simpan", (d, w) -> {
                    int sp = sb.getProgress() + 6;
                    prefs().edit().putInt("editor_font_size_sp", sp).apply();
                    editor.setTextSizePx(dp(sp));
                    toast("Ukuran font: " + sp + " sp");
                })
                .setNegativeButton("Batal", null)
                .show();
    }


    private void showEmpty(boolean empty) {
        binding.txtEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        editor.setVisibility(empty ? View.GONE : View.VISIBLE);
    }

    // =========================================================== tab + buka file

    /** Buka file (path relatif ke app/src/main). Kalau sudah terbuka, fokus tab yang ada. */
    private void openFile(String rel) {
        int existing = openPaths.indexOf(rel);
        if (existing >= 0) { selectTabIndex(existing); return; }
        File f = new File(ProjectConfig.appDir(proj), rel);
        if (!f.isFile()) { toast("Bukan file: " + rel); return; }
        openPaths.add(rel);
        addTabView(rel);
        selectTabIndex(openPaths.size() - 1);
    }

    /** TabLayout ala ACS: ikon file + nama sebaris, indikator elastis.
     *  Ketuk = pindah file, tekan lama = tutup tab. */
    private void setupTabs() {
        tabLayout.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override public void onTabSelected(TabLayout.Tab tab) {
                if (!syncingTabs) selectTabIndex(tab.getPosition());
            }
            @Override public void onTabUnselected(TabLayout.Tab tab) {}
            @Override public void onTabReselected(TabLayout.Tab tab) {}
        });
    }

    /** Tambah tab baru (ikon + nama file, seperti updateTabs ACS). */
    private void addTabView(String rel) {
        String name = new File(rel).getName();
        TabLayout.Tab tab = tabLayout.newTab()
                .setText(name)
                .setIcon(FileIconManager.forFile(name));
        syncingTabs = true;
        tabLayout.addTab(tab, false);
        syncingTabs = false;
        attachTabLongPress(tab);
        refreshAllTabLabels();
    }

    private void attachTabLongPress(TabLayout.Tab tab) {
        tab.view.post(() -> tab.view.setOnLongClickListener(v -> {
            int idx = tab.getPosition();
            if (idx >= 0) closeTab(idx);
            return true;
        }));
    }

    /** Label tab ala ACS: nama sama dari folder beda ditampilkan dengan
     *  folder induknya, file belum disimpan diberi awalan *. */
    private String tabLabel(int idx) {
        String rel = openPaths.get(idx);
        String name = new File(rel).getName();
        int same = 0;
        for (String other : openPaths) if (new File(other).getName().equals(name)) same++;
        String label = name;
        if (same > 1) {
            String parent = new File(rel).getParent();
            if (parent != null && !parent.isEmpty())
                label = new File(parent).getName() + "/" + name;
        }
        return dirtyTabs.contains(idx) ? "*" + label : label;
    }

    private void refreshAllTabLabels() {
        for (int i = 0; i < tabLayout.getTabCount() && i < openPaths.size(); i++) {
            TabLayout.Tab tab = tabLayout.getTabAt(i);
            if (tab != null) tab.setText(tabLabel(i));
        }
    }

    /** Fokus tab index: simpan buffer tab lama, muat file tab baru ke sora. */
    private void selectTabIndex(int idx) { selectTabIndex(idx, false); }

    private void selectTabIndex(int idx, boolean force) {
        if (idx < 0 || idx >= openPaths.size()) return;
        if (idx == activeIndex && !force) return;
        saveActiveFile();  // simpan perubahan buffer tab lama sebelum pindah
        activeIndex = idx;
        String rel = openPaths.get(idx);
        File f = new File(ProjectConfig.appDir(proj), rel);
        loadFile(f, rel);
        syncingTabs = true;
        TabLayout.Tab tab = tabLayout.getTabAt(idx);
        if (tab != null && !tab.isSelected()) tab.select();
        syncingTabs = false;
    }

    /** Tutup tab (tekan lama). Kalau yang ditutup aktif, pindah ke tab di
     *  kirinya (atau berikutnya). */
    private void closeTab(int idx) {
        if (idx < 0 || idx >= openPaths.size()) return;
        openPaths.remove(idx);
        syncingTabs = true;
        tabLayout.removeTabAt(idx);
        syncingTabs = false;
        // geser indeks dirty sesudah tab yang ditutup
        java.util.Set<Integer> shifted = new java.util.HashSet<>();
        for (int d : dirtyTabs) {
            if (d < idx) shifted.add(d);
            else if (d > idx) shifted.add(d - 1);
        }
        dirtyTabs.clear();
        dirtyTabs.addAll(shifted);
        refreshAllTabLabels();
        if (openPaths.isEmpty()) {
            activeIndex = -1;
            editor.setText("");
            editor.setEditorLanguage(new EmptyLanguage());
            showEmpty(true);
            return;
        }
        if (idx < activeIndex) {
            activeIndex--;
            syncingTabs = true;
            TabLayout.Tab tab = tabLayout.getTabAt(activeIndex);
            if (tab != null && !tab.isSelected()) tab.select();
            syncingTabs = false;
        } else if (idx == activeIndex) {
            activeIndex = -1;
            selectTabIndex(Math.min(idx, openPaths.size() - 1), true);
        }
    }

    /** Muat isi file ke editor + pilih bahasa dari ekstensi. */
    private void loadFile(File f, String rel) {
        String text;
        try { text = Util.readText(f); }
        catch (Exception e) { toast("Gagal baca: " + e.getMessage()); return; }
        loadingFile = true;
        editor.setEditorLanguage(languageFor(rel));
        editor.setText(text);
        editor.setSelection(0, 0);
        loadingFile = false;
        if (AppSettings.lspEnabled(this)
                && (rel.endsWith(".java") || rel.endsWith(".kt"))) {
            new Thread(() -> {
                java.util.List<String> probs =
                        LspDiagnostics.INSTANCE.check(text, f.getName(), proj);
                for (String pr : probs) problem("[lsp] " + pr);
            }).start();
        }
        showEmpty(false);
        binding.txtProjName.setText(new File(rel).getName());
        if (fileAdapter != null) fileAdapter.setSelected(f);
    }

    /** Bahasa highlight dari ekstensi. .kt/.kts/.xml/.java -> TextMate (language-textmate);
     *  fallback JavaLanguage utk .java, plain EmptyLanguage utk lainnya. */
    private Language languageFor(String path) {
        String lower = path.toLowerCase();
        Language tm = TextMateLanguages.languageFor(this, path);
        if (tm != null) {
            if (AppSettings.lspEnabled(this)
                    && (lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".kts"))) {
                LspLite.INSTANCE.indexAsync(proj);
                LspLite.INSTANCE.indexAndroidAsync(
                        new java.io.File(getFilesDir(), "toolchain/libs/android.jar"));
                return new LspLite.LanguageWrapper(tm);
            }
            return tm;
        }
        if (lower.endsWith(".java")) return new JavaLanguage();
        return new EmptyLanguage();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_UI_HIDDEN && AppSettings.isLowMemory(this)) {
            com.ikram.apkbuild.build.BuildPipeline.trimStaticCaches();
            com.ikram.apkbuild.build.InProcessTools.clearCache();
        }
    }

    @Override
    protected void onDestroy() {
        // simpan perubahan file aktif sebelum keluar
        saveActiveFile();
        saveTabs();
        super.onDestroy();
        binding = null;
        // Matikan worker kotlin fork (dalvikvm) supaya tidak ada proses jalan yang
        // menggantung di background saat keluar proyek. Singleton statis tetap hidup
        // antar instance BuildPipeline, jadi stop() di sini menutup VM worker sekali.
        try {
            BuildPipeline pl = lastPipeline;
            if (pl != null) pl.stopWorker();
        } catch (Throwable ignored) {}
        // Bebaskan memori proyek ini (seperti CodeAssist 3.59): cache statis
        // dipangkas, buffer log dikosongkan. InProcessTools.clearCache tetap
        // tidak dipakai: memaksa reload 68MB+ kotlin/r8 proyek berikutnya.
        try { com.ikram.apkbuild.build.BuildPipeline.trimStaticCaches(); } catch (Throwable ignored) {}
        synchronized (logBuf) { logBuf.setLength(0); }
        synchronized (errBuf) { errBuf.setLength(0); }
    }

    @Override
    public void onBackPressed() {
        if (drawer != null && drawer.isDrawerOpen(GravityCompat.START)) {
            drawer.closeDrawer(GravityCompat.START);
            return;
        }
        saveActiveFile();
        super.onBackPressed();
    }

    /** Simpan isi editor ke file tab aktif (dipanggil saat pindah tab / keluar). */
    /** tombol Save: simpan tab aktif + bersihkan tanda dirty. */
    private void saveTab() {
        if (activeIndex < 0 || activeIndex >= openPaths.size()) { toast("Tidak ada file terbuka"); return; }
        String rel = openPaths.get(activeIndex);
        File f = new File(ProjectConfig.appDir(proj), rel);
        try {
            Util.writeText(f, editor.getText().toString());
            dirtyTabs.remove(activeIndex);
            refreshTabLabel(activeIndex);
            toast("Tersimpan: " + new File(rel).getName());
        } catch (Exception e) { problem("simpan gagal " + rel + ": " + e.getMessage()); }
    }

    /** pasang listener perubahan konten -> tandai tab aktif dirty. */
    private void subscribeDirty() {
        try {
            editor.subscribeEvent(io.github.rosemoe.sora.event.ContentChangeEvent.class, (event, unsubscribe) -> {
                if (loadingFile) return;
                if (activeIndex >= 0 && dirtyTabs.add(activeIndex)) refreshTabLabel(activeIndex);
            });
        } catch (Throwable ignored) {}
    }

    /** perbarui label tab (awalan * kalau dirty, seperti ACS). */
    private void refreshTabLabel(int idx) {
        if (idx < 0 || idx >= tabLayout.getTabCount() || idx >= openPaths.size()) return;
        TabLayout.Tab tab = tabLayout.getTabAt(idx);
        if (tab != null) tab.setText(tabLabel(idx));
    }
    private void saveActiveFile() {
        if (editor == null || activeIndex < 0 || activeIndex >= openPaths.size()) return;
        String rel = openPaths.get(activeIndex);
        File f = new File(ProjectConfig.appDir(proj), rel);
        try { Util.writeText(f, editor.getText().toString()); }
        catch (Exception e) { problem("simpan gagal " + rel + ": " + e.getMessage()); }
    }

    /** Halaman drawer ala ACS: 0=File, 1=Git, 2=Pengaturan. Bar bawah
     *  tetap terlihat dan item aktifnya berpindah highlight. */
    private void showDrawerPage(int page) {
        binding.gitPanel.setVisibility(page == 1 ? View.VISIBLE : View.GONE);
        binding.settingsPanel.setVisibility(page == 2 ? View.VISIBLE : View.GONE);
        binding.treeHeader.setVisibility(page == 0 ? View.VISIBLE : View.GONE);
        binding.listFiles.setVisibility(page == 0 ? View.VISIBLE : View.GONE);
        if (page != 0) binding.treeSearchBar.setVisibility(View.GONE);
        int activeBg = com.google.android.material.color.MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorPrimaryContainer, 0);
        int activeFg = com.google.android.material.color.MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnPrimaryContainer, 0);
        int idleFg = com.google.android.material.color.MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0);
        com.google.android.material.button.MaterialButton[] nav = {
                binding.btnNavFiles, binding.btnGit, binding.btnProjSettings};
        for (int i = 0; i < nav.length; i++) {
            boolean active = i == page;
            nav[i].setBackgroundTintList(
                    android.content.res.ColorStateList.valueOf(active ? activeBg : 0));
            nav[i].setIconTint(
                    android.content.res.ColorStateList.valueOf(active ? activeFg : idleFg));
        }
        if (page == 1) {
            if (gitPanel == null)
                gitPanel = new GitPanel(this, binding.gitPanel, proj,
                        () -> showDrawerPage(0));
            gitPanel.refresh();
        } else if (page == 2) {
            if (settingsPanel == null)
                settingsPanel = new SettingsPanel(this, binding.settingsPanel, proj,
                        () -> showDrawerPage(0));
            settingsPanel.refresh();
        }
    }

    // ---- drawer: daftar file ----

    private void refreshFileList() {
        fileAdapter.load(ProjectConfig.appDir(proj));
        binding.drawerTitle.setText(proj.getName());
        binding.drawerSubtitle.setText(proj.getAbsolutePath());
        restoreTreeState();
    }

    // =========================================================== konsol + build

    /** Indexing saat buka proyek: tombol Run ditiadakan sementara, hangatkan cache agar build cepat. */
    /** Coba ekstrak toolchain lagi setelah gagal, lalu pemanasan. */
    /** Ikon Build jadi spinner berputar selama toolchain/pemanasan/build. */
    private void spinBuildIcon(boolean on) {
        ((android.widget.ImageButton) buildBtn).setImageResource(
                on ? R.drawable.ic_build_spinner : R.drawable.ic_run_acs);
        buildBtn.clearAnimation();
        if (on) {
            android.view.animation.RotateAnimation rot =
                    new android.view.animation.RotateAnimation(0f, 360f,
                            android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f,
                            android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f);
            rot.setDuration(900);
            rot.setRepeatCount(android.view.animation.Animation.INFINITE);
            rot.setInterpolator(new android.view.animation.LinearInterpolator());
            buildBtn.startAnimation(rot);
        }
    }

    private void retryToolchain() {
        buildBtn.setEnabled(false);
        buildBtn.setAlpha(0.4f);
        spinBuildIcon(true);
        binding.editorProgress.setVisibility(View.VISIBLE);
        new Thread(() -> {
            tc.ensure();
            runOnUiThread(() -> {
                if (binding == null) return;
                appendLog("[status] toolchain " + (tc.ready() ? "SIAP" : "BELUM siap"));
                if (tc.ready()) {
                    buildBtn.setOnClickListener(v -> startBuild());
                    startIndexing();
                } else {
                    binding.editorProgress.setVisibility(View.GONE);
spinBuildIcon(false);
                    problem("[status] toolchain masih BELUM siap — ketuk lagi untuk mencoba");
                    buildBtn.setEnabled(true);
                    buildBtn.setAlpha(1f);
                }
            });
        }).start();
    }

    private void startIndexing() {
        if (AppSettings.isLowMemory(this)) {
            appendLog("\n[index] mode hemat memori: pemanasan latar dilewati");
            buildBtn.setEnabled(true);
            buildBtn.setAlpha(1f);
spinBuildIcon(false);
            binding.editorProgress.setVisibility(View.GONE);
            return;
        }
        indexing = true;
        buildBtn.setEnabled(false);
        buildBtn.setAlpha(0.4f);
        binding.editorProgress.setVisibility(View.VISIBLE);
        spinBuildIcon(true);
        binding.txtProjName.setText(proj.getName() + "  (mengindeks...)");
        appendLog("\n[index] menyiapkan cache (ECJ/D8/sign classloader + library)...");
        Thread t = new Thread(() -> {
            boolean ok;
            try {
                BuildPipeline pl = new BuildPipeline(this, tc, this);
                lastPipeline = pl;
                ok = pl.warm(proj);
            } catch (Throwable th) {
                ok = false;
                problem("[index] " + th);
            }
            final boolean success = ok;
            runOnUiThread(() -> {
                if (binding == null) return; // activity sudah ditutup
                indexing = false;
    spinBuildIcon(false);
                binding.txtProjName.setText(proj.getName());
                buildBtn.setEnabled(true);
                buildBtn.setAlpha(1f);
                binding.editorProgress.setVisibility(View.GONE);
                appendLog("[index] selesai " + (success ? "" : "(gagal, fallback build)") + " -> tombol Build aktif.");
            });
        });
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        // Beri UI waktu tampil dulu sebelum pemanasan berat mulai.
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(() -> { if (binding != null) t.start(); }, 2500);
        indexingThread = t;
    }

    private void selectTab(boolean err) {
        showingErr = err;
        int activeBg = getColor(com.ikram.apkbuild.R.color.surface_container);
        if (err) {
            binding.tabLog.setTextColor(getColor(com.ikram.apkbuild.R.color.on_surface_variant));
            binding.tabLog.setBackgroundColor(0x00000000);
            binding.tabProblem.setTextColor(getColor(com.ikram.apkbuild.R.color.error));
            binding.tabProblem.setBackgroundColor(activeBg);
            binding.txtConsole.setText(errBuf.toString());
        } else {
            binding.tabProblem.setTextColor(getColor(com.ikram.apkbuild.R.color.on_surface_variant));
            binding.tabProblem.setBackgroundColor(0x00000000);
            binding.tabLog.setTextColor(getColor(com.ikram.apkbuild.R.color.primary));
            binding.tabLog.setBackgroundColor(activeBg);
            binding.txtConsole.setText(
                    AppSettings.detailedLog(this) ? logBuf.toString() : briefLog());
            logShownLen = logBuf.length();
        }
        autoScroll();
    }


    /** Toggle seluruh panel konsol: sembunyikan (editor penuh) atau buka lagi. */
    private String consoleKey() { return "console_open_" + proj.getName(); }

    /** Bottom sheet konsol ala ACS EditorBottomSheet: peek kartu status 56dp,
     *  geser ke atas membuka log (setengah lalu penuh), geser ke bawah menutup. */
    private void setupConsoleSheet() {
        consoleBehavior = BottomSheetBehavior.from(binding.consolePanel);
        consoleBehavior.setHideable(false);
        consoleBehavior.setFitToContents(false);
        consoleBehavior.setHalfExpandedRatio(0.5f);
        consoleBehavior.setPeekHeight((int) (64 * getResources().getDisplayMetrics().density));
        consoleOpen = prefs().getBoolean(consoleKey(), false);
        consoleBehavior.setState(consoleOpen
                ? BottomSheetBehavior.STATE_HALF_EXPANDED
                : BottomSheetBehavior.STATE_COLLAPSED);
        updateConsoleToggleIcon();
        consoleBehavior.addBottomSheetCallback(new BottomSheetBehavior.BottomSheetCallback() {
            @Override public void onStateChanged(View sheet, int newState) {
                if (newState == BottomSheetBehavior.STATE_COLLAPSED) {
                    consoleOpen = false;
                } else if (newState == BottomSheetBehavior.STATE_HALF_EXPANDED
                        || newState == BottomSheetBehavior.STATE_EXPANDED) {
                    consoleOpen = true;
                } else return;
                prefs().edit().putBoolean(consoleKey(), consoleOpen).apply();
                updateConsoleToggleIcon();
                binding.txtSwipeHint.setText(consoleOpen
                        ? "Geser ke bawah untuk menutup log."
                        : "Geser ke atas atau ketuk untuk output build, log, dan lainnya.");
            }
            @Override public void onSlide(View sheet, float slideOffset) {}
        });
        binding.consoleHeader.setOnClickListener(v -> toggleConsole());
        binding.btnClearLog.setOnClickListener(v -> {
            logBuf.setLength(0);
            errBuf.setLength(0);
            errorCount = 0;
            binding.tabProblem.setText("PROBLEM");
            binding.txtConsole.setText("");
            logShownLen = 0;
            binding.txtBuildStatus.setText("Log build");
        });
    }

    private void updateConsoleToggleIcon() {
        // ikon chevron toolbar sudah pindah ke menu overflow; status sheet
        // terlihat dari kartu status di bawah.
    }

    /** Menu overflow toolbar ala ACS: ikon + tulisan untuk aksi sekunder. */
    private void showOverflowMenu(View anchor) {
        android.widget.PopupMenu popup = new android.widget.PopupMenu(this, anchor);
        android.view.Menu menu = popup.getMenu();
        int iconTint = com.google.android.material.color.MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOnSurfaceVariant, 0);
        menu.add(0, 1, 0, "Pengaturan editor & APK").setIcon(R.drawable.ic_nav_settings);
        menu.add(0, 2, 1, "Snippet & generate kode").setIcon(R.drawable.ic_text);
        menu.add(0, 3, 2, "Library").setIcon(R.drawable.ic_library);
        menu.add(0, 4, 3, consoleOpen ? "Tutup log" : "Buka log")
                .setIcon(consoleOpen ? R.drawable.ic_chevron_down : R.drawable.ic_chevron_right);
        menu.add(0, 6, 4, "Clean project").setIcon(R.drawable.ic_sweep_delete);
        // Proyek C++ terdeteksi -> menu unduh/pasang library C++.
        if (new java.io.File(proj, "app/src/main/cpp").isDirectory())
            menu.add(0, 7, 5, "Library C++").setIcon(R.drawable.ic_library);
        menu.add(0, 5, 5, "Kembali ke beranda").setIcon(R.drawable.ic_arrow_back);
        for (int i = 0; i < menu.size(); i++) {
            android.graphics.drawable.Drawable icon = menu.getItem(i).getIcon();
            if (icon != null) {
                icon = icon.mutate();
                icon.setTint(iconTint);
                menu.getItem(i).setIcon(icon);
            }
        }
        try {
            java.lang.reflect.Method m = menu.getClass().getDeclaredMethod(
                    "setOptionalIconsVisible", boolean.class);
            m.setAccessible(true);
            m.invoke(menu, true);
        } catch (Exception ignored) {}
        popup.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1: openEditorSettingsMenu(); return true;
                case 2: promptCodeTools(); return true;
                case 3: promptLibraries(); return true;
                case 4: toggleConsole(); return true;
                case 6: cleanProject(); return true;
                case 7: {
                    android.content.Intent i = new android.content.Intent(
                            this, NativeLibraryActivity.class);
                    i.putExtra("project", proj.getAbsolutePath());
                    startActivity(i);
                    return true;
                }
                case 5: finish(); return true;
                default: return false;
            }
        });
        popup.show();
    }

    /** Clean project seperti CodeAssist: hapus output build, build berikutnya segar. */
    private void cleanProject() {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Clean project")
                .setMessage("Hapus output build proyek ini? Build berikutnya mulai dari awal.")
                .setPositiveButton("Clean", (d, w) -> new Thread(() -> {
                    long freed = 0;
                    java.io.File[] targets = {
                            new java.io.File(proj, "app/build"),
                            new java.io.File(proj, "build")};
                    for (java.io.File t : targets) {
                        freed += dirSize(t);
                        Util.deleteRecursive(t);
                    }
                    final long mb = freed / (1024 * 1024);
                    runOnUiThread(() -> {
                        if (binding == null) return;
                        appendLog("[clean] output build dihapus (" + mb + " MB)");
                        android.widget.Toast.makeText(this,
                                "Clean selesai (" + mb + " MB)", android.widget.Toast.LENGTH_SHORT).show();
                    });
                }).start())
                .setNegativeButton("Batal", null)
                .show();
    }

    private long dirSize(java.io.File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long sum = 0;
        java.io.File[] c = f.listFiles();
        if (c != null) for (java.io.File x : c) sum += dirSize(x);
        return sum;
    }

    private void toggleConsole() {
        if (consoleBehavior == null) return;
        consoleBehavior.setState(consoleOpen
                ? BottomSheetBehavior.STATE_COLLAPSED
                : BottomSheetBehavior.STATE_HALF_EXPANDED);
    }

    /** Baris log terakhir jadi teks status di kartu peek, seperti ACS. */
    private void updateBuildStatus(String line) {
        if (binding == null || line == null) return;
        String t = line.trim();
        if (!t.isEmpty()) binding.txtBuildStatus.setText(t);
    }

    /** Tampilkan/sembunyikan progress bar build. */
    private void setBuildProgress(boolean on) {
        binding.buildProgress.setVisibility(on ? View.VISIBLE : View.GONE);
        binding.editorProgress.setVisibility(on ? View.VISIBLE : View.GONE);
        ((android.widget.ImageButton) buildBtn).setImageResource(on ? R.drawable.ic_build_spinner : R.drawable.ic_run_acs);
        buildBtn.setEnabled(!on);
        buildBtn.clearAnimation();
        if (on) {
            android.view.animation.RotateAnimation rot = new android.view.animation.RotateAnimation(
                    0f, 360f, android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f,
                    android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f);
            rot.setDuration(1200);
            rot.setRepeatCount(android.view.animation.Animation.INFINITE);
            rot.setInterpolator(new android.view.animation.LinearInterpolator());
            buildBtn.startAnimation(rot);
        }
    }

    // Util.Log
    @Override public void log(String msg) { appendLog(msg); }
    @Override public void problem(String msg0) {
        String msg = AppLog.sanitize(msg0);
        // Tulis ke KEDUA buffer: sebelumnya hanya errBuf, jadi tab log (logBuf) berhenti mendadak
        // tanpa pesan - urutan kejadian hilang dan penyebab error tak terlihat di console.
        logBuf.append("[!] ").append(msg).append(0x0A);
        errorCount++;
        errBuf.append("[!] ").append(msg).append('\n');
        lastLogLine = msg;
        runOnUiThread(() -> {
            binding.tabProblem.setText("PROBLEM (" + errorCount + ")");
            if (showingErr) binding.txtConsole.setText(errBuf.toString());
        });
        scheduleLogUi();
    }

    // ---- log UI: dibatch, jangan setText seluruh buffer tiap baris ----
    // Dulu tiap baris log build langsung runOnUiThread + setText(logBuf)
    // utuh + fullScroll: TextView me-layout ulang seluruh log yang makin
    // panjang, dan di tahap akhir (dex/sign, baris log rapat + CPU sibuk)
    // itu terasa sebagai lag sebentar saat scroll editor. Sekarang update
    // UI digabung maksimal tiap 250ms dan hanya menambah teks baru.
    private final android.os.Handler logHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean logUiPending = false;
    private int logShownLen = 0;
    private String lastLogLine = "";

    private void appendLog(final String s0) {
        String s = AppLog.sanitize(s0);
        logBuf.append(s).append('\n');
        if (!s.trim().isEmpty()) lastLogLine = s;
        scheduleLogUi();
    }

    private void scheduleLogUi() {
        synchronized (logHandler) {
            if (logUiPending) return;
            logUiPending = true;
        }
        logHandler.postDelayed(() -> {
            synchronized (logHandler) { logUiPending = false; }
            flushLogUi();
        }, 250L);
    }

    private void flushLogUi() {
        if (binding == null) return;
        updateBuildStatus(lastLogLine);
        if (!showingErr) {
            int len = logBuf.length();
            if (!AppSettings.detailedLog(this)) {
                // Mode ringkas: hanya tahap penting + waktunya.
                String brief = briefLog();
                if (!brief.contentEquals(binding.txtConsole.getText()))
                    binding.txtConsole.setText(brief);
            } else if (len < logShownLen) { // buffer direset
                binding.txtConsole.setText(logBuf.toString());
            } else if (len > logShownLen) {
                binding.txtConsole.append(logBuf.subSequence(logShownLen, len));
            }
            logShownLen = len;
        }
        if (consoleOpen) autoScroll();
    }

    /** Saring log jadi tahap penting saja (compile/dex/sign/install + waktu). */
    private String briefLog() {
        StringBuilder out = new StringBuilder();
        for (String line : logBuf.toString().split("\n")) {
            String l = line.toLowerCase(java.util.Locale.ROOT);
            boolean important = l.startsWith("==")
                    || l.startsWith("[stage]")
                    || l.matches("^\\[\\d+/\\d+\\].*")
                    || l.startsWith("[time] total")
                    || l.startsWith("[selesai]")
                    || l.startsWith("[install]")
                    || l.contains("[fail]") || l.contains("[!]")
                    || l.contains("[status] toolchain")
                    || l.startsWith("[native]") || l.startsWith("[jni]")
                    || (l.contains("error") && !l.contains("0 error"));
            if (important && !line.trim().isEmpty()) out.append(line).append('\n');
        }
        return out.toString();
    }

    private void autoScroll() {
        binding.scrollConsole.post(() -> binding.scrollConsole.fullScroll(View.FOCUS_DOWN));
    }

    // ---- file list ----
    private String rel(File base, File f) { return f.getPath().substring(base.getPath().length() + 1); }

    private void openConfig() { Intent i = new Intent(this, ModuleConfigActivity.class); i.putExtra("path", proj.getAbsolutePath()); startActivity(i); }

    /** menu Pengaturan: editor (ukuran font) vs APK (module config). */
    private void openEditorSettingsMenu() {
        String[] items = {"Editor - ukuran font", "APK - pengaturan proyek"};
        new AlertDialog.Builder(this)
                .setTitle("Pengaturan")
                .setItems(items, (d, which) -> {
                    if (which == 0) promptFontSize();
                    else openConfig();
                })
                .show();
    }

    // =========================================================== tree persist

    /** simpan daftar folder terbuka (path absolut) ke SharedPreferences proyek. */
    private void saveTreeState() {
        StringBuilder sb = new StringBuilder();
        for (String k : fileAdapter.getExpanded()) sb.append(k).append('\n');
        prefs().edit().putString(treeStateKey(), sb.toString()).apply();
    }

    /** buka kembali folder yg tersimpan, lalu auto-expand rantai folder tunggal. */
    private void restoreTreeState() {
        String raw = prefs().getString(treeStateKey(), "");
        fileAdapter.getExpanded().clear();
        if (!raw.isEmpty()) for (String line : raw.split("\n")) if (!line.isEmpty())
            fileAdapter.getExpanded().add(line);
        fileAdapter.rebuild();
        // ponytail: auto-expand hanya rantai folder tunggal; upgrade jk perlu expand semua
        fileAdapter.autoExpandSingle();
    }

    private String treeStateKey() { return "tree_" + proj.getName(); }
    private android.content.SharedPreferences prefs() { return getSharedPreferences("apkbuild_editor", MODE_PRIVATE); }

    // =========================================================== tab persist

    /** Simpan daftar tab terbuka + tab aktif ke SharedPreferences proyek (baris: path, header "*"). */
    private void saveTabs() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < openPaths.size(); i++) {
            sb.append(openPaths.get(i)).append('\n');
        }
        sb.append(activeIndex);
        prefs().edit().putString(tabsStateKey(), sb.toString()).apply();
    }

    /** Buka kembali tab tersimpan sesuai posisi terakhir. */
    private void restoreTabs() {
        String raw = prefs().getString(tabsStateKey(), "");
        if (raw.isEmpty()) return;
        String[] lines = raw.split("\n");
        int active = -1;
        try { active = Integer.parseInt(lines[lines.length - 1]); } catch (Exception ignored) {}
        for (int i = 0; i < lines.length - 1; i++) {
            String rel = lines[i];
            if (rel.isEmpty()) continue;
            File f = new File(ProjectConfig.appDir(proj), rel);
            if (!f.isFile()) continue;
            openPaths.add(rel);
            addTabView(rel);
        }
        if (!openPaths.isEmpty()) {
            if (active < 0 || active >= openPaths.size()) active = openPaths.size() - 1;
            selectTabIndex(active);
        }
    }

    private String tabsStateKey() { return "tabs_" + proj.getName(); }

    // =========================================================== long-press menu

    /** menu long-press node: file/folder baru, rename, hapus, salin path (+ preview utk layout XML). */
    private void promptFileMenu(File f, boolean isDir) {
        // [LAYOUT-PREVIEW-V1] file di folder layout* & berekstensi .xml -> tawari preview statis.
        boolean isLayout = !isDir && f.getName().endsWith(".xml")
                && f.getParentFile() != null && f.getParentFile().getName().startsWith("layout");
        String[] items = isDir
                ? new String[]{"File baru", "Folder baru", "Rename", "Hapus", "Salin path"}
                : (isLayout
                    ? new String[]{"Preview layout", "Rename", "Hapus", "Salin path"}
                    : new String[]{"Rename", "Hapus", "Salin path"});
        new AlertDialog.Builder(this)
                .setTitle(f.getName())
                .setItems(items, (d, which) -> {
                    String sel = items[which];
                    if (sel.equals("File baru")) promptNew(f, false);
                    else if (sel.equals("Folder baru")) promptNew(f, true);
                    else if (sel.equals("Preview layout")) previewLayout(f);
                    else if (sel.equals("Rename")) promptRename(f);
                    else if (sel.equals("Hapus")) confirmDelete(f);
                    else copyPath(f);
                })
                .show();
    }

    /**
     * [LAYOUT-PREVIEW-V5] Buka preview statis layout XML (mesin Kotlin di paket preview;
     * Java -> Kotlin lewat Intent berisi String/int polos). Semua yang dibutuhkan mesin
     * diserahkan di sini: jalur aapt2 + android.jar dari toolchain, folder res + manifest
     * + package/sdk dari ProjectConfig. Mesin men-compile res proyek dengan aapt2 di
     * tempat karena LayoutInflater menolak XML teks mentah (hanya mau XML biner).
     */
    private void previewLayout(File f) {
        ProjectConfig cfg = ProjectConfig.load(proj);
        startActivity(com.ikram.apkbuild.preview.LayoutPreviewActivity.intent(
                this, f.getAbsolutePath(), f.getName(),
                tc.aapt2().getAbsolutePath(), tc.androidJar().getAbsolutePath(),
                ProjectConfig.resDir(proj).getAbsolutePath(),
                ProjectConfig.manifestFile(proj).getAbsolutePath(),
                cfg.packageName, cfg.minSdk, cfg.targetSdk,
                new File(getFilesDir(), "resflat").getAbsolutePath()));
    }

    // ---- Snippet + Generate (mesin Kotlin: codegen.CodeGen) ---- [SNIPPET-GEN-V1]

    /** Menu tombol Kode: pilih Snippet atau Generate utk file yang sedang dibuka. */
    private void promptCodeTools() {
        if (activeIndex < 0 || activeIndex >= openPaths.size()) { toast("Tidak ada file terbuka"); return; }
        String name = new File(openPaths.get(activeIndex)).getName();
        boolean kt = name.endsWith(".kt");
        if (!kt && !name.endsWith(".java")) { toast("Snippet/Generate hanya utk file .java / .kt"); return; }
        String[] items = {"Sisipkan Snippet", "Generate Kode"};
        new AlertDialog.Builder(this)
                .setTitle("Kode — " + name)
                .setItems(items, (d, which) -> {
                    if (which == 0) promptSnippets(kt); else promptGenerate(kt);
                })
                .show();
    }

    private void promptSnippets(boolean kt) {
        String[] labels = com.ikram.apkbuild.codegen.CodeGen.snippetLabels(kt);
        new AlertDialog.Builder(this)
                .setTitle("Snippet " + (kt ? "Kotlin" : "Java"))
                .setItems(labels, (d, which) -> insertSnippet(kt, which))
                .show();
    }

    /** Sisip snippet di kursor; placeholder utama CodeGen diseleksi sesudahnya. */
    private void insertSnippet(boolean kt, int idx) {
        String src = editor.getText().toString();
        io.github.rosemoe.sora.text.Cursor cur = editor.getText().getCursor();
        int line = cur.isSelected() ? cur.getRightLine() : cur.getLeftLine();
        int col = cur.isSelected() ? cur.getRightColumn() : cur.getLeftColumn();
        String indent = indentOfLine(src, line);
        String text = com.ikram.apkbuild.codegen.CodeGen.snippetText(kt, idx, indent);
        int[] sel = com.ikram.apkbuild.codegen.CodeGen.snippetSelection(kt, idx, indent);
        int startOff = sel[0] >= 0 ? sel[0] : text.length();
        editor.insertText(text, startOff);
        if (sel[0] >= 0 && sel[1] > sel[0]) {
            int[] a = offsetLineCol(text, sel[0], line, col);
            int[] b = offsetLineCol(text, sel[1], line, col);
            editor.setSelectionRegion(a[0], a[1], b[0], b[1]);
        }
    }

    private void promptGenerate(boolean kt) {
        String src = editor.getText().toString();
        String[] fields = com.ikram.apkbuild.codegen.CodeGen.fieldSummary(src, kt);
        if (fields.length == 0) { toast("Tidak ada field terdeteksi di file ini"); return; }
        String[] labels = com.ikram.apkbuild.codegen.CodeGen.generateLabels(kt);
        int[] kinds = com.ikram.apkbuild.codegen.CodeGen.generateKinds(kt);
        new AlertDialog.Builder(this)
                .setTitle("Generate (" + fields.length + " field)")
                .setItems(labels, (d, which) -> {
                    String code = com.ikram.apkbuild.codegen.CodeGen.generate(src, kt, kinds[which]);
                    if (code.isEmpty()) { toast("Tidak bisa di-generate utk file ini"); return; }
                    int off = com.ikram.apkbuild.codegen.CodeGen.classInsertOffset(src);
                    int[] lc = offsetLineCol(src, off, 0, 0);
                    editor.getText().insert(lc[0], lc[1], "\n" + code + "\n");
                    editor.setSelection(lc[0], lc[1]);
                })
                .show();
    }

    /** Indent (spasi/tab awal) baris ke-`line` di sumber. */
    private static String indentOfLine(String src, int line) {
        int idx = 0, l = 0;
        while (l < line && idx < src.length()) { if (src.charAt(idx) == '\n') l++; idx++; }
        StringBuilder sb = new StringBuilder();
        while (idx < src.length() && (src.charAt(idx) == ' ' || src.charAt(idx) == '\t')) {
            sb.append(src.charAt(idx)); idx++;
        }
        return sb.toString();
    }

    /** Konversi offset char di `text` -> [line, col], dihitung dari posisi awal (baseLine, baseCol). */
    private static int[] offsetLineCol(String text, int off, int baseLine, int baseCol) {
        int l = baseLine, c = baseCol;
        int n = Math.min(off, text.length());
        for (int i = 0; i < n; i++) {
            if (text.charAt(i) == '\n') { l++; c = 0; } else c++;
        }
        return new int[]{l, c};
    }

    /** dialog nama utk file/folder baru di dalam dir. */
    private void promptNew(File dir, boolean folder) {
        EditText et = new EditText(this);
        et.setHint(folder ? "nama_folder" : "Nama.java");
        new AlertDialog.Builder(this)
                .setTitle((folder ? "Folder baru di " : "File baru di ") + dir.getName())
                .setView(et)
                .setPositiveButton("Buat", (d, w) -> {
                    String name = et.getText().toString().trim();
                    if (name.isEmpty()) { toast("Nama kosong"); return; }
                    File target = new File(dir, name);
                    try {
                        if (folder) { if (!target.mkdirs()) throw new Exception("gagal mkdir"); }
                        else { target.getParentFile().mkdirs(); Util.writeText(target, ""); }
                        refreshTreeKeepState();
                    } catch (Exception e) { toast("Gagal: " + e.getMessage()); }
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void promptRename(File f) {
        EditText et = new EditText(this);
        et.setText(f.getName());
        new AlertDialog.Builder(this)
                .setTitle("Rename")
                .setView(et)
                .setPositiveButton("Simpan", (d, w) -> {
                    String name = et.getText().toString().trim();
                    if (name.isEmpty() || name.contains("/")) { toast("Nama tidak valid"); return; }
                    File target = new File(f.getParentFile(), name);
                    if (target.exists()) { toast("Sudah ada: " + name); return; }
                    if (f.renameTo(target)) refreshTreeKeepState();
                    else toast("Gagal rename");
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void confirmDelete(File f) {
        new AlertDialog.Builder(this)
                .setTitle("Hapus")
                .setMessage("Hapus \"" + f.getName() + "\"" + (f.isDirectory() ? " beserta isinya?" : "?"))
                .setPositiveButton("Hapus", (d, w) -> {
                    try { Util.deleteRecursive(f); closeTabsUnder(f); refreshTreeKeepState(); }
                    catch (Exception e) { toast("Gagal hapus: " + e.getMessage()); }
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    /** tutup tab yg menunjuk file di dalam f (kalau f dihapus/rename). */
    private void closeTabsUnder(File f) {
        String base = ProjectConfig.appDir(proj).getAbsolutePath();
        for (int i = openPaths.size() - 1; i >= 0; i--) {
            File tf = new File(ProjectConfig.appDir(proj), openPaths.get(i));
            if (tf.getAbsolutePath().startsWith(f.getAbsolutePath())) closeTab(i);
        }
    }

    private void copyPath(File f) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("path", f.getAbsolutePath()));
        toast("Path disalin");
    }

    /** refresh tree tanpa menutup folder yang sedang terbuka. */
    private void refreshTreeKeepState() {
        java.util.Set<String> keep = new java.util.HashSet<>(fileAdapter.getExpanded());
        fileAdapter.rebuild();
        fileAdapter.getExpanded().clear();
        fileAdapter.getExpanded().addAll(keep);
        fileAdapter.rebuild();
        saveTreeState();
    }

    // =========================================================== folder browser + settings

    /** telusuri seluruh file proyek (di luar app/src/main) dalam dialog datar. */
    private void openFolderBrowser() {
        final File root = proj;
        final List<String> rels = new ArrayList<>();
        collectAll(root, root, rels);
        new AlertDialog.Builder(this)
                .setTitle("File proyek")
                .setItems(rels.toArray(new String[0]), (d, which) -> {
                    String r = rels.get(which);
                    openFile(r.startsWith("app/src/main/") ? r.substring("app/src/main/".length()) : r);
                    drawer.closeDrawer(GravityCompat.START);
                })
                .setNegativeButton("Tutup", null)
                .show();
    }

    private void collectAll(File root, File dir, List<String> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        java.util.Arrays.sort(fs, java.util.Comparator.comparing(File::getName));
        for (File f : fs) {
            if (f.isDirectory()) collectAll(root, f, out);
            else out.add(f.getPath().substring(root.getPath().length() + 1));
        }
    }

    /** drag singkat pengaturan proyek: nama paket, version, sdk, versi java. */
    private void openProjectSettings() { openConfig(); }


    /** Tombol Library: dialog centang library terunduh; langsung simpan ke module.toml. */
    private void promptLibraries() {
        ProjectConfig cfg = ProjectConfig.load(proj);
        if (cfg == null) { toast("Tidak ada module.toml"); return; }
        ModuleConfigActivity.promptLibraries(this, cfg, null, true);
    }
    private void copyLog() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        String all = (showingErr ? errBuf : logBuf).toString();
        cm.setPrimaryClip(ClipData.newPlainText("log", all));
        // tulis juga ke file supaya mudah dibuka/dibaca utuh (konsol TextView tak selalu render semua baris)
        try {
            File app = ProjectConfig.appDir(proj);
            File f = new File(app, "build/console.log");
            f.getParentFile().mkdirs();
            Util.writeText(f, all);
            toast("Disalin + " + f.getAbsolutePath());
        } catch (Exception e) {
            toast("Disalin");
        }
    }

    private void startBuild() {
        if (indexing) { toast("Menunggu indexing selesai"); return; }
        setBuildProgress(true);
        saveActiveFile();
        buildBtn.setEnabled(false);
        errBuf.setLength(0); errorCount = 0;
        selectTab(false);
        if (consoleBehavior != null && !consoleOpen)
            consoleBehavior.setState(BottomSheetBehavior.STATE_HALF_EXPANDED);
        appendLog("\n============= BUILD " + proj.getName() + " =============");
        appendLog("[mulai] " + java.text.SimpleDateFormat.getDateTimeInstance().format(new java.util.Date()));
        Thread buildThread = new Thread(() -> {
            android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_BACKGROUND);
            try {
                BuildPipeline pl = new BuildPipeline(this, tc, this);
                lastPipeline = pl;
                boolean ok = pl.build(proj);
                if (ok) {
                    appendLog("\n[selesai] SUKSES");
                    final File apk = ProjectConfig.outApk(proj);
                    appendLog("-> " + apk.getAbsolutePath());
                    if (apk.exists()) installApk(apk); // [INSTALL-BG-V1] installApk kini async: ia melepas thread latar sendiri, JANGAN dibungkus runOnUiThread lagi
                } else {
                    appendLog("\n[selesai] GAGAL - APK dibatalkan (ada error).");
                }
            } catch (Exception ex) {
                problem("build exception: " + ex);
            } finally {
                runOnUiThread(() -> {
                    flushLogUi();
                    setBuildProgress(false);
                    selectTab(errorCount > 0);
                });
            }
        });
        buildThread.setPriority(Thread.MIN_PRIORITY + 2);
        buildThread.start();
    }

    /**
     * Pasang APK hasil build. Dua jalur, dan URUTANNYA PENTING:
     *
     * 1) `pm install -r` lewat shell. Ini yang benar: "-r" = REPLACE paket yang sudah ada, jadi
     *    APK baru benar-benar dipakai walau versionCode-nya sama (module.toml proyek user umumnya
     *    tetap "versionCode = 1"). Lewat installer sistem (jalur 2), versionCode yang sama sering
     *    dibiarkan "sudah terpasang" sehingga APK LAMA tetap jalan - gejalanya: build sukses, tapi
     *    aplikasi tetap crash karena kode lama mencari id/view yang baru saja ditambahkan.
     * 2) Bila shell gagal (pm tak ada / izin), baru buka installer sistem seperti semula.
     */
    /**
     * [INSTALL-BG-V1] Pintu masuk pemasangan: pekerjaan beratnya SELALU di thread latar.
     *
     * Dulu installApk() dipanggil lewat runOnUiThread, jadi salin APK +
     * `cmd package install` + waitFor() semuanya menahan thread UI -> aplikasi
     * membeku/patah-patah selama pemasangan. Sekarang thread UI hanya menerima
     * log (appendLog aman dari thread mana pun) - isi pemasangan tidak berubah,
     * lihat doInstall(). Guard `installing` juga menutup celah lama: dua build
     * beruntun bisa memasang bersamaan dan berebut file temp yang sama
     * (/data/local/tmp/apkbuild-install.apk).
     */
    private void installApk(final File apk) {
        if (installing) { appendLog("[install] pemasangan sebelumnya masih berjalan - lewati"); return; }
        installing = true;
        Thread t = new Thread(() -> {
            try {
                doInstall(apk);
            } finally {
                installing = false;
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /** Isi lama installApk() - HANYA boleh dipanggil dari thread latar (lihat installApk). */
    private void doInstall(File apk) {
        if (installViaPm(apk)) return;
        try {
            Uri uri = FileProvider.getUriForFile(this, "com.ikram.apkbuild.fileprovider", apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            appendLog("[install] pm gagal -> membuka installer...");
            startActivity(i);
        } catch (Exception e) {
            appendLog("[install] gagal buka installer: " + e.getMessage());
            // fallback: minta izin install unknown apps
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                    appendLog("[install] beri izin 'install aplikasi tidak dikenal' lalu build ulang.");
                } catch (Exception ex2) {
                    problem("[install] " + ex2.getMessage());
                }
            }
        }
    }

    /** Salin file (APK) ke /data/local/tmp agar bisa dibaca system_server. */
    private void copyTo(File src, File dst) throws java.io.IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(src);
             java.io.OutputStream os = new java.io.FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    /** `pm install -r <apk>`: penggantian paket eksplisit. Return true bila exit code 0.
     *
     *  APK di /storage/emulated/0 TIDAK bisa dibaca system_server: itu mount FUSE
     *  (u:object_r:fuse:s0), jadi `pm` gagal dengan "Can't open file". Salin dulu ke
     *  /data/local/tmp (world-readable, konteks shell_data_file) lalu install dari sana. */
    private boolean installViaPm(File apk) {
        // SELinux: system_server (yang menjalankan `pm`) HANYA boleh membaca file berkonteks
        // shell_data_file / tmpfs. Dua lokasi ini TERBUKTI GAGAL dan tak usah dicoba:
        //   - /storage/emulated/0 : FUSE  (u:object_r:fuse:s0)
        //   - getCacheDir()/getFilesDir() : u:object_r:app_data_file  ->  "Unknown class
        //     fileSystem server has no access to read file context ... app_data_file"
        // Jadi HANYA /data/local/tmp yang layak dicoba lewat path.
        File tmp = new File("/data/local/tmp/apkbuild-install.apk");
        boolean copied = false;
        try {
            copyTo(apk, tmp);
            // Beri izin baca (0644) supaya system_server bisa membukanya.
            try { tmp.setReadable(true, false); } catch (Throwable ignored) {}
            copied = true;
            appendLog("[install] salin ke " + tmp.getAbsolutePath());
        } catch (Exception e) {
            appendLog("[install] gagal salin ke " + tmp.getAbsolutePath() + ": " + e.getMessage());
        }
        // Jalur 1: `cmd package install` dari /data/local/tmp (konteks shell_data_file).
        if (copied && runPm(java.util.Arrays.asList("/system/bin/cmd", "package", "install", "-r", "-d", tmp.getAbsolutePath()))) {
            return true;
        }
        // Jalur 2 (paling andal): `pm install -S <size>` + APK dialirkan lewat stdin. `pm` tak
        // membuka path sama sekali, jadi kebal pembatasan SELinux di atas.
        appendLog("[install] coba pm install -S (stream stdin)...");
        return runPmStream(apk);
    }

    /** Jalankan `pm`, catat output, return true bila exit code 0. */
    private boolean runPm(java.util.List<String> cmd) {
        try {
            java.lang.Process pr = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(pr.getInputStream()));
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) out.append(line).append('\n');
            int code = pr.waitFor();
            appendLog("[install] pm exit=" + code + " " + out.toString().trim());
            return code == 0;
        } catch (Exception e) {
            appendLog("[install] pm gagal: " + e.getMessage());
            return false;
        }
    }

    /** `cmd package install -S <size>` lalu salin byte APK ke stdin. Bekerja walau file APK
     *  tak bisa dibuka system_server (tak ada akses path).
     *
     *  PENTING: pakai /system/bin/cmd, BUKAN /system/bin/pm. `pm` hanyalah shell script tipis
     *  yang memanggil `cmd package ...`; script itu TIDAK meneruskan stdin ke `cmd`, sehingga
     *  jalur -S gagal dengan EPIPE (Broken pipe) - persis yang terlihat di console.log. */
    private boolean runPmStream(File apk) {
        java.lang.Process pr = null;
        try {
            java.util.List<String> cmd = java.util.Arrays.asList(
                    "/system/bin/cmd", "package", "install", "-r", "-d",
                    "-S", String.valueOf(apk.length()));
            pr = new ProcessBuilder(cmd).redirectErrorStream(false).start();
            try (java.io.InputStream in = new java.io.FileInputStream(apk);
                 java.io.OutputStream os = pr.getOutputStream()) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.flush();
            } catch (Exception e) {
                appendLog("[install] stream gagal: " + e.getMessage());
                if (pr != null) pr.destroy();
                return false;
            }
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(pr.getInputStream()));
            StringBuilder out = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) out.append(line).append('\n');
            int code = pr.waitFor();
            appendLog("[install] pm -S exit=" + code + " " + out.toString().trim());
            return code == 0;
        } catch (Exception e) {
            appendLog("[install] pm -S gagal: " + e.getMessage());
            if (pr != null) pr.destroy();
            return false;
        }
    }

    private void toast(String s) { runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show()); }
}

