package com.ikram.apkbuild

import android.os.Bundle
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.completion.SimpleCompletionItem
import io.github.rosemoe.sora.lang.format.Formatter
import io.github.rosemoe.sora.lang.smartEnter.NewlineHandler
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.SymbolPairMatch
import java.io.File

/**
 * LSP ringan tahap 1: indeks simbol proyek (class/fungsi/variabel Java &
 * Kotlin) untuk autocomplete di editor sora. Default mati; diaktifkan di
 * Pengaturan. Pewarnaan tetap dari bahasa dasar (TextMate).
 */
object LspLite {
    data class Symbol(val name: String, val kind: String, val file: String)

    @Volatile private var symbols: List<Symbol> = emptyList()
    @Volatile private var indexedRoot: String? = null

    private val keywords = listOf(
        "class", "interface", "object", "fun", "val", "var", "if", "else",
        "when", "for", "while", "return", "import", "package", "public",
        "private", "protected", "static", "void", "int", "boolean", "new",
        "extends", "implements", "override", "null", "true", "false", "this",
        "super", "try", "catch", "finally", "throw", "throws", "final",
        "abstract", "enum", "data", "sealed", "suspend", "lateinit", "companion"
    )

    /** Bangun indeks di latar; aman dipanggil berulang untuk proyek sama. */
    fun indexAsync(projectRoot: File) {
        if (indexedRoot == projectRoot.absolutePath) return
        indexedRoot = projectRoot.absolutePath
        Thread {
            val found = mutableListOf<Symbol>()
            val src = File(projectRoot, "app/src/main")
            src.walkTopDown()
                .onEnter { it.name != "build" }
                .filter { it.isFile && (it.extension == "java" || it.extension == "kt") }
                .take(500)
                .forEach { f ->
                    runCatching {
                        val text = f.readText()
                        collect(text, f.name, found)
                    }
                }
            symbols = found.distinctBy { it.name + it.kind }
        }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    private fun collect(text: String, file: String, out: MutableList<Symbol>) {
        val patterns = listOf(
            Regex("""\b(?:class|interface|object|enum)\s+([A-Z]\w*)""") to "class",
            Regex("""\bfun\s+(?:<[^>]+>\s*)?(?:[\w.]+\.)?(\w+)\s*\(""") to "fun",
            Regex("""\b(?:val|var)\s+(\w+)""") to "var",
            Regex("""(?m)^\s*(?:public|private|protected)\s+(?:static\s+)?(?:final\s+)?[\w<>\[\].]+\s+(\w+)\s*\(""") to "method"
        )
        for ((re, kind) in patterns) {
            for (m in re.findAll(text)) {
                val name = m.groupValues[1]
                if (name.length > 1) out.add(Symbol(name, kind, file))
            }
        }
    }

    @Volatile private var androidSymbols: List<Symbol> = emptyList()
    @Volatile private var androidIndexed = false

    /** Indeks nama class API Android dari android.jar toolchain (sekali, di latar). */
    fun indexAndroidAsync(androidJar: File) {
        if (androidIndexed || !androidJar.isFile) return
        androidIndexed = true
        Thread {
            runCatching {
                val found = mutableListOf<Symbol>()
                java.util.zip.ZipFile(androidJar).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val name = entries.nextElement().name
                        if (!name.endsWith(".class") || name.contains('$')) continue
                        val simple = name.substringAfterLast('/').removeSuffix(".class")
                        val pkg = name.substringBeforeLast('/', "").replace('/', '.')
                        if (simple.length > 1 && simple[0].isUpperCase())
                            found.add(Symbol(simple, "android", pkg))
                    }
                }
                androidSymbols = found.distinctBy { it.name + it.file }
            }
        }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    // Member umum class Android yang paling sering dipakai.
    private val androidMembers = mapOf(
        "Toast" to listOf("makeText", "show", "LENGTH_SHORT", "LENGTH_LONG"),
        "Intent" to listOf("putExtra", "getStringExtra", "setClass", "ACTION_VIEW"),
        "View" to listOf("setOnClickListener", "visibility", "VISIBLE", "GONE"),
        "TextView" to listOf("text", "setText", "textSize"),
        "Button" to listOf("setOnClickListener", "text"),
        "Log" to listOf("d", "e", "w", "i"),
        "Bundle" to listOf("putString", "getString", "putInt", "getInt"),
        "File" to listOf("exists", "isFile", "isDirectory", "listFiles", "mkdirs", "name"),
        "String" to listOf("length", "isEmpty", "contains", "replace", "split", "trim"),
        "List" to listOf("size", "isEmpty", "add", "get", "contains")
    )

