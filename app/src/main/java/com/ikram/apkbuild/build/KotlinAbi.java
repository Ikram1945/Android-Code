package com.ikram.apkbuild.build;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import kotlin.metadata.Attributes;
import kotlin.metadata.KmDeclarationContainer;
import kotlin.metadata.KmFunction;
import kotlin.metadata.KmProperty;
import kotlin.metadata.jvm.KotlinClassMetadata;

/**
 * Snapshot ABI sebuah .class hasil compile Kotlin (ala CodeAssist KotlinAbi).
 *
 * Hash ini berubah HANYA bila perubahan class bisa memaksa dependent ikut recompile:
 *   - header class (nama, super, interface, access, signature)
 *   - field non-private (nama + desc + access + signature)
 *   - method non-private (nama + desc + access + signature + exceptions)
 *   - anotasi @kotlin.Metadata (RAW) - memuat deklarasi level-Kotlin (nullability, variance,
 *     default-arg, declaration set, internal) yang hilang dari bytecode.
 *
 * Body method & anggota private SENGAJA tidak di-hash: mengedit body tak mengubah ABI, jadi
 * dependent tak perlu recompile.
 *
 * Fungsi/properti `inline` membakar body-nya ke bytecode PEMANGGIL, jadi body-nya BAGIAN dari ABI.
 * Bytecode tak menyimpan flag inline, jadi deteksinya lewat @kotlin.Metadata
 * (`org.jetbrains.kotlin:kotlin-metadata-jvm`): ada inline -> hash PENUH file. Alur:
 *   ASM baca @kotlin.Metadata -> Proxy implement kotlin.Metadata -> KotlinClassMetadata.readLenient
 *   -> Attributes.isInline(fungsi/aksesor properti).
 *
 * CATATAN (jangan dihapus): `KotlinClassMetadata` butuh `META-INF/services/
 * kotlin.metadata.internal.extensions.MetadataExtensions` dari JAR-nya (ServiceLoader). D8 TIDAK
 * membawa entri META-INF - jadi bila KotlinAbi pernah di-dex ke dex-zip, resource itu wajib
 * disertakan (seperti ecj.dex.zip menyertakan messages.properties). Di host ia jalan in-process,
 * jadi jar `kotlin-metadata-jvm` ada di classpath biasa dan ServiceLoader menemukannya.
 * Nilai anotasi: ASM kirim `mv`/`bv` sbg int[] LEWAT visit() (bukan visitArray), sedangkan
 * `d1`/`d2` per-elemen LEWAT visitArray - dua-duanya harus ditangani, dan `k`/`xi` datang sbg
 * Integer (bukan String) sehingga visit() tak boleh memfilter tipe.
 */
public final class KotlinAbi {

    private KotlinAbi() {}

