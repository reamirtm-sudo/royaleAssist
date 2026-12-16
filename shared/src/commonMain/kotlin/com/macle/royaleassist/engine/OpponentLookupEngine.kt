package com.macle.royaleassist.engine

import com.macle.royaleassist.lookup.PlayerHit
import com.macle.royaleassist.lookup.RecentDeck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import com.macle.royaleassist.util.nowMillis

/**
 * Data boundary for the new engine. Implementations own HTTP, caching and parsing; this class owns
 * the order of work and emits a deck as soon as the primary battle-log response is available.
 */
interface OpponentLookupDataSource {
    suspend fun searchPlayers(query: String, exact: Boolean): PlayerSearchResponse
    suspend fun searchClanMembers(clanName: String): PlayerSearchResponse = PlayerSearchResponse(emptyList())
    suspend fun loadLatestDeck(playerTag: String): LatestDeckResult

    /** Optional enrichment. A failure here must never invalidate a deck already delivered. */
    suspend fun loadExtraDecks(playerTag: String, current: List<RecentDeck>): List<RecentDeck> = current
}

class OpponentLookupEngine(
    private val dataSource: OpponentLookupDataSource,
    private val ranker: CandidateRanker = CandidateRanker(),
    private val clock: () -> Long = ::nowMillis,
) {
    fun lookup(clues: OpponentClues): Flow<LookupEvent> = flow {
        val hypotheses = clues.names
            .filter { it.normalizedText.isNotBlank() }
            .sortedByDescending { it.confidence }
            .distinctBy { it.normalizedText.lowercase() }
            .take(MAX_SEARCH_HYPOTHESES)

        if (hypotheses.isEmpty()) {
            emit(LookupEvent.Failed(LookupProblem.NO_READABLE_NAME, "No readable opponent name was found."))
            return@flow
        }

        emit(LookupEvent.StageChanged(LookupStage.SEARCHING_PLAYERS))
        val searchStarted = clock()
        var searches = coroutineScope {
            hypotheses.flatMap { hypothesis ->
                listOf(true, false).map { exact ->
                    async {
                        try {
                            dataSource.searchPlayers(hypothesis.normalizedText, exact)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            PlayerSearchResponse(emptyList(), errors = listOf(e.message ?: e::class.simpleName.orEmpty()))
                        }
                    }
                }
            }.awaitAll()
        }
        var searchMs = (clock() - searchStarted).coerceAtLeast(0)
        val searchClues = clues.copy(names = hypotheses)
        var hits = searches.flatMap { it.candidates }
        var needsVerification = searches.any { it.needsVerification }
        var resolution = ranker.resolve(searchClues, hits)

        // If name searches produced no reliable match, use the visible clan as a bounded fallback.
        // This is not a blind guess: returned members are scored against the same OCR name evidence.
        if (resolution is CandidateResolution.NoMatch && !clues.clan.isNullOrBlank() && !needsVerification) {
            emit(LookupEvent.StageChanged(LookupStage.SEARCHING_CLAN))
            val clanStarted = clock()
            val clanResponse = try {
                dataSource.searchClanMembers(clues.clan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PlayerSearchResponse(emptyList(), errors = listOf(e.message ?: e::class.simpleName.orEmpty()))
            }
            searchMs += (clock() - clanStarted).coerceAtLeast(0)
            searches = searches + clanResponse
            hits = hits + clanResponse.candidates
            needsVerification = needsVerification || clanResponse.needsVerification
            resolution = ranker.resolve(searchClues, hits)
        }

        when (resolution) {
            is CandidateResolution.Ambiguous -> {
                emit(LookupEvent.CandidatesAmbiguous(resolution.candidates))
                emit(LookupEvent.Failed(LookupProblem.PLAYER_AMBIGUOUS, "Several players match the available name and clan evidence."))
                emit(LookupEvent.TimingsUpdated(EngineTimings(searchMs = searchMs)))
                return@flow
            }
            is CandidateResolution.NoMatch -> {
                val networkFailed = !needsVerification && searches.any { it.candidates.isEmpty() && it.errors.isNotEmpty() }
                val problem = when {
                    needsVerification -> LookupProblem.CLOUDFLARE_VERIFICATION_REQUIRED
                    networkFailed -> LookupProblem.NETWORK_ERROR
                    else -> LookupProblem.PLAYER_NOT_FOUND
                }
                emit(LookupEvent.PlayerNotFound(resolution.candidates, needsVerification))
                val message = when (problem) {
                    LookupProblem.CLOUDFLARE_VERIFICATION_REQUIRED -> "RoyaleAPI requires browser verification."
                    LookupProblem.NETWORK_ERROR -> "Player search failed: ${searches.flatMap { it.errors }.distinct().joinToString("; ")}"
                    else -> "No sufficiently reliable player match was found."
                }
                emit(LookupEvent.Failed(problem, message))
                emit(LookupEvent.TimingsUpdated(EngineTimings(searchMs = searchMs)))
                return@flow
            }
            is CandidateResolution.Found -> {
                val player = resolution.player
                emit(LookupEvent.PlayerFound(player))
                emit(LookupEvent.TimingsUpdated(EngineTimings(searchMs = searchMs)))

                emit(LookupEvent.StageChanged(LookupStage.LOADING_LATEST_DECK))
                val deckStarted = clock()
                when (val deck = try {
                    dataSource.loadLatestDeck(player.hit.tag)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LatestDeckResult.Unavailable(e.message ?: "Deck request failed.")
                }) {
                    is LatestDeckResult.Unavailable -> {
                        emit(LookupEvent.DeckUnavailable(player.hit.tag, deck.reason, deck.needsVerification))
                        val problem = if (deck.needsVerification) LookupProblem.CLOUDFLARE_VERIFICATION_REQUIRED else LookupProblem.DECK_UNAVAILABLE
                        emit(LookupEvent.Failed(problem, deck.reason))
                        emit(LookupEvent.TimingsUpdated(EngineTimings(searchMs = searchMs, firstDeckMs = (clock() - deckStarted).coerceAtLeast(0))))
                        return@flow
                    }
                    is LatestDeckResult.Found -> {
                        if (deck.battle.cards.size != 8 || deck.decks.none { it.cards.size == 8 }) {
                            val message = "The battle history did not contain a complete 8-card deck."
                            emit(LookupEvent.DeckUnavailable(player.hit.tag, message, false))
                            emit(LookupEvent.Failed(LookupProblem.DECK_UNAVAILABLE, message))
                            emit(LookupEvent.TimingsUpdated(EngineTimings(searchMs = searchMs, firstDeckMs = (clock() - deckStarted).coerceAtLeast(0))))
                            return@flow
                        }
                        val firstDeckMs = (clock() - deckStarted).coerceAtLeast(0)
                        emit(LookupEvent.DeckReady(player.hit.tag, deck.battle, deck.decks, final = false))
                        emit(LookupEvent.TimingsUpdated(EngineTimings(searchMs = searchMs, firstDeckMs = firstDeckMs)))

                        emit(LookupEvent.StageChanged(LookupStage.LOADING_EXTRA_DECKS))
                        val extrasStarted = clock()
                        val enriched = try {
                            dataSource.loadExtraDecks(player.hit.tag, deck.decks)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            deck.decks
                        }
                        val finalDecks = enriched.ifEmpty { deck.decks }
                        if (finalDecks != deck.decks) {
                            emit(LookupEvent.DeckReady(player.hit.tag, deck.battle, finalDecks, final = true))
                        }
                        emit(
                            LookupEvent.TimingsUpdated(
                                EngineTimings(
                                    searchMs = searchMs,
                                    firstDeckMs = firstDeckMs,
                                    extraDecksMs = (clock() - extrasStarted).coerceAtLeast(0),
                                )
                            )
                        )
                        emit(LookupEvent.StageChanged(LookupStage.COMPLETE))
                    }
                }
            }
        }
    }
}


private const val MAX_SEARCH_HYPOTHESES = 2
