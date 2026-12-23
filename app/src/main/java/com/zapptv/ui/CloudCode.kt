package com.zapptv.ui

import android.text.InputType
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.zapptv.R
import com.zapptv.core.Net
import com.zapptv.epg.CloudGuide
import com.zapptv.epg.CodeBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Zapp Cloud Code: 10 numbers. The long ZAPP-… codes handed out before keep working, typed or already on the TV. */
object CloudCode {
    class Wrong(msg: String) : Exception(msg)

    /** a number code → the long key it stands for; a long key → itself. Throws Wrong with a line to show. */
    suspend fun resolve(text: String): String {
        val code = CodeBox.clean(text)
        if (code.isEmpty()) {
            if (CloudGuide.validKey(text)) return text.trim().uppercase()
            throw Wrong(if (text.any { it.isLetter() }) "That code is not complete" else "The code has ${CodeBox.DIGITS} numbers")
        }
        return withContext(Dispatchers.IO) {
            val o = CodeBox.derive(code)
            val file = try {
                Net.client.newCall(okhttp3.Request.Builder().url(com.zapptv.BuildConfig.GUIDE_CODES + o.name).header("Cache-Control", "no-cache").build()).execute().use { r ->
                    when {
                        r.code == 404 -> throw Wrong("That code is not right. Check the numbers")
                        !r.isSuccessful -> throw Wrong("The cloud did not answer (${r.code}). Try again")
                        else -> r.body?.string().orEmpty()
                    }
                }
            } catch (e: java.io.IOException) { throw Wrong("No internet connection. Try again") }
            val key = try { CodeBox.open(o, file) } catch (e: Exception) { throw Wrong("The code could not be opened. Try again") }
            if (!CloudGuide.validKey(key)) throw Wrong("The code could not be opened. Try again")
            key
        }
    }

    /** asks for the code and checks it on the spot; onKey gets the long key. Mistakes are shown in the window, which stays open. */
    fun ask(a: BaseActivity, onKey: (String) -> Unit) {
        val et = EditText(a).apply {
            hint = "10 numbers"
            setSingleLine()
            textSize = 20f
            setTextColor(0xFFFFFFFF.toInt()); setHintTextColor(0xFF7F8FA6.toInt())
            setBackgroundResource(R.drawable.input_bg)
            setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        val note = TextView(a).apply { text = "Type the 10 numbers you were given"; textSize = 13f; setTextColor(0xB3FFFFFF.toInt()); setPadding(a.dp(2), a.dp(8), 0, 0); minLines = 1 }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(a.dp(22), a.dp(8), a.dp(22), 0)
            addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(note)
        }
        val d = AlertDialog.Builder(a).setTitle("Zapp Cloud Code").setView(box)
            .setPositiveButton("Connect", null).setNegativeButton("Cancel", null).setNeutralButton("Code With Letters", null).create()
        var busy = false
        fun say(t: String, error: Boolean) { note.text = t; note.setTextColor(if (error) 0xFFFFB74D.toInt() else 0xB3FFFFFF.toInt()) }
        fun go() {
            if (busy) return
            busy = true; et.isEnabled = false
            say("Checking your code…", false)
            a.lifecycleScope.launch {
                try {
                    val key = resolve(et.text.toString())
                    if (!d.isShowing) return@launch          // cancelled meanwhile: nothing is changed
                    d.dismiss(); onKey(key)
                } catch (e: Wrong) {
                    say(e.message.orEmpty(), true)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    say("Something went wrong. Try again", true)
                } finally {
                    busy = false; et.isEnabled = true
                    if (d.isShowing) { et.requestFocus(); et.setSelection(et.text.length) }
                }
            }
        }
        et.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { go(); true } else false }
        d.show()
        // set here, so a wrong code does not close the window
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { go() }
        val swap = d.getButton(AlertDialog.BUTTON_NEUTRAL)
        swap.setOnClickListener {
            val letters = et.inputType == InputType.TYPE_CLASS_NUMBER
            et.setText("")
            et.inputType = if (letters) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI else InputType.TYPE_CLASS_NUMBER
            et.hint = if (letters) "ZAPP-XXXXX-XXXXX-XXXXX-XXXXX" else "10 numbers"
            swap.text = if (letters) "Code With Numbers" else "Code With Letters"
            say(if (letters) "Type the code that starts with ZAPP" else "Type the 10 numbers you were given", false)
            et.requestFocus()
        }
        et.requestFocus()
    }
}
