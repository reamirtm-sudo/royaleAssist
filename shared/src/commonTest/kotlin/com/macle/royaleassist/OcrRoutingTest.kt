package com.macle.royaleassist

import com.macle.royaleassist.ocr.Box
import com.macle.royaleassist.ocr.OcrLine
import com.macle.royaleassist.ocr.OcrRouting
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OcrRoutingTest {
    private fun line(
        text: String,
        top: Int,
        bottom: Int,
        confidence: Float = 0.8f,
        source: String = "latin",
        warmth: Double = 0.0,
    ) = OcrLine(text, Box(80, top, 300, bottom), confidence, source, warmth = warmth)

    @Test
    fun acceptsClearLatinNameAndClan() {
        val lines = listOf(
            line("MasterX", 100, 150, confidence = 0.56f, warmth = 0.30),
            line("Night Crew", 156, 184, confidence = 0.81f),
        )
        assertTrue(OcrRouting.canUseLatinFastPath(lines))
    }

    @Test
    fun fallsBackWhenNameIsNotWarmOrNotConfident() {
        val clan = line("Night Crew", 156, 184, confidence = 0.81f)
        assertFalse(
            OcrRouting.canUseLatinFastPath(
                listOf(line("MasterX", 100, 150, confidence = 0.8f, warmth = 0.02), clan)
            )
        )
        assertFalse(
            OcrRouting.canUseLatinFastPath(
                listOf(line("MasterX", 100, 150, confidence = 0.3f, warmth = 0.30), clan)
            )
        )
    }

    @Test
    fun acceptsClearLatinNameWithExplicitNoClan() {
        val name = line("MasterX", 100, 150, confidence = 0.8f, warmth = 0.30)
        val noClan = line("No Clan", 156, 184, confidence = 0.75f)
        assertTrue(OcrRouting.canUseLatinFastPath(listOf(name, noClan)))
    }

    @Test
    fun fallsBackWhenClanIsMissingOrUsesAnotherScript() {
        val name = line("MasterX", 100, 150, confidence = 0.8f, warmth = 0.30)
        assertFalse(OcrRouting.canUseLatinFastPath(listOf(name)))
        assertFalse(
            OcrRouting.canUseLatinFastPath(
                listOf(name, line("时光", 156, 184, source = "chinese"))
            )
        )
    }
}
