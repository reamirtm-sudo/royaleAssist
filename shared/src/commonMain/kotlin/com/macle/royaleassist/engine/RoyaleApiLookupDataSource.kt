package com.macle.royaleassist.engine

import com.macle.royaleassist.cache.CacheTtl
import com.macle.royaleassist.cache.LookupCache
import com.macle.royaleassist.lookup.BattleLog
import com.macle.royaleassist.lookup.CloudflareBlockedException
import com.macle.royaleassist.lookup.DeckCard
import com.macle.royaleassist.lookup.HttpClients
import com.macle.royaleassist.lookup.OfficialApi
import com.macle.royaleassist.lookup.PlayerHit
import com.macle.royaleassist.lookup.RecentDeck
import com.macle.royaleassist.lookup.RoyaleApiWeb
import com.macle.royaleassist.lookup.tagNoHash
import com.macle.royaleassist.util.nowMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Real data source for the new engine. Player identity is found from search pages; deck data comes
 * from the official battle-log proxy when configured, otherwise from the RoyaleAPI battles page.
 */
class RoyaleApiLookupDataSource(
    private val http: HttpClients,
    private val tokenProvider: suspend () -> String? = { null },
    private val cache: LookupCache? = null,
    private val cacheTtl: CacheTtl = CacheTtl.DEFAULT,
    private val clock: () -> Long = ::nowMillis,
) : OpponentLookupDataSource {
    private val officialApi = OfficialApi(http)

    override suspend fun searchPlayers(query: String, exact: Boolean): PlayerSearchResponse {
        val url = RoyaleApiWeb.searchUrl(query, exact)
        if (cache != null) {
            cache.search(url, cacheTtl, clock())?.let {
                return PlayerSearchResponse(it)
            }
        }

        return try {
            val html = withTimeoutOrNull(SEARCH_TIMEOUT_MS) { http.getHtml(url) }
                ?: return PlayerSearchResponse(emptyList(), errors = listOf("Search request timed out."))
            val rows = RoyaleApiWeb.parseSearch(html)
            cache?.putSearch(url, rows, clock())
            PlayerSearchResponse(rows)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudflareBlockedException) {
            PlayerSearchResponse(emptyList(), needsVerification = true)
        } catch (e: Exception) {
            PlayerSearchResponse(emptyList(), errors = listOf(e.message ?: e::class.simpleName.orEmpty()))
        }
    }

    override suspend fun loadLatestDeck(playerTag: String): LatestDeckResult {
        val tag = tagNoHash(playerTag)
        var apiFailure: String? = null

        val token = try {
            tokenProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            apiFailure = "Could not read the API token: ${e.message}"
            null
        }

        if (!token.isNullOrBlank()) {
            try {
                val apiBattles = withTimeoutOrNull(OFFICIAL_API_TIMEOUT_MS) { officialApi.battleLog(tag, token) }
                if (apiBattles == null) {
                    apiFailure = "Official battle log timed out."
                } else {
                    val battles = BattleLog.fromApiAll(apiBattles, tag)
                    if (battles.isNotEmpty()) {
                        return LatestDeckResult.Found(
                            battle = battles.first(),
                            decks = BattleLog.uniqueDecks(battles, MAX_DECKS),
                        )
                    }
                    apiFailure = "The official battle log returned no usable battles."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apiFailure = "Official battle log failed: ${e.message}"
            }
        }

        return try {
            val html = withTimeoutOrNull(WEB_DECK_TIMEOUT_MS) { http.getHtml(RoyaleApiWeb.battlesUrl(tag)) }
                ?: return LatestDeckResult.Unavailable("Battle history request timed out.")
            val battles = BattleLog.parseRoyaleApiBattles(html, tag)
            val newest = battles.firstOrNull()
                ?: return LatestDeckResult.Unavailable(
                    apiFailure?.let { "$it RoyaleAPI returned no readable battles." }
                        ?: "RoyaleAPI returned no readable battles."
                )
            LatestDeckResult.Found(
                battle = newest,
                decks = BattleLog.uniqueDecks(battles, MAX_DECKS),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudflareBlockedException) {
            LatestDeckResult.Unavailable("RoyaleAPI needs browser verification.", needsVerification = true)
        } catch (e: Exception) {
            LatestDeckResult.Unavailable(
                listOfNotNull(apiFailure, "Battle history failed: ${e.message}").joinToString(" ")
            )
        }
    }

    /**
     * Enrich already-visible decks from the optional seven-day Decks page. This is intentionally a
     * second request: the first deck has already been emitted and rendered before this starts.
     */
    override suspend fun loadExtraDecks(playerTag: String, current: List<RecentDeck>): List<RecentDeck> {
        if (current.size >= MAX_DECKS) return current

        val html = withTimeoutOrNull(EXTRA_DECK_TIMEOUT_MS) {
            http.getHtml(RoyaleApiWeb.decksUrl(tagNoHash(playerTag)))
        } ?: return current
        val tab = BattleLog.parseRoyaleApiDecksTab(html)
        if (tab.isEmpty()) return current

        val tabByKey = tab.associateBy { BattleLog.deckKey(it.cards) }
        val result = current.map { deck ->
            tabByKey[BattleLog.deckKey(deck.cards)]?.let { extra ->
                deck.copy(weekGames = extra.games, weekTotal = extra.total)
            } ?: deck
        }.toMutableList()

        val known = result.mapTo(mutableSetOf()) { BattleLog.deckKey(it.cards) }
        for (extra in tab) {
            if (result.size >= MAX_DECKS) break
            val key = BattleLog.deckKey(extra.cards)
            if (known.add(key)) {
                result += RecentDeck(
                    cards = extra.cards,
                    weekGames = extra.games,
                    weekTotal = extra.total,
                )
            }
        }
        return result.take(MAX_DECKS)
    }

    companion object {
        const val MAX_DECKS = 3
        const val SEARCH_TIMEOUT_MS = 7_000L
        const val OFFICIAL_API_TIMEOUT_MS = 5_000L
        const val WEB_DECK_TIMEOUT_MS = 8_000L
        const val EXTRA_DECK_TIMEOUT_MS = 3_000L
    }
}
