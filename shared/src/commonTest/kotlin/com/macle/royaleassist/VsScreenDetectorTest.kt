package com.macle.royaleassist

import com.macle.royaleassist.ocr.Box
import com.macle.royaleassist.ocr.OcrLine
import com.macle.royaleassist.ocr.VsScreenDetector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VsScreenDetectorTest {
    private fun line(text: String, box: Box, confidence: Float = 0.9f, warmth: Float = 0f) =
        OcrLine(text, box, confidence, "latin").copy(warmth = warmth)

    @Test
    fun acceptsStandaloneVsNearScreenCenter() {
        val marker = line("V.S.", Box(450, 470, 550, 525))
        assertTrue(VsScreenDetector.isVsScreen(listOf(marker), 1000, 1000))
    }

    @Test
    fun rejectsVsTextAwayFromCenter() {
        val marker = line("VS", Box(20, 40, 90, 90))
        assertFalse(VsScreenDetector.isVsScreen(listOf(marker), 1000, 1000))
    }

    @Test
    fun rejectsLowConfidenceOrUnrelatedText() {
        val weak = line("VS", Box(450, 470, 550, 525), confidence = 0.1f)
        val unrelated = line("VEST", Box(450, 470, 550, 525))
        assertFalse(VsScreenDetector.isVsScreen(listOf(weak), 1000, 1000))
        assertFalse(VsScreenDetector.isVsScreen(listOf(unrelated), 1000, 1000))
    }

    @Test
    fun picksOpponentFromUpperBannerNotLocalPlayerBelowVs() {
        val opponent = line("OpponentName", Box(120, 280, 430, 326), warmth = 0.25f)
        val marker = line("VS", Box(450, 470, 550, 525))
        val localPlayer = line("MyName", Box(120, 680, 430, 726), warmth = 0.25f)

        val pick = VsScreenDetector.pickOpponent(listOf(opponent, marker, localPlayer), 1000, 1000)

        assertEquals("OpponentName", pick.name?.text)
    }

    @Test
    fun opponentLinePoolExcludesVsMarkerAndLocalPlayer() {
        val opponent = line("OpponentName", Box(120, 280, 430, 326), warmth = 0.25f)
        val marker = line("VS", Box(450, 470, 550, 525))
        val localPlayer = line("MyName", Box(120, 680, 430, 726), warmth = 0.25f)

        val selected = VsScreenDetector.opponentLines(listOf(opponent, marker, localPlayer), 1000, 1000)

        assertEquals(listOf("OpponentName"), selected.map { it.text })
    }

    @Test
    fun fallsBackToUpperHalfWhenIntroMarkerDisappearsDuringCapture() {
        val opponent = line("OpponentName", Box(120, 280, 430, 326), warmth = 0.25f)
        val localPlayer = line("MyName", Box(120, 680, 430, 726), warmth = 0.25f)

        val pick = VsScreenDetector.pickOpponent(listOf(opponent, localPlayer), 1000, 1000)

        assertEquals("OpponentName", pick.name?.text)
    }

    @Test
    fun rejectsInvalidScreenDimensions() {
        val marker = line("VS", Box(450, 470, 550, 525))
        assertFalse(VsScreenDetector.isVsScreen(listOf(marker), 0, 1000))
    }
}
