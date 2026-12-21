package com.ikram.apkbuild;

import java.util.HashMap;
import java.util.Map;

/**
 * Ikon file tree + tab, pemetaan persis FileExtension ACS
 * (706412584/android-acs): ikon bahasa ic_language_*, bukan ic_file_*
 * yang di ACS hanya dipakai file browser.
 */
public final class FileIconManager {
    private static final Map<String, Integer> MAP = new HashMap<>();
    static {
        put("java", R.drawable.ic_language_java);
        put("jar", R.drawable.ic_language_java);
        put("kt", R.drawable.ic_language_kotlin);
        put("kts", R.drawable.ic_language_kts);
        put("xml", R.drawable.ic_language_xml);
        put("gradle", R.drawable.ic_gradle);
        put("json", R.drawable.ic_language_json);
        put("properties", R.drawable.ic_language_properties);
        put("apk", R.drawable.ic_file_apk);
        put("txt", R.drawable.ic_file_txt);
        put("log", R.drawable.ic_file_txt);
        put("cpp", R.drawable.ic_language_cpp);
        put("h", R.drawable.ic_language_cpp);
        put("bat", R.drawable.ic_terminal);
        // ekstensi lain yang sudah punya ikon sendiri tetap dipertahankan
        put("md", R.drawable.ic_file_markdown);
        put("prop", R.drawable.ic_language_properties);
        put("py", R.drawable.ic_file_python);
        put("c", R.drawable.ic_file_c);
        put("svg", R.drawable.ic_file_svg);
        put("png", R.drawable.ic_file_image);
        put("jpg", R.drawable.ic_file_image);
        put("jpeg", R.drawable.ic_file_image);
        put("gif", R.drawable.ic_file_image);
        put("webp", R.drawable.ic_file_image);
        put("mp4", R.drawable.ic_file_video);
        put("mkv", R.drawable.ic_file_video);
        put("mp3", R.drawable.ic_file_audio);
        put("wav", R.drawable.ic_file_audio);
        put("zip", R.drawable.ic_file_archive);
        put("aab", R.drawable.ic_file_apk);
        put("dex", R.drawable.ic_file_dex);
    }
    private static void put(String ext, int res) { MAP.put(ext, res); }

    private FileIconManager() {}

    /** Ikon untuk nama file; gradlew terminal, sisanya ic_file_unknown. */
    public static int forFile(String name) {
        if ("gradlew".equals(name)) return R.drawable.ic_terminal;
        int i = name.lastIndexOf('.');
        if (i < 0 || i == name.length() - 1) return R.drawable.ic_file_unknown;
        Integer r = MAP.get(name.substring(i + 1).toLowerCase());
        return r != null ? r : R.drawable.ic_file_unknown;
    }
}
