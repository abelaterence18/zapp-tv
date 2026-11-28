package com.zapptv.core

import java.text.Normalizer

/**
 * Channel name normalisation used for EPG matching, search and football channel lookup.
 * Handles the many ways providers write the same channel:
 *   "UK: Sky Sports Main Event FHD", "|EN| SKY SPORTS MAIN EVENT ᴴᴰ", "Sky Sports Main Event (UK)"
 * all become  country=GB, key="skysportmainevent".
 */
object Norm {

    data class Parsed(val country: String, val norm: String, val key: String, val tokens: List<String>)

    /** alias -> ISO-2 country code */
    val COUNTRY: Map<String, String> = buildMap {
        fun add(code: String, vararg names: String) { names.forEach { put(it, code) } }
        add("GB", "uk", "gb", "en", "eng", "england", "united kingdom", "unitedkingdom", "british", "britain", "scotland", "wales")
        add("IE", "ie", "irl", "ireland", "eire")
        add("IT", "it", "ita", "italy", "italia", "italian")
        add("ES", "es", "esp", "spain", "espana", "spanish", "españa")
        add("DE", "de", "ger", "deu", "germany", "deutschland", "german")
        add("AT", "at", "aut", "austria", "osterreich")
        add("CH", "ch", "sui", "swiss", "switzerland", "schweiz")
        add("FR", "fr", "fra", "france", "french")
        add("BE", "be", "bel", "belgium")
        add("NL", "nl", "ned", "nld", "netherlands", "holland", "dutch")
        add("PT", "pt", "por", "portugal", "portuguese")
        add("BR", "br", "bra", "brazil", "brasil")
        add("US", "us", "usa", "united states", "america")
        add("CA", "ca", "can", "canada")
        add("MX", "mx", "mex", "mexico")
        add("AR", "arg", "argentina")
        add("MT", "mt", "mlt", "malta", "maltese")
        add("TR", "tr", "tur", "turkey", "turkiye", "turkish")
        add("GR", "gr", "gre", "greece", "greek")
        add("AL", "al", "alb", "albania", "shqip")
        add("PL", "pl", "pol", "poland", "polska")
        add("RO", "ro", "rou", "romania")
        add("RS", "rs", "srb", "serbia")
        add("HR", "hr", "cro", "croatia", "hrvatska")
        add("BA", "ba", "bih", "bosnia")
        add("SI", "si", "slo", "slovenia")
        add("HU", "hu", "hun", "hungary")
        add("CZ", "cz", "cze", "czech")
        add("SK", "sk", "svk", "slovakia")
        add("BG", "bg", "bul", "bulgaria")
        add("SE", "se", "swe", "sweden", "sverige")
        add("NO", "no", "nor", "norway", "norge")
        add("DK", "dk", "den", "denmark", "danmark")
        add("FI", "fi", "fin", "finland")
        add("RU", "ru", "rus", "russia")
        add("UA", "ua", "ukr", "ukraine")
        add("IN", "in", "ind", "india")
        add("PK", "pk", "pak", "pakistan")
        add("AU", "au", "aus", "australia")
        add("NZ", "nz", "new zealand")
        add("ZA", "za", "rsa", "south africa")
        add("AE", "ae", "uae")
        add("SA", "ksa", "saudi")
        add("ARB", "ar", "arab", "arabic", "mena")
        add("AF", "afr", "africa")
        add("LAT", "latino", "latin", "lat")
        add("EXYU", "exyu", "ex yu", "yu")
        add("CY", "cy", "cyp", "cyprus")
    }

    private val QUALITY = setOf(
        "hd", "fhd", "uhd", "sd", "hq", "lq", "4k", "8k", "hevc", "h265", "h264", "x265", "1080p", "1080", "720p", "720",
        "2160p", "50fps", "60fps", "25fps", "fps", "raw", "backup", "bkp", "bk", "vip", "multi", "multiaudio", "geo",
        "geoblocked", "alt", "direct", "orig", "original", "premium", "ott", "iptv", "live", "new", "test", "s", "op", "opt",
        "plus+", "mono", "stereo", "dolby", "ac3", "eac3", "dd", "low", "high", "mobile", "local", "feed", "sat"
    )
    private val DROP = setOf("tv", "channel", "the", "television", "network", "uk", "gb")
    private val NUMWORDS = mapOf("one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5", "uno" to "1", "due" to "2", "tre" to "3")
    private val SUPERSCRIPT = mapOf(
        "ᴴᴰ" to " hd ", "ᶠᴴᴰ" to " fhd ", "ᵁᴴᴰ" to " uhd ", "ᴿᴬᵂ" to " raw ", "ʀᴀᴡ" to " raw ", "ᴴᴱᵛᶜ" to " hevc ",
        "⁴ᴷ" to " 4k ", "ˢᴰ" to " sd ", "ᵀᴿ" to " ", "ᴸᴵⱽᴱ" to " live ", "ᴮᴷ" to " bk ", "ᴴᴰ⁺" to " hd "
    )
    private val SEP_CHARS = charArrayOf(':', '|', '-', ']', ')', '•', '»', '/', '>', '*', '·', '–', '—', '_')

