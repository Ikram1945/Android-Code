package com.ikram.apkbuild.codegen

/**
 * Snippet + generate code (fitur Q1 riset) — [MARKER: SNIPPET-GEN-V1]
 *
 * Mesin TEKS murni: String masuk -> String keluar, tanpa satu pun referensi ke
 * kelas proyek / Android. Karena itu aman utk aturan kompilasi Kotlin-sebelum-
 * Java dan gampang diuji. Sisi Java (EditorActivity) yang mengurus dialog,
 * kursor Sora, dan penyisipan; semua keputusan isi ada di sini.
 *
 * SNIPPET: badan ditulis dengan penanda «placeholder» — placeholder PERTAMA
 * adalah yang utama (dipilih/seleksi oleh editor sesudah disisipkan). Fungsi
 * snippetText() mengembalikan teks bersih (penanda dibuang, baris lanjutan
 * diberi indent baris kursor); snippetSelection() mengembalikan rentang
 * [start, end) placeholder utama di dalam teks bersih yang sama.
 *
 * GENERATE (Java): Getter / Setter / Getter+Setter / Constructor / toString
 * dari field yang terdeteksi di sumber aktif. Deteksi memakai regex per baris
 * — v1 sengaja sederhana: deklarasi satu field per baris, tanpa method.
 * Kotlin: field = properti val/var; generate hanya toString (getter/setter &
 * constructor memang bukan idiom Kotlin).
 */
object CodeGen {

    // ---------------- Snippet ----------------

    private val SNIPPETS_JAVA: List<Pair<String, String>> = listOf(
        "main (psvm)" to "public static void main(String[] args) {\n    «»\n}",
        "for" to "for (int i = 0; i < «10»; i++) {\n    \n}",
        "for-each" to "for («String» item : items) {\n    \n}",
        "if" to "if («condition») {\n    \n}",
        "if-else" to "if («condition») {\n    \n} else {\n    \n}",
        "while" to "while («condition») {\n    \n}",
        "try-catch" to "try {\n    «»\n} catch (Exception e) {\n    e.printStackTrace();\n}",
        "class" to "public class «Nama» {\n    \n}",
        "method" to "public void «namaMethod»() {\n    \n}",
        "sout" to "System.out.println(«teks»);",
        "Log.d" to "Log.d(\"TAG\", \"«pesan»\");",
        "Toast" to "Toast.makeText(this, \"«pesan»\", Toast.LENGTH_SHORT).show();",
        "Intent" to "Intent intent = new Intent(this, «Tujuan».class);\nstartActivity(intent);",
        "onCreate" to "@Override\nprotected void onCreate(Bundle savedInstanceState) {\n    super.onCreate(savedInstanceState);\n    «»\n}"
    )

    private val SNIPPETS_KOTLIN: List<Pair<String, String>> = listOf(
        "fun" to "fun «nama»() {\n    \n}",
        "main" to "fun main() {\n    «»\n}",
        "for" to "for (i in 0 until «10») {\n    \n}",
        "for-each" to "«list».forEach { item ->\n    \n}",
        "if" to "if («kondisi») {\n    \n}",
        "when" to "when («nilai») {\n    \n    else -> \n}",
        "try-catch" to "try {\n    «»\n} catch (e: Exception) {\n    e.printStackTrace()\n}",
        "class" to "class «Nama» {\n    \n}",
        "data class" to "data class «Nama»(val id: Int)",
        "object" to "object «Nama» {\n    \n}",
        "val" to "val «nama» = ",
        "Log.d" to "Log.d(\"TAG\", \"«pesan»\")",
        "Toast" to "Toast.makeText(this, \"«pesan»\", Toast.LENGTH_SHORT).show()",
        "onCreate" to "override fun onCreate(savedInstanceState: Bundle?) {\n    super.onCreate(savedInstanceState)\n    «»\n}"
    )

    private fun snippets(kotlin: Boolean) = if (kotlin) SNIPPETS_KOTLIN else SNIPPETS_JAVA

    @JvmStatic
    fun snippetLabels(kotlin: Boolean): Array<String> =
        snippets(kotlin).map { it.first }.toTypedArray()

    @JvmStatic
    fun snippetText(kotlin: Boolean, index: Int, indent: String): String =
        expand(snippets(kotlin)[index].second, indent).first

    /** Rentang [start, end) placeholder utama di snippetText() utk argumen yang sama; [-1,-1] bila tak ada. */
    @JvmStatic
    fun snippetSelection(kotlin: Boolean, index: Int, indent: String): IntArray =
        expand(snippets(kotlin)[index].second, indent).second

    /** Terapkan indent ke baris lanjutan, cari placeholder pertama, buang penandanya. */
    private fun expand(body: String, indent: String): Pair<String, IntArray> {
        val sb = StringBuilder()
        body.split("\n").forEachIndexed { i, ln ->
            if (i > 0) sb.append('\n').append(indent)
            sb.append(ln)
        }
        var text = sb.toString()
        val open = text.indexOf('«')
        if (open < 0) return text to intArrayOf(-1, -1)
        val close = text.indexOf('»', open)
        if (close < 0) return text.replace("«", "").replace("»", "") to intArrayOf(-1, -1)
        val selStart = open
        val selEnd = close - 1
        text = text.removeRange(close, close + 1).removeRange(open, open + 1)
        return text to intArrayOf(selStart, selEnd)
    }

    // ---------------- Deteksi field ----------------

    private data class Field(val type: String, val name: String, val statik: Boolean, val final: Boolean)

