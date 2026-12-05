package com.ikram.apkbuild.build;

import com.ikram.apkbuild.Util;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * Ubah R.java (aapt2 --extra-packages) jadi R.jar BYTECODE, ala AGP `R.jar` / CodeAssist
 * `RBytecodeGenerator`. Alasan: aapt2 menulis SELURUH tabel resource sekali per package library — di
 * proyek NxMusic itu 28 file R.java x 1.9MB = 55MB / 1.1 juta baris. Meng-compile itu dengan ECJ tiap
 * build lambat dan tak perlu: R hanya berisi `public static final int` (+ int[] styleable), jadi
 * menuliskannya sebagai bytecode jauh lebih murah dan itulah cara AGP menghindari biaya yang sama.
 *
 * Lebih baik dari CodeAssist yang meng-compile dulu lalu membungkus: di sini bytecode dibuat LANGSUNG
 * dari R.java, jadi ECJ sama sekali tidak menyentuh file R.
 *
 * Parser line-oriented karena keluaran aapt2 kaku & machine-generated. Dua bentuk muncul: R final app
 * (`public static final int x=0x…;`, bisa di-inline) dan R non-final library (`public static int x=0x…;`).
 */
public final class RBytecode {
    private RBytecode() {}

    private static final class IntField { final String name; final int value; final boolean isFinal; IntField(String n, int v, boolean f){name=n;value=v;isFinal=f;} }
    private static final class ArrayField { final String name; final int[] values; final boolean isFinal; ArrayField(String n, int[] v, boolean f){name=n;values=v;isFinal=f;} }
    private static final class TypeClass {
        final String name;
        final List<IntField> ints = new ArrayList<>();
        final List<ArrayField> arrays = new ArrayList<>();
        TypeClass(String n){name=n;}
    }
    private static final class RModel {
        final String pkg;
        final List<TypeClass> types;
        RModel(String p, List<TypeClass> t){pkg=p;types=t;}
    }

    private static final int CLASS_ACCESS = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER;
    private static final int INNER_ACCESS = Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL;

