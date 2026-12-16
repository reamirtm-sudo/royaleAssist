package com.macle.royaleassist

import com.macle.royaleassist.engine.LatestDeckResult
import com.macle.royaleassist.engine.LookupEvent
import com.macle.royaleassist.engine.LookupProblem
import com.macle.royaleassist.engine.NameHypothesis
import com.macle.royaleassist.engine.OpponentClues
import com.macle.royaleassist.engine.OpponentLookupDataSource
import com.macle.royaleassist.engine.OpponentLookupEngine
import com.macle.royaleassist.engine.PlayerSearchResponse
import com.macle.royaleassist.lookup.DeckCard
import com.macle.royaleassist.lookup.LastBattle
import com.macle.royaleassist.lookup.PlayerHit
import com.macle.royaleassist.lookup.RecentDeck
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.toList
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OpponentLookupEngineTest {
    private val cards = (1..8).map { DeckCard("card-$it", null, null) }
    private val battle = LastBattle("Ladder", 1_000L, cards, "test")

    @Test
    fun firstDeckIsEmittedBeforeOptionalEnrichment() = runTest {
        val source = object : OpponentLookupDataSource {
            override suspend fun searchPlayers(query: String, exact: Boolean) =
                PlayerSearchResponse(listOf(PlayerHit("MasterX", "AAA111", "Night Crew")))

            override suspend fun loadLatestDeck(playerTag: String) =
                LatestDeckResult.Found(battle, listOf(RecentDeck(cards)))

            override suspend fun loadExtraDecks(playerTag: String, current: List<RecentDeck>): List<RecentDeck> {
                error("Optional enrichment is allowed to fail.")
            }
        }
        val events = OpponentLookupEngine(source).lookup(
            OpponentClues(listOf(NameHypothesis("MasterX", 0.99f, "latin")), clan = "Night Crew")
        ).toList()

        val firstDeckIndex = events.indexOfFirst { it is LookupEvent.DeckReady }
        val extraStageIndex = events.indexOfFirst {
            it is LookupEvent.StageChanged &&
                it.stage == com.macle.royaleassist.engine.LookupStage.LOADING_EXTRA_DECKS
        }
        assertTrue(firstDeckIndex >= 0)
        assertTrue(extraStageIndex > firstDeckIndex)
        assertTrue(events.any { it is LookupEvent.StageChanged && it.stage == com.macle.royaleassist.engine.LookupStage.COMPLETE })
        assertTrue(events.none { it is LookupEvent.Failed && it.problem == LookupProblem.DECK_UNAVAILABLE })
    }

    @Test
    fun totalSearchFailureIsNotReportedAsPlayerNotFound() = runTest {
        val source = object : OpponentLookupDataSource {
            override suspend fun searchPlayers(query: String, exact: Boolean): PlayerSearchResponse =
                PlayerSearchResponse(emptyList(), errors = listOf("offline"))

            override suspend fun loadLatestDeck(playerTag: String): LatestDeckResult =
                error("Deck lookup must not run when player search failed.")
        }
        val events = OpponentLookupEngine(source).lookup(
            OpponentClues(listOf(NameHypothesis("MasterX", 0.99f, "latin")), clan = "Night Crew")
        ).toList()

        val failure = events.filterIsInstance<LookupEvent.Failed>().single()
        assertIs<LookupProblem>(failure.problem)
        assertTrue(failure.problem == LookupProblem.NETWORK_ERROR)
    }
    @Test
    fun clanFallbackCanResolvePlayerAfterNameSearchMisses() = runTest {
        val source = object : OpponentLookupDataSource {
            override suspend fun searchPlayers(query: String, exact: Boolean) =
                PlayerSearchResponse(emptyList())

            override suspend fun searchClanMembers(clanName: String) =
                PlayerSearchResponse(listOf(PlayerHit("MasterX", "CCC333", "Night Crew")))

            override suspend fun loadLatestDeck(playerTag: String) =
                LatestDeckResult.Found(battle, listOf(RecentDeck(cards)))
        }
        val events = OpponentLookupEngine(source).lookup(
            OpponentClues(listOf(NameHypothesis("MasterX", 0.99f, "latin")), clan = "Night Crew")
        ).toList()

        assertTrue(events.any {
            it is LookupEvent.StageChanged &&
                it.stage == com.macle.royaleassist.engine.LookupStage.SEARCHING_CLAN
        })
        assertTrue(events.any { it is LookupEvent.PlayerFound && it.player.hit.tag == "CCC333" })
        assertTrue(events.any { it is LookupEvent.DeckReady && it.tag == "CCC333" })
    }

}