    fun complete(prefix: String): List<SimpleCompletionItem> {
        if (prefix.isEmpty()) return emptyList()
        val items = mutableListOf<SimpleCompletionItem>()
        for (s in symbols) {
            if (s.name.startsWith(prefix) && s.name != prefix) {
                items.add(SimpleCompletionItem(s.name, "${s.kind} · ${s.file}",
                    prefix.length, s.name))
            }
            if (items.size >= 50) break
        }
        for (s in androidSymbols) {
            if (s.name.startsWith(prefix) && s.name != prefix) {
                items.add(SimpleCompletionItem(s.name, "android · ${s.file}",
                    prefix.length, s.name))
            }
            if (items.size >= 80) break
        }
        for (k in keywords) {
            if (k.startsWith(prefix) && k != prefix) {
                items.add(SimpleCompletionItem(k, "keyword", prefix.length, k))
            }
        }
        return items
    }

    /** Bungkus bahasa dasar: analisis/pewarnaan dari dasar, completion dari indeks. */
    class LanguageWrapper(private val base: Language) : Language {
        override fun getAnalyzeManager(): AnalyzeManager = base.analyzeManager
        override fun getInterruptionLevel(): Int = base.interruptionLevel
        override fun requireAutoComplete(
            content: ContentReference, position: CharPosition,
            publisher: CompletionPublisher, extraArguments: Bundle
        ) {
            val line = content.getLine(position.line).toString()
            var start = position.column
            while (start > 0 && (line[start - 1].isLetterOrDigit() || line[start - 1] == '_')) start--
            val prefix = line.substring(start, position.column)
            val before = line.substring(0, start).trimEnd()
            val owner = if (before.endsWith(".")) {
                var o = before.length - 2
                while (o >= 0 && (before[o].isLetterOrDigit() || before[o] == '_')) o--
                before.substring(o + 1, before.length - 1)
            } else ""
            val members = androidMembers[owner]
            if (members != null) {
                publisher.addItems(members
                    .filter { it.startsWith(prefix) && it != prefix }
                    .map { SimpleCompletionItem(it, "$owner member", prefix.length, it) })
            } else {
                publisher.addItems(complete(prefix))
            }
            publisher.updateList()
        }
        override fun getIndentAdvance(content: ContentReference, line: Int, column: Int): Int =
            base.getIndentAdvance(content, line, column)
        override fun useTab(): Boolean = base.useTab()
        override fun getFormatter(): Formatter = base.formatter
        override fun getSymbolPairs(): SymbolPairMatch = base.symbolPairs
        override fun getNewlineHandlers(): Array<out NewlineHandler?>? = base.newlineHandlers
        override fun destroy() = base.destroy()
    }
}

/** Diagnostik dasar tahap 2: kurung seimbang + import proyek yang hilang. */
object LspDiagnostics {
    fun check(text: String, fileName: String, projectRoot: File): List<String> {
        val problems = mutableListOf<String>()
        // Kurung di luar string/komentar sederhana: abaikan isi string.
        val stripped = text
            .replace(Regex("\"\"\"[\\s\\S]*?\"\"\""), "\"\"")
            .replace(Regex("\"(?:\\\\.|[^\"\\\\])*\""), "\"\"")
            .replace(Regex("'(?:\\\\.|[^'\\\\])'"), "''")
            .replace(Regex("//.*"), "")
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
        val stack = mutableListOf<Pair<Char, Int>>()
        val pairs = mapOf(')' to '(', ']' to '[', '}' to '{')
        var line = 1
        for (c in stripped) {
            if (c == '\n') line++
            when (c) {
                '(', '[', '{' -> stack.add(c to line)
                ')', ']', '}' -> {
                    if (stack.isEmpty() || stack.last().first != pairs[c]) {
                        problems.add("$fileName:$line kurung '$c' tidak punya pasangan")
                    } else stack.removeAt(stack.lastIndex)
                }
            }
        }
        for ((c, l) in stack) problems.add("$fileName:$l kurung '$c' belum ditutup")
        // Import class proyek sendiri yang berkasnya tidak ada.
        val pkg = Regex("""(?m)^\s*package\s+([\w.]+)""").find(text)?.groupValues?.get(1)
        if (pkg != null) {
            val rootPkg = pkg.substringBeforeLast('.', pkg)
            for (m in Regex("""(?m)^\s*import\s+([\w.]+)""").findAll(text)) {
                val imp = m.groupValues[1]
                if (!imp.startsWith(rootPkg)) continue
                val rel = imp.replace('.', '/')
                val java = File(projectRoot, "app/src/main/java/$rel.java")
                val kt = File(projectRoot, "app/src/main/java/$rel.kt")
                if (!java.isFile && !kt.isFile) {
                    val ln = text.substring(0, m.range.first).count { it == '\n' } + 1
                    problems.add("$fileName:$ln import tidak ditemukan: $imp")
                }
            }
        }
        return problems.take(20)
    }
}
