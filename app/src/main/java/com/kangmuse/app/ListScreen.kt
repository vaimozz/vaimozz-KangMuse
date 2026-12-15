package com.kangmuse.app

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView

/** Two-line list rows using the platform simple_list_item_2 layout. */
class TwoLineAdapter(context: Context, rows: List<Pair<String, String>>) :
    ArrayAdapter<Pair<String, String>>(context, android.R.layout.simple_list_item_2, android.R.id.text1, rows) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val v = super.getView(position, convertView, parent)
        val (title, sub) = getItem(position)!!
        v.findViewById<TextView>(android.R.id.text1).text = title
        v.findViewById<TextView>(android.R.id.text2).text = sub
        return v
    }
}
