package com.macle.royaleassist

import com.macle.royaleassist.engine.CandidateRanker
import com.macle.royaleassist.engine.CandidateResolution
import com.macle.royaleassist.engine.NameHypothesis
import com.macle.royaleassist.engine.OpponentClues
import com.macle.royaleassist.lookup.PlayerHit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CandidateRankerTest {
    private val ranker = CandidateRanker()

    @Test
    fun exactNameAndClanSelectTheMatchingPlayer() {
        val clues = OpponentClues(
            names = listOf(NameHypothesis("MasterX", 0.95f, "latin")),
            clan = "Night Crew",
        )
        val result = ranker.resolve(
            clues,
            listOf(
                PlayerHit("MasterX", "AAA111", "Other Clan"),
                PlayerHit("MasterX", "BBB222", "Night Crew"),
            ),
        )
        val found = assertIs<CandidateResolution.Found>(result)
        assertEquals("BBB222", found.player.hit.tag)
        assertEquals(1.0, found.player.clanScore)
    }

    @Test
    fun sameNameAndSameClanRemainAmbiguous() {
        val clues = OpponentClues(
            names = listOf(NameHypothesis("MasterX", 0.99f, "latin")),
            clan = "Night Crew",
        )
        val result = ranker.resolve(
            clues,
            listOf(
                PlayerHit("MasterX", "AAA111", "Night Crew"),
                PlayerHit("MasterX", "BBB222", "Night Crew"),
            ),
        )
        assertIs<CandidateResolution.Ambiguous>(result)
    }

    @Test
    fun rejectsWeakNameInsteadOfGuessing() {
        val clues = OpponentClues(
            names = listOf(NameHypothesis("Mstr", 0.55f, "latin")),
            clan = "Night Crew",
        )
        val result = ranker.resolve(clues, listOf(PlayerHit("MasterX", "AAA111", "Night Crew")))
        assertIs<CandidateResolution.NoMatch>(result)
    }

    @Test
    fun noClanClueDoesNotAccidentallySelectSomeonesClan() {
        val clues = OpponentClues(
            names = listOf(NameHypothesis("MasterX", 0.99f, "latin")),
            noClan = true,
        )
        val result = ranker.resolve(
            clues,
            listOf(
                PlayerHit("MasterX", "AAA111", "Night Crew"),
                PlayerHit("MasterX", "BBB222", null),
            ),
        )
        val found = assertIs<CandidateResolution.Found>(result)
        assertEquals("BBB222", found.player.hit.tag)
    }

    @Test
    fun usesAlternativeOcrHypothesisWhenPrimaryWasWrong() {
        val clues = OpponentClues(
            names = listOf(
                NameHypothesis("MasteX", 0.82f, "latin"),
                NameHypothesis("MasterX", 0.78f, "japanese"),
            ),
            clan = "Night Crew",
        )
        val result = ranker.resolve(clues, listOf(PlayerHit("MasterX", "BBB222", "Night Crew")))
        val found = assertIs<CandidateResolution.Found>(result)
        assertEquals("BBB222", found.player.hit.tag)
    }
    @Test
    fun rejectsAnExactButLowConfidenceOcrGuess() {
        val clues = OpponentClues(
            names = listOf(NameHypothesis("MasterX", 0.30f, "latin")),
            clan = "Night Crew",
        )
        val result = ranker.resolve(clues, listOf(PlayerHit("MasterX", "AAA111", "Night Crew")))
        assertIs<CandidateResolution.NoMatch>(result)
    }

    @Test
    fun penalizesNonLatinTextFromAnIncompatibleRecognizer() {
        val clues = OpponentClues(
            names = listOf(NameHypothesis("마스터엑스", 0.99f, "chinese")),
            clan = "Night Crew",
        )
        val result = ranker.resolve(clues, listOf(PlayerHit("마스터엑스", "AAA111", "Night Crew")))
        assertIs<CandidateResolution.NoMatch>(result)
    }

}
