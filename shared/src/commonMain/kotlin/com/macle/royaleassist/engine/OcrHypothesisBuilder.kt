package com.macle.royaleassist.engine

import com.macle.royaleassist.lookup.StringSim
import com.macle.royaleassist.ocr.OcrLine
import com.macle.royaleassist.pipeline.OcrOutcome
import kotlin.math.abs
import kotlin.math.min

/** Builds search hypotheses without throwing away competing recognizer readings too early. */
object OcrHypothesisBuilder {
    fun from(outcome: OcrOutcome): OpponentClues {
        val primary = outcome.pick.name
        val hint = outcome.pick.hint()
        if (primary == null) {
            return OpponentClues(
                names = emptyList(),
                clan = hint.clan,
                noClan = hint.noClan,
                league = hint.league,
                trophies = hint.trophies,
            )
        }

        val allReadings = buildList {
            add(primary)
            addAll(outcome.raw.values.flatten())
            addAll(outcome.lines)
        }
        val hypotheses = allReadings
            .filter { sameTextRow(primary, it) }
            .filter { ScriptsForEngine.hasName(it.text) }
            .distinctBy { StringSim.compact(it.text) }
            .sortedWith(
                compareByDescending<OcrLine> { it.confidence }
                    .thenByDescending { it.warmth }
            )
            .take(CandidateRanker.MAX_HYPOTHESES)
            .map { NameHypothesis(it.text.trim(), it.confidence, it.source) }

        return OpponentClues(
            names = hypotheses,
            clan = hint.clan,
            noClan = hint.noClan,
            league = hint.league,
            trophies = hint.trophies,
        )
    }

    private fun sameTextRow(anchor: OcrLine, candidate: OcrLine): Boolean {
        if (candidate === anchor || candidate == anchor) return true
        val a = anchor.box
        val b = candidate.box
        val minHeight = min(a.height, b.height).coerceAtLeast(1)
        val verticalOverlap = (min(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0)
        val verticalFit = verticalOverlap.toDouble() / minHeight
        if (verticalFit < 0.35) return false

        val minWidth = min(a.width, b.width).coerceAtLeast(1)
        val horizontalOverlap = (min(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0)
        val horizontalFit = horizontalOverlap.toDouble() / minWidth
        return horizontalFit >= 0.25 || abs(a.centerY - b.centerY) <= minHeight * 0.15
    }

    private object ScriptsForEngine {
        fun hasName(text: String): Boolean =
            StringSim.compact(text).length >= 3 && text.any(Char::isLetter)
    }
}