    /**
     * Bungkus SEMUA [rJava] (file R.java) jadi satu [outJar] berisi bytecode R + R$*. Return jumlah class.
     * Jar kosong tetap ditulis (tanpa entri, JarOutputStream ART melempar "No entries").
     */
    public static int writeJar(List<File> rJava, File outJar) throws Exception {
        File parent = outJar.getParentFile();
        if (parent != null) parent.mkdirs();
        // Tulis ke file KERJA lalu ganti secara atomic: bila proses gagal di tengah,
        // R.jar lama tetap utuh. Tanpa ini, R.jar yang truncated (tak ada class R)
        // terbaca ECJ sebagai "R tak punya field" untuk SEMUA resource baru.
        File tmpJar = new File(parent, outJar.getName() + ".tmp-" + System.nanoTime());
        int total = 0;
        try (JarOutputStream jos = new JarOutputStream(new java.io.FileOutputStream(tmpJar))) {
            for (File rj : rJava) {
                RModel m = parse(read(rj));
                if (m == null || m.pkg.isEmpty()) continue;
                total += emit(m, (name, bytes) -> {
                    jos.putNextEntry(newJosEntry(name + ".class"));
                    jos.write(bytes);
                    jos.closeEntry();
                });
            }
            if (total == 0) {
                jos.putNextEntry(newJosEntry("META-INF/MANIFEST.MF"));
                jos.write("Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }
        } catch (Exception e) {
            tmpJar.delete();
            throw e;
        } catch (Error e) {
            tmpJar.delete();
            throw e;
        }
        try {
            java.nio.file.Files.move(tmpJar.toPath(), outJar.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception mv) {
            // Storage tanpa atomic move (FUSE/sdcard): RENAME ke tujuan .bak dulu, baru
            // pasang file baru. Tujuan tak pernah kosong -> R.jar lama tetap ada bila gagal.
            File bak = new File(parent, outJar.getName() + ".bak");
            bak.delete();
            if (outJar.exists() && !outJar.renameTo(bak)) {
                tmpJar.delete();
                throw new java.io.IOException("gagal backup R.jar: " + mv.getMessage());
            }
            if (!tmpJar.renameTo(outJar)) {
                // Kembalikan R.jar lama supaya build berikutnya tak lihat state ragu.
                if (bak.exists()) bak.renameTo(outJar);
                tmpJar.delete();
                throw new java.io.IOException("gagal pasang R.jar: " + mv.getMessage());
            }
            bak.delete();
        }
        return total;
    }

    /**
     * Entry ZIP dengan WAKTU TETAP (2000-01-01 UTC).
     *
     * SEBAB: JarEntry tanpa setTime memakai System.currentTimeMillis() saat putNextEntry, jadi arkade
     * ditulis dua kali dari R.java yang SAMA menghasilkan byte BERBEDA (field DOS time di header).
     * md5(R.jar) ikut berubah -> fingerprint Kotlin (rjarContent) & validasi mtime/md5 R.jar di
     * stageCompile melihat "R berubah" -> paksa recompile Kotlin+Java PENUH tiap resources.ap_ di-regen
     * (edit nilai string/warna), walau tabel id R tak bergeser. Waktu tetap memutus rantai itu: R.jar
     * jadi fungsi isi R.java saja -> stabil antar edit nilai.
     */
    private static JarEntry newJosEntry(String name) {
        JarEntry e = new JarEntry(name);
        e.setTime(FIXED_ZIP_TIME);
        return e;
    }

    /** 2000-01-01 00:00:00 UTC - dalam rentang DOS time (1980..2107). */
    private static final long FIXED_ZIP_TIME = 946684800000L;

    interface Sink { void put(String internalName, byte[] bytes) throws Exception; }

    private static int emit(RModel model, Sink sink) throws Exception {
        String rName = model.pkg.replace('.', '/') + "/R";
        sink.put(rName, classBytes(cw -> {
            cw.visit(Opcodes.V1_8, CLASS_ACCESS, rName, null, "java/lang/Object", null);
            for (TypeClass t : model.types) cw.visitInnerClass(rName + "$" + t.name, rName, t.name, INNER_ACCESS);
            emitCtor(cw);
        }));
        for (TypeClass t : model.types) {
            String internal = rName + "$" + t.name;
            sink.put(internal, classBytes(cw -> {
                // ACC_STATIC nested class hanya di atribut InnerClasses, bukan access_flags class.
                cw.visit(Opcodes.V1_8, CLASS_ACCESS, internal, null, "java/lang/Object", null);
                cw.visitInnerClass(internal, rName, t.name, INNER_ACCESS);
                for (IntField f : t.ints)
                    cw.visitField(fieldAccess(f.isFinal), f.name, "I", null, f.isFinal ? Integer.valueOf(f.value) : null).visitEnd();
                for (ArrayField a : t.arrays)
                    cw.visitField(fieldAccess(a.isFinal), a.name, "[I", null, null).visitEnd();
                emitCtor(cw);
                emitClinit(cw, internal, t.ints, t.arrays);
            }));
        }
        return 1 + model.types.size();
    }

    interface Build { void run(ClassWriter cw); }
    private static byte[] classBytes(Build b) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        b.run(cw);
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void emitCtor(ClassWriter cw) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /** Tulis int non-final + bangun semua int[] di <clinit>. Tak ada yang ditulis bila keduanya kosong. */
    private static void emitClinit(ClassWriter cw, String internal, List<IntField> ints, List<ArrayField> arrays) {
        List<IntField> nonFinal = new ArrayList<>();
        for (IntField f : ints) if (!f.isFinal) nonFinal.add(f);
        if (nonFinal.isEmpty() && arrays.isEmpty()) return;
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        mv.visitCode();
        for (IntField f : nonFinal) {
            pushInt(mv, f.value);
            mv.visitFieldInsn(Opcodes.PUTSTATIC, internal, f.name, "I");
        }
        for (ArrayField a : arrays) {
            pushInt(mv, a.values.length);
            mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
            for (int i = 0; i < a.values.length; i++) {
                mv.visitInsn(Opcodes.DUP);
                pushInt(mv, i);
                pushInt(mv, a.values[i]);
                mv.visitInsn(Opcodes.IASTORE);
            }
            mv.visitFieldInsn(Opcodes.PUTSTATIC, internal, a.name, "[I");
        }
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void pushInt(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) mv.visitInsn(Opcodes.ICONST_0 + v);
        else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) mv.visitIntInsn(Opcodes.BIPUSH, v);
        else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) mv.visitIntInsn(Opcodes.SIPUSH, v);
        else mv.visitLdcInsn(v);
    }

    private static int fieldAccess(boolean isFinal) {
        return Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | (isFinal ? Opcodes.ACC_FINAL : 0);
    }

    private static String read(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[65536]; int n;
            while ((n = in.read(b)) != -1) bos.write(b, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /** Dekode id resource hex (`0x7f…`) / indeks styleable desimal, toleran koma & spasi. */
    private static int decodeInt(String token) {
        String t = token.trim();
        while (t.endsWith(",") || t.endsWith(";")) t = t.substring(0, t.length() - 1).trim();
        if (t.isEmpty()) return 0;
        return Long.decode(t).intValue();
    }

    private static RModel parse(String text) {
        String pkg = "";
        List<TypeClass> types = new ArrayList<>();
        TypeClass cur = null;
        String arrName = null;
        boolean arrFinal = false;
        List<Integer> arrVals = new ArrayList<>();
        StringBuilder arrBuf = null;

        for (String rawLine : text.split("\n", -1)) {
            String line = rawLine.trim();
            if (arrName != null) {
                // Di tengah literal int[] yang mungkin multi-baris.
                String seg = line.contains("}") ? line.substring(0, line.indexOf('}')) : line;
                arrBuf.append(seg);
                if (line.contains("}")) {
                    cur.arrays.add(new ArrayField(arrName, toIntArray(arrBuf.toString()), arrFinal));
                    arrName = null; arrBuf = null; arrVals.clear();
                }
                continue;
            }
            if (line.startsWith("package ")) {
                pkg = line.substring("package ".length());
                int sc = pkg.indexOf(';');
                if (sc >= 0) pkg = pkg.substring(0, sc);
                pkg = pkg.trim();
            } else if (line.startsWith("public static") && line.contains(" class ")) {
                String nm = line.substring(line.indexOf(" class ") + " class ".length());
                int br = nm.indexOf('{');
                if (br >= 0) nm = nm.substring(0, br);
                cur = new TypeClass(nm.trim());
                types.add(cur);
            } else if (line.startsWith("public static") && line.contains("int[] ")) {
                arrFinal = line.contains("final");
                String rest = line.substring(line.indexOf("int[] ") + "int[] ".length());
                int eq = rest.indexOf('=');
                arrName = (eq >= 0 ? rest.substring(0, eq) : rest).trim();
                arrBuf = new StringBuilder();
                arrVals.clear();
                int br = rest.indexOf('{');
                if (br >= 0) {
                    String after = rest.substring(br + 1);
                    String seg = after.contains("}") ? after.substring(0, after.indexOf('}')) : after;
                    arrBuf.append(seg);
                    if (after.contains("}")) {
                        cur.arrays.add(new ArrayField(arrName, toIntArray(arrBuf.toString()), arrFinal));
                        arrName = null; arrBuf = null;
                    }
                }
            } else if (line.startsWith("public static") && line.contains("int ")) {
                boolean isFinal = line.contains("final");
                String rest = line.substring(line.indexOf("int ") + "int ".length());
                int semi = rest.indexOf(';');
                if (semi >= 0) rest = rest.substring(0, semi);
                int eq = rest.indexOf('=');
                if (eq > 0 && cur != null) {
                    String name = rest.substring(0, eq).trim();
                    cur.ints.add(new IntField(name, decodeInt(rest.substring(eq + 1)), isFinal));
                }
            }
        }
        return new RModel(pkg, types);
    }

    private static int[] toIntArray(String body) {
        String[] parts = body.split(",");
        List<Integer> vals = new ArrayList<>();
        for (String p : parts) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            try { vals.add(decodeInt(t)); } catch (Exception ignored) {}
        }
        int[] out = new int[vals.size()];
        for (int i = 0; i < out.length; i++) out[i] = vals.get(i);
        return out;
    }

    /** Self-check: parse + emit model kecil, verifikasi class & field ada di jar. */
    public static void selfCheck(File tmpDir) throws Exception {
        String r = "package com.example;\n"
                + "public final class R {\n"
                + "  public static final class id {\n"
                + "    public static final int btn=0x7f070001;\n"
                + "  }\n"
                + "  public static final class styleable {\n"
                + "    public static final int[] Foo={ 0x7f030001, 0x7f030002 };\n"
                + "    public static final int Foo_bar=0;\n"
                + "  }\n"
                + "}\n";
        File src = new File(tmpDir, "R.java");
        Util.writeText(src, r);
        File jar = new File(tmpDir, "r.jar");
        int n = writeJar(java.util.Collections.singletonList(src), jar);
        if (n != 3) throw new AssertionError("expected 3 classes, got " + n);
        try (java.util.jar.JarFile jf = new java.util.jar.JarFile(jar)) {
            if (jf.getEntry("com/example/R.class") == null) throw new AssertionError("missing R.class");
            if (jf.getEntry("com/example/R$id.class") == null) throw new AssertionError("missing R$id.class");
            if (jf.getEntry("com/example/R$styleable.class") == null) throw new AssertionError("missing R$styleable.class");
        }
    }
}
