package com.zapptv.ui

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * "Set up with your phone" – how your details get from the phone to this TV without anyone else being able to read them:
 *
 *  1. This TV makes a new random name (128 bits) and a new random key (256 bits) for every setup, and shows both
 *     only inside the QR code on its screen.
 *  2. The phone page (Zapp's own page on GitHub, no other code) locks the details with AES-256-GCM on the phone itself.
 *     The key sits in the part of the link after "#", which browsers never send to any website.
 *  3. The locked package goes through a public drop-off (ntfy.sh) under the random name; this TV picks it up. The drop-off
 *     only ever sees an unreadable package. A package that was not locked with this TV's key fails the GCM check and is
 *     ignored, so nobody can read or fake one.
 *  4. Only packages sent after the code appeared count, only the first good one is taken, and after 10 minutes (or once
 *     the screen closes) the name and key are forgotten for good. Nothing is added before you confirm on the TV.
 */
class PhoneSetup(val firstBox: Boolean) {
    /** what the phone sent */
    data class Details(
        val xtream: Boolean, val name: String,
        val server: String, val user: String, val pass: String,
        val m3u: String, val epg: String,
        /** first box: provider | cloud | own;  further playlist: same | provider | link */
        val guide: String, val cloudKey: String, val link: String
    )

    private val rnd = SecureRandom()
    private val topic: String
    private val key = ByteArray(32).also { rnd.nextBytes(it) }
    private val since = System.currentTimeMillis() / 1000 - 5
    val endsAt = System.currentTimeMillis() + LIFETIME

    init {
        val b = ByteArray(16).also { rnd.nextBytes(it) }
        topic = "zapp" + base32(b).take(26)
    }

    /** the address inside the QR code */
    fun link(): String = "$PAGE#1.$topic.${b64u(key)}.${if (firstBox) "f" else "a"}"

    fun qr(size: Int): Bitmap {
        val hints = mapOf(
            com.google.zxing.EncodeHintType.MARGIN to 1,
            com.google.zxing.EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M
        )
        val m = com.google.zxing.qrcode.QRCodeWriter().encode(link(), com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints)
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.RGB_565)
    }

    /** waits for the phone (checks every 2 s); null when the 10 minutes are over */
    suspend fun await(): Details? = withContext(Dispatchers.IO) {
        val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        val seen = HashSet<String>()
        while (System.currentTimeMillis() < endsAt) {
            try {
                val req = Request.Builder().url("$RELAY/$topic/json?poll=1&since=$since").header("Cache-Control", "no-cache").build()
                client.newCall(req).execute().use { r ->
                    if (r.isSuccessful) r.body?.string().orEmpty().lineSequence().forEach { line ->
                        val o = try { JSONObject(line) } catch (_: Exception) { return@forEach }
                        if (o.optString("event") != "message") return@forEach
                        val id = o.optString("id")
                        if (!seen.add(id)) return@forEach
                        open(o.optString("message"))?.let { return@withContext it }
                    }
                }
            } catch (_: Exception) { /* no internet for a moment: try again */ }
            delay(2000)
        }
        null
    }

    /** unlocks and checks a package; anything not locked with this TV's key (or not well-formed) is ignored */
    private fun open(msg: String): Details? = try {
        val all = Base64.decode(msg.trim(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        require(all.size in 13..12_000)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, all, 0, 12))
        c.updateAAD("zapp-setup-v1|$topic".toByteArray())
        val o = JSONObject(String(c.doFinal(all, 12, all.size - 12), Charsets.UTF_8))
        require(o.optInt("v") == 1)
        fun s(k: String, max: Int) = o.optString(k).trim().take(max)
        val xt = o.optString("t") == "x"
        val d = Details(xt, s("n", 60), s("s", 300), s("u", 200), o.optString("p").take(200), s("m", 1500), s("e", 1500),
            s("g", 12), s("k", 40), s("l", 1500))
        fun link(u: String) = u.isEmpty() || u.startsWith("http://", true) || u.startsWith("https://", true)
        require(if (xt) d.server.isNotEmpty() && d.user.isNotEmpty() && d.pass.isNotEmpty() && link(d.server) else d.m3u.isNotEmpty() && link(d.m3u))
        require(link(d.epg) && link(d.link))
        d
    } catch (_: Exception) { null }

    companion object {
        const val PAGE = "https://abelaterence18.github.io/zapp-tv/setup/"
        private const val RELAY = "https://ntfy.sh"
        const val LIFETIME = 10 * 60_000L

        private fun b64u(b: ByteArray) = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        private fun base32(b: ByteArray): String {
            val abc = "abcdefghijklmnopqrstuvwxyz234567"
            val sb = StringBuilder(); var buf = 0; var bits = 0
            for (x in b) { buf = (buf shl 8) or (x.toInt() and 0xFF); bits += 8; while (bits >= 5) { sb.append(abc[(buf shr (bits - 5)) and 31]); bits -= 5 } }
            if (bits > 0) sb.append(abc[(buf shl (5 - bits)) and 31])
            return sb.toString()
        }
    }
}
