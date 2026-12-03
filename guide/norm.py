"""Channel name normalisation – the same rules Zapp uses on the box (core/Norm.kt), so matches agree.

"UK: Sky Sports Main Event FHD", "|EN| SKY SPORTS MAIN EVENT ᴴᴰ", "Sky Sports Main Event (UK)"
all become country=GB, key="skysportmainevent".
"""
import re
import unicodedata

COUNTRY = {}


def _add(code, *names):
    for n in names:
        COUNTRY[n] = code


_add("GB", "uk", "gb", "en", "eng", "england", "united kingdom", "unitedkingdom", "british", "britain", "scotland", "wales")
_add("IE", "ie", "irl", "ireland", "eire")
_add("IT", "it", "ita", "italy", "italia", "italian")
_add("ES", "es", "esp", "spain", "espana", "spanish", "españa")
_add("DE", "de", "ger", "deu", "germany", "deutschland", "german")
_add("AT", "at", "aut", "austria", "osterreich")
_add("CH", "ch", "sui", "swiss", "switzerland", "schweiz")
_add("FR", "fr", "fra", "france", "french")
_add("BE", "be", "bel", "belgium")
_add("NL", "nl", "ned", "nld", "netherlands", "holland", "dutch")
_add("PT", "pt", "por", "portugal", "portuguese")
_add("BR", "br", "bra", "brazil", "brasil")
_add("US", "us", "usa", "united states", "america")
_add("CA", "ca", "can", "canada")
_add("MX", "mx", "mex", "mexico")
_add("AR", "arg", "argentina")
_add("MT", "mt", "mlt", "malta", "maltese")
_add("TR", "tr", "tur", "turkey", "turkiye", "turkish")
_add("GR", "gr", "gre", "greece", "greek")
_add("AL", "al", "alb", "albania", "shqip")
_add("PL", "pl", "pol", "poland", "polska")
_add("RO", "ro", "rou", "romania")
_add("RS", "rs", "srb", "serbia")
_add("HR", "hr", "cro", "croatia", "hrvatska")
_add("BA", "ba", "bih", "bosnia")
_add("SI", "si", "slo", "slovenia")
_add("HU", "hu", "hun", "hungary")
_add("CZ", "cz", "cze", "czech")
_add("SK", "sk", "svk", "slovakia")
_add("BG", "bg", "bul", "bulgaria")
_add("SE", "se", "swe", "sweden", "sverige")
_add("NO", "no", "nor", "norway", "norge")
_add("DK", "dk", "den", "denmark", "danmark")
_add("FI", "fi", "fin", "finland")
_add("RU", "ru", "rus", "russia")
_add("UA", "ua", "ukr", "ukraine")
_add("IN", "in", "ind", "india")
_add("PK", "pk", "pak", "pakistan")
_add("AU", "au", "aus", "australia")
_add("NZ", "nz", "new zealand")
_add("ZA", "za", "rsa", "south africa")
_add("AE", "ae", "uae")
_add("SA", "ksa", "saudi")
_add("ARB", "ar", "arab", "arabic", "mena")
_add("AF", "afr", "africa")
_add("LAT", "latino", "latin", "lat")
_add("EXYU", "exyu", "ex yu", "yu")
_add("CY", "cy", "cyp", "cyprus")
_add("TH", "th", "tha", "thailand", "thai")
_add("PH", "ph", "phl", "philippines", "philipines", "pinoy")
_add("ID", "indonesia", "indo")
_add("JP", "jp", "jpn", "japan")
_add("IL", "il", "isr", "israel", "hebrew")
_add("VN", "vn", "vie", "vietnam")
_add("KR", "kr", "kor", "korea")
_add("CN", "cn", "chn", "china", "chinese")
_add("HK", "hk", "hong kong")
_add("TW", "tw", "taiwan")
_add("MY", "my", "malaysia")
_add("SG", "sg", "singapore")
_add("BD", "bd", "bangladesh", "bangla")
_add("LK", "lk", "sri lanka")
_add("NG", "ng", "nigeria")
_add("KE", "ke", "kenya")
_add("GH", "gh", "ghana")
_add("EG", "eg", "egypt")
_add("MK", "mk", "macedonia")
_add("ME", "montenegro")
_add("LT", "lt", "lithuania")
_add("LV", "lv", "latvia")
_add("EE", "ee", "estonia")
_add("IS", "iceland")
_add("LU", "lu", "luxembourg")
_add("CL", "cl", "chile")
_add("CO", "co", "colombia")
_add("PE", "pe", "peru")
_add("VE", "ve", "venezuela")
_add("DO", "dominican")

