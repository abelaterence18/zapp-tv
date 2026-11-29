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
    fun time(ms: Long): String = SimpleDateFormat(if (Prefs.clock24) "HH:mm" else "h:mm a", Locale.getDefault()).format(Date(ms))
    fun dayTime(ms: Long): String = SimpleDateFormat("EEE d MMM, " + if (Prefs.clock24) "HH:mm" else "h:mm a", Locale.getDefault()).format(Date(ms))
    fun date(ms: Long): String = SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(ms))
    fun day(ms: Long): String = SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(ms))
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
    /** Makes the focused option of a list dialog clearly visible on a TV. */
    fun styled(d: AlertDialog): AlertDialog {
        d.listView?.let { lv ->
            lv.selector = androidx.core.content.ContextCompat.getDrawable(d.context, R.drawable.dialog_selector)
            lv.setDrawSelectorOnTop(false)
            lv.divider = null
            lv.isFocusable = true
            lv.post { if (lv.selectedItemPosition < 0) lv.setSelection(0); lv.requestFocus() }
        }
        return d
    }

    fun choose(a: Activity, title: String, items: List<String>, checked: Int = -1, onPick: (Int) -> Unit) {
        val b = AlertDialog.Builder(a).setTitle(title)
        if (checked >= 0) b.setSingleChoiceItems(items.toTypedArray(), checked) { d, w -> d.dismiss(); onPick(w) }
        else b.setItems(items.toTypedArray()) { d, w -> d.dismiss(); onPick(w) }
        styled(b.setNegativeButton("Cancel", null).show())
    }

    fun chooseOrCancel(a: Activity, title: String, items: List<String>, onCancel: () -> Unit, onPick: (Int) -> Unit) {
        styled(AlertDialog.Builder(a).setTitle(title)
            .setItems(items.toTypedArray()) { d, w -> d.dismiss(); onPick(w) }
            .setOnCancelListener { onCancel() }
            .show())
    }

    fun multi(a: Activity, title: String, items: List<String>, checked: BooleanArray, onDone: (BooleanArray) -> Unit) {
        val state = checked.copyOf()
        AlertDialog.Builder(a).setTitle(title)
            .setMultiChoiceItems(items.toTypedArray(), state) { _, w, c -> state[w] = c }
            .setPositiveButton("OK") { _, _ -> onDone(state) }
            .setNegativeButton("Cancel", null).show().also { styled(it) }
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

    fun time(a: Activity, title: String, minutes: Int, onOk: (Int) -> Unit) {
        val hp = NumberPicker(a).apply { minValue = 0; maxValue = 23; value = minutes / 60; setFormatter { String.format("%02d", it) } }
        val mp = NumberPicker(a).apply {
            minValue = 0; maxValue = 11; value = (minutes % 60) / 5
            displayedValues = Array(12) { String.format("%02d", it * 5) }
        }
        val colon = TextView(a).apply { text = ":"; textSize = 28f; setTextColor(0xFFFFFFFF.toInt()); gravity = Gravity.CENTER }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, a.dp(12), 0, 0)
            addView(hp); addView(colon, LinearLayout.LayoutParams(a.dp(30), ViewGroup.LayoutParams.WRAP_CONTENT)); addView(mp)
        }
        AlertDialog.Builder(a).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> onOk(hp.value * 60 + mp.value * 5) }
            .setNegativeButton("Cancel", null).show()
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
