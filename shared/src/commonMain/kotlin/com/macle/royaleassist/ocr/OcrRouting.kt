package com.macle.royaleassist.ocr

/**
 * Conservative routing for the Android OCR fast path.
 *
 * A Latin-only pass is accepted only when it has both a warm, readable player-name candidate
 * and a readable Latin clan line. Any ambiguity falls back to all script recognizers.
 */
object OcrRouting {
    const val MIN_NAME_CONFIDENCE = 0.50f
    const val MIN_CLAN_CONFIDENCE = 0.45f
    const val MIN_LETTERS = 3
    const val MIN_SCRIPT_FIT = 0.95

    fun canUseLatinFastPath(lines: List<OcrLine>): Boolean {
        val pick = NamePicker.pick(lines)
        val name = pick.name ?: return false
        val clan = pick.clan ?: return false

        return name.source == "latin" &&
            name.warmth >= NamePicker.WARM &&
            name.confidence >= MIN_NAME_CONFIDENCE &&
            Scripts.letterCount(name.text) >= MIN_LETTERS &&
            Scripts.fitFraction(name.text, name.source) >= MIN_SCRIPT_FIT &&
            clan.source == "latin" &&
            clan.confidence >= MIN_CLAN_CONFIDENCE &&
            Scripts.letterCount(clan.text) >= MIN_LETTERS &&
            Scripts.fitFraction(clan.text, clan.source) >= MIN_SCRIPT_FIT
    }
}