    /** Digest hex stabil dari ABI [classBytes]. */
    public static String snapshot(byte[] classBytes) {
        try {
            // Inline dulu: body fungsi/properti `inline` DIBEKUKAN ke bytecode pemanggil, jadi
            // body-nya BAGIAN dari ABI. Deteksinya butuh parse @kotlin.Metadata (bytecode tak
            // menyimpan flag inline). Ada inline -> hash PENUH file (konservatif, ala CodeAssist).
            if (hasInlineDeclarations(classBytes)) return hashFull(classBytes);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            new ClassReader(classBytes).accept(new AbiVisitor(md),
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return hex(md);
        } catch (Throwable t) {
            // Bytecode/metadata tak terbaca -> konservatif: hash penuh isi (selalu memaksa recompile).
            return hashFull(classBytes);
        }
    }

    /** True bila @kotlin.Metadata mendeklarasikan fungsi/properti `inline` (body-nya ikut ABI). */
    static boolean hasInlineDeclarations(byte[] classBytes) {
        final kotlin.Metadata meta = extractMetadata(classBytes);
        if (meta == null) return false; // kelas Java / tanpa metadata -> tak ada body yg dibekukan
        KotlinClassMetadata md;
        try { md = KotlinClassMetadata.readLenient(meta); } catch (Throwable t) { return false; }
        KmDeclarationContainer c;
        if (md instanceof KotlinClassMetadata.Class) c = ((KotlinClassMetadata.Class) md).getKmClass();
        else if (md instanceof KotlinClassMetadata.FileFacade) c = ((KotlinClassMetadata.FileFacade) md).getKmPackage();
        else if (md instanceof KotlinClassMetadata.MultiFileClassPart) c = ((KotlinClassMetadata.MultiFileClassPart) md).getKmPackage();
        else return false; // SyntheticClass / Unknown: tak ada deklarasi inline yg bisa dibekukan
        for (KmFunction f : c.getFunctions()) if (Attributes.isInline(f)) return true;
        for (KmProperty p : c.getProperties()) {
            if (Attributes.isInline(p.getGetter())) return true;
            if (p.getSetter() != null && Attributes.isInline(p.getSetter())) return true;
        }
        return false;
    }

    /**
     * Ekstrak anotasi @kotlin.Metadata jadi instance [kotlin.Metadata].
     * Java tak bisa `new kotlin.Metadata(...)` (annotation class), jadi dibangun lewat Proxy:
     * anotasi = interface, dan readLenient hanya memanggil method accessor-nya.
     */
    static kotlin.Metadata extractMetadata(byte[] classBytes) {
        final Map<String, Object> vals = new java.util.HashMap<String, Object>();
        try {
            new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public org.objectweb.asm.AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    if (!"Lkotlin/Metadata;".equals(desc)) return null;
                    vals.put("__present", Boolean.TRUE);
                    return new org.objectweb.asm.AnnotationVisitor(Opcodes.ASM9) {
                        @Override public void visit(String name, Object value) {
                            // ASM bisa kirim int[] (mv/bv), Integer (k/xi), atau String (xs/pn).
                            if (value != null) vals.put(name, value);
                        }
                        @Override public org.objectweb.asm.AnnotationVisitor visitArray(final String name) {
                            final List<Object> arr = new ArrayList<Object>();
                            vals.put(name, arr);
                            return new org.objectweb.asm.AnnotationVisitor(Opcodes.ASM9) {
                                @Override public void visit(String n, Object value) { if (value != null) arr.add(value); }
                                @Override public void visitEnd() {
                                    // "mv" = int[] (versi metadata). ASM kirim per-elemen Integer.
                                    if ("mv".equals(name) || "bv".equals(name)) {
                                        int[] iv = new int[arr.size()];
                                        for (int i = 0; i < iv.length; i++) iv[i] = num(arr.get(i), 0);
                                        vals.put(name, iv);
                                    }
                                }
                            };
                        }
                    };
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (Throwable t) { return null; }
        if (vals.get("__present") == null) return null;

        // Normalisasi ke tipe yang diharapkan accessor kotlin.Metadata.
        int kind = num(vals.get("k"), 1);
        int[] mv = vals.get("mv") instanceof int[] ? (int[]) vals.get("mv") : new int[0];
        String[] d1 = strArr(vals.get("d1"));
        String[] d2 = strArr(vals.get("d2"));
        int xi = num(vals.get("xi"), 0);
        String xs = str(vals.get("xs"));
        String pn = str(vals.get("pn"));
        final Map<String, Object> p = new java.util.HashMap<String, Object>();
        int[] bv = vals.get("bv") instanceof int[] ? (int[]) vals.get("bv") : new int[0];
        p.put("k", kind); p.put("mv", mv); p.put("d1", d1); p.put("d2", d2);
        p.put("bv", bv); p.put("xi", xi); p.put("xs", xs); p.put("pn", pn);
        try {
            return (kotlin.Metadata) java.lang.reflect.Proxy.newProxyInstance(
                    KotlinAbi.class.getClassLoader(), new Class<?>[]{kotlin.Metadata.class},
                    new java.lang.reflect.InvocationHandler() {
                        @Override public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] a) {
                            String n = m.getName();
                            // accessor kotlin.Metadata bernama pendek: k(), mv(), d1(), d2(), xi(), xs(), pn(), bv()
                            if (p.containsKey(n)) return p.get(n);
                            if ("annotationType".equals(n) || "annotationType".equals(n)) return kotlin.Metadata.class;
                            if (n.startsWith("get")) n = Character.toLowerCase(n.charAt(3)) + n.substring(4);
                            if (p.containsKey(n)) return p.get(n);
                            if ("toString".equals(n)) return "@kotlin.Metadata";
                            if ("hashCode".equals(n)) return 0;
                            if ("equals".equals(n)) return proxy == (a == null ? null : a[0]);
                            return m.getReturnType().isPrimitive() ? 0 : "";
                        }
                    });
        } catch (Throwable t) { return null; }
    }

    private static int num(Object o, int def) { return o instanceof Integer ? (Integer) o : def; }
    private static String str(Object o) { return o instanceof String ? (String) o : ""; }
    private static String[] strArr(Object o) {
        if (o instanceof String[]) return (String[]) o;
        if (o instanceof List) {
            List<?> l = (List<?>) o;
            String[] r = new String[l.size()];
            for (int i = 0; i < r.length; i++) r[i] = str(l.get(i));
            return r;
        }
        return new String[0];
    }