    private val JAVA_FIELD = Regex(
        """^\s*(?:(?:public|private|protected|static|final|transient|volatile)\s+)*([A-Za-z_$][\w$<>\[\],.?]*)\s+([A-Za-z_$][\w$]*)\s*(?:=[^;]*)?;\s*$""")

    private val KT_PROP = Regex(
        """^\s*(?:(?:private|internal|protected|public|lateinit|override)\s+)*(?:val|var)\s+([A-Za-z_]\w*)\s*:\s*([A-Za-z_][\w<>\[\],.? ]*?)\s*(?:=.*)?$""")

    private val SKIP_START = listOf("return", "if", "for", "while", "switch", "catch",
        "import", "package", "throw", "case", "else", "do", "new", "this", "super")

    private fun detectFields(source: String, kotlin: Boolean): List<Field> {
        val out = mutableListOf<Field>()
        for (raw in source.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("//") || line.startsWith("*")) continue
            if (kotlin) {
                val m = KT_PROP.find(raw) ?: continue
                out += Field(m.groupValues[2].trim(), m.groupValues[1], statik = false, final = false)
            } else {
                if (line.contains('(')) continue
                if (SKIP_START.any { line == it || line.startsWith("$it ") || line.startsWith("$it;") }) continue
                val m = JAVA_FIELD.find(raw) ?: continue
                val type = m.groupValues[1].trim()
                if (type == "class" || type == "void") continue
                out += Field(type, m.groupValues[2],
                    statik = Regex("""\bstatic\b""").containsMatchIn(line),
                    final = Regex("""\bfinal\b""").containsMatchIn(line))
            }
        }
        return out
    }

    /** Ringkasan field utk dialog: "tipe nama", satu per field terdeteksi. */
    @JvmStatic
    fun fieldSummary(source: String, kotlin: Boolean): Array<String> =
        detectFields(source, kotlin).map { "${it.type} ${it.name}" }.toTypedArray()

    // ---------------- Generate ----------------

    const val KIND_GETTER = 0
    const val KIND_SETTER = 1
    const val KIND_BOTH = 2
    const val KIND_CTOR = 3
    const val KIND_TOSTRING = 4

    @JvmStatic
    fun generateLabels(kotlin: Boolean): Array<String> =
        if (kotlin) arrayOf("toString()")
        else arrayOf("Getter", "Setter", "Getter + Setter", "Constructor", "toString()")

    @JvmStatic
    fun generateKinds(kotlin: Boolean): IntArray =
        if (kotlin) intArrayOf(KIND_TOSTRING)
        else intArrayOf(KIND_GETTER, KIND_SETTER, KIND_BOTH, KIND_CTOR, KIND_TOSTRING)

    private fun className(source: String): String =
        Regex("""\bclass\s+([A-Za-z_$][\w$]*)""").find(source)?.groupValues?.get(1) ?: ""

    private fun cap(s: String): String = s.replaceFirstChar { it.uppercase() }

    /** Hasilkan blok kode (indent 4 spasi, tanpa newline di awal/akhir); "" bila tak bisa. */
    @JvmStatic
    fun generate(source: String, kotlin: Boolean, kind: Int): String {
        val fields = detectFields(source, kotlin)
        if (fields.isEmpty()) return ""
        val cls = className(source)
        return when (kind) {
            KIND_GETTER -> if (kotlin) "" else fields.joinToString("\n\n") { getter(it) }
            KIND_SETTER -> if (kotlin) "" else fields.filter { !it.final }
                .joinToString("\n\n") { setter(it) }
            KIND_BOTH -> if (kotlin) "" else fields.joinToString("\n\n") { f ->
                if (f.final) getter(f) else getter(f) + "\n\n" + setter(f)
            }
            KIND_CTOR -> {
                if (kotlin || cls.isEmpty()) ""
                else {
                    val inst = fields.filter { !it.statik }
                    if (inst.isEmpty()) ""
                    else {
                        val params = inst.joinToString(", ") { "${it.type} ${it.name}" }
                        val assigns = inst.joinToString("\n") { "        this.${it.name} = ${it.name};" }
                        "    public $cls($params) {\n$assigns\n    }"
                    }
                }
            }
            KIND_TOSTRING -> {
                val inst = fields.filter { !it.statik }
                if (cls.isEmpty() || inst.isEmpty()) ""
                else if (kotlin) {
                    val parts = inst.joinToString(", ") { "${it.name}=" + "\$" + it.name }
                    "    override fun toString(): String {\n        return \"$cls($parts)\"\n    }"
                } else {
                    val sb = StringBuilder()
                    sb.append("    @Override\n    public String toString() {\n        return \"$cls{\" +\n")
                    inst.forEachIndexed { i, f ->
                        val prefix = if (i == 0) "" else ", "
                        sb.append("                \"$prefix${f.name}=\" + ${f.name}")
                        if (i < inst.size - 1) sb.append(" +\n") else sb.append(" +\n                '}';\n    }")
                    }
                    sb.toString()
                }
            }
            else -> ""
        }
    }

    private fun getter(f: Field): String {
        val prefix = if (f.type == "boolean") "is" else "get"
        return "    public ${f.type} $prefix${cap(f.name)}() {\n        return ${f.name};\n    }"
    }

    private fun setter(f: Field): String =
        "    public void set${cap(f.name)}(${f.type} ${f.name}) {\n        this.${f.name} = ${f.name};\n    }"

    /** Offset sisip anggota kelas baru: tepat sebelum '}' terakhir di file (penutup kelas). */
    @JvmStatic
    fun classInsertOffset(source: String): Int {
        val i = source.lastIndexOf('}')
        return if (i >= 0) i else source.length
    }
}
