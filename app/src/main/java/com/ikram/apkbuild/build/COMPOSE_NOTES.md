# Compose compiler plugin: validated on ART

Konfigurasi TERBUKTI (fase 1, 2026-09-28):

```
K2:        kotlin-compiler.dex.zip  (versi 2.4.20-dev-6138)
plugin:    kotlin-compose-compiler-plugin-embeddable:2.4.20  (jar asli)
           -> pluginClasspaths = jar path (K2 baca META-INF/services dari jar)
           -> class plugin di-dex (D8, --min-api 26) + di classpath VM
runtime:   androidx.compose.runtime:runtime-android:1.8.0 classes.jar di classpath compile
home:      META-INF di-extract ke kotlin-home/ (sudah ada polanya)
```

Hasil: `fun Greeting(name: String): String` menjadi
`Greeting(String, Composer, int)` — Compose rewrite AKTIF.

## Fakta penting

- versi K2 di android-code = **2.4.20-dev-6138** (bukan 2.4.0).
  Plugin yang cocok = 2.4.20 (branch sama; `2.4.0` REJECTED — registrar API beda).
- pluginPath **harus jar**, bukan dex: K2 load `ComposePluginRegistrar`
  via ServiceLoader dari `META-INF/services` — resource itu tidak ada di dex.
- dex plugin tetap wajib di classpath VM: di ART class jar tidak bisa
  didefinisikan saat runtime; ServiceLoader resolve nama class dari jar lalu
  delegasi parent ke classloader VM yang sudah load dex.
- `IllegalArgumentException: 0: 1090538797` saat exit = warning exit-code mapper,
  NON-FATAL — output class tetap dihasilkan. Abaikan.
- Compose plugin butuh runtime asli di compile classpath, bukan stub
  Composable.class. Stub hanya cocok untuk deteksi `isComposeModule()`.
- tanpa plugin: K2 compile @Composable biasa, bytecode TIDAK di-rewrite
  -> NoClassDefFoundError Composer di runtime.

## Waktu
~12s cold (one-shot dalvikvm64, Xmx3g) untuk 1 file kecil.
android-code pakai forkworker persisten -> plugin load sekali, reuse.

## File kerja (di /tmp)
cc220.jar  plugin jar asli (865KB)
d220/classes.dex  plugin dex (1033KB)
crex/classes.jar  compose runtime classes.jar (1.5MB)
kcd/  compiler dex zip di-extract
khome/  META-INF compiler home

## Tambahan (validasi integrasi, 2026-09-28 #2)

### Dependency HARUS varian -android
Artifact Compose flat (`runtime:`, `ui:`, `material3:`) adalah AAR STUB (hanya
AndroidManifest.xml, 287 byte, TANPA classes.jar). Class betulan hanya terbit di
varian `-android`. Konsekuensi: `Composable.class` hanya ada di
`runtime-android`. Template Compose (ProjectCreator) + sample compose-test
sudah diperbaiki ke varian -android.

### Tiga mode compile K2 — SEMUA dukung Compose
- inprocess (DEFAULT): dex plugin di-append ke path DexClassLoader compiler
  (InProcessTools.kotlinc, property `kotlinc.pluginDex`). WAJIB satu loader
  dengan compiler dex: tanpa compiler dex, verifikasi class plugin gagal
  (ComposePluginRegistrar extends class compiler).
- forkworker: dex plugin di classpath VM saat start + `-Dkotlinc.pluginClasspaths`.
  Worker persisten mempertahankan plugin -> restart bila status plugin berubah
  (startedPluginClasspaths).
- fork one-shot: dex plugin di vmCp + `-Dkotlinc.pluginClasspaths`.

### Catatan jebakan
- DexClassLoader(pluginDex saja, parent=null) -> ClassNotFoundException.
  Bukan dex rusak: class plugin butuh class compiler utk verifikasi.
  DexClassLoader(compilerDexZip:pluginDex, parent=null) -> OK.
- Compile ECJ java (test harness) butuh classpath dgn android.jar AND
  core-lambda-stubs; StringConcatFactory tidak ada di android.jar SDK ini
  (hanya stub) -> test java pakai level 17 + hindari string concat (+) atau
  pakai StringBuilder.
