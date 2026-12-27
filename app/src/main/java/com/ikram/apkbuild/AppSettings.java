package com.ikram.apkbuild;

import android.app.ActivityManager;
import android.content.Context;

/**
 * Pengaturan murni APK (app-global), terpisah dari pengaturan proyek/module.toml.
 * Meniru "Low memory mode" CodeAssist di halaman Build Runtime: Auto mengikuti
 * deteksi perangkat, On memaksa hemat, Off tidak pernah hemat.
 */
public final class AppSettings {
    private static final String PREFS = "apkbuild_app";
    private static final String KEY_LOW_MEMORY = "low_memory_mode";
    private static final String KEY_COMPILER_EXEC = "compiler_exec";
    private static final String KEY_DETAILED_LOG = "detailed_log";

    public static final int MEM_AUTO = 0;
    public static final int MEM_ON = 1;
    public static final int MEM_OFF = 2;

    /** Eksekusi compiler: ikut proyek, paksa fork proses sementara, atau paksa dalam proses. */
    public static final int EXEC_PROJECT = 0;
    public static final int EXEC_FORK = 1;
    public static final int EXEC_INPROCESS = 2;

    private AppSettings() {}

    public static int lowMemoryMode(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_LOW_MEMORY, MEM_AUTO);
    }

    public static void setLowMemoryMode(Context c, int v) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_LOW_MEMORY, v).apply();
    }

    /** Perangkat terdeteksi RAM kecil: flag low-RAM, heap class kecil, atau RAM fisik <= 4 GB. */
    public static boolean detectedLowMemory(Context c) {
        ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return false;
        if (am.isLowRamDevice()) return true;
        if (am.getMemoryClass() <= 192) return true;
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        return mi.totalMem > 0 && mi.totalMem <= 4L * 1024 * 1024 * 1024;
    }

    /** Mode hemat memori yang berlaku sekarang. */
    public static boolean isLowMemory(Context c) {
        int mode = lowMemoryMode(c);
        if (mode == MEM_ON) return true;
        if (mode == MEM_OFF) return false;
        return detectedLowMemory(c);
    }

    public static int compilerExec(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_COMPILER_EXEC, EXEC_PROJECT);
    }

    public static void setCompilerExec(Context c, int v) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_COMPILER_EXEC, v).apply();
    }

    /** Log konsol rinci (true) atau ringkas tahap penting saja (false). */
    public static boolean detailedLog(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DETAILED_LOG, false);
    }

    /** LSP ringan Java/Kotlin (autocomplete simbol proyek). Default mati. */
    public static boolean lspEnabled(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("lsp_enabled", false);
    }

    public static void setLspEnabled(Context c, boolean v) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("lsp_enabled", v).apply();
    }

    public static void setDetailedLog(Context c, boolean v) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DETAILED_LOG, v).apply();
    }

    public static String lowMemoryLabel(Context c) {
        switch (lowMemoryMode(c)) {
            case MEM_ON: return "On";
            case MEM_OFF: return "Off";
            default: return "Auto" + (detectedLowMemory(c) ? " (hemat)" : " (normal)");
        }
    }
}
