package com.zapptv.ui

import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.zapptv.data.Category

/** Applies a new folder list to an adapter by changing only the rows that differ – no flash, no focus loss. */
object FolderDiff {
    fun same(a: List<Category>, b: List<Category>) =
        a.size == b.size && a.indices.all { a[it].catId == b[it].catId && a[it].name == b[it].name && a[it].cnt == b[it].cnt }

    fun apply(old: List<Category>, new: List<Category>, adapter: RecyclerView.Adapter<*>) {
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = new.size
            override fun areItemsTheSame(o: Int, n: Int) = old[o].catId == new[n].catId
            override fun areContentsTheSame(o: Int, n: Int) = old[o].name == new[n].name && old[o].cnt == new[n].cnt
        }, false).dispatchUpdatesTo(adapter)
    }
}
