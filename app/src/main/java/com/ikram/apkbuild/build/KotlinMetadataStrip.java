package com.ikram.apkbuild.build;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Buang anotasi {@code @kotlin.Metadata} dari class Kotlin SEBELUM di-dex.
 *
 * <p>R8/D8 yang dibundel (8.13.x) membawa {@code kotlin-metadata-jvm} lebih tua dari compiler Kotlin
 * proyek (K2 2.4). Saat D8 tak bisa me-rewrite {@code @kotlin.Metadata}, ia melempar error internal,
 * mencetak WARNING saja, mengembalikan "sukses", lalu <b>menjatuhkan seluruh output dex per-class
 * untuk invocation itu</b> — class Kotlin hilang diam-diam dari APK ({@code ClassNotFoundException}
 * saat app dibuka). Gejala yang terlihat hanya "GAGAL - APK dibatalkan" tanpa pesan error.
 *
 * <p>Solusi ini sama dengan CodeAssist ({@code DexArchives.strippedKotlinMetadata} + {@code strippedJar}):
 * hapus anotasinya, maka D8 tak pernah masuk jalur metadata sama sekali. Metadata itu hanya dipakai
 * {@code kotlin-reflect} atas tipe tersebut — tak dibutuhkan eksekusi/Compose — jadi aman dibuang
 * (R8 release pun tak menyimpannya secara default).
 */
public final class KotlinMetadataStrip {

    private KotlinMetadataStrip() {}

    /** True bila jar punya {@code META-INF/*.kotlin_module} (penanda berisi class Kotlin). */
    public static boolean hasKotlinModule(File jar) {
        if (jar == null || !jar.isFile()) return false;
        try (ZipFile zf = new ZipFile(jar)) {
            java.util.Enumeration<? extends ZipEntry> e = zf.entries();
            while (e.hasMoreElements()) {
                String n = e.nextElement().getName();
                if (n.startsWith("META-INF/") && n.endsWith(".kotlin_module")) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Salinan [bytes] tanpa {@code @kotlin.Metadata}; byte asli bila tak ada anotasi itu. */
    public static byte[] stripped(byte[] bytes) {
        final boolean[] found = {false};
        ClassReader reader = new ClassReader(bytes);
        // ClassWriter(0): hanya menghapus satu anotasi, frame/maxs tak tersentuh -> tak perlu recompute.
        ClassWriter writer = new ClassWriter(0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                if ("Lkotlin/Metadata;".equals(descriptor)) {
                    found[0] = true;
                    return null;
                }
                return super.visitAnnotation(descriptor, visible);
            }
        }, 0);
        return found[0] ? writer.toByteArray() : bytes;
    }

    /**
     * Salinan [jar] di [dst] dengan {@code @kotlin.Metadata} dibuang dari setiap class.
     * Jar murni-Java (tanpa .kotlin_module) dikembalikan apa adanya — tak perlu di-jar ulang.
     * Entry non-class disalin byte-for-byte.
     */
    public static File strippedJar(File jar, File dst) {
        if (jar == null || !jar.isFile()) return jar;
        if (!hasKotlinModule(jar)) return jar;
        try {
            File parent = dst.getParentFile();
            if (parent != null) parent.mkdirs();
            try (ZipFile zf = new ZipFile(jar);
                 JarOutputStream jos = new JarOutputStream(Files.newOutputStream(dst.toPath()))) {
                java.util.Enumeration<? extends ZipEntry> e = zf.entries();
                while (e.hasMoreElements()) {
                    ZipEntry entry = e.nextElement();
                    if (entry.isDirectory()) continue;
                    byte[] bytes;
                    try (InputStream in = zf.getInputStream(entry)) {
                        bytes = readAll(in);
                    }
                    jos.putNextEntry(new JarEntry(entry.getName()));
                    jos.write(entry.getName().endsWith(".class") ? stripped(bytes) : bytes);
                    jos.closeEntry();
                }
            }
            return dst;
        } catch (Exception e) {
            // Strip gagal -> pakai jar asli. Di-dex bisa saja tetap menjatuhkannya,
            // tapi tak lebih buruk dari sebelumnya.
            return jar;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    /**
     * Salinan satu file {@code .class} tanpa {@code @kotlin.Metadata}, ditulis ke [dst].
     * Bila [src] bukan class Kotlin ber-anotasi, [src] dikembalikan apa adanya (tak menulis apa pun).
     */
    public static File strippedClass(File src, File dst) {
        try {
            byte[] bytes = Files.readAllBytes(src.toPath());
            byte[] out = stripped(bytes);
            if (out == bytes) return src;   // tak ada anotasi -> pakai asli
            File parent = dst.getParentFile();
            if (parent != null) parent.mkdirs();
            try (OutputStream os = Files.newOutputStream(dst.toPath())) { os.write(out); }
            return dst;
        } catch (Exception e) {
            return src;
        }
    }
}
