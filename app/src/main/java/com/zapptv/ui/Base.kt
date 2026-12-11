package com.zapptv.ui

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import coil.load
import com.zapptv.R
import com.zapptv.core.Prefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object Themes {
    val NAMES = listOf("Ocean Blue", "Crimson Red", "Emerald Green", "Royal Purple", "Sunset Orange", "Midnight Teal")
    fun style(i: Int = Prefs.theme) = when (i) {
        1 -> R.style.Theme_Zapp_Crimson
        2 -> R.style.Theme_Zapp_Emerald
        3 -> R.style.Theme_Zapp_Royal
        4 -> R.style.Theme_Zapp_Sunset
        5 -> R.style.Theme_Zapp_Midnight
        else -> R.style.Theme_Zapp_Ocean
    }
}

open class BaseActivity : AppCompatActivity() {
    private var appliedTheme = -1
    /** Screens with text fields: leave full-screen mode so the keyboard pushes the form up instead of covering it. */
    protected open val hasTextFields = false
    /** what this screen means for background updates (Home slows them down, full-screen video does not) */
    protected open val uiState: String get() = com.zapptv.sync.UiState.MENU

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedTheme = Prefs.theme
        setTheme(Themes.style(appliedTheme))
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (hasTextFields) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            @Suppress("DEPRECATION")
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        }
        if (Prefs.animations) overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    override fun onResume() {
        super.onResume()
        if (appliedTheme != -1 && appliedTheme != Prefs.theme) recreate()
        UpdateUi.resumeIfAllowed(this)
        com.zapptv.sync.UiState.set(this, uiState)
        com.zapptv.sync.SyncClient.startMirror(this)
    }

    fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == BackupUi.REQ_OPEN && resultCode == RESULT_OK) BackupUi.onResult(this, data)
    }

    fun attrColor(attr: Int): Int {
        val tv = TypedValue()
        theme.resolveAttribute(attr, tv, true)
        return tv.data
    }
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

object Fmt {
    /** 8.4 Mbps / 12 Mbps / 850 kbps */
    fun bitrate(kbps: Int): String = when {
        kbps >= 10_000 -> "${(kbps + 500) / 1000} Mbps"
        kbps >= 1000 -> String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
        else -> "${(kbps + 5) / 10 * 10} kbps"
    }
    fun time(ms: Long): String = SimpleDateFormat(if (Prefs.clock24) "HH:mm" else "h:mm a", Locale.getDefault()).format(Date(ms))
    fun dayTime(ms: Long): String = SimpleDateFormat("EEE d MMM, " + if (Prefs.clock24) "HH:mm" else "h:mm a", Locale.getDefault()).format(Date(ms))
    fun date(ms: Long): String = SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(ms))
    fun day(ms: Long): String = SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(ms))
    /** "today at 04:02", "yesterday at 17:00", "tomorrow at 04:00", otherwise "Mon 30 Nov at 17:00" */
    fun whenAt(ms: Long): String {
        if (ms <= 0) return "never"
        val c = java.util.Calendar.getInstance()
        val today = c.get(java.util.Calendar.YEAR) * 400 + c.get(java.util.Calendar.DAY_OF_YEAR)
        c.timeInMillis = ms
        val d = c.get(java.util.Calendar.YEAR) * 400 + c.get(java.util.Calendar.DAY_OF_YEAR)
        val day = when (d - today) { 0 -> "today"; -1 -> "yesterday"; 1 -> "tomorrow"; else -> day(ms) }
        return "$day at ${time(ms)}"
    }
    fun ago(ms: Long): String {
        if (ms <= 0) return "never"
        val m = (System.currentTimeMillis() - ms) / 60000
        return when {
            m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ago"; else -> "${m / 1440} days ago"
        }
    }
    fun expiry(ms: Long): String {
        if (ms <= 0) return "Expiry: not reported by provider"
        val days = (ms - System.currentTimeMillis()) / 86400_000L
        return when {
            days < 0 -> "EXPIRED on ${date(ms)}"
            days == 0L -> "Expires TODAY (${date(ms)})"
            else -> "Expires ${date(ms)} ($days days left)"
        }
    }
    fun duration(ms: Long): String {
        val s = ms / 1000; val h = s / 3600; val m = (s % 3600) / 60
        return if (h > 0) "${h}h ${m}m" else "${m} min"
    }
}

