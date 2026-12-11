package com.ikram.apkbuild.build

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.Arrays

import kotlin.metadata.isInline
import kotlin.metadata.KmDeclarationContainer
import kotlin.metadata.jvm.KotlinClassMetadata

/**
 * KT-MIG-V1: terjemahan Kotlin dari KotlinAbi.java (murni migrasi, perilaku identik).
 *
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
 *   -> isInline (extension property kotlin.metadata; dari Java: Attributes.isInline).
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
object KotlinAbi {

    /** Digest hex stabil dari ABI [classBytes]. */
    @JvmStatic
    fun snapshot(classBytes: ByteArray): String {
        try {
            // Inline dulu: body fungsi/properti `inline` DIBEKUKAN ke bytecode pemanggil, jadi
            // body-nya BAGIAN dari ABI. Deteksinya butuh parse @kotlin.Metadata (bytecode tak
            // menyimpan flag inline). Ada inline -> hash PENUH file (konservatif, ala CodeAssist).
            if (hasInlineDeclarations(classBytes)) return hashFull(classBytes)
            val md = MessageDigest.getInstance("SHA-256")
            ClassReader(classBytes).accept(AbiVisitor(md),
                    ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            return hex(md)
        } catch (t: Throwable) {
            // Bytecode/metadata tak terbaca -> konservatif: hash penuh isi (selalu memaksa recompile).
            return hashFull(classBytes)
        }
    }

    /** True bila @kotlin.Metadata mendeklarasikan fungsi/properti `inline` (body-nya ikut ABI). */
    private fun hasInlineDeclarations(classBytes: ByteArray): Boolean {
        val meta = extractMetadata(classBytes)
                ?: return false // kelas Java / tanpa metadata -> tak ada body yg dibekukan
        val md: KotlinClassMetadata
        try {
            md = KotlinClassMetadata.readLenient(meta)
        } catch (t: Throwable) {
            return false
        }
        val c: KmDeclarationContainer = when (md) {
            is KotlinClassMetadata.Class -> md.kmClass
            is KotlinClassMetadata.FileFacade -> md.kmPackage
            is KotlinClassMetadata.MultiFileClassPart -> md.kmPackage
            else -> return false // SyntheticClass / Unknown: tak ada deklarasi inline yg bisa dibekukan
        }
        for (f in c.functions) if (f.isInline) return true
        for (p in c.properties) {
            if (p.getter.isInline) return true
            val setter = p.setter
            if (setter != null && setter.isInline) return true
        }
        return false
    }

    /**
     * Ekstrak anotasi @kotlin.Metadata jadi instance [kotlin.Metadata].
     * Java tak bisa `new kotlin.Metadata(...)` (annotation class), jadi dibangun lewat Proxy:
     * anotasi = interface, dan readLenient hanya memanggil method accessor-nya.
     */
    private fun extractMetadata(classBytes: ByteArray): Metadata? {
        val vals = HashMap<String?, Any?>()
        try {
            ClassReader(classBytes).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(desc: String?, visible: Boolean): AnnotationVisitor? {
                    if ("Lkotlin/Metadata;" != desc) return null
                    vals["__present"] = true
                    return object : AnnotationVisitor(Opcodes.ASM9) {
                        override fun visit(name: String?, value: Any?) {
                            // ASM bisa kirim int[] (mv/bv), Integer (k/xi), atau String (xs/pn).
                            if (value != null) vals[name] = value
                        }

                        override fun visitArray(name: String?): AnnotationVisitor {
                            val arr = ArrayList<Any?>()
                            vals[name] = arr
                            return object : AnnotationVisitor(Opcodes.ASM9) {
                                override fun visit(n: String?, value: Any?) {
                                    if (value != null) arr.add(value)
                                }

                                override fun visitEnd() {
                                    // "mv" = int[] (versi metadata). ASM kirim per-elemen Integer.
                                    if ("mv" == name || "bv" == name) {
                                        val iv = IntArray(arr.size)
                                        for (i in iv.indices) iv[i] = num(arr[i], 0)
                                        vals[name] = iv
                                    }
                                }
                            }
                        }
                    }
                }
            }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        } catch (t: Throwable) {
            return null
        }
        if (vals["__present"] == null) return null

        // Normalisasi ke tipe yang diharapkan accessor kotlin.Metadata.
        val kind = num(vals["k"], 1)
        val mv = vals["mv"] as? IntArray ?: IntArray(0)
        val d1 = strArr(vals["d1"])
        val d2 = strArr(vals["d2"])
        val xi = num(vals["xi"], 0)
        val xs = str(vals["xs"])
        val pn = str(vals["pn"])
        val p = HashMap<String, Any?>()
        val bv = vals["bv"] as? IntArray ?: IntArray(0)
        p["k"] = kind; p["mv"] = mv; p["d1"] = d1; p["d2"] = d2
        p["bv"] = bv; p["xi"] = xi; p["xs"] = xs; p["pn"] = pn
        try {
            return Proxy.newProxyInstance(
                    KotlinAbi::class.java.classLoader, arrayOf<Class<*>>(Metadata::class.java),
                    object : InvocationHandler {
                        override fun invoke(proxy: Any?, m: Method, a: Array<out Any?>?): Any? {
                            var n = m.name
                            // accessor kotlin.Metadata bernama pendek: k(), mv(), d1(), d2(), xi(), xs(), pn(), bv()
                            if (p.containsKey(n)) return p[n]
                            if ("annotationType" == n || "annotationType" == n) return Metadata::class.java
                            if (n.startsWith("get")) n = Character.toLowerCase(n[3]).toString() + n.substring(4)
                            if (p.containsKey(n)) return p[n]
                            if ("toString" == n) return "@kotlin.Metadata"
                            if ("hashCode" == n) return 0
                            if ("equals" == n) return proxy === a?.get(0)
                            return if (m.returnType.isPrimitive) 0 else ""
                        }
                    }) as Metadata
        } catch (t: Throwable) {
            return null
        }
    }

    private fun num(o: Any?, def: Int): Int = if (o is Int) o else def

    private fun str(o: Any?): String = if (o is String) o else ""

    private fun strArr(o: Any?): Array<String> {
        if (o is Array<*>) {
            val r = Array(o.size) { "" }
            for (i in r.indices) r[i] = str(o[i])
            return r
        }
        if (o is List<*>) {
            val r = Array(o.size) { "" }
            for (i in r.indices) r[i] = str(o[i])
            return r
        }
        return emptyArray()
    }

    private fun hashFull(b: ByteArray): String {
        try {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(b)
            return hex(md)
        } catch (e: Exception) {
            return "!" + b.size
        }
    }

    private fun hex(md: MessageDigest): String {
        val d = md.digest()
        val sb = StringBuilder(32)
        for (i in 0 until 16) sb.append(String.format("%02x", d[i].toInt() and 0xFF))
        return sb.toString()
    }

    private fun put(md: MessageDigest, s: String?) {
        if (s == null) {
            md.update('-'.code.toByte())
            return
        }
        md.update(s.toByteArray(StandardCharsets.UTF_8))
        md.update(0.toByte())
    }

    private class AbiVisitor(private val md: MessageDigest) : ClassVisitor(Opcodes.ASM9) {

        override fun visit(version: Int, access: Int, name: String?, signature: String?,
                           superName: String?, interfaces: Array<String>?) {
            // version TIDAK di-hash: bump class-file version tak mengubah ABI.
            put(md, "C"); put(md, name); put(md, signature); put(md, superName)
            put(md, (access and MASK_CLASS).toString())
            if (interfaces != null) {
                val sorted = interfaces.clone()
                Arrays.sort(sorted)
                for (itf in sorted) put(md, itf)
            }
        }

        override fun visitAnnotation(desc: String?, visible: Boolean): AnnotationVisitor? {
            if ("Lkotlin/Metadata;" != desc) return null
            put(md, "M"); put(md, desc)
            // Hash RAW isi @Metadata: deklarasi Kotlin-level ada di sini, body method tidak.
            return object : AnnotationVisitor(Opcodes.ASM9) {
                override fun visit(name: String?, value: Any?) {
                    put(md, name)
                    when (value) {
                        is ByteArray -> put(md, bytesToHex(value))
                        is IntArray -> put(md, Arrays.toString(value))
                        else -> put(md, value.toString())
                    }
                }

                override fun visitArray(name: String?): AnnotationVisitor {
                    put(md, name)
                    return this
                }

                override fun visitAnnotation(name: String?, d: String?): AnnotationVisitor {
                    put(md, name)
                    return this
                }

                override fun visitEnd() {
                    put(md, "/M")
                }
            }
        }

        override fun visitField(access: Int, name: String?, desc: String?, signature: String?,
                                value: Any?): FieldVisitor? {
            if (access and (Opcodes.ACC_PRIVATE or Opcodes.ACC_SYNTHETIC) != 0) return null // surface only
            put(md, "F"); put(md, name); put(md, desc); put(md, signature)
            put(md, (access and MASK_MEMBER).toString())
            if (value != null) put(md, value.toString()) // konstanta compile-time = bagian ABI
            return null
        }

        override fun visitMethod(access: Int, name: String?, desc: String?, signature: String?,
                                 exceptions: Array<String>?): MethodVisitor? {
            if (access and (Opcodes.ACC_PRIVATE or Opcodes.ACC_SYNTHETIC) != 0) return null // surface only
            put(md, "m"); put(md, name); put(md, desc); put(md, signature)
            put(md, (access and MASK_MEMBER).toString())
            if (exceptions != null) {
                val sorted = exceptions.clone()
                Arrays.sort(sorted)
                for (e in sorted) put(md, e)
            }
            return null // SKIP_CODE: body tidak masuk ABI
        }
    }

    // Access bit yang mengubah ABI bagi dependent.
    private val MASK_MEMBER =
            Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL or
                    Opcodes.ACC_ABSTRACT or Opcodes.ACC_NATIVE or Opcodes.ACC_SYNCHRONIZED or Opcodes.ACC_STRICT or
                    Opcodes.ACC_VARARGS or Opcodes.ACC_INTERFACE or Opcodes.ACC_ENUM
    private val MASK_CLASS = MASK_MEMBER or Opcodes.ACC_ANNOTATION

    private fun bytesToHex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append(String.format("%02x", x.toInt() and 0xFF))
        return sb.toString()
    }

    // ---- self-check ----
    // kotlinc KotlinAbi.kt && java -cp .:... com.ikram.apkbuild.build.KotlinAbi
    @JvmStatic
    fun main(args: Array<String>) {
        if (snapshot(emit("Ping")) != snapshot(emit("Ping")))
            throw AssertionError("deterministik gagal")
        if (snapshot(emit("Ping")) == snapshot(emit("Pong")))
            throw AssertionError("nama method tak masuk ABI")
        if (snapshot(emit("Ping")) != snapshot(emitPrivate("Ping")))
            throw AssertionError("private ikut ABI")
        if (snapshot(emit("Ping")) != snapshot(emit("Ping", 99)))
            throw AssertionError("body ikut ABI")
        // Kelas TANPA @kotlin.Metadata (Java/ASM-buatan) -> bukan inline -> surface-hash.
        if (hasInlineDeclarations(emit("Ping")))
            throw AssertionError("kelas tanpa metadata dianggap inline")

        // Opsional: bila argumen diberi file .class Kotlin, cek jalur metadata penuh
        // (extractMetadata -> readLenient -> isInline) TIDAK melempar.
        //   java KotlinAbi <file.class> [<file-inline.class>]
        // Argumen kedua (bila diberi) HARUS kelas dengan fungsi inline -> hasInlineDeclarations true.
        if (args.isNotEmpty()) {
            val k = Files.readAllBytes(Paths.get(args[0]))
            snapshot(k)   // tak boleh melempar
            println("metadata OK: " + args[0] + " inline=" + hasInlineDeclarations(k))
        }
        if (args.size > 1) {
            val k2 = Files.readAllBytes(Paths.get(args[1]))
            if (!hasInlineDeclarations(k2))
                throw AssertionError("kelas inline tak terdeteksi: " + args[1])
            println("inline terdeteksi: " + args[1])
        }
        println("KotlinAbi self-check PASS")
    }

    private fun emit(methodName: String): ByteArray = emit(methodName, 42)

    private fun emit(methodName: String, ret: Int): ByteArray {
        val cw = org.objectweb.asm.ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "T", null, "java/lang/Object", null)
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, "()I", null, null)
        mv.visitCode()
        mv.visitIntInsn(Opcodes.BIPUSH, ret)
        mv.visitInsn(Opcodes.IRETURN)
        mv.visitMaxs(1, 1)
        mv.visitEnd()
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun emitPrivate(methodName: String): ByteArray {
        val cw = org.objectweb.asm.ClassWriter(0)
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "T", null, "java/lang/Object", null)
        cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, "()I", null, null).visitCode()
        cw.visitMethod(Opcodes.ACC_PRIVATE, "hidden", "()V", null, null).visitCode()
        cw.visitEnd()
        return cw.toByteArray()
    }
}
