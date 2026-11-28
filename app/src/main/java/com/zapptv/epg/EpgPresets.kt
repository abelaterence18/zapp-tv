package com.zapptv.epg

/**
 * Free, community maintained XMLTV guides per country (epgshare01 – rebuilt daily, ~3-4 days ahead).
 * Users can add any other XMLTV URL in Settings → TV Guide → Sources.
 */
object EpgPresets {
    data class Preset(val code: String, val name: String, val urls: List<String>)

    private fun es(vararg files: String) = files.map { "https://epgshare01.online/epgshare01/epg_ripper_$it.xml.gz" }

    val ALL: List<Preset> = listOf(
        Preset("GB", "United Kingdom", es("UK1")),
        Preset("IE", "Ireland", es("IE1")),
        Preset("IT", "Italy", es("IT1")),
        Preset("ES", "Spain", es("ES1")),
        Preset("DE", "Germany", es("DE1")),
        Preset("FR", "France", es("FR1")),
        Preset("PT", "Portugal", es("PT1")),
        Preset("NL", "Netherlands", es("NL1")),
        Preset("BE", "Belgium", es("BE2")),
        Preset("CH", "Switzerland", es("CH1")),
        Preset("AT", "Austria", es("AT1")),
        Preset("US", "United States", es("US2")),
        Preset("CA", "Canada", es("CA2")),
        Preset("AU", "Australia", es("AU1")),
        Preset("TR", "Turkey", es("TR1")),
        Preset("GR", "Greece", es("GR1")),
        Preset("AL", "Albania", es("AL1")),
        Preset("PL", "Poland", es("PL1")),
        Preset("RO", "Romania", es("RO1")),
        Preset("HU", "Hungary", es("HU1")),
        Preset("CZ", "Czechia", es("CZ1")),
        Preset("SE", "Sweden", es("SE1")),
        Preset("NO", "Norway", es("NO1")),
        Preset("DK", "Denmark", es("DK1")),
        Preset("FI", "Finland", es("FI1")),
        Preset("BR", "Brazil", es("BR1")),
        Preset("MX", "Mexico", es("MX1")),
        Preset("IN", "India", es("IN1")),
        Preset("ZA", "South Africa", es("ZA1")),
        Preset("ARB", "Arabic / beIN", es("BEIN1", "AE1")),
        Preset("SPORT", "Sport channels (worldwide)", es("DAZN1", "BEIN1"))
    )

    fun byCode(code: String) = ALL.firstOrNull { it.code == code }
}