    fun stripAccents(s: String): String {
        val n = Normalizer.normalize(s, Normalizer.Form.NFD)
        val sb = StringBuilder(n.length)
        for (c in n) if (Character.getType(c) != Character.NON_SPACING_MARK.toInt()) sb.append(c)
        return sb.toString()
    }

    /** Lower-case, accent-free, punctuation collapsed. Used for the `search` column. */
    fun searchKey(name: String): String {
        var s = stripAccents(name).lowercase()
        s = s.replace("+", " plus ").replace("&", " and ")
        val sb = StringBuilder(s.length)
        var space = true
        for (c in s) {
            if (c.isLetterOrDigit()) { sb.append(c); space = false }
            else if (!space) { sb.append(' '); space = true }
        }
        return sb.toString().trim()
    }

    private fun countryOf(token: String): String? = COUNTRY[token.trim().lowercase()]

    /**
     * Detects the country from prefixes ("UK:", "|IT|", "[DE]", "ES -", "UK ") and suffixes ("(UK)", ".uk").
     * Returns pair(countryCode, nameWithoutCountry).
     */
    fun splitCountry(raw: String, hint: String = ""): Pair<String, String> {
        var s = raw.trim()
        for ((k, v) in SUPERSCRIPT) if (s.contains(k)) s = s.replace(k, v)
        s = s.trim()
        // xmltv style ids: SkySportsMainEvent.uk
        val dot = s.lastIndexOf('.')
        if (dot > 0 && dot >= s.length - 4 && !s.contains(' ')) {
            val c = countryOf(s.substring(dot + 1))
            if (c != null) return c to s.substring(0, dot)
        }
        // prefix with explicit separator, possibly wrapped: |UK| , [IT] , (DE) , UK: , UK - , UK |
        val lead = s.trimStart('|', '[', '(', '{', ' ', '#', '★', '⭐', '*')
        val sepIdx = lead.indexOfAny(SEP_CHARS)
        if (sepIdx in 1..16) {
            val c = countryOf(lead.substring(0, sepIdx))
            if (c != null) {
                val rest = lead.substring(sepIdx + 1).trimStart(*SEP_CHARS, ' ', '|', ']', ')')
                if (rest.isNotBlank()) return c to rest
            }
        }
        // "UK Sky Sports" (upper case code followed by space)
        val sp = lead.indexOf(' ')
        if (sp in 2..3) {
            val code = lead.substring(0, sp)
            if (code.all { it.isUpperCase() }) {
                val c = countryOf(code)
                if (c != null) return c to lead.substring(sp + 1)
            }
        }
        // suffix: "Sky Sports 1 (UK)" / "Sky Sports 1 [UK]" / "Sky Sports 1 UK"
        val m = Regex("""[\s(\[|]+([A-Za-z]{2,3})[)\]|]*\s*$""").find(s)
        if (m != null) {
            val c = countryOf(m.groupValues[1])
            if (c != null && (m.groupValues[1].all { it.isUpperCase() } || m.value.contains('(') || m.value.contains('['))) {
                return c to s.substring(0, m.range.first)
            }
        }
        if (hint.isNotEmpty()) {
            val hc = splitCountry(hint, "").first
            if (hc.isNotEmpty()) return hc to s
        }
        return "" to s
    }

    fun parse(raw: String, categoryHint: String = ""): Parsed {
        val (country, rest) = splitCountry(raw, categoryHint)
        val toks = tokens(rest)
        return Parsed(country, toks.joinToString(" "), toks.joinToString(""), toks)
    }

    fun tokens(rest: String): List<String> {
        var s = stripAccents(rest).lowercase()
        // remove bracketed junk like (1080p) [backup] {vip}
        s = s.replace(Regex("""[\[({][^\])}]{0,14}[\])}]""")) { m ->
            val inner = m.value.substring(1, m.value.length - 1).trim()
            if (inner.any { it.isDigit() } && inner.length <= 2) " $inner " else " "
        }
        s = s.replace("+", " plus ").replace("&", " and ")
        val out = ArrayList<String>(6)
        val sb = StringBuilder()
        fun flush() {
            if (sb.isEmpty()) return
            var t = sb.toString(); sb.setLength(0)
            t = NUMWORDS[t] ?: t
            if (t == "sports") t = "sport"
            if (t == "movies") t = "movie"
            if (t == "cinemas") t = "cinema"
            if (t == "fps" || t == "p" || t == "i") {
                if (out.isNotEmpty() && out.last().all { it.isDigit() } && out.last().length >= 2) out.removeAt(out.size - 1)
                return
            }
            if (t.length == 1 && t[0].isLetter()) return
            if (t in QUALITY || t in DROP) return
            out.add(t)
        }
        for (c in s) {
            if (c.isLetterOrDigit()) {
                // split "sport1" -> "sport 1" for matching consistency
                if (sb.isNotEmpty() && c.isDigit() != sb.last().isDigit() && sb.length > 2) flush()
                sb.append(c)
            } else flush()
        }
        flush()
        return out
    }

    private val ADULT = Regex("""(?i)(adult|xxx|18\+|\+18|porn|for adults|erotic|playboy|hustler|brazzers|redlight|private)""")
    fun isAdult(categoryName: String) = ADULT.containsMatchIn(categoryName)
}