    private static String hashFull(byte[] b) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(b);
            return hex(md);
        } catch (Exception e) {
            return "!" + b.length;
        }
    }

    private static String hex(MessageDigest md) {
        byte[] d = md.digest();
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 16; i++) sb.append(String.format("%02x", d[i] & 0xFF));
        return sb.toString();
    }

    private static void put(MessageDigest md, String s) {
        if (s == null) { md.update((byte) '-'); return; }
        md.update(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        md.update((byte) 0);
    }

    private static final class AbiVisitor extends ClassVisitor {
        private final MessageDigest md;

        AbiVisitor(MessageDigest md) {
            super(Opcodes.ASM9);
            this.md = md;
        }

        @Override public void visit(int version, int access, String name, String signature,
                                    String superName, String[] interfaces) {
            // version TIDAK di-hash: bump class-file version tak mengubah ABI.
            put(md, "C"); put(md, name); put(md, signature); put(md, superName);
            put(md, String.valueOf(access & MASK_CLASS));
            if (interfaces != null) {
                String[] sorted = interfaces.clone();
                java.util.Arrays.sort(sorted);
                for (String itf : sorted) put(md, itf);
            }
        }

        @Override public org.objectweb.asm.AnnotationVisitor visitAnnotation(String desc, boolean visible) {
            if (!"Lkotlin/Metadata;".equals(desc)) return null;
            put(md, "M"); put(md, desc);
            // Hash RAW isi @Metadata: deklarasi Kotlin-level ada di sini, body method tidak.
            return new org.objectweb.asm.AnnotationVisitor(Opcodes.ASM9) {
                @Override public void visit(String name, Object value) {
                    put(md, name);
                    if (value instanceof byte[]) put(md, bytesToHex((byte[]) value));
                    else if (value instanceof int[]) put(md, java.util.Arrays.toString((int[]) value));
                    else put(md, String.valueOf(value));
                }
                @Override public org.objectweb.asm.AnnotationVisitor visitArray(String name) { put(md, name); return this; }
                @Override public org.objectweb.asm.AnnotationVisitor visitAnnotation(String name, String d) { put(md, name); return this; }
                @Override public void visitEnd() { put(md, "/M"); }
            };
        }

        @Override public FieldVisitor visitField(int access, String name, String desc, String signature, Object value) {
            if ((access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC)) != 0) return null; // surface only
            put(md, "F"); put(md, name); put(md, desc); put(md, signature);
            put(md, String.valueOf(access & MASK_MEMBER));
            if (value != null) put(md, String.valueOf(value)); // konstanta compile-time = bagian ABI
            return null;
        }

        @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
            if ((access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC)) != 0) return null; // surface only
            put(md, "m"); put(md, name); put(md, desc); put(md, signature);
            put(md, String.valueOf(access & MASK_MEMBER));
            if (exceptions != null) {
                String[] sorted = exceptions.clone();
                java.util.Arrays.sort(sorted);
                for (String e : sorted) put(md, e);
            }
            return null; // SKIP_CODE: body tidak masuk ABI
        }
    }

    // Access bit yang mengubah ABI bagi dependent.
    private static final int MASK_MEMBER =
            Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL |
            Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_STRICT |
            Opcodes.ACC_VARARGS | Opcodes.ACC_INTERFACE | Opcodes.ACC_ENUM;
    private static final int MASK_CLASS = MASK_MEMBER | Opcodes.ACC_ANNOTATION;

    private static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    // ---- self-check ----
    // javac -cp asm-9.7.jar KotlinAbi.java && java -ea -cp .:asm-9.7.jar KotlinAbi
    public static void main(String[] args) throws Exception {
        if (!snapshot(emit("Ping")).equals(snapshot(emit("Ping"))))
            throw new AssertionError("deterministik gagal");
        if (snapshot(emit("Ping")).equals(snapshot(emit("Pong"))))
            throw new AssertionError("nama method tak masuk ABI");
        if (!snapshot(emit("Ping")).equals(snapshot(emitPrivate("Ping"))))
            throw new AssertionError("private ikut ABI");
        if (!snapshot(emit("Ping")).equals(snapshot(emit("Ping", 99))))
            throw new AssertionError("body ikut ABI");
        // Kelas TANPA @kotlin.Metadata (Java/ASM-buatan) -> bukan inline -> surface-hash.
        if (hasInlineDeclarations(emit("Ping")))
            throw new AssertionError("kelas tanpa metadata dianggap inline");

        // Opsional: bila argumen diberi file .class Kotlin, cek jalur metadata penuh
        // (extractMetadata -> readLenient -> isInline) TIDAK melempar.
        //   java KotlinAbi <file.class> [<file-inline.class>]
        // Argumen kedua (bila diberi) HARUS kelas dengan fungsi inline -> hasInlineDeclarations true.
        if (args.length > 0) {
            byte[] k = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(args[0]));
            snapshot(k);   // tak boleh melempar
            System.out.println("metadata OK: " + args[0] + " inline=" + hasInlineDeclarations(k));
        }
        if (args.length > 1) {
            byte[] k2 = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(args[1]));
            if (!hasInlineDeclarations(k2))
                throw new AssertionError("kelas inline tak terdeteksi: " + args[1]);
            System.out.println("inline terdeteksi: " + args[1]);
        }
        System.out.println("KotlinAbi self-check PASS");
    }

    private static byte[] emit(String methodName) { return emit(methodName, 42); }

    private static byte[] emit(String methodName, int ret) {
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "T", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, "()I", null, null);
        mv.visitCode();
        mv.visitIntInsn(Opcodes.BIPUSH, ret);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] emitPrivate(String methodName) {
        org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "T", null, "java/lang/Object", null);
        cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, "()I", null, null).visitCode();
        cw.visitMethod(Opcodes.ACC_PRIVATE, "hidden", "()V", null, null).visitCode();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
