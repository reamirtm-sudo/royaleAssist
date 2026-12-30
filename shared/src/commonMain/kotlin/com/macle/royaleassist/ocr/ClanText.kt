package com.macle.royaleassist.ocr

import com.macle.royaleassist.lookup.StringSim

/** Text shown in the clan slot when the player has no clan, across supported game locales. */
object ClanText {
    private val PLACEHOLDERS = listOf(
        "No Clan", "Pas de clan", "Kein Clan", "Sin clan", "Nessun clan", "Sem clã",
        "Geen clan", "Ingen klan", "Klan yok", "Не в клане", "Нет клана",
        "Không có Hội", "لا عشيرة", "لا توجد قبيلة", "بدون قبیله",
        "Tidak ada Klan", "Tiada Klan", "ไม่มีแคลน",
        "클랜 없음", "無部落", "无部落", "クランなし",
        // ML Kit's Latin model reading "Не в клане" / "Нет клана".
        "He B KNaHe", "He B KAaHe", "HeT KnaHa",
    ).map { StringSim.compact(it) }.toSet()

    /** True for localized no-clan labels and close OCR readings of them. */
    fun isNoClanPlaceholder(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val c = StringSim.compact(text)
        if (c.isEmpty()) return false
        return c in PLACEHOLDERS || PLACEHOLDERS.any { p -> p.length >= 4 && StringSim.similarity(text, p) >= 0.9 }
    }
}
