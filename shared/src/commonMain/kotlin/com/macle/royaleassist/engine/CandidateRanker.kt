package com.macle.royaleassist.engine

import com.macle.royaleassist.lookup.PlayerHit
import com.macle.royaleassist.lookup.StringSim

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
            val confidenceWeight = 0.90 + 0.10 * hypothesis.confidence.coerceIn(0f, 1f)
            StringSim.similarity(hit.name, hypothesis.normalizedText) * confidenceWeight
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
