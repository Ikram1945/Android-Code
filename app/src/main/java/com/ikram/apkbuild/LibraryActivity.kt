package com.ikram.apkbuild

import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import com.ikram.apkbuild.adapter.LibraryAdapter
import com.ikram.apkbuild.databinding.ActivityLibraryBinding
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Menu Library gaya ACS (migrasi Kotlin): katalog umum, input koordinat
 * manual, dan pencarian library di Maven Central. Ketuk item untuk
 * mengunduh via MavenResolver ke cache disk (filesDir/libraries),
 * dipakai lintas proyek. Item yang sudah ada ditandai centang.
 */
class LibraryActivity : ThemedActivity() {
    private lateinit var binding: ActivityLibraryBinding
    private val rows = ArrayList<Array<String>>() // [group, artifact, version]
    private lateinit var adapter: LibraryAdapter

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        binding = ActivityLibraryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = LibraryAdapter(this, rows)
        binding.listLibraries.adapter = adapter
        binding.listLibraries.setOnItemClickListener { _, _, i, _ -> onTapLibrary(i) }
        binding.btnBack.setOnClickListener { finish() }
        binding.btnAddCoord.setOnClickListener { onAddCoord() }
        binding.btnSearch.setOnClickListener { onSearch() }
        binding.inputSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { onSearch(); true } else false
        }
        showCatalog()
    }

    private fun showCatalog() {
        rows.clear()
        for (lib in LibraryCatalog.LIBRARIES) rows.add(arrayOf(lib[0], lib[1], lib[2]))
        refresh()
        binding.txtLibHint.text =
            "Katalog umum. Ketuk library untuk mengunduh; yang sudah ada di cache ditandai centang."
    }

    private fun refresh() {
        // Status centang dihitung ulang tiap tampil.
        val marked = rows.map { lib ->
            val have = LibraryCatalog.downloaded(this, LibraryCatalog.coord(lib))
            arrayOf(lib[0], lib[1] + if (have) "  ✓" else "", lib[2])
        }
        adapter.update(marked)
    }

    private fun onTapLibrary(index: Int) {
        val lib = rows[index]
        download(LibraryCatalog.coord(lib), lib[1])
    }

    private fun onAddCoord() {
        val coord = binding.inputCoord.text?.toString()?.trim().orEmpty()
        val parts = coord.split(":")
        if (parts.size != 3 || parts.any { it.isBlank() }) {
            toast("Format: group:artifact:version")
            return
        }
        download(coord, parts[1])
    }

    private fun download(coord: String, name: String) {
        if (LibraryCatalog.downloaded(this, coord)) { toast("Sudah diunduh: $coord"); return }
        toast("Mengunduh $coord ...")
        Thread {
            val res = try {
                val n = LibraryCatalog.downloadTransitive(this, coord, object : Util.Log {
                    override fun log(m: String?) {}
                    override fun problem(m: String?) {}
                })
                if (n > 0) "OK ($n artifact)" else "GAGAL"
            } catch (t: Throwable) {
                "ERROR: ${t.message}"
            }
            runOnUiThread {
                refresh()
                toast("Unduh $name: $res")
            }
        }.start()
    }

    /** Cari di Maven Central (solrsearch): hasil menggantikan daftar katalog. */
    private fun onSearch() {
        val q = binding.inputSearch.text?.toString()?.trim().orEmpty()
        if (q.isEmpty()) { showCatalog(); return }
        binding.txtLibHint.text = "Mencari \"$q\" di Maven Central..."
        Thread {
            val found = try {
                searchMavenCentral(q)
            } catch (t: Throwable) {
                null
            }
            runOnUiThread {
                if (found == null) {
                    binding.txtLibHint.text = "Pencarian gagal (jaringan?). Coba lagi."
                } else if (found.isEmpty()) {
                    binding.txtLibHint.text = "Tidak ketemu \"$q\" di Maven Central."
                } else {
                    rows.clear(); rows.addAll(found); refresh()
                    binding.txtLibHint.text =
                        "Hasil pencarian \"$q\" (${found.size}). Ketuk untuk mengunduh versi terbaru."
                }
            }
        }.start()
    }

    private fun searchMavenCentral(q: String): List<Array<String>> {
        val url = "https://search.maven.org/solrsearch/select?q=" +
                URLEncoder.encode(q, "UTF-8") + "&rows=30&wt=json"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        val text = conn.inputStream.bufferedReader().readText()
        val docs = JSONObject(text).getJSONObject("response").getJSONArray("docs")
        val out = ArrayList<Array<String>>()
        for (i in 0 until docs.length()) {
            val d = docs.getJSONObject(i)
            out.add(arrayOf(d.getString("g"), d.getString("a"), d.getString("latestVersion")))
        }
        return out
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
