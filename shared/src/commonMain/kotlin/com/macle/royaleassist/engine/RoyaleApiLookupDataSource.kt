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
import com.macle.royaleassist.lookup.StringSim
import com.macle.royaleassist.lookup.tagNoHash
import com.macle.royaleassist.util.nowMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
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

    override suspend fun searchClanMembers(clanName: String): PlayerSearchResponse {
        val url = RoyaleApiWeb.clanSearchUrl(clanName)
        if (cache != null) {
            cache.search(url, cacheTtl, clock())?.let { return PlayerSearchResponse(it) }
        }

        val html = try {
            withTimeoutOrNull(SEARCH_TIMEOUT_MS) { http.getHtml(url) }
                ?: return PlayerSearchResponse(emptyList(), errors = listOf("Clan search request timed out."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudflareBlockedException) {
            return PlayerSearchResponse(emptyList(), needsVerification = true)
        } catch (e: Exception) {
            return PlayerSearchResponse(emptyList(), errors = listOf(e.message ?: "Clan search failed."))
        }

        val clans = RoyaleApiWeb.parseClanCards(html)
            .map { card -> card to StringSim.clanSimilarity(card.name, clanName) }
            .filter { it.second >= MIN_CLAN_SIMILARITY }
            .sortedWith(
                compareByDescending<Pair<RoyaleApiWeb.ClanCard, Double>> { it.second }
                    .thenByDescending { it.first.members ?: 0 }
                    .thenByDescending { it.first.trophies ?: 0 }
            )
            .take(MAX_CLANS_PER_FALLBACK)

        if (clans.isEmpty()) {
            cache?.putSearch(url, emptyList(), clock())
            return PlayerSearchResponse(emptyList())
        }

        val pageResults = coroutineScope {
            clans.map { (clan, _) ->
                async {
                    try {
                        val page = withTimeoutOrNull(SEARCH_TIMEOUT_MS) { http.getHtml(RoyaleApiWeb.clanUrl(clan.tag)) }
                            ?: return@async PlayerSearchResponse(emptyList(), errors = listOf("Clan member page timed out."))
                        PlayerSearchResponse(RoyaleApiWeb.parseClanMembers(page, clan.tag, clan.name))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: CloudflareBlockedException) {
                        PlayerSearchResponse(emptyList(), needsVerification = true)
                    } catch (e: Exception) {
                        PlayerSearchResponse(emptyList(), errors = listOf(e.message ?: "Clan member page failed."))
                    }
                }
            }.awaitAll()
        }
        val members = pageResults.flatMap { it.candidates }.distinctBy { it.tag.uppercase() }
        val response = PlayerSearchResponse(
            candidates = members,
            needsVerification = pageResults.any { it.needsVerification },
            errors = pageResults.flatMap { it.errors },
        )
        if (!response.needsVerification && response.errors.isEmpty()) {
            cache?.putSearch(url, response.candidates, clock())
        }
        return response
    }

    override suspend fun loadLatestDeck(playerTag: String): LatestDeckResult {
        val tag = tagNoHash(playerTag)
        val token = try {
            tokenProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

        // Without an official token there is only one supported source.
        if (token.isNullOrBlank()) return loadWebDeck(tag)

        // With a token, race the two independent battle-history sources. The first valid complete
        // deck wins; a slow or blocked source cannot hold up the other one.
        return coroutineScope {
            val apiTask = async { loadOfficialDeck(tag, token) }
            val webTask = async { loadWebDeck(tag) }
            var apiDone = false
            var webDone = false
            val failures = mutableListOf<LatestDeckResult.Unavailable>()

            while (!apiDone || !webDone) {
                val (source, result) = select<Pair<String, LatestDeckResult>> {
                    if (!apiDone) apiTask.onAwait { "official" to it }
                    if (!webDone) webTask.onAwait { "web" to it }
                }

                if (result is LatestDeckResult.Found) {
                    if (source == "official") webTask.cancel() else apiTask.cancel()
                    return@coroutineScope result
                }

                failures += result as LatestDeckResult.Unavailable
                if (source == "official") apiDone = true else webDone = true
            }

            val reason = failures.joinToString(" ") { it.reason }.ifBlank {
                "No complete battle history was returned."
            }
            LatestDeckResult.Unavailable(
                reason = reason,
                needsVerification = failures.any { it.needsVerification },
            )
        }
    }

    private suspend fun loadOfficialDeck(tag: String, token: String): LatestDeckResult {
        return try {
            val apiBattles = withTimeoutOrNull(OFFICIAL_API_TIMEOUT_MS) { officialApi.battleLog(tag, token) }
                ?: return LatestDeckResult.Unavailable("Official battle log timed out.")
            val battles = BattleLog.fromApiAll(apiBattles, tag)
            val newest = battles.firstOrNull()
                ?: return LatestDeckResult.Unavailable("Official battle log returned no usable battles.")
            if (newest.cards.size != 8) {
                return LatestDeckResult.Unavailable("Official battle log returned an incomplete deck.")
            }
            LatestDeckResult.Found(
                battle = newest,
                decks = BattleLog.uniqueDecks(battles.filter { it.cards.size == 8 }, MAX_DECKS),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LatestDeckResult.Unavailable("Official battle log failed: ${e.message}")
        }
    }

    private suspend fun loadWebDeck(tag: String): LatestDeckResult {
        return try {
            val html = withTimeoutOrNull(WEB_DECK_TIMEOUT_MS) { http.getHtml(RoyaleApiWeb.battlesUrl(tag)) }
                ?: return LatestDeckResult.Unavailable("Battle history request timed out.")
            val battles = BattleLog.parseRoyaleApiBattles(html, tag)
                .filter { it.cards.size == 8 }
            val newest = battles.firstOrNull()
                ?: return LatestDeckResult.Unavailable("RoyaleAPI returned no complete 8-card battle deck.")
            LatestDeckResult.Found(
                battle = newest,
                decks = BattleLog.uniqueDecks(battles, MAX_DECKS),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudflareBlockedException) {
            LatestDeckResult.Unavailable("RoyaleAPI needs browser verification.", needsVerification = true)
        } catch (e: Exception) {
            LatestDeckResult.Unavailable("RoyaleAPI battle history failed: ${e.message}")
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
        const val MAX_CLANS_PER_FALLBACK = 2
        const val MIN_CLAN_SIMILARITY = 0.82
        const val SEARCH_TIMEOUT_MS = 7_000L
        const val OFFICIAL_API_TIMEOUT_MS = 5_000L
        const val WEB_DECK_TIMEOUT_MS = 8_000L
        const val EXTRA_DECK_TIMEOUT_MS = 3_000L
    }
}
