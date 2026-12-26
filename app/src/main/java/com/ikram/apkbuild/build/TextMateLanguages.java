package com.ikram.apkbuild.build;

import android.content.Context;
import android.util.Log;

import org.eclipse.tm4e.core.registry.IGrammarSource;
import org.eclipse.tm4e.core.registry.IGrammarSource.ContentType;
import org.eclipse.tm4e.core.registry.IThemeSource;

import io.github.rosemoe.sora.lang.Language;
import io.github.rosemoe.sora.langs.textmate.TextMateColorScheme;
import io.github.rosemoe.sora.langs.textmate.TextMateLanguage;
import io.github.rosemoe.sora.langs.textmate.registry.GrammarRegistry;
import io.github.rosemoe.sora.langs.textmate.registry.ThemeRegistry;
import io.github.rosemoe.sora.langs.textmate.registry.model.GrammarDefinition;
import io.github.rosemoe.sora.langs.textmate.registry.model.ThemeModel;

import java.io.File;
import java.io.InputStream;

/**
 * TextMate grammar (language-textmate 0.24.6): highlight Kotlin/XML/Java di editor,
 * persis pola repo rosemoe/sora-editor (app/src/main/assets/textmate/).
 *
 * Assets: textmate/<lang>/syntaxes/*.tmLanguage + language-configuration.json + darcula.json.
 * GrammarRegistry singleton; TextMateLanguage.create(scopeName, registry, themeRegistry, ...).
 * File disalin ke filesDir/textmate/ karena GrammarRegistry perlu path file (IGrammarSource.fromFile).
 */
public final class TextMateLanguages {
    private static final String TAG = "TextMate";
    private static volatile boolean initialized = false;
    private static volatile boolean cppRegistered = false;
    private static volatile File assetsDir;
    private static volatile GrammarRegistry grammarRegistry;
    private static volatile ThemeRegistry themeRegistry;
    private static volatile ThemeModel themeModel;

    public static synchronized void ensure(Context ctx) {
        if (initialized) return;
        try {
            File dir = copyAssets(ctx);
            grammarRegistry = GrammarRegistry.getInstance();
            themeRegistry = ThemeRegistry.getInstance();
            // Tema (darcula) — TextMateColorScheme pakai theme model utk warna.
            try {
                ThemeModel theme = new ThemeModel(IThemeSource.fromFile(new File(dir, "darcula.json")));
                themeModel = theme;
                // Tema TM (dracula) selalu gelap; isDark() skema perlu true supaya
                // default TEXT_NORMAL / background skema konsisten gelap.
                theme.setDark(true);
                themeRegistry.loadTheme(theme);
            } catch (Exception e) { Log.w(TAG, "gagal load tema: " + e.getMessage()); }
            // Daftarkan grammar kotlin, xml, java (sekali; ignore error kalau gagal).
            register(ctx, dir, "kotlin", "source.kotlin", "Kotlin.tmLanguage", "language-configuration.json");
            register(ctx, dir, "xml", "text.xml", "xml.tmLanguage.json", "language-configuration.json");
            register(ctx, dir, "java", "source.java", "java.tmLanguage.json", "language-configuration.json");
            assetsDir = dir;
            initialized = true;
        } catch (Throwable t) {
            Log.w(TAG, "init gagal: " + t);
        }
    }

