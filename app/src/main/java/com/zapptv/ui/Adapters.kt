package com.zapptv.ui

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.zapptv.R
import com.zapptv.data.Category

data class PosterInfo(val id: String, val name: String, val image: String, val rating: String)

/** Watched mark on a poster: pct = -1 seen it all, 1..99 how far you got (0 = no bar); label e.g. "S2 E4" */
data class WatchMark(val pct: Int, val label: String = "")

class PosterVH(v: View) : RecyclerView.ViewHolder(v) {
    val img: ImageView = v.findViewById(R.id.img)
    val name: TextView = v.findViewById(R.id.name)
    val rating: TextView = v.findViewById(R.id.rating)
    val watched: View? = v.findViewById(R.id.watched)
    val epLabel: TextView? = v.findViewById(R.id.epLabel)
    val prog: android.widget.ProgressBar? = v.findViewById(R.id.posterProg)
    fun mark(m: WatchMark?) {
        watched?.show(m != null && m.pct < 0 && m.label.isEmpty())
        epLabel?.let { it.show(m != null && m.label.isNotEmpty()); it.text = if (m != null && m.pct < 0 && m.label.isNotEmpty()) "✓ ${m.label}" else m?.label.orEmpty() }
        prog?.let { val on = m != null && m.pct in 1..99; it.show(on); if (on) it.progress = m!!.pct }
    }
    // rounded picture corners: nothing pokes out of the highlight frame
    init { v.findViewById<View>(R.id.posterFrame)?.clipToOutline = true }
}

/** Paged poster grid that only ever holds the visible page in memory. */
class PosterAdapter<T : Any>(
    diff: DiffUtil.ItemCallback<T>,
    private val info: (T) -> PosterInfo,
    private val onClick: (T) -> Unit,
    private val onLeftEdge: (() -> Unit)? = null,
    private val spanProvider: () -> Int = { 6 },
    var onLongPress: ((T) -> Boolean)? = null
) : PagingDataAdapter<T, PosterVH>(diff) {

    /** watched marks by poster id; changing them only repaints the marks (no picture reloads) */
    var marks: Map<String, WatchMark> = emptyMap()
        set(v) { if (field != v) { field = v; if (itemCount > 0) notifyItemRangeChanged(0, itemCount, MARKS) } }

    override fun onBindViewHolder(h: PosterVH, pos: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === MARKS }) { h.mark(peek(pos)?.let { marks[info(it).id] }); return }
        onBindViewHolder(h, pos)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PosterVH {
        val vh = PosterVH(LayoutInflater.from(parent.context).inflate(R.layout.item_poster, parent, false))
        vh.itemView.setOnClickListener {
            val pos = vh.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) getItem(pos)?.let(onClick)
        }
        vh.itemView.setOnLongClickListener {
            val pos = vh.bindingAdapterPosition
            val it = if (pos != RecyclerView.NO_POSITION) getItem(pos) else null
            it != null && onLongPress?.invoke(it) == true
        }
        vh.itemView.setOnKeyListener { v, k, e ->
            val rv = v.parent as? RecyclerView
            if (rv != null && (rv.layoutManager as? PosterGridManager)?.move(rv, e) == true) true
            else if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_LEFT && onLeftEdge != null) {
                val pos = vh.bindingAdapterPosition
                if (pos >= 0 && pos % spanProvider() == 0) { onLeftEdge.invoke(); true } else false
            } else false
        }
        return vh
    }

    override fun onBindViewHolder(h: PosterVH, pos: Int) {
        val item = getItem(pos)
        if (item == null) {
            h.name.text = ""; h.img.setImageDrawable(null); h.rating.show(false); h.mark(null); return
        }
        val i = info(item)
        h.mark(marks[i.id])
        h.name.text = i.name
        h.rating.show(i.rating.isNotEmpty())
        h.rating.text = "★ ${i.rating}"
        h.img.load(i.image.ifEmpty { null }) { size(220, 330); error(R.drawable.ic_movie) }
    }
}

private val MARKS = Any()

/** Category column shared by Movies / Series / Guide screens. */
class CatListAdapter(
    private val onSelect: (Category) -> Unit,
    private val onFocusSelect: ((Category) -> Unit)? = null,
    private val onRight: (() -> Unit)? = null
) : RecyclerView.Adapter<CatListAdapter.VH>() {
    var items: List<Category> = emptyList()
    var selected = ""
    var labeler: (Category) -> String = { it.name }
    /** true while the focus is inside the category column: the "selected" marker is hidden then */
    var focusInside = false
        set(v) { if (field != v) { field = v; items.indexOfFirst { it.catId == selected }.let { if (it >= 0) notifyItemChanged(it, "act") } } }
    /** focus arriving by itself before this time does not switch category */
    var suppressUntil = 0L

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val name: TextView = v.findViewById(R.id.name)
        val count: TextView = v.findViewById(R.id.count)
    }

    /** Marks a category as selected repainting only the affected rows (keeps D-pad focus where it is). */
    fun select(id: String) {
        val old = items.indexOfFirst { it.catId == selected }
        selected = id
        if (old >= 0) notifyItemChanged(old, "act")
        items.indexOfFirst { it.catId == id }.let { if (it >= 0) notifyItemChanged(it, "act") }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_category, parent, false))
    override fun getItemCount() = items.size
    override fun onBindViewHolder(h: VH, pos: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) { h.itemView.isActivated = items[pos].catId == selected && !focusInside; return }
        onBindViewHolder(h, pos)
    }
    override fun onBindViewHolder(h: VH, pos: Int) {
        val c = items[pos]
        h.name.text = labeler(c)
        h.count.text = if (c.cnt > 0) c.cnt.toString() else ""
        h.itemView.isActivated = c.catId == selected && !focusInside
        h.itemView.setOnClickListener { onSelect(c) }
        h.itemView.setOnFocusChangeListener { _, has ->
            if (has && c.catId != selected && System.currentTimeMillis() > suppressUntil) onFocusSelect?.invoke(c)
        }
        h.itemView.setOnKeyListener { _, k, e ->
            if (((h.itemView.parent as? RecyclerView)?.layoutManager as? CenterLayoutManager)?.held(e) == true) true
            else if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_RIGHT && onRight != null) { onRight.invoke(); true } else false
        }
    }
}
