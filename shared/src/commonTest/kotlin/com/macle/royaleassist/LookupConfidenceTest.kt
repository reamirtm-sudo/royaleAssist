package com.macle.royaleassist

import com.macle.royaleassist.lookup.LookupChain
import com.macle.royaleassist.lookup.PlayerHit
import com.macle.royaleassist.ocr.Box
import com.macle.royaleassist.ocr.NamePick
import com.macle.royaleassist.ocr.NamePicker
import com.macle.royaleassist.ocr.OcrLine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LookupConfidenceTest {
    @Test
    fun nameOnlyMatchRequiresNearExactSimilarity() {
        val player = PlayerHit("Macle", "ABC123")
        val borderline = LookupChain.Scored(player, 0.90, 0.0, 0.90)
        val confirmed = LookupChain.Scored(player, 0.94, 0.0, 0.94)

        assertFalse(LookupChain.isStrong(borderline, clan = null, noClan = false))
        assertTrue(LookupChain.isStrong(confirmed, clan = null, noClan = false))
    }

    @Test
    fun weakOcrConfidenceRequiresUserConfirmation() {
        val player = PlayerHit("Macle", "ABC123")
        val match = LookupChain.Scored(player, 0.97, 0.0, 0.97)

        assertFalse(
            LookupChain.isStrong(match, clan = null, noClan = false, ocrConfidence = 0.30f),
            "a weak OCR reading must not auto-confirm a likely match",
        )
        assertTrue(
            LookupChain.isStrong(match, clan = null, noClan = false, ocrConfidence = 0.80f),
        )
        assertTrue(
            LookupChain.isStrong(match, clan = null, noClan = false, ocrConfidence = null),
            "typed and manually selected names have no OCR confidence gate",
        )
        assertFalse(LookupChain.allowsAutomaticConfirmation(0.30f))
        assertTrue(LookupChain.allowsAutomaticConfirmation(null))
        assertTrue(LookupChain.allowsAutomaticConfirmation(0.80f))
    }

    @Test
    fun manualLineSelectionDoesNotCarryWeakOcrConfidence() {
        val line = OcrLine("Macle", Box(0, 0, 100, 24), 0.2f, "latin")
        assertEquals(0.2f, NamePick(line, null).hint().nameConfidence)
        assertNull(NamePicker.pickWithName(line, listOf(line)).hint().nameConfidence)
    }

    @Test
    fun clanEvidenceKeepsExistingThreshold() {
        val player = PlayerHit("Macle", "ABC123", "Kings & Queens")
        val match = LookupChain.Scored(player, 0.88, 0.98, 0.92)
        assertTrue(LookupChain.isStrong(match, clan = "Kings & Queens", noClan = false))
    }
}
