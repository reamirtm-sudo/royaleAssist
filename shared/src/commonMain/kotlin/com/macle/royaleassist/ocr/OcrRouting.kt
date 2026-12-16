package com.macle.royaleassist.ocr

/**
 * Conservative routing for Android OCR.
 *
 * A clean warm Latin name plus a readable Latin clan (or an explicit Latin "No Clan" marker)
 * is enough to skip the secondary script models. Ambiguous/missing clan text still falls back.
 */
object OcrRouting {
    const val MIN_NAME_CONFIDENCE = 0.50f
    const val MIN_CLAN_CONFIDENCE = 0.45f
    const val MIN_NO_CLAN_CONFIDENCE = 0.40f
    const val MIN_LETTERS = 3
    const val MIN_SCRIPT_FIT = 0.95

    fun canUseLatinFastPath(lines: List<OcrLine>): Boolean {
        val pick = NamePicker.pick(lines)
        val name = pick.name ?: return false
        val nameIsClear = name.source == "latin" &&
            name.warmth >= NamePicker.WARM &&
            name.confidence >= MIN_NAME_CONFIDENCE &&
            Scripts.letterCount(name.text) >= MIN_LETTERS &&
            Scripts.fitFraction(name.text, name.source) >= MIN_SCRIPT_FIT
        if (!nameIsClear) return false

        val clan = pick.clan
        if (clan != null) {
            return clan.source == "latin" &&
                clan.confidence >= MIN_CLAN_CONFIDENCE &&
                Scripts.letterCount(clan.text) >= MIN_LETTERS &&
                Scripts.fitFraction(clan.text, clan.source) >= MIN_SCRIPT_FIT
        }

        if (!pick.noClan) return false
        val placeholder = lines
            .filter { ClanText.isNoClanPlaceholder(it.text) && it.box.top >= name.box.centerY }
            .maxByOrNull { it.confidence }
            ?: return false
        return placeholder.source == "latin" &&
            placeholder.confidence >= MIN_NO_CLAN_CONFIDENCE &&
            Scripts.fitFraction(placeholder.text, placeholder.source) >= MIN_SCRIPT_FIT
    }
}