QUALITY = {
    "hd", "fhd", "uhd", "sd", "hq", "lq", "4k", "8k", "hevc", "h265", "h264", "x265", "1080p", "1080", "720p", "720",
    "2160p", "50fps", "60fps", "25fps", "fps", "raw", "backup", "bkp", "bk", "vip", "multi", "multiaudio", "geo",
    "geoblocked", "alt", "direct", "orig", "original", "premium", "ott", "iptv", "live", "new", "test", "s", "op", "opt",
    "plus+", "mono", "stereo", "dolby", "ac3", "eac3", "dd", "low", "high", "mobile", "local", "feed", "sat",
}
DROP = {"tv", "channel", "the", "television", "network", "uk", "gb"}
NUMWORDS = {"one": "1", "two": "2", "three": "3", "four": "4", "five": "5", "uno": "1", "due": "2", "tre": "3"}
SUPERSCRIPT = {
    "ᴴᴰ": " hd ", "ᶠᴴᴰ": " fhd ", "ᵁᴴᴰ": " uhd ", "ᴿᴬᵂ": " raw ", "ʀᴀᴡ": " raw ", "ᴴᴱᵛᶜ": " hevc ",
    "⁴ᴷ": " 4k ", "ˢᴰ": " sd ", "ᵀᴿ": " ", "ᴸᴵⱽᴱ": " live ", "ᴮᴷ": " bk ", "ᴴᴰ⁺": " hd ",
}
SEP_CHARS = set(":|-])•»/>*·–—_")
_BRACKET = re.compile(r"[\[({][^\])}]{0,14}[\])}]")
_SUFFIX = re.compile(r"[\s(\[|]+([A-Za-z]{2,3})[)\]|]*\s*$")


def strip_accents(s):
    return "".join(c for c in unicodedata.normalize("NFD", s) if unicodedata.category(c) != "Mn")


def country_of(tok):
    return COUNTRY.get(tok.strip().lower())


def split_country(raw, hint=""):
    s = raw.strip()
    for k, v in SUPERSCRIPT.items():
        if k in s:
            s = s.replace(k, v)
    s = s.strip()
    dot = s.rfind(".")
    if 0 < dot >= len(s) - 4 and " " not in s:
        c = country_of(s[dot + 1:])
        if c:
            return c, s[:dot]
    lead = s.lstrip("|[({ #★⭐*")
    sep = next((i for i, ch in enumerate(lead) if ch in SEP_CHARS), -1)
    if 1 <= sep <= 16:
        c = country_of(lead[:sep])
        if c:
            rest = lead[sep + 1:].lstrip("".join(SEP_CHARS) + " |])")
            if rest.strip():
                return c, rest
    sp = lead.find(" ")
    # "UK Sky Sports": only when the rest is written in normal case (in an all-capitals name "AL JAZEERA" is no country)
    if 2 <= sp <= 3 and any(ch.islower() for ch in lead[sp + 1:]):
        code = lead[:sp]
        if code.isupper():
            c = country_of(code)
            if c:
                return c, lead[sp + 1:]
    # a short label that is not a country ("RK:", "PRIME:", "AT&T:", "TUBI |"): the provider's own tag – dropped,
    # and the country is then taken from the rest of the name or the folder
    if 1 <= sep <= 12:
        tag = lead[:sep].strip()
        rest = lead[sep + 1:].lstrip("".join(SEP_CHARS) + " |])")
        if tag and rest.strip() and re.fullmatch(r"[A-Z0-9&+.\- ]{1,12}", tag) and len(rest.strip()) >= 2:
            c2, r2 = split_country(rest, hint)
            return c2, r2
    m = _SUFFIX.search(s)
    if m:
        c = country_of(m.group(1))
        if c and (m.group(1).isupper() or "(" in m.group(0) or "[" in m.group(0)):
            return c, s[:m.start()]
    if hint:
        hc = split_country(hint, "")[0]
        if hc:
            return hc, s
    return "", s


def tokens(rest):
    s = strip_accents(rest).lower()

    def br(m):
        inner = m.group(0)[1:-1].strip()
        return f" {inner} " if any(ch.isdigit() for ch in inner) and len(inner) <= 2 else " "

    s = _BRACKET.sub(br, s)
    s = s.replace("+", " plus ").replace("&", " and ")
    out = []
    sb = []

    def flush():
        if not sb:
            return
        t = "".join(sb)
        sb.clear()
        t = NUMWORDS.get(t, t)
        if t == "sports":
            t = "sport"
        elif t == "movies":
            t = "movie"
        elif t == "cinemas":
            t = "cinema"
        if t in ("fps", "p", "i"):
            if out and out[-1].isdigit() and len(out[-1]) >= 2:
                out.pop()
            return
        if len(t) == 1 and t.isalpha():
            return
        if t in QUALITY or t in DROP:
            return
        out.append(t)

    for ch in s:
        if ch.isalnum():
            if sb and ch.isdigit() != sb[-1].isdigit() and len(sb) > 2:
                flush()
            sb.append(ch)
        else:
            flush()
    flush()
    return out


def parse(raw, hint=""):
    country, rest = split_country(raw, hint)
    toks = tokens(rest)
    return country, "".join(toks), toks
