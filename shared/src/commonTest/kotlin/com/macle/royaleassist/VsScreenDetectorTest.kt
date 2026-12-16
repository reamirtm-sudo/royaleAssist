package com.macle.royaleassist

import com.macle.royaleassist.ocr.Box
import com.macle.royaleassist.ocr.OcrLine
import com.macle.royaleassist.ocr.VsScreenDetector
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VsScreenDetectorTest {
    private fun line(text: String, box: Box, confidence: Float = 0.9f) =
        OcrLine(text, box, confidence, "latin")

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
    fun rejectsInvalidScreenDimensions() {
        val marker = line("VS", Box(450, 470, 550, 525))
        assertFalse(VsScreenDetector.isVsScreen(listOf(marker), 0, 1000))
    }
}
