package com.macle.royaleassist

import com.macle.royaleassist.engine.OcrHypothesisBuilder
import com.macle.royaleassist.ocr.Box
import com.macle.royaleassist.ocr.NamePick
import com.macle.royaleassist.ocr.OcrLine
import com.macle.royaleassist.pipeline.OcrOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OcrHypothesisBuilderTest {
    @Test
    fun keepsOverlappingNameReadingsButNotTheClanLine() {
        val primary = OcrLine("MasteX", Box(10, 100, 150, 130), 0.91f, "latin", warmth = 0.30)
        val alternate = OcrLine("MasterX", Box(12, 101, 151, 131), 0.84f, "japanese")
        val clan = OcrLine("Night Crew", Box(12, 136, 145, 158), 0.96f, "latin")
        val outcome = OcrOutcome(
            lines = listOf(primary, clan),
            pick = NamePick(primary, clan),
            tesseractUsed = false,
            millis = 15,
            raw = mapOf(
                "latin" to listOf(primary, clan),
                "japanese" to listOf(alternate),
            ),
        )

        val clues = OcrHypothesisBuilder.from(outcome)

        assertEquals("Night Crew", clues.clan)
        assertEquals(2, clues.names.size)
        assertTrue(clues.names.any { it.text == "MasteX" })
        assertTrue(clues.names.any { it.text == "MasterX" })
        assertTrue(clues.names.none { it.text == "Night Crew" })
    }
}
