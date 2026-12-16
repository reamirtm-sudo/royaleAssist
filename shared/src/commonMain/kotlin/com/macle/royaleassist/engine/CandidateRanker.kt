package com.macle.royaleassist.engine

import com.macle.royaleassist.lookup.PlayerHit
import com.macle.royaleassist.lookup.StringSim
import com.macle.royaleassist.ocr.Scripts
import com.macle.royaleassist.text.UScript

/**
 * Deterministic player matching. The ranker deliberately prefers "not sure" over selecting a
 * similarly named player whose clan does not match.
 */
class CandidateRanker(
    private val minNameWithClan: Double = 0.84,
    private val minClan: Double = 0.82,
    private val minNameWithoutClan: Double = 0.94,
    private val minSeparation: Double = 0.08,
) {
    fun resolve(clues: OpponentClues, hits: List<PlayerHit>): CandidateResolution {
        val hypotheses = clues.names
            .filter { it.normalizedText.isNotBlank() }
            .take(MAX_HYPOTHESES)
        if (hypotheses.isEmpty()) return CandidateResolution.NoMatch(emptyList())

        val scored = hits
            .filter { it.tag.isNotBlank() && it.name.isNotBlank() }
            .map { score(it, clues, hypotheses) }
            .groupBy { it.hit.tag.trim().removePrefix("#").uppercase() }
            .values
            .mapNotNull { sameTag -> sameTag.maxByOrNull { it.totalScore } }
            .sortedWith(
                compareByDescending<ScoredPlayer> { it.totalScore }
                    .thenByDescending { it.nameScore }
                    .thenByDescending { it.clanScore ?: 0.0 }
            )
            .take(MAX_CANDIDATES)

        if (scored.isEmpty()) return CandidateResolution.NoMatch(emptyList())

        val plausible = scored.filter { isPlausible(it, clues) }
        val best = plausible.firstOrNull() ?: return CandidateResolution.NoMatch(scored)

        val second = plausible.getOrNull(1)
        if (second != null && best.totalScore - second.totalScore < minSeparation) {
            return CandidateResolution.Ambiguous(plausible.take(MAX_CANDIDATES))
        }
        return CandidateResolution.Found(best)
    }

    private fun score(
        hit: PlayerHit,
        clues: OpponentClues,
        hypotheses: List<NameHypothesis>,
    ): ScoredPlayer {
        val nameScore = hypotheses.maxOf { hypothesis ->
            val confidence = hypothesis.confidence.coerceIn(0f, 1f)
            val confidenceWeight = 0.65 + 0.35 * confidence
            val dominant = Scripts.dominant(hypothesis.text)
            val source = hypothesis.source.removeSuffix("+2nd")
            val multilingualSource = source in setOf("latin", "chinese", "japanese", "korean", "devanagari", "tesseract-ara", "tesseract-rus")
            val scriptFit = if (dominant == UScript.LATIN || !multilingualSource) {
                1.0
            } else {
                Scripts.fitFraction(hypothesis.text, source)
            }
            val scriptWeight = 0.80 + 0.20 * scriptFit
            StringSim.similarity(hit.name, hypothesis.normalizedText) * confidenceWeight * scriptWeight
        }

        val clanScore = when {
            !clues.clan.isNullOrBlank() -> StringSim.clanSimilarity(hit.clanName, clues.clan)
            clues.noClan -> if (hit.clanName.isNullOrBlank()) 1.0 else 0.0
            else -> null
        }

        val totalScore = when {
            clanScore == null -> nameScore
            else -> nameScore * 0.68 + clanScore * 0.32
        }
        return ScoredPlayer(hit, nameScore, clanScore, totalScore)
    }

    private fun isPlausible(candidate: ScoredPlayer, clues: OpponentClues): Boolean = when {
        !clues.clan.isNullOrBlank() ->
            candidate.nameScore >= minNameWithClan && (candidate.clanScore ?: 0.0) >= minClan
        clues.noClan ->
            candidate.nameScore >= minNameWithClan && candidate.clanScore == 1.0
        else -> candidate.nameScore >= minNameWithoutClan
    }

    companion object {
        const val MAX_HYPOTHESES = 3
        const val MAX_CANDIDATES = 5
    }
}
