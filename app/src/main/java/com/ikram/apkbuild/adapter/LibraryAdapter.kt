package com.ikram.apkbuild.adapter

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView
import com.ikram.apkbuild.R

/** Adapter daftar library gaya ACS (kartu item_library): judul + koordinat. */
class LibraryAdapter(ctx: Context, private var items: List<Array<String>>) : BaseAdapter() {
    private val inflater: LayoutInflater = LayoutInflater.from(ctx)

    fun update(newItems: List<Array<String>>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size
    override fun getItem(i: Int): Array<String> = items[i]
    override fun getItemId(i: Int): Long = i.toLong()

    override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
        val view = convert ?: inflater.inflate(R.layout.item_library, parent, false)
        val lib = items[position]
        view.findViewById<TextView>(R.id.tvLibTitle).text = "${lib[1]} : ${lib[2]}"
        view.findViewById<TextView>(R.id.tvLibSub).text = lib[0]
        return view
    }
}