/** D-pad friendly dialogs. */
object Dialogs {
    fun choose(a: Activity, title: String, items: List<String>, checked: Int = -1, onPick: (Int) -> Unit) =
        pick(a, title, items, checked, null, onPick)

    fun chooseOrCancel(a: Activity, title: String, items: List<String>, onCancel: () -> Unit, onPick: (Int) -> Unit) =
        pick(a, title, items, -1, onCancel, onPick)

    /**
     * Option list built from real focusable rows (the stock Android list does not show the
     * remote's position reliably on TV boxes). The row you are on is filled with the theme colour.
     */
    private fun pick(a: Activity, title: String, items: List<String>, checked: Int, onCancel: (() -> Unit)?, onPick: (Int) -> Unit) {
        var dialog: AlertDialog? = null
        var picked = false
        val rv = androidx.recyclerview.widget.RecyclerView(a)
        rv.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(a)
        rv.itemAnimator = null
        rv.overScrollMode = View.OVER_SCROLL_NEVER
        rv.adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                object : androidx.recyclerview.widget.RecyclerView.ViewHolder(a.layoutInflater.inflate(R.layout.item_dialog_row, parent, false)) {}
            override fun getItemCount() = items.size
            override fun onBindViewHolder(h: androidx.recyclerview.widget.RecyclerView.ViewHolder, pos: Int) {
                val tv = h.itemView as TextView
                tv.text = (if (pos == checked) "✓   " else "") + items[pos]
                tv.setOnClickListener { picked = true; dialog?.dismiss(); onPick(pos) }
            }
        }
        val rowH = a.dp(54)
        val maxH = (a.resources.displayMetrics.heightPixels * 0.62).toInt()
        val box = LinearLayout(a).apply { setPadding(0, a.dp(6), 0, a.dp(4)) }
        box.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, minOf(maxH, rowH * items.size + a.dp(8))))
        val b = AlertDialog.Builder(a).setTitle(title).setView(box)
            .setNegativeButton(if (onCancel != null) "Back" else "Cancel") { _, _ -> }
            .setOnDismissListener { if (!picked) onCancel?.invoke() }
        dialog = b.show()
        val start = if (checked in items.indices) checked else 0
        rv.scrollToPosition(start)
        rv.post { rv.findViewHolderForAdapterPosition(start)?.itemView?.requestFocus() ?: rv.getChildAt(0)?.requestFocus() }
    }

    fun styled(d: AlertDialog): AlertDialog = d

    /** A row of a rich list: big title, small line under it, optional logo or number and a role badge on the right. */
    data class Row(val title: String, val sub: String = "", val badge: String = "", val badgeStyle: Int = 0,
                   val logo: String? = null, val rank: String = "")
    const val BADGE_PRIMARY = 1; const val BADGE_OUTLINE = 2; const val BADGE_DIM = 3

    fun rich(a: Activity, title: String, rows: List<Row>, focus: Int = 0, button: String? = null, onButton: (() -> Unit)? = null, onPick: (Int) -> Unit) {
        var dialog: AlertDialog? = null
        val rv = androidx.recyclerview.widget.RecyclerView(a)
        rv.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(a)
        rv.itemAnimator = null
        rv.overScrollMode = View.OVER_SCROLL_NEVER
        rv.adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                object : androidx.recyclerview.widget.RecyclerView.ViewHolder(a.layoutInflater.inflate(R.layout.item_rich_row, parent, false)) {}
            override fun getItemCount() = rows.size
            override fun onBindViewHolder(h: androidx.recyclerview.widget.RecyclerView.ViewHolder, pos: Int) {
                val r = rows[pos]; val v = h.itemView
                v.findViewById<TextView>(R.id.title).text = r.title
                v.findViewById<TextView>(R.id.sub).apply { text = r.sub; show(r.sub.isNotEmpty()) }
                v.findViewById<TextView>(R.id.rank).apply { text = r.rank; show(r.rank.isNotEmpty()) }
                v.findViewById<android.widget.ImageView>(R.id.logo).apply {
                    show(r.logo != null)
                    if (r.logo != null) load(r.logo.ifEmpty { null }) { size(124, 80); error(R.drawable.ic_tv) }
                }
                v.findViewById<TextView>(R.id.badge).apply {
                    show(r.badge.isNotEmpty()); text = r.badge
                    when (r.badgeStyle) {
                        BADGE_PRIMARY -> { setBackgroundResource(R.drawable.role_primary); setTypeface(null, android.graphics.Typeface.BOLD); alpha = 1f }
                        BADGE_OUTLINE -> { setBackgroundResource(R.drawable.role_outline); setTypeface(null, android.graphics.Typeface.BOLD); alpha = 1f }
                        else -> { setBackgroundResource(R.drawable.role_outline); setTypeface(null, android.graphics.Typeface.BOLD); alpha = 0.5f }
                    }
                }
                v.setOnClickListener { dialog?.dismiss(); onPick(pos) }
            }
        }
        val maxH = (a.resources.displayMetrics.heightPixels * 0.62).toInt()
        val box = LinearLayout(a).apply { setPadding(0, a.dp(6), 0, a.dp(4)) }
        box.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, minOf(maxH, a.dp(70) * rows.size + a.dp(8))))
        val b = AlertDialog.Builder(a).setTitle(title).setView(box).setNegativeButton("Close", null)
        if (button != null && onButton != null) b.setPositiveButton(button) { _, _ -> onButton() }
        dialog = b.show()
        val start = focus.coerceIn(0, maxOf(0, rows.size - 1))
        rv.scrollToPosition(start)
        rv.post { rv.findViewHolderForAdapterPosition(start)?.itemView?.requestFocus() ?: rv.getChildAt(0)?.requestFocus() }
    }

    fun multi(a: Activity, title: String, items: List<String>, checked: BooleanArray, onDone: (BooleanArray) -> Unit) {
        val state = checked.copyOf()
        val rv = androidx.recyclerview.widget.RecyclerView(a)
        rv.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(a)
        rv.itemAnimator = null
        rv.adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                object : androidx.recyclerview.widget.RecyclerView.ViewHolder(a.layoutInflater.inflate(R.layout.item_dialog_row, parent, false)) {}
            override fun getItemCount() = items.size
            override fun onBindViewHolder(h: androidx.recyclerview.widget.RecyclerView.ViewHolder, pos: Int) {
                val tv = h.itemView as TextView
                tv.text = (if (state[pos]) "☑   " else "☐   ") + items[pos]
                tv.setOnClickListener { state[pos] = !state[pos]; tv.text = (if (state[pos]) "☑   " else "☐   ") + items[pos] }
            }
        }
        val maxH = (a.resources.displayMetrics.heightPixels * 0.6).toInt()
        val box = LinearLayout(a).apply { setPadding(0, a.dp(6), 0, a.dp(4)) }
        box.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, minOf(maxH, a.dp(54) * items.size + a.dp(8))))
        AlertDialog.Builder(a).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> onDone(state) }
            .setNegativeButton("Cancel", null).show()
        rv.post { rv.getChildAt(0)?.requestFocus() }
    }

    fun input(a: Activity, title: String, initial: String = "", hint: String = "", password: Boolean = false, number: Boolean = false, onOk: (String) -> Unit) {
        val et = EditText(a)
        et.setText(initial)
        et.hint = hint
        et.setSingleLine()
        et.setTextColor(0xFFFFFFFF.toInt())
        et.setHintTextColor(0xFF7F8FA6.toInt())
        et.setBackgroundResource(R.drawable.input_bg)
        et.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
        et.inputType = when {
            password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            number -> InputType.TYPE_CLASS_NUMBER
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        et.imeOptions = EditorInfo.IME_ACTION_DONE
        val box = LinearLayout(a).apply { setPadding(a.dp(22), a.dp(8), a.dp(22), 0); addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        val d = AlertDialog.Builder(a).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> onOk(et.text.toString()) }
            .setNegativeButton("Cancel", null).create()
        et.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_DONE) { d.dismiss(); onOk(et.text.toString()); true } else false
        }
        d.show()
    }

    fun confirm(a: Activity, title: String, msg: String, ok: String = "OK", onOk: () -> Unit) {
        AlertDialog.Builder(a).setTitle(title).setMessage(msg).setPositiveButton(ok) { _, _ -> onOk() }.setNegativeButton("Cancel", null).show()
    }

    fun info(a: Activity, title: String, msg: String) {
        AlertDialog.Builder(a).setTitle(title).setMessage(msg).setPositiveButton("OK", null).show()
    }

    fun pin(a: Activity, title: String = "Enter PIN", onOk: () -> Unit) {
        input(a, title, "", "4 digits (default 0000)", password = false, number = true) {
            if (it == Prefs.pin()) onOk() else Toast.makeText(a, "Wrong PIN", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Time picker made for the remote: ▲ ▼ change the value (hold to run), ◀ ▶ switch between hours and minutes,
     * OK saves straight away, BACK cancels. No need to move to a button.
     */
    fun time(a: Activity, title: String, minutes: Int, onOk: (Int) -> Unit) {
        var h = (minutes / 60).coerceIn(0, 23)
        var m = ((minutes % 60) / 5 * 5).coerceIn(0, 55)
        val tv = android.util.TypedValue()
        val accent = if (a.theme.resolveAttribute(R.attr.zAccent, tv, true)) tv.data else 0xFF2E7DFF.toInt()
        fun bg(c: Int) = android.graphics.drawable.GradientDrawable().apply { setColor(c); cornerRadius = a.dp(14).toFloat() }
        fun field() = TextView(a).apply {
            textSize = 44f; typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt()); isFocusable = true; isFocusableInTouchMode = true
            setPadding(a.dp(22), a.dp(10), a.dp(22), a.dp(10))
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), bg(accent))
                addState(intArrayOf(), bg(0x22FFFFFF))
            }
        }
        val hv = field(); val mv = field()
        fun render() { hv.text = String.format("%02d", h); mv.text = String.format("%02d", m) }
        render()
        val colon = TextView(a).apply { text = ":"; textSize = 44f; setTextColor(0xFFFFFFFF.toInt()); gravity = Gravity.CENTER }
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            addView(hv); addView(colon, LinearLayout.LayoutParams(a.dp(36), ViewGroup.LayoutParams.WRAP_CONTENT)); addView(mv)
        }
        val hint = TextView(a).apply {
            text = "▲ ▼  change     ◀ ▶  hours / minutes     OK  save"
            textSize = 13f; setTextColor(0xB3FFFFFF.toInt()); gravity = Gravity.CENTER; setPadding(0, a.dp(14), 0, 0)
        }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(a.dp(16), a.dp(16), a.dp(16), a.dp(4))
            addView(row); addView(hint)
        }
        var d: AlertDialog? = null
        val keys = View.OnKeyListener { v, k, e ->
            if (e.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
            val hours = v === hv
            when {
                k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_CHANNEL_UP -> { if (hours) h = (h + 1) % 24 else m = (m + 5) % 60; render(); true }
                k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_CHANNEL_DOWN -> { if (hours) h = (h + 23) % 24 else m = (m + 55) % 60; render(); true }
                k == KeyEvent.KEYCODE_DPAD_RIGHT && hours -> { mv.requestFocus(); true }
                k == KeyEvent.KEYCODE_DPAD_LEFT && !hours -> { hv.requestFocus(); true }
                k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT -> true
                Keys.isOk(k) -> { d?.dismiss(); onOk(h * 60 + m); true }
                else -> false
            }
        }
        hv.setOnKeyListener(keys); mv.setOnKeyListener(keys)
        hv.setOnClickListener { d?.dismiss(); onOk(h * 60 + m) }; mv.setOnClickListener { d?.dismiss(); onOk(h * 60 + m) }
        d = AlertDialog.Builder(a).setTitle(title).setView(box)
            .setPositiveButton("Save") { _, _ -> onOk(h * 60 + m) }
            .setNegativeButton("Cancel", null).create()
        d.setOnShowListener { hv.requestFocus() }
        d.show()
    }
}

/** Treats the usual remote keys uniformly. */
object Keys {
    fun isOk(k: Int) = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER || k == KeyEvent.KEYCODE_BUTTON_A
    fun isUp(k: Int) = k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_CHANNEL_UP || k == KeyEvent.KEYCODE_PAGE_UP
    fun isDown(k: Int) = k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_CHANNEL_DOWN || k == KeyEvent.KEYCODE_PAGE_DOWN
    fun isMenu(k: Int) = k == KeyEvent.KEYCODE_MENU || k == KeyEvent.KEYCODE_INFO || k == KeyEvent.KEYCODE_SETTINGS || k == KeyEvent.KEYCODE_BUTTON_Y
    fun digit(k: Int): Int = when (k) {
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> k - KeyEvent.KEYCODE_0
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> k - KeyEvent.KEYCODE_NUMPAD_0
        else -> -1
    }
}

fun View.show(v: Boolean) { visibility = if (v) View.VISIBLE else View.GONE }
