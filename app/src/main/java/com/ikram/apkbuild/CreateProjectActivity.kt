package com.ikram.apkbuild

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Environment
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.File

/**
 * Menu buat proyek: wizard 2 langkah meniru android-acs (AtcWizardDialog).
 * Langkah 1 "Template": cari + chip kategori + daftar kartu template.
 * Langkah 2 "Opsi": ringkasan template terpilih, dasar proyek
 * (nama/paket/lokasi/bahasa), lalu opsi build yang bisa dilipat
 * (SDK, versi, Java, eksekusi compiler, heap, D8, library).
 * Seluruh layout ditulis di Kotlin (tanpa XML), seperti baris template ACS
 * yang juga dibangun dari kode.
 */
class CreateProjectActivity : ThemedActivity() {

    private data class Template(
        val title: String,
        val description: String,
        val category: String, // "android" | "compose"
        val badge: String?,
    )

    private val templates = listOf(
        Template(
            "Empty Activity",
            "Template paling sederhana: satu Activity kosong + layout XML, cocok untuk mulai dari nol.",
            "android", null,
        ),
        Template(
            "Basic Activity",
            "Antarmuka Material standar dengan AppBar dan FloatingActionButton, cocok untuk aplikasi umum.",
            "android", "Material You (M3 + FAB)",
        ),
        Template(
            "Compose Activity",
            "UI deklaratif Jetpack Compose: satu Activity + layar Compose, antarmuka ditulis murni Kotlin.",
            "compose", "Kotlin + M3",
        ),
        Template(
            "Android Native (C++)",
            "Activity Java + kode C++ di app/src/main/cpp lewat JNI. Butuh plugin C++ terpasang (Pengaturan > Plugin).",
            "android", "C++ / JNI",
        ),
    )

    private var selectedTemplate = 0
    private var showingOptions = false
    private val selectedLibs = ArrayList<String>()

    // Warna tema (diisi di onCreate dari ?attr, sama seperti ACS membaca MaterialColors)
    private var ink = 0
    private var muted = 0
    private var hot = 0
    private var onHot = 0
    private var surface = 0
    private var cardBg = 0
    private var outline = 0
    private var primaryContainer = 0

    private lateinit var pageTemplates: LinearLayout
    private lateinit var pageOptions: LinearLayout
    private lateinit var stepTemplates: MaterialButton
    private lateinit var stepOptions: MaterialButton
    private lateinit var templateActions: LinearLayout
    private lateinit var wizardActions: LinearLayout
    private lateinit var selectionTitle: TextView
    private lateinit var nextButton: MaterialButton
    private lateinit var scroll: ScrollView
    private val templateCards = ArrayList<MaterialCardView>()
    private val templateChecks = ArrayList<TextView>()
    private lateinit var templatesEmpty: TextView
    private lateinit var selectedTitle: TextView
    private lateinit var selectedDescription: TextView

    private lateinit var inName: TextInputEditText
    private lateinit var inPackage: TextInputEditText
    private lateinit var inLocation: TextInputEditText
    private lateinit var inVerName: TextInputEditText
    private lateinit var inVerCode: TextInputEditText
    private lateinit var inCompileSdk: TextInputEditText
    private lateinit var inMinSdk: TextInputEditText
    private lateinit var inTargetSdk: TextInputEditText
    private lateinit var rgJava: RadioGroup
    private lateinit var rgJavaExec: RadioGroup
    private lateinit var rgKotlinExec: RadioGroup
    private lateinit var rgKotlinWorker: RadioGroup
    private lateinit var sbKotlinHeap: SeekBar
    private lateinit var sbDexForks: SeekBar
    private lateinit var txtLibStatus: TextView
    private lateinit var buildOptionsBody: LinearLayout
    private lateinit var buildOptionsHeader: MaterialButton

