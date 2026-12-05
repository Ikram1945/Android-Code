package com.ikram.apkbuild.build;

/**
 * Satu tahap build yang bisa di-skip (ala CodeAssist `Task` + `TaskResult.UpToDate`).
 *
 * Bedanya dgn CodeAssist: di sana task menyusun DAG (dependency disimpulkan dari declaredPaths) dan
 * berjalan paralel per level. Di sini tahapnya LINEAR dan tetap - satu modul, urutan tak pernah berubah -
 * jadi StageRunner cukup meloop daftarnya. DAG baru perlu saat ada modul kedua (:app bergantung :lib).
 *
 * Kontrak: inputFp + outputFp di-hash dari KONTEN (bukan mtime - lihat ATURAN di README), disimpan di
 * work/.stage-cache/<name>.fp. Cocok dua-duanya -> run() di-skip. Output ikut di-hash supaya output yang
 * dihapus/dirusak manual menggugurkan cache (pola sama seperti .pkg-fp).
 *
 * PENTING: Stage hanya LAPISAN ATAS penentu jalan/skip. Cache internal tiap tahap tetap dipakai
 * (.resap-fp, .userfp, .rjar-fp, bucket manifest, libdex/<hash>, .pkg-fp) - jangan dihapus, karena
 * versi-versinya (RES_MERGE_VERSION, BUCKET_CACHE_VERSION) yang menjaga validitas saat format berubah.
 */
interface Stage {

    /** Nama pendek untuk konsol, mis. "compileJava". */
    String name();

    /**
     * Fingerprint INPUT tahap ini (isi file yang dibaca). Null = tak bisa dipastikan -> SELALU jalan.
     */
    String inputFp();

    /**
     * Fingerprint OUTPUT tahap ini (isi file yang dihasilkan). Null = tak bisa dipastikan ->
     * SELALU jalan (jangan skip berdasarkan output yang tak diketahui).
     */
    String outputFp();

    /**
     * Jalankan tahap. Return true = sukses, false = gagal (hentikan build).
     * Dipanggil HANYA bila cache tidak cocok.
     */
    boolean run();

    /**
     * Dipanggil StageRunner TEPAT SEBELUM run() pada tahap yang cache-nya gugur.
     *
     * Gunanya: buang memo hash dalam-proses. Wajib karena tahap ini akan MENULIS file yang juga
     * dibaca fingerprint-nya (classes/, dex/, R.jar, output.apk). Memo hash di-key size+mtime -
     * di bawah FUSE/editor mtime bisa TERTAHAN walau isi berubah, sehingga memo basi membuat
     * fingerprint "tak berubah" padahal berubah -> cache skip -> APK basi (persis ATURAN README).
     * Yang tak pernah menulis boleh mengabaikan hook ini (default no-op).
     */
    default void beforeRun(StageRunner runner) {}
}