    /** Salin assets/textmate -> filesDir/textmate sekali (biar IGrammarSource.fromFile jalan). */
    private static File copyAssets(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "textmate");
        // Salin ulang hanya bila APK berubah (versi/waktu update); membuka
        // proyek berikutnya tidak menyalin ~700 KB grammar lagi di UI thread.
        try {
            android.content.pm.PackageInfo pi =
                    ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            String stamp = pi.versionCode + "-" + pi.lastUpdateTime;
            File marker = new File(dir, ".stamp");
            String old = marker.isFile()
                    ? new String(java.nio.file.Files.readAllBytes(marker.toPath()),
                            java.nio.charset.StandardCharsets.UTF_8).trim() : "";
            if (!stamp.equals(old)) {
                copyDir(ctx, "textmate", dir);
                dir.mkdirs();
                java.nio.file.Files.write(marker.toPath(),
                        stamp.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            Log.w(TAG, "cek stamp assets gagal, salin ulang: " + e.getMessage());
            copyDir(ctx, "textmate", dir);
        }
        return dir;
    }

    /** Grammar C++ (paling besar) didaftarkan malas, hanya saat berkas C/C++ dibuka. */
    private static synchronized void ensureCpp(Context ctx) {
        if (cppRegistered || assetsDir == null) return;
        register(ctx, assetsDir, "cpp", "source.cpp", "cpp.tmLanguage.json",
                "language-configuration.json");
        cppRegistered = true;
    }

    private static void copyDir(Context ctx, String assetPath, File outDir) {
        try {
            String[] names = ctx.getAssets().list(assetPath);
            if (names == null) return;
            for (String n : names) {
                File target = new File(outDir, n);
                if (n.contains(".")) {
                    target.getParentFile().mkdirs();
                    try (InputStream in = ctx.getAssets().open(assetPath + "/" + n)) {
                        java.io.OutputStream os = new java.io.FileOutputStream(target);
                        byte[] buf = new byte[8192];
                        int r;
                        while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
                        os.close();
                    }
                } else {
                    copyDir(ctx, assetPath + "/" + n, new File(outDir, n));
                }
            }
        } catch (Exception e) { Log.w(TAG, "salin assets gagal: " + e.getMessage()); }
    }

    private static void register(Context ctx, File dir, String lang, String scope,
                                 String syntaxFile, String configFile) {
        try {
            File syntax = new File(dir, lang + "/syntaxes/" + syntaxFile);
            File config = new File(dir, lang + "/" + configFile);
            if (!syntax.exists()) { Log.w(TAG, "grammar tak ada: " + syntax); return; }
            // Tentuan ContentType eksplisit: Kotlin.tmLanguage adalah PLIST XML, bukan JSON.
            // fromFile(file) menebak dari ekstensi (.tmLanguage -> default JSON) -> parse gagal
            // -> grammar tak terdaftar -> TextMateLanguage.create dapat grammar null -> editor blank.
            ContentType ct;
            String sn = syntaxFile.toLowerCase();
            if (sn.endsWith(".json")) ct = ContentType.JSON;
            else if (sn.endsWith(".yaml") || sn.endsWith(".yml")) ct = ContentType.YAML;
            else ct = ContentType.XML;   // .tmLanguage = plist
            IGrammarSource grammarSrc = IGrammarSource.fromFile(syntax, ct, java.nio.charset.StandardCharsets.UTF_8);
            // GrammarDefinition (interface, 4 method): baca dari anonymous class.
            GrammarDefinition def = new GrammarDefinition() {
                public String getName() { return lang; }
                public String getLanguageConfiguration() { return config.exists() ? config.getAbsolutePath() : null; }
                public String getScopeName() { return scope; }
                public org.eclipse.tm4e.core.registry.IGrammarSource getGrammar() { return grammarSrc; }
            };
            grammarRegistry.loadGrammar(def);
        } catch (Throwable t) { Log.w(TAG, "register " + lang + " gagal: " + t.getMessage()); }
    }

    /** Tema TextMate aktif (null kalau init gagal) — dipakai EditorActivity utk TextMateColorScheme. */
    public static ThemeModel currentTheme() {
        if (themeModel == null) return null;
        try {
            if (!themeModel.isLoaded()) themeModel.load();
        } catch (Throwable t) { Log.w(TAG, "gagal load tema: " + t.getMessage()); }
        return themeModel;
    }

    /** TextMateLanguage utk [path]; null kalau init gagal (pemanggil fallback EmptyLanguage). */
    public static Language languageFor(Context ctx, String path) {
        try {
            if (grammarRegistry == null) return null;
            String lower = path.toLowerCase();
            String scope = null;
            if (lower.endsWith(".kt") || lower.endsWith(".kts")) scope = "source.kotlin";
            else if (lower.endsWith(".xml")) scope = "text.xml";
            else if (lower.endsWith(".java")) scope = "source.java";
            else if (lower.endsWith(".cpp") || lower.endsWith(".cc") || lower.endsWith(".cxx")
                    || lower.endsWith(".c") || lower.endsWith(".h") || lower.endsWith(".hpp"))
                scope = "source.cpp";
            if (scope == null) return null;
            if ("source.cpp".equals(scope)) ensureCpp(ctx);
            // JANGAN create kalau grammar tak ter-load: TextMateLanguage dengan grammar null
            // bikin analyze rusak -> editor tampak kosong. Fallback EmptyLanguage aman.
            if (grammarRegistry.findGrammar(scope) == null) { Log.w(TAG, "grammar belum ada: " + scope); return null; }
            return TextMateLanguage.create(scope, grammarRegistry, themeRegistry, false);
        } catch (Throwable t) {
            Log.w(TAG, "languageFor gagal: " + t.getMessage());
            return null;
        }
    }
}