    private val Int.dp: Int
        get() = (this * resources.displayMetrics.density).toInt()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        ink = color(com.google.android.material.R.attr.colorOnSurface)
        muted = color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        hot = color(com.google.android.material.R.attr.colorPrimary)
        onHot = color(com.google.android.material.R.attr.colorOnPrimary)
        surface = color(com.google.android.material.R.attr.colorSurface)
        cardBg = color(com.google.android.material.R.attr.colorSurfaceContainerLow)
        outline = color(com.google.android.material.R.attr.colorOutline)
        primaryContainer = color(com.google.android.material.R.attr.colorPrimaryContainer)
        setContentView(buildRoot())
        selectTemplate(0)
        showTemplatePage()
    }

    private fun color(attr: Int): Int = MaterialColors.getColor(this, attr, 0)

    // ---------- kerangka wizard (dialog_atc_wizard.xml ACS) ----------

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
        }
        // Header: tombol kembali 48dp + judul "Proyek Baru" 18sp bold
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8.dp, 0, 8.dp, 0)
        }
        header.addView(ImageButton(this).apply {
            setImageResource(R.drawable.ic_arrow_back)
            setColorFilter(ink)
            background = selectableBg()
            contentDescription = "Kembali"
            setOnClickListener { if (showingOptions) showTemplatePage() else finish() }
        }, LinearLayout.LayoutParams(48.dp, 48.dp))
        header.addView(label("Proyek Baru", 18f, ink, bold = true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)

        // Baris langkah: Template — Opsi
        val steps = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16.dp, 0, 16.dp, 0)
        }
        stepTemplates = textButton("1. Template") { showTemplatePage() }
        stepOptions = textButton("2. Opsi") { if (showingOptions) Unit }
        steps.addView(stepTemplates, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        steps.addView(View(this).apply { setBackgroundColor(outline) },
            LinearLayout.LayoutParams(20.dp, 1.dp))
        steps.addView(stepOptions, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(steps)

        scroll = ScrollView(this).apply { isFillViewport = true }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp, 0, 16.dp, 16.dp)
        }
        pageTemplates = buildTemplatePage()
        pageOptions = buildOptionsPage()
        container.addView(pageTemplates)
        container.addView(pageOptions)
        scroll.addView(container)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Bilah bawah langkah 1: judul pilihan + Berikutnya
        templateActions = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16.dp, 8.dp, 16.dp, 8.dp)
        }
        selectionTitle = label("", 13f, muted)
        templateActions.addView(selectionTitle,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        nextButton = primaryButton("Berikutnya") { showOptionsPage() }
        templateActions.addView(nextButton)
        root.addView(templateActions)

        // Bilah bawah langkah 2: Sebelumnya (1) + Buat (2)
        wizardActions = LinearLayout(this).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(16.dp, 8.dp, 16.dp, 8.dp)
            visibility = View.GONE
        }
        wizardActions.addView(textButton("Sebelumnya") { showTemplatePage() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginEnd = 12.dp })
        wizardActions.addView(primaryButton("Buat & Buka Proyek") { createProject() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f))
        root.addView(wizardActions)
        return root
    }

    // ---------- langkah 1: template ----------

    private fun buildTemplatePage(): LinearLayout {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val search = input("Cari template", singleLine = true)
        search.box.startIconDrawable = getDrawable(R.drawable.ic_search)
        search.box.isHintEnabled = false
        search.edit.hint = "Cari template"
        page.addView(search.box)

        val chips = ChipGroup(this).apply {
            isSingleLine = true
            isSingleSelection = true
            isSelectionRequired = true
            chipSpacingHorizontal = 4.dp
        }
        val chipAll = filterChip("Semua (${templates.size})")
        val chipAndroid = filterChip("Android")
        val chipCompose = filterChip("Compose")
        chips.addView(chipAll); chips.addView(chipAndroid); chips.addView(chipCompose)
        chips.check(chipAll.id)
        page.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        })

        templates.forEachIndexed { i, t -> page.addView(templateCard(i, t)) }
        templatesEmpty = label("Tidak ada template yang cocok.", 15f, muted).apply {
            gravity = Gravity.CENTER
            setPadding(24.dp, 24.dp, 24.dp, 24.dp)
            visibility = View.GONE
        }
        page.addView(templatesEmpty)

        fun refilter() {
            val q = search.edit.text.toString().trim().lowercase()
            val cat = when (chips.checkedChipId) {
                chipAndroid.id -> "android"
                chipCompose.id -> "compose"
                else -> null
            }
            var visible = 0
            templates.forEachIndexed { i, t ->
                val show = (cat == null || t.category == cat) &&
                    (q.isEmpty() || t.title.lowercase().contains(q) ||
                        t.description.lowercase().contains(q))
                templateCards[i].visibility = if (show) View.VISIBLE else View.GONE
                if (show) visible++
            }
            templatesEmpty.visibility = if (visible == 0) View.VISIBLE else View.GONE
        }
        search.edit.addTextChangedListener(simpleWatcher { refilter() })
        chips.setOnCheckedStateChangeListener { _, _ -> refilter() }
        return page
    }

    /** Baris template ACS: ikon 40x48, judul 15sp bold, deskripsi 13sp maks 3 baris, badge, centang. */
    private fun templateCard(index: Int, t: Template): MaterialCardView {
        val card = MaterialCardView(this).apply {
            radius = 16.dp.toFloat()
            cardElevation = 0f
            strokeWidth = 1.dp
            setCardBackgroundColor(cardBg)
            isClickable = true
            isFocusable = true
            foreground = selectableBg()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = 8.dp }
            setOnClickListener { selectTemplate(index) }
        }
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dp, 12.dp, 12.dp, 12.dp)
        }
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.home_ic_folder)
            setColorFilter(hot)
            setPadding(8.dp, 8.dp, 8.dp, 8.dp)
            background = GradientDrawable().apply {
                cornerRadius = 12.dp.toFloat()
                setColor(primaryContainer)
            }
        }, LinearLayout.LayoutParams(40.dp, 48.dp).apply { marginEnd = 12.dp })

        val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        copy.addView(label(t.title, 15f, ink, bold = true))
        copy.addView(label(t.description, 13f, muted).apply {
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (t.badge != null) copy.addView(label(t.badge, 13f, hot))
        row.addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val check = label("✓", 20f, hot, bold = true).apply {
            gravity = Gravity.CENTER
            visibility = View.INVISIBLE
        }
        templateChecks.add(check)
        row.addView(check, LinearLayout.LayoutParams(32.dp, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(row)
        templateCards.add(card)
        return card
    }

    private fun selectTemplate(index: Int) {
        selectedTemplate = index
        templateCards.forEachIndexed { i, card ->
            card.strokeColor = if (i == index) hot else outline
            card.strokeWidth = if (i == index) 2.dp else 1.dp
            templateChecks[i].visibility = if (i == index) View.VISIBLE else View.INVISIBLE
        }
        if (::selectionTitle.isInitialized) selectionTitle.text = templates[index].title
        if (::selectedTitle.isInitialized) {
            selectedTitle.text = templates[index].title
            selectedDescription.text = templates[index].description
        }
    }

    // ---------- langkah 2: opsi ----------

    private fun buildOptionsPage(): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        // Ringkasan template terpilih + Ganti
        val summary = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dp, 12.dp, 12.dp, 12.dp)
            background = GradientDrawable().apply {
                cornerRadius = 16.dp.toFloat()
                setColor(cardBg)
            }
        }
        val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        selectedTitle = label("", 15f, ink, bold = true)
        selectedDescription = label("", 13f, muted).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        copy.addView(selectedTitle)
        copy.addView(selectedDescription)
        summary.addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        summary.addView(textButton("Ganti") { showTemplatePage() })
        page.addView(summary)

        page.addView(sectionLabel("Dasar proyek"))
        val name = input("Nama folder proyek", singleLine = true)
        inName = name.edit
        inName.hint = "myapp"
        page.addView(name.box)
        val pkg = input("Nama paket", singleLine = true)
        inPackage = pkg.edit
        inPackage.setText("com.ikram.myapp")
        page.addView(pkg.box)
        val loc = input("Lokasi proyek", singleLine = true)
        inLocation = loc.edit
        inLocation.isEnabled = false
        page.addView(loc.box)
        inName.addTextChangedListener(simpleWatcher { refreshLocation() })
        refreshLocation()

        val lang = input("Bahasa", singleLine = true)
        lang.edit.setText("Kotlin / Java (ikut template)")
        lang.edit.isEnabled = false
        page.addView(lang.box)

        // Opsi build (dilipat, seperti ACS)
        buildOptionsHeader = textButton("Opsi build") {
            val open = buildOptionsBody.visibility != View.VISIBLE
            buildOptionsBody.visibility = if (open) View.VISIBLE else View.GONE
            refreshBuildHeader(open)
        }.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = 8.dp }
        }
        page.addView(buildOptionsHeader)
        buildOptionsBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        page.addView(buildOptionsBody)

        val rowVer = LinearLayout(this)
        val verName = input("versionName", singleLine = true)
        inVerName = verName.edit; inVerName.setText("1.0")
        val verCode = input("versionCode", number = true)
        inVerCode = verCode.edit; inVerCode.setText("1")
        rowVer.addView(verName.box, halfParams(marginEnd = true))
        rowVer.addView(verCode.box, halfParams())
        buildOptionsBody.addView(rowVer)

        val rowSdk = LinearLayout(this)
        val compile = input("compileSdk", number = true)
        inCompileSdk = compile.edit; inCompileSdk.setText("36")
        val min = input("minSdk", number = true)
        inMinSdk = min.edit; inMinSdk.setText("26")
        val target = input("targetSdk", number = true)
        inTargetSdk = target.edit; inTargetSdk.setText("34")
        rowSdk.addView(compile.box, thirdParams())
        rowSdk.addView(min.box, thirdParams())
        rowSdk.addView(target.box, thirdParams(last = true))
        buildOptionsBody.addView(rowSdk)

        rgJava = radioRow("Versi Java", listOf("Java 17", "Java 21"), 0)
        rgJavaExec = radioRow("Eksekusi compiler Java",
            listOf("In-Process", "Fork (dalvikvm)"), 0)
        rgKotlinExec = radioRow("Eksekusi compiler Kotlin",
            listOf("In-Process", "Fork (dalvikvm)"), 0)
        rgKotlinWorker = radioRow("Eksekusi compiler Kotlin (worker)",
            listOf("In-Process", "Fork Worker"), 0)
        // Fork Worker ON -> sinkronkan radio Kotlin ke "Fork".
        rgKotlinWorker.setOnCheckedChangeListener { _, id ->
            if (id == 1) rgKotlinExec.check(1)
        }

        buildOptionsBody.addView(label("Heap worker Kotlin", 13f, muted).apply {
            setPadding(0, 12.dp, 0, 0)
        })
        val txtHeap = label(heapLabel(0), 13f, muted)
        buildOptionsBody.addView(txtHeap)
        sbKotlinHeap = SeekBar(this).apply {
            max = 4; progress = 0
            setOnSeekBarChangeListener(seekListener { txtHeap.text = heapLabel(it) })
        }
        buildOptionsBody.addView(sbKotlinHeap)

        buildOptionsBody.addView(label("Max fork merge D8", 13f, muted).apply {
            setPadding(0, 12.dp, 0, 0)
        })
        val txtDex = label("0 (auto, max 3)", 13f, muted)
        buildOptionsBody.addView(txtDex)
        sbDexForks = SeekBar(this).apply {
            max = 8; progress = 0
            setOnSeekBarChangeListener(seekListener {
                txtDex.text = "$it fork" + if (it == 0) " (auto, max 3)" else ""
            })
        }
        buildOptionsBody.addView(sbDexForks)

        buildOptionsBody.addView(label("Library (dependency)", 13f, muted).apply {
            setPadding(0, 12.dp, 0, 4.dp)
        })
        buildOptionsBody.addView(MaterialButton(this).apply {
            text = "+ Tambah Library"
            isAllCaps = false
            setOnClickListener { showLibraryDialog() }
        })
        txtLibStatus = label("Belum ada library", 13f, muted).apply {
            setPadding(4.dp, 4.dp, 4.dp, 4.dp)
        }
        buildOptionsBody.addView(txtLibStatus)
        refreshBuildHeader(false)
        return page
    }

    private fun refreshBuildHeader(open: Boolean) {
        buildOptionsHeader.text =
            "Opsi build · SDK ${inCompileSdk.text}/${inMinSdk.text}/${inTargetSdk.text} " +
                if (open) "▾" else "▸"
    }

    private fun refreshLocation() {
        val n = inName.text.toString().trim().ifEmpty { "myapp" }
        inLocation.setText(File(File(Environment.getExternalStorageDirectory(), "Ikram"), n).absolutePath)
    }

    // ---------- navigasi langkah ----------

    private fun showTemplatePage() {
        showingOptions = false
        pageTemplates.visibility = View.VISIBLE
        pageOptions.visibility = View.GONE
        templateActions.visibility = View.VISIBLE
        wizardActions.visibility = View.GONE
        bindSteps()
        scroll.scrollTo(0, 0)
    }

    private fun showOptionsPage() {
        showingOptions = true
        pageTemplates.visibility = View.GONE
        pageOptions.visibility = View.VISIBLE
        templateActions.visibility = View.GONE
        wizardActions.visibility = View.VISIBLE
        selectTemplate(selectedTemplate)
        refreshLocation()
        bindSteps()
        scroll.scrollTo(0, 0)
    }

    private fun bindSteps() {
        stepTemplates.setTextColor(if (showingOptions) muted else hot)
        stepOptions.setTextColor(if (showingOptions) hot else muted)
        stepOptions.isEnabled = showingOptions
    }

    override fun onBackPressed() {
        if (showingOptions) showTemplatePage() else super.onBackPressed()
    }

    // ---------- buat proyek ----------

    private fun createProject() {
        val n = inName.text.toString().trim()
        val p = inPackage.text.toString().trim()
        if (n.isEmpty() || p.isEmpty()) { toast("Isi nama & package"); return }
        val javaL = if (rgJava.checkedRadioButtonId == 1) 21 else 17
        // Template: 0 = Empty Activity, 1 = Basic/Material You, 2 = Compose.
        val tpl = selectedTemplate
        if (tpl >= 1 && intval(inMinSdk, 26) < 21) inMinSdk.setText("21")
        val root = File(File(Environment.getExternalStorageDirectory(), "Ikram"), n)
        val je = if (rgJavaExec.checkedRadioButtonId == 1) "fork" else "inprocess"
        val ke = when {
            rgKotlinWorker.checkedRadioButtonId == 1 -> "forkworker"
            rgKotlinExec.checkedRadioButtonId == 1 -> "fork"
            else -> "inprocess"
        }
        val ok = ProjectCreator(this).create(
            root, n, p,
            inVerName.text.toString().trim().ifEmpty { "1.0" }, intval(inVerCode, 1),
            intval(inCompileSdk, 36), intval(inMinSdk, 26), intval(inTargetSdk, 34), javaL,
            je, ke, heapMbAt(sbKotlinHeap.progress), sbDexForks.progress, selectedLibs, tpl,
        )
        if (ok) {
            toast("Proyek dibuat, membuka editor...")
            startActivity(Intent(this, EditorActivity::class.java)
                .putExtra("path", root.absolutePath))
            finish()
        } else toast("Gagal buat proyek (folder mungkin sudah ada)")
    }

    private fun showLibraryDialog() {
        val libs = LibraryCatalog.LIBRARIES
        val labels = Array(libs.size) { LibraryCatalog.label(libs[it]) }
        val checked = BooleanArray(libs.size) { selectedLibs.contains(LibraryCatalog.coord(libs[it])) }
        AlertDialog.Builder(this)
            .setTitle("Pilih Library")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val coord = LibraryCatalog.coord(libs[which])
                if (isChecked) { if (!selectedLibs.contains(coord)) selectedLibs.add(coord) }
                else selectedLibs.remove(coord)
                refreshLibStatus()
            }
            .setPositiveButton("OK") { _, _ -> refreshLibStatus() }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun refreshLibStatus() {
        txtLibStatus.text = if (selectedLibs.isEmpty()) "Belum ada library"
        else selectedLibs.joinToString("\n") { "• $it" }
    }

    // ---------- pembantu UI ----------

    private class Input(val box: TextInputLayout, val edit: TextInputEditText)

    /** TextInputLayout outlined radius 12dp, margin atas 8dp (acs_ui_input). */
    private fun input(hint: String, singleLine: Boolean = false, number: Boolean = false): Input {
        val edit = TextInputEditText(this).apply {
            if (singleLine) setSingleLine()
            inputType = if (number) InputType.TYPE_CLASS_NUMBER
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val box = TextInputLayout(this).apply {
            this.hint = hint
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxCornerRadii(12.dp.toFloat(), 12.dp.toFloat(), 12.dp.toFloat(), 12.dp.toFloat())
            boxStrokeWidth = 1.dp
            boxStrokeWidthFocused = 2.dp
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = 8.dp }
            addView(edit, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        return Input(box, edit)
    }

    private fun label(text: String, sizeSp: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun sectionLabel(text: String) = label(text, 13f, hot, bold = true).apply {
        setPadding(0, 16.dp, 0, 4.dp)
    }

    private fun textButton(text: String, onClick: () -> Unit) = MaterialButton(this).apply {
        this.text = text
        isAllCaps = false
        minHeight = 48.dp
        backgroundTintList = android.content.res.ColorStateList.valueOf(0)
        setTextColor(hot)
        elevation = 0f
        setOnClickListener { onClick() }
    }

    private fun primaryButton(text: String, onClick: () -> Unit) = MaterialButton(this).apply {
        this.text = text
        isAllCaps = false
        minHeight = 48.dp
        cornerRadius = 12.dp
        backgroundTintList = android.content.res.ColorStateList.valueOf(hot)
        setTextColor(onHot)
        setOnClickListener { onClick() }
    }

    private fun filterChip(text: String) = Chip(this).apply {
        id = View.generateViewId()
        this.text = text
        isCheckable = true
        isCheckedIconVisible = false
    }

    /** Label + RadioGroup horizontal; id radio = indeksnya. */
    private fun radioRow(title: String, options: List<String>, checked: Int): RadioGroup {
        buildOptionsBody.addView(label(title, 13f, muted).apply { setPadding(0, 12.dp, 0, 0) })
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        options.forEachIndexed { i, opt ->
            group.addView(RadioButton(this).apply {
                id = i
                text = opt
                setTextColor(ink)
            })
        }
        group.check(checked)
        buildOptionsBody.addView(group)
        return group
    }

    private fun halfParams(marginEnd: Boolean = false) = LinearLayout.LayoutParams(
        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (marginEnd) this.marginEnd = 6.dp }

    private fun thirdParams(last: Boolean = false) = LinearLayout.LayoutParams(
        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (!last) marginEnd = 6.dp }

    private fun selectableBg(): android.graphics.drawable.Drawable? {
        val tv = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        return if (tv.resourceId != 0) getDrawable(tv.resourceId) else null
    }

    private fun simpleWatcher(onChange: () -> Unit) = object : TextWatcher {
        override fun afterTextChanged(s: Editable?) { onChange() }
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
    }

    private fun seekListener(onChange: (Int) -> Unit) =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { onChange(p) }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        }

    private fun intval(e: EditText, def: Int): Int =
        e.text.toString().trim().toIntOrNull() ?: def

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun heapMbAt(pos: Int) = when (pos) {
        1 -> 768; 2 -> 1024; 3 -> 1536; 4 -> 2048; else -> 0
    }

    private fun heapLabel(pos: Int) =
        if (pos == 0) "0 MB (auto)" else "${heapMbAt(pos)} MB"
}
