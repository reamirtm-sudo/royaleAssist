package com.macle.royaleassist.lookup

import com.macle.royaleassist.L
import com.macle.royaleassist.cache.CachePolicy
import com.macle.royaleassist.cache.CacheTtl
import com.macle.royaleassist.cache.LookupCache
import com.macle.royaleassist.lookup.OfficialApi.Companion.toStats
import com.macle.royaleassist.settings.Settings
import com.macle.royaleassist.text.UScript
import com.macle.royaleassist.text.fmt2
import com.macle.royaleassist.util.ConcurrentMap
import com.macle.royaleassist.util.nowMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Where a lookup was started; decides whether the recent decks are fetched ([LookupChain.wantsDecks]). */
enum class LookupOrigin {
    /** The Android overlay (bubble tap, its card's Refresh) and the debug lookups. */
    Overlay,
    /** Typed or scanned in the app (iOS quick lookup and screenshot scan). */
    App,
}

/**
 * Turns an OCR'd player name (+ optional clan name) into a player tag and basic stats by trying a
 * chain of strategies. Every strategy yields candidate players; each candidate is scored by name
 * similarity and (when a clan was read) clan similarity. The chain stops at the first *strong*
 * candidate (name and clan both match); otherwise it keeps going and finally returns the best
 * acceptable candidate. Each step logs to logcat (tag RoyaleAssist) and into [LookupResult.log].
 *
 *  L1   RoyaleAPI website, "exact" name search (case-sensitive; the site still returns prefixes).
 *  L2   RoyaleAPI website, fuzzy name search.
 *  L2v  Fuzzy search again with typical OCR confusions fixed (v->y, rn->m, 0->O, ...).
 *  L2c  RoyaleAPI website clan search by the OCR'd clan name, then that clan's member list.
 *  L3   Official API (token only): clan search, then member list.
 *
 * The game font draws lowercase as small capitals, so OCR case is unreliable ("TRaiNeR fart");
 * all comparisons are case-insensitive and the exact search is only the cheap first try.
 *
 * Stats come from the official API when a token is configured, else from the RoyaleAPI profile
 * page, else just the search hit. Recent decks are retrieved for every confirmed result; the
 * display preference controls layout, not whether the data is loaded.
 */
class LookupChain(
    private val http: HttpClients,
    private val settings: Settings,
    private val cache: LookupCache? = null,
    private val clock: () -> Long = ::nowMillis,
) {
    private val api = OfficialApi(http)

    data class Scored(val hit: PlayerHit, val nameSim: Double, val clanSim: Double, val score: Double)

    private class Ctx(
        val name: String,
        val clan: String?,
        val token: String?,
        val wantDeck: Boolean = false,
        val ttl: CacheTtl = CacheTtl.DEFAULT,
        val bypassCache: Boolean = false,
        val queryKey: String? = null,
        val hint: ScreenHint = ScreenHint(clan),
        /** Compact overlay can use the official profile's current deck without waiting for battle history. */
        val preferCurrentDeck: Boolean = false,
    ) {
        val noClan get() = hint.noClan && clan == null
        val log = mutableListOf<String>()
        var cloudflareBlocked = false
        var officialClanDone = false
        val candidates = LinkedHashMap<String, Scored>()
        /** Profiles fetched for the tie-break, reused for the final stats. */
        val profiles = HashMap<String, PlayerStats>()
        /** Battle logs fetched for the recency tie-break (newest first), reused for the decks. */
        val battles = ConcurrentMap<String, List<LastBattle>>()
        fun sc(h: PlayerHit, n: String = name) = score(h, n, clan, noClan)
        /** Another candidate also has a matching name (then only an exact clan decides). */
        fun nameUnique(x: Scored) = candidates.values.none { it.hit.tag != x.hit.tag && it.nameSim >= STRONG_NAME_SIM }
        fun strong(x: Scored) = isStrong(x, clan, noClan, nameUnique(x), hint.nameConfidence)
        fun log(msg: String) { L.i("lookup: $msg"); log += msg }
    }

    private class Strategy(val id: String, val web: Boolean, val run: suspend (Ctx) -> List<PlayerHit>)

    private data class StrategyAttempt(val hits: List<PlayerHit>, val failure: Exception? = null, val millis: Long = 0L)

    private val strategies = listOf(
        Strategy("L1 RoyaleAPI exact search", web = true) { ctx ->
            searchRows(ctx, RoyaleApiWeb.searchUrl(ctx.name, exact = true), logCacheHit = false)
        },
        Strategy("L2 RoyaleAPI fuzzy search", web = true) { ctx ->
            val rows = searchRows(ctx, RoyaleApiWeb.searchUrl(ctx.name, exact = false), logCacheHit = false)
            if (rows.size < SEARCH_CAP) {
                rows
            } else {
                // The site shows only the 100 most relevant rows. Case-sensitive exact searches for
                // each letter case (OCR case is meaningless) reach the players the cap hides.
                val out = rows.toMutableList()
                for (v in caseVariants(ctx.name)) {
                    val r = searchRows(ctx, RoyaleApiWeb.searchUrl(v, exact = true))
                    ctx.log("  exact '$v': ${r.size} rows")
                    out += r
                }
                out.distinctBy { it.tag }
            }
        },
        Strategy("L2c RoyaleAPI clan members", web = true) { ctx ->
            val clan = ctx.clan
            if (clan == null || StringSim.normalize(clan).length < 2) {
                emptyList()
            } else {
                // Clans already seen on earlier search hits come first (they carry the exact clan tag),
                // then the clan search results.
                val fromHits = ctx.candidates.values
                    .filter { it.hit.clanTag != null && it.clanSim >= 0.8 }
                    .sortedByDescending { it.clanSim }
                    .map { it.hit.clanTag!! to (it.hit.clanName ?: clan) }
                // The clan slot sometimes shows a tag ("Klan: #GORGQPCJ"): use it directly.
                val tagged = CLAN_TAG_RE.find(clan)?.groupValues?.get(1)?.uppercase()?.let { listOf(it to clan) }.orEmpty()
                val cards = if (tagged.isNotEmpty()) emptyList() else RoyaleApiWeb.parseClanCards(http.getHtml(RoyaleApiWeb.clanSearchUrl(clan)))
                // Short or emoji-decorated names ("⚽JP⚽" read as "JP") cannot be found by name: check
                // many more clans, exact clan-name matches first, then the biggest.
                val wide = StringSim.compact(ctx.name).length <= 4 || ctx.hint.decorated
                val limit = if (wide) MAX_CLAN_PAGES_WIDE else MAX_CLAN_PAGES
                var found = rankClanCards(cards, clan)
                val word = clan.split(' ').maxBy { it.length }
                if (tagged.isEmpty() && found.isEmpty() && word != clan && word.length >= 4) {
                    // A star or emoji between words is lost by OCR: search one word, compare the full name.
                    found = rankClanCards(RoyaleApiWeb.parseClanCards(http.getHtml(RoyaleApiWeb.clanSearchUrl(word))), clan)
                }
                val ranked = (tagged + fromHits + found).distinctBy { it.first }.take(limit)
                ctx.log("  ${cards.size} clans found by name, ${fromHits.map { it.first }.distinct().size} from search hits, checking ${ranked.size}${if (wide) " (short/decorated name)" else ""}")
                val out = mutableListOf<PlayerHit>()
                // Even ordinary clan lookups use two requests per batch; wide searches keep four.
                for (batch in ranked.chunked(if (wide) CLAN_PAGE_CONCURRENCY else DEFAULT_CLAN_PAGE_CONCURRENCY)) {
                    val pages = coroutineScope {
                        batch.map { (tag, cName) ->
                            async {
                                try {
                                    RoyaleApiWeb.parseClanMembers(http.getHtml(RoyaleApiWeb.clanUrl(tag)), tag, cName)
                                } catch (e: CloudflareBlockedException) {
                                    throw e
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    ctx.log("  clan #$tag failed: ${e.message}")
                                    emptyList()
                                }
                            }
                        }.map { it.await() }
                    }
                    pages.forEach { out += it }
                    if (pages.flatten().any { ctx.strong(ctx.sc(it)) && it.clanName != null && StringSim.clanSimilarity(it.clanName, clan) >= 1.0 }) break
                }
                out
            }
        },
        Strategy("L2s RoyaleAPI search without symbols", web = true) { ctx ->
            // Search independent OCR-cleaned variants together instead of waiting for each response.
            // Keep result order deterministic when candidates are scored by the outer chain.
            val variants = (symbolVariants(ctx.name) + trailingDigitVariants(ctx.name).take(2)).distinct()
            val responses = coroutineScope {
                variants.map { q ->
                    async { q to searchRows(ctx, RoyaleApiWeb.searchUrl(q, exact = false), logCacheHit = false) }
                }.awaitAll()
            }
            responses.forEach { (q, rows) -> ctx.log("  without symbols '$q': ${rows.size} rows") }
            responses.flatMap { it.second }
        },
        Strategy("L2p RoyaleAPI prefix search", web = true) { ctx ->
            // RoyaleAPI matches word prefixes (not substrings). Try up to two prefixes at once,
            // then stop as soon as the batch contains a strong match.
            val prefixes = progressivePrefixes(ctx.name)
            if (ctx.candidates.isNotEmpty() || prefixes.isEmpty()) {
                emptyList()
            } else {
                val out = mutableListOf<PlayerHit>()
                for (batch in prefixes.chunked(FALLBACK_SEARCH_CONCURRENCY)) {
                    val responses = coroutineScope {
                        batch.map { q ->
                            async {
                                try {
                                    Triple(q, searchRows(ctx, RoyaleApiWeb.searchUrl(q, exact = false)), null as Exception?)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Triple(q, emptyList(), e)
                                }
                            }
                        }.awaitAll()
                    }
                    responses.forEach { (q, rows, failure) ->
                        if (failure is CloudflareBlockedException) ctx.cloudflareBlocked = true
                        ctx.log("  prefix '$q': ${rows.size} rows" + (failure?.let { " (failed: ${it.message})" } ?: ""))
                        out += rows
                    }
                    if (ctx.cloudflareBlocked || out.any { ctx.strong(ctx.sc(it)) }) break
                }
                out
            }
        },
        Strategy("L2v RoyaleAPI search with OCR fixes", web = true) { ctx ->
            // OCR correction queries are independent; run them in small batches to avoid serial waits.
            val variants = ocrVariants(ctx.name).take(4)
            val out = mutableListOf<PlayerHit>()
            for (batch in variants.chunked(FALLBACK_SEARCH_CONCURRENCY)) {
                val responses = coroutineScope {
                    batch.map { v ->
                        async {
                            try {
                                Triple(v, searchRows(ctx, RoyaleApiWeb.searchUrl(v, exact = false)), null as Exception?)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Triple(v, emptyList(), e)
                            }
                        }
                    }.awaitAll()
                }
                var strongInBatch = false
                responses.forEach { (v, rows, failure) ->
                    if (failure is CloudflareBlockedException) ctx.cloudflareBlocked = true
                    ctx.log("  variant '$v': ${rows.size} rows" + (failure?.let { " (failed: ${it.message})" } ?: ""))
                    out += rows
                    if (rows.any { ctx.strong(ctx.sc(it)) || ctx.strong(ctx.sc(it, v)) }) strongInBatch = true
                }
                if (ctx.cloudflareBlocked || strongInBatch) break
            }
            out
        },
        Strategy("L3 official API clan members", web = false) { ctx ->
            val token = ctx.token
            val clan = ctx.clan
            when {
                ctx.officialClanDone -> { ctx.log("  already checked"); emptyList() }
                token == null -> { ctx.log("  skipped (no API token)"); emptyList() }
                clan == null || clan.trim().length < 3 -> { ctx.log("  skipped (no usable clan name)"); emptyList() }
                else -> {
                    val clans = rankClans(api.searchClans(clan.trim(), token).map { it.tag to it.name }, clan).take(MAX_CLAN_PAGES_WIDE)
                    val out = mutableListOf<PlayerHit>()
                    for (batch in clans.chunked(5)) {
                        val members = coroutineScope {
                            batch.map { (tag, cName) ->
                                async {
                                    try {
                                        api.clanMembers(tag, token).map {
                                            PlayerHit(it.name, tagNoHash(it.tag), cName, tagNoHash(tag), it.trophies)
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        ctx.log("  clan #${tagNoHash(tag)} failed: ${e.message}")
                                        emptyList()
                                    }
                                }
                            }.map { it.await() }
                        }.flatten()
                        out += members
                        if (members.any { ctx.strong(ctx.sc(it)) || it.trophies == ctx.hint.trophies && ctx.sc(it).nameSim >= 0.6 }) break
                    }
                    out
                }
            }
        },
    )

    /**
     * With a token and a clan the official API alone usually answers, without touching the website
     * (which rate-limits and asks for verification). Null: carry on with the website search.
     */
    private suspend fun officialClanRoute(ctx: Ctx): LookupResult? {
        val clan = ctx.clan ?: return null
        if (ctx.token == null || clan.trim().length < 3 || CLAN_TAG_RE.find(clan) != null) return null
        val strategy = strategies.first { it.id.startsWith("L3") }
        val started = clock()
        val hits = try {
            strategy.run(ctx)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ctx.log("${strategy.id}: failed: ${e.message}")
            return null // the chain tries it again at its usual place
        }
        ctx.officialClanDone = true
        ctx.log("${strategy.id}: ${hits.size} candidates first, in ${clock() - started} ms")
        for (candidate in hits.map { ctx.sc(it) }) {
            val old = ctx.candidates[candidate.hit.tag]
            if (old == null || candidate.score > old.score) ctx.candidates[candidate.hit.tag] = candidate
        }
        val strongs = ctx.candidates.values.filter { ctx.strong(it) }
        if (strongs.isNotEmpty()) return decide(ctx, strongs, strategy.id)
        return confirmByTrophies(ctx)?.let {
            finish(ctx, it, "clan + trophies", alternatives(ctx, it), strong = true)
        }
    }

    /** Search page rows, from the cache when fresh. */
    private suspend fun searchRows(ctx: Ctx, url: String, logCacheHit: Boolean = true): List<PlayerHit> {
        if (cache != null && !ctx.bypassCache) {
            cache.search(url, ctx.ttl, clock())?.let {
                if (logCacheHit) ctx.log("  cached search ${url.substringAfter("?")}: ${it.size} rows")
                return it
            }
        }
        val rows = RoyaleApiWeb.parseSearch(http.getHtml(url))
        cache?.putSearch(url, rows, clock())
        return rows
    }

    /**
     * Main entry: OCR'd name + optional clan -> result. A repeated (name, clan) within the cache
     * TTL is answered from the local cache without any network. Never throws (except cancellation).
     */
    suspend fun lookup(name: String, clan: String?, bypassCache: Boolean = false): LookupResult =
        lookup(name, ScreenHint(clan), bypassCache)

    /**
     * [origin] decides whether the recent decks are fetched (see [wantsDecks]): the overlay follows
     * the "Show only recent decks" setting, a lookup started in the app always fetches them.
     */
    suspend fun lookup(
        name: String, hint0: ScreenHint, bypassCache: Boolean = false, origin: LookupOrigin = LookupOrigin.Overlay,
    ): LookupResult {
        val cleanName = cleanOcrName(name)
        val clan = hint0.clan
        // A clan reading that is really a number (tower HP, level badge) is worse than no clan;
        // "No Clan" read as the clan means the player has none.
        val placeholder = clan != null && com.macle.royaleassist.ocr.ClanText.isNoClanPlaceholder(clan)
        val cleanClan = clan?.let(::cleanOcrName)?.ifBlank { null }?.takeIf { isPlausibleText(it) && !placeholder }
        val hint = hint0.copy(clan = cleanClan, noClan = cleanClan == null && (hint0.noClan || placeholder))
        val key = CachePolicy.queryKey(cleanName, cleanClan, hint.noClan)
        val token = settings.currentToken()
        val deckOnly = settings.overlayPrefs.first().deckOnly
        val ctx = Ctx(
            cleanName, cleanClan, token, wantsDecks(origin, deckOnly),
            settings.cacheTtl.first(), bypassCache, key, hint,
            preferCurrentDeck = shouldUseFastCurrentDeck(origin, deckOnly, token != null),
        )
        ctx.log("query name='$cleanName' ${hint.describe()} token=${if (ctx.token != null) "yes" else "no"}")
        if (cleanName.isBlank()) return LookupResult(name, clan, null, null, 0.0, null, hint = hint, log = ctx.log, error = "Empty name")
        if (!TAG_RE.matches(cleanName) && !isPlausibleText(cleanName)) {
            ctx.log("rejected query '$cleanName': not a name (numbers or too few letters), no search sent")
            return LookupResult(name, clan, null, null, 0.0, null, hint = hint, log = ctx.log, error = "No name found")
        }

        if (cache != null && !bypassCache) {
            val trustCachedIdentity = allowsAutomaticConfirmation(hint.nameConfidence)
            val hit = if (trustCachedIdentity) cache.byQuery(key) else null
            if (!trustCachedIdentity) {
                ctx.log("query cache skipped: OCR confidence ${hint.nameConfidence} requires identity confirmation")
            }
            if (hit != null && CachePolicy.isFresh(hit.entity.fetchedAt, clock(), ctx.ttl)) {
                ctx.log("cache hit for '$key' -> #${hit.entity.tag} (fetched ${CachePolicy.age(hit.entity.fetchedAt, clock())}, no network)")
                return fromCache(ctx, hit, "cache")
            }
            if (hit != null) ctx.log("cache entry for '$key' is stale (${CachePolicy.age(hit.entity.fetchedAt, clock())})")
        }

        // A tag typed directly ("#98VQRGCQ") skips the search.
        if (TAG_RE.matches(cleanName)) {
            return finish(ctx, Scored(PlayerHit(cleanName, tagNoHash(cleanName)), 1.0, 0.0, 1.0), "direct tag", emptyList(), strong = true)
        }

        officialClanRoute(ctx)?.let { return it }

        // The exact and fuzzy searches are independent network requests. Run them together,
        // then process their results in the original order so candidate ranking stays deterministic.
        val initialStarted = clock()
        val initialAttempts = coroutineScope {
            // Exact + fuzzy are enough for the common path. Defer symbol-normalized searches until
            // these fail to produce a strong match, rather than waiting for a third request every time.
            strategies.take(2).map { strategy ->
                async {
                    val started = clock()
                    try {
                        StrategyAttempt(strategy.run(ctx), millis = clock() - started)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        StrategyAttempt(emptyList(), e, clock() - started)
                    }
                }
            }.awaitAll()
        }
        ctx.log("exact + fuzzy searches completed in ${clock() - initialStarted} ms")

        var bestFrom: String? = null
        for ((index, strategy) in strategies.withIndex()) {
            // The first three independent name searches have already completed in parallel.
            // If OCR confidence is weak, return the candidates from those searches for manual
            // confirmation rather than spending seconds on increasingly broad guesses.
            if (index == initialAttempts.size &&
                ctx.hint.nameConfidence != null &&
                ctx.hint.nameConfidence < MIN_OCR_CONFIDENCE_FOR_AUTO_MATCH
            ) {
                val best = ctx.candidates.values.maxByOrNull { it.score }
                if (best != null && best.nameSim >= MIN_NAME_SIM) {
                    ctx.log("OCR confidence ${ctx.hint.nameConfidence} is below the auto-confirm threshold; asking the user to confirm the candidate")
                    return finish(
                        ctx, best, "OCR confidence gate", alternatives(ctx, best), strong = false,
                        note = "The detected name was uncertain. Confirm the player before loading decks.",
                    )
                }
                ctx.log("OCR confidence ${ctx.hint.nameConfidence} is below the auto-confirm threshold; stopping broad searches")
                return LookupResult(
                    query = cleanName,
                    clanQuery = cleanClan,
                    hit = null,
                    strategy = "OCR confidence gate",
                    confidence = 0.0,
                    stats = null,
                    needsVerification = ctx.cloudflareBlocked,
                    hint = hint,
                    log = ctx.log,
                    error = "The detected name is uncertain. Tap the name line in the scan details to correct it.",
                )
            }

            if (index >= initialAttempts.size && strategy.web && ctx.cloudflareBlocked) continue
            val attempt = if (index < initialAttempts.size) {
                initialAttempts[index]
            } else {
                val started = clock()
                try {
                    StrategyAttempt(strategy.run(ctx), millis = clock() - started)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    StrategyAttempt(emptyList(), e, clock() - started)
                }
            }
            ctx.log("${strategy.id}: completed in ${attempt.millis} ms")
            val failure = attempt.failure
            if (failure is CloudflareBlockedException) {
                ctx.cloudflareBlocked = true
                ctx.log("${strategy.id}: blocked by Cloudflare (open the verifier once)")
            } else if (failure != null) {
                ctx.log("${strategy.id}: failed: ${failure.message}")
            }
            val hits = if (failure == null) attempt.hits else emptyList()
            if (hits.isEmpty()) {
                ctx.log("${strategy.id}: no candidates")
                continue
            }
            val scored = hits.map { ctx.sc(it) }
            val prevBest = ctx.candidates.values.maxByOrNull { it.score }
            for (candidate in scored) {
                val old = ctx.candidates[candidate.hit.tag]
                if (old == null || candidate.score > old.score) ctx.candidates[candidate.hit.tag] = candidate
            }
            val top = scored.maxBy { it.score }
            ctx.log("${strategy.id}: ${hits.size} candidates, best ${describe(top)}")
            if (prevBest == null || top.score > prevBest.score) bestFrom = strategy.id
            // The game's case-sensitive exact search alone never decides; pool it with fuzzy rows.
            if (strategy.id.startsWith("L1")) continue
            val strongs = ctx.candidates.values.filter { ctx.strong(it) }
            if (strongs.isNotEmpty()) return decide(ctx, strongs, strategy.id)
        }
        confirmByTrophies(ctx)?.let { return finish(ctx, it, "clan + trophies", alternatives(ctx, it), strong = true) }
        val best0 = ctx.candidates.values.maxByOrNull { it.score }
        if (best0 != null && best0.nameSim >= MIN_NAME_SIM) {
            ctx.log("no strong match; using best weak candidate ${describe(best0)}")
            val best = best0
            ctx.log("weak match: skipping recency/profile requests; identity is not confirmed")
            val note = if (ctx.noClan && !best.hit.clanName.isNullOrBlank()) {
                "The opponent showed No Clan; this candidate is in ${best.hit.clanName}."
            } else null
            return finish(ctx, best, bestFrom ?: "best weak candidate", alternatives(ctx, best), strong = false, note = note)
        }
        ctx.log("no strategy found a player")
        return LookupResult(
            name, clan, null, null, 0.0, null, hint = hint,
            alternatives = ctx.candidates.values.sortedByDescending { it.score }.take(5).map { it.hit },
            needsVerification = ctx.cloudflareBlocked, log = ctx.log,
            error = if (ctx.cloudflareBlocked) "RoyaleAPI needs verification" else "Player not found",
        )
    }

    /**
     * Several strong candidates can remain, e.g. 23 no-clan players named "mbg"/"MBG"/"Mbg".
     *
     * 1. Recency: the opponent is playing right now, so their newest battle ended minutes ago. The
     *    battle logs of up to [MAX_RECENCY_CHECKS] tied players are read ([RECENCY_CONCURRENCY] at
     *    a time). Exactly one player active in the last [ACTIVE_WINDOW_SEC] is a strong match.
     * 2. Among several active players (or all checked, when none is active), the profiles of up to
     *    [MAX_TIE_PROFILES] are compared with what the screen showed (ranked league, else trophies);
     *    exactly one agreeing player is a strong match.
     * 3. Otherwise the most recently active player is a best guess (never cached as the answer for
     *    this reading) with the others listed.
     */
    /**
     * A misread or ambiguous name: exactly the trophies on screen identify the player, together with
     * the clan, or with a matching name when the player has no clan.
     */
    private suspend fun confirmByTrophies(ctx: Ctx): Scored? {
        val shown = ctx.hint.trophies ?: return null
        val pool = ctx.candidates.values
            .filter {
                if (ctx.clan != null) it.clanSim >= 1.0 || it.nameSim >= 0.99
                else ctx.hint.noClan && it.nameSim >= 0.9
            }
            .sortedWith(compareByDescending<Scored> { it.clanSim }.thenByDescending { it.nameSim })
        singleByTrophies(ctx, pool)?.let { return it }
        return byTagInClanName(ctx, shown)
    }

    /** The OCR sometimes drops the leading "1" of a five-digit trophy count. */
    private fun sameTrophies(actual: Int?, shown: Int) =
        actual != null && (actual == shown || shown in 1000..4999 && actual == shown + 10_000)

    /**
     * The one player of [pool] whose trophies are those on screen. With a token up to
     * [TROPHY_CHECKS] profiles are read from the official API, ten at a time.
     */
    private suspend fun singleByTrophies(ctx: Ctx, pool: List<Scored>): Scored? {
        val shown = ctx.hint.trophies ?: return null
        // Member lists that carry trophies need no extra request.
        val listed = pool.filter { sameTrophies(it.hit.trophies, shown) }
        if (listed.isNotEmpty()) return listed.singleOrNull()
        val unknown = pool.filter { it.hit.trophies == null }
        val token = ctx.token
        if (token == null) return unknown.take(3).firstOrNull { hasTrophies(ctx, it.hit, shown) }
        val matches = mutableListOf<Scored>()
        var read = 0
        for (batch in unknown.take(TROPHY_CHECKS).chunked(10)) {
            val found = coroutineScope {
                batch.map { c ->
                    async {
                        try {
                            c.takeIf { sameTrophies(api.player(c.hit.tag, token).trophies, shown) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    }
                }.map { it.await() }
            }
            matches += found.filterNotNull()
            read += batch.size
            if (matches.isNotEmpty()) break
        }
        ctx.log("trophies: ${matches.size} of $read profiles have $shown (${pool.size} candidates)")
        return matches.singleOrNull()
    }

    private suspend fun hasTrophies(ctx: Ctx, hit: PlayerHit, shown: Int): Boolean = try {
        sameTrophies(fetchStats(ctx, hit).trophies, shown)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ctx.log("  trophy check #${hit.tag} failed: ${e.message}")
        false
    }

    /**
     * The clan name may contain a tag. It is only a hint (anyone can name a clan so), therefore a
     * member counts only when both the trophies and, roughly, the name match.
     */
    private suspend fun byTagInClanName(ctx: Ctx, shown: Int): Scored? {
        val token = ctx.token ?: return null
        val read = ctx.clan?.let { CLAN_TAG_RE.find(it) }?.groupValues?.get(1)?.uppercase() ?: return null
        // Tags never contain the letter O: the OCR misread a Q or a zero.
        for (tag in listOf(read.replace('O', 'Q'), read.replace('O', '0')).distinct()) {
            val members = try {
                api.clanMembers(tag, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ctx.log("  clan tag #$tag failed: ${e.message}")
                continue
            }
            val match = members
                .map { ctx.sc(PlayerHit(it.name, tagNoHash(it.tag), ctx.clan, tag, it.trophies)) }
                .filter { sameTrophies(it.hit.trophies, shown) && it.nameSim >= 0.6 }
                .singleOrNull()
            if (match != null) return match
        }
        return null
    }

    private suspend fun decide(ctx: Ctx, strongs: List<Scored>, strategy: String): LookupResult {
        val best = strongs.maxBy { it.score }
        val tied = strongs.filter { it.score >= best.score - TIE_MARGIN }.sortedByDescending { it.score }
        if (tied.size == 1) return finish(ctx, best, strategy, alternatives(ctx, best), strong = true)
        ctx.log("${tied.size} players fit equally (${ctx.hint.describe()}): " + tied.take(8).joinToString { "'${it.hit.name}' #${it.hit.tag}" })
        // Many namesakes: the exact trophies on screen usually single one out.
        singleByTrophies(ctx, tied)?.let { pick ->
            return finish(
                ctx, pick, strategy,
                tied.filter { it.hit.tag != pick.hit.tag }.map { it.hit }.take(5), strong = true,
                note = "Matched by the trophies on screen among ${tied.size} players named like this.",
            )
        }
        val checked = tied.take(MAX_RECENCY_CHECKS)
        val nowSec = clock() / 1000
        val rec = byRecency(checked, lastBattleTimes(ctx, checked), nowSec)
        ctx.log("recency: " + describeRecency(rec, nowSec) + if (tied.size > checked.size) " (${tied.size - checked.size} more not checked)" else "")
        fun others(pick: Scored) = (tied.filter { it.hit.tag != pick.hit.tag }.map { it.hit } + alternatives(ctx, best))
            .filter { it.tag != pick.hit.tag }.distinctBy { it.tag }.take(5)
        val window = "${ACTIVE_WINDOW_SEC / 60} min"
        if (rec.active.size == 1) {
            val pick = rec.active.single()
            ctx.log("recency: only #${pick.hit.tag} played in the last $window; decisive")
            return finish(
                ctx, pick, strategy, others(pick), strong = true,
                note = "The only one of ${tied.size} players named like this who played in the last $window.",
            )
        }
        // Several active: only they are still in the running; none active: everyone checked.
        val pool = if (rec.active.size >= 2) rec.active else rec.ordered
        val profiled = pool.take(MAX_TIE_PROFILES)
        if (ctx.hint.league != null || ctx.hint.trophies != null) {
            for (c in profiled) {
                if (ctx.cloudflareBlocked) break
                try {
                    RoyaleApiWeb.parseProfile(http.getHtml(RoyaleApiWeb.playerUrl(c.hit.tag)), c.hit.tag)?.let { ctx.profiles[c.hit.tag] = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CloudflareBlockedException) {
                    ctx.cloudflareBlocked = true
                } catch (e: Exception) {
                    ctx.log("tie-break: profile #${c.hit.tag} failed: ${e.message}")
                }
                ctx.profiles[c.hit.tag]?.let { p -> ctx.log("tie-break: #${c.hit.tag} League ${p.league ?: "?"}, ${p.trophies ?: "?"} trophies") }
            }
        }
        val agreeing = tieBreak(profiled, ctx.profiles, ctx.hint)
        val among = if (rec.active.size >= 2) "${rec.active.size} players active in the last $window" else "${tied.size} players named like this"
        if (agreeing.size == 1) {
            val pick = agreeing.single()
            ctx.log("tie-break: only #${pick.hit.tag} matches ${ctx.hint.describe()} among $among")
            return finish(ctx, pick, strategy, others(pick), strong = true, note = "Matched by ${ctx.hint.describe()} among $among.")
        }
        // Undecided: the most recently active player (of those agreeing, if several agree) is the
        // best guess; without any battle times, a ranked player with the most trophies.
        val inRunning = agreeing.ifEmpty { pool }.map { it.hit.tag }.toSet()
        val pick = rec.ordered.firstOrNull { it.hit.tag in inRunning && rec.times[it.hit.tag] != null }
            ?: agreeing.firstOrNull()
            ?: pool.filter { ctx.profiles[it.hit.tag]?.league != null }.maxByOrNull { ctx.profiles[it.hit.tag]?.trophies ?: 0 }
            ?: best
        val why = listOf(
            if (rec.active.isEmpty()) "none played in the last $window" else "${rec.active.size} played in the last $window",
            when {
                ctx.hint.league == null && ctx.hint.trophies == null -> "no league or trophies on screen"
                agreeing.isEmpty() -> "none of the ${profiled.size} checked matched ${ctx.hint.describe()}"
                else -> "${agreeing.size} match ${ctx.hint.describe()}"
            },
        ).joinToString(", ")
        val last = rec.times[pick.hit.tag]?.let { BattleLog.relative(it, nowSec) }
        ctx.log("tie-break: undecided ($why); best guess #${pick.hit.tag}" + (last?.let { ", last battle $it" } ?: ""))
        return finish(
            ctx, pick, strategy, others(pick), strong = false,
            note = "${tied.size} players named like this fit; $why" + (last?.let { "; picked the one whose last battle was $it" } ?: "") + ".",
        )
    }

    /**
     * Several equally good weak candidates (e.g. a misread clan): if any of them played in the
     * last [ACTIVE_WINDOW_SEC], the most recent one is the better guess. Never makes it strong.
     */
    private suspend fun weakTieByRecency(ctx: Ctx, best: Scored): Scored {
        val tied = ctx.candidates.values.filter { it.score >= best.score - TIE_MARGIN && it.nameSim >= MIN_NAME_SIM }
            .sortedByDescending { it.score }
        if (tied.size <= 1) return best
        // Many namesakes: the exact trophies on screen usually single one out.
        singleByTrophies(ctx, tied)?.let { pick ->
            return finish(
                ctx, pick, strategy,
                tied.filter { it.hit.tag != pick.hit.tag }.map { it.hit }.take(5), strong = true,
                note = "Matched by the trophies on screen among ${tied.size} players named like this.",
            )
        }
        val checked = tied.take(MAX_RECENCY_CHECKS)
        val nowSec = clock() / 1000
        val rec = byRecency(checked, lastBattleTimes(ctx, checked), nowSec)
        ctx.log("recency (${tied.size} weak candidates tie): " + describeRecency(rec, nowSec))
        val active = rec.active.firstOrNull() ?: return best
        if (active.hit.tag != best.hit.tag) ctx.log("recency: #${active.hit.tag} played most recently; using it instead")
        return active
    }

    /**
     * Newest battle time (epoch s) of each candidate, from the official battle log with a token,
     * else the royaleapi.com battles page; at most [RECENCY_CONCURRENCY] requests at a time. The
     * parsed battles are kept in [Ctx.battles] so the chosen player's decks need no second fetch.
     */
    /**
     * The official battle log can contain only one unique deck across recent entries. When fewer
     * than MAX_DECKS are available, supplement them from RoyaleAPI's Decks tab. A failed
     * supplement never discards decks already found in the battle log.
     */
    private suspend fun supplementFromDecksTab(
        ctx: Ctx,
        tag: String,
        battles: List<LastBattle>,
        current: List<com.macle.royaleassist.lookup.RecentDeck>,
    ): List<com.macle.royaleassist.lookup.RecentDeck> {
        if (battles.isEmpty() || current.size >= MAX_DECKS) return current
        val tab = try {
            BattleLog.parseRoyaleApiDecksTab(http.getHtml(RoyaleApiWeb.decksUrl(tag)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: CloudflareBlockedException) {
            ctx.cloudflareBlocked = true
            ctx.log("battle: deck supplement needs RoyaleAPI verification")
            emptyList()
        } catch (e: Exception) {
            ctx.log("battle: deck supplement failed: ${e.message}")
            emptyList()
        }
        if (tab.isEmpty()) return current
        val merged = BattleLog.uniqueDecks(battles, MAX_DECKS, tab)
        ctx.log("battle: deck tab supplemented ${(merged.size - current.size).coerceAtLeast(0)} decks")
        return merged
    }

    private suspend fun lastBattleTimes(ctx: Ctx, cands: List<Scored>): Map<String, Long?> {
        if (ctx.token == null && ctx.cloudflareBlocked) return emptyMap()
        val gate = Semaphore(RECENCY_CONCURRENCY)
        val t0 = clock()
        val out = coroutineScope {
            cands.map { c ->
                async {
                    gate.withPermit {
                        val tag = c.hit.tag
                        val cached = ctx.battles[tag]
                        val battles = cached ?: try {
                            fetchBattles(ctx, tag)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: CloudflareBlockedException) {
                            ctx.cloudflareBlocked = true
                            null
                        } catch (e: Exception) {
                            ctx.log("recency: battles of #$tag failed: ${e.message}")
                            null
                        }
                        if (battles != null && cached == null) ctx.battles[tag] = battles
                        tag to battles?.mapNotNull { it.time }?.maxOrNull()
                    }
                }
            }.map { it.await() }
        }.toMap()
        ctx.log("recency: ${out.count { it.value != null }} of ${cands.size} battle logs read in ${clock() - t0} ms")
        return out
    }

    /** Battles newest first: official API with a token (else, or on failure, royaleapi.com). */
    private suspend fun fetchBattles(ctx: Ctx, tag: String): List<LastBattle> {
        ctx.token?.let { token ->
            try {
                val b = BattleLog.fromApiAll(api.battleLog(tag, token), tag)
                if (b.isNotEmpty()) return b
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ctx.log("recency: official battle log of #$tag failed: ${e.message}")
            }
        }
        if (ctx.cloudflareBlocked) return emptyList()
        return BattleLog.parseRoyaleApiBattles(http.getHtml(RoyaleApiWeb.battlesUrl(tag)), tag)
    }

    /**
     * Re-runs a lookup for the pinned card's Refresh: a best guess repeats the whole search
     * (bypassing the cache) with the same screen information; a strong match re-fetches its tag.
     */
    suspend fun refresh(r: LookupResult, origin: LookupOrigin = LookupOrigin.Overlay): LookupResult {
        val tag = r.stats?.tag ?: r.hit?.tag
        if (!r.strongMatch && r.query.isNotBlank()) {
            return lookup(r.query, r.hint.copy(clan = r.clanQuery ?: r.hint.clan), bypassCache = true, origin = origin)
        }
        return if (tag != null) refresh(tag, origin) else lookup(r.query, r.hint, bypassCache = true, origin = origin)
    }

    private fun alternatives(ctx: Ctx, chosen: Scored) =
        ctx.candidates.values.filter { it.hit.tag != chosen.hit.tag }.sortedByDescending { it.score }.take(5).map { it.hit }

    /** Re-fetches stats and deck for a known tag, ignoring the cache (the panel's Refresh). */
    suspend fun refresh(tag: String, origin: LookupOrigin = LookupOrigin.Overlay): LookupResult {
        val t = tagNoHash(tag)
        val old = cache?.byTag(t)
        val ctx = Ctx(
            old?.entity?.name ?: "#$t", old?.entity?.clanName, settings.currentToken(),
            wantsDecks(origin, settings.overlayPrefs.first().deckOnly),
            settings.cacheTtl.first(), bypassCache = true, queryKey = null,
        )
        ctx.log("refresh #$t (cache bypassed)")
        val hit = PlayerHit(old?.entity?.name ?: "#$t", t, old?.entity?.clanName, old?.entity?.clanTag)
        return finish(
            ctx, Scored(hit, 1.0, 1.0, old?.entity?.score ?: 1.0), old?.entity?.strategy ?: "direct tag", emptyList(),
            strong = old?.entity?.strongMatch ?: true,
        )
    }

    /** Builds a result from a cache entry; fetches only a missing deck when the deck view needs it. */
    private suspend fun fromCache(ctx: Ctx, c: LookupCache.Cached, strategy: String?): LookupResult {
        var battle = c.battle
        var decks = c.decks
        var battleError: String? = null
        if (ctx.preferCurrentDeck) {
            val current = BattleLog.currentDeckFallback(c.stats.deckCards)
            if (current.isNotEmpty()) {
                // In the compact overlay, the official profile already has the 8 cards. Do not
                // block the first render on a separate battle-log and RoyaleAPI Decks-tab fetch.
                battle = null
                decks = current
                ctx.log("cache: compact fast path used the official current deck; skipped battle history")
            }
        }
        if (ctx.wantDeck && (battle == null || decks.isEmpty())) {
            ctx.log("cache has no usable deck; fetching recent battle data")
            val r = fetchDecks(ctx, c.entity.tag)
            r.getOrNull()?.let { info ->
                battle = info.last
                decks = info.decks
                cache?.updateDecks(c.entity.tag, info.last, info.decks)
            }
            battleError = r.exceptionOrNull()?.message
            if (decks.isEmpty()) {
                decks = BattleLog.currentDeckFallback(c.stats.deckCards)
                if (decks.isNotEmpty()) ctx.log("cache: using current deck from the official player profile")
            }
        }
        cache?.touch(c.entity.tag, clock())
        return LookupResult(
            query = ctx.name,
            clanQuery = ctx.clan,
            hit = PlayerHit(c.entity.name, c.entity.tag, c.entity.clanName, c.entity.clanTag),
            strategy = c.entity.strategy ?: strategy,
            confidence = c.entity.score,
            stats = c.stats,
            strongMatch = c.entity.strongMatch,
            hint = ctx.hint,
            lastBattle = battle,
            recentDecks = decks,
            lastBattleError = battleError,
            cached = true,
            fetchedAt = c.entity.fetchedAt,
            log = ctx.log,
        )
    }

    private suspend fun finish(
        ctx: Ctx, found: Scored, strategy: String, alternatives: List<PlayerHit>, strong: Boolean, note: String? = null,
    ): LookupResult {
        ctx.log("$strategy: picked ${describe(found)}")
        if (!strong) {
            val candidates = (listOf(found.hit) + alternatives).distinctBy { it.tag }.take(5)
            ctx.log("unverified candidate: no profile or deck request, no result cache write")
            return LookupResult(
                query = ctx.name,
                clanQuery = ctx.clan,
                hit = found.hit,
                strategy = strategy,
                confidence = found.score,
                stats = null,
                alternatives = candidates,
                needsVerification = ctx.cloudflareBlocked,
                strongMatch = false,
                hint = ctx.hint,
                note = note,
                fetchedAt = clock(),
                log = ctx.log,
                error = "Could not confidently identify this player. Check the detected name and clan, then scan again.",
            )
        }
        // The search found a player whose stats are already cached (e.g. a different OCR reading).
        if (cache != null && !ctx.bypassCache) {
            val c = cache.byTag(found.hit.tag)
            if (c != null && CachePolicy.isFresh(c.entity.fetchedAt, clock(), ctx.ttl)) {
                ctx.log("stats for #${found.hit.tag} served from cache")
                if (strong) ctx.queryKey?.let { cache.putQuery(it, found.hit.tag, clock()) }
                return fromCache(ctx, c, strategy).copy(
                    alternatives = alternatives, needsVerification = ctx.cloudflareBlocked, strongMatch = strong, note = note,
                    confidence = found.score, strategy = strategy,
                )
            }
        }
        // The compact overlay needs only the official current deck. Once the player tag is known,
        // one profile request returns both stats and 8 cards; waiting for battle history and the
        // RoyaleAPI Decks tab would only delay the first useful render. If currentDeck is absent,
        // preserve the full battle-history fallback. Other views keep the existing parallel fetch.
        val (stats, battle) = if (ctx.preferCurrentDeck) {
            val profileStarted = clock()
            val profile = fetchStats(ctx, found.hit)
            val currentDeck = BattleLog.currentDeckFallback(profile.deckCards)
            if (currentDeck.isNotEmpty()) {
                ctx.log("profile/current deck ready in ${clock() - profileStarted} ms; skipped battle log and Decks tab")
                profile to null
            } else {
                ctx.log("official current deck unavailable; falling back to recent battle data")
                val recent = if (ctx.wantDeck) fetchDecks(ctx, found.hit.tag) else null
                profile to recent
            }
        } else {
            coroutineScope {
                val s = async { fetchStats(ctx, found.hit) }
                val b = async { if (ctx.wantDeck) fetchDecks(ctx, found.hit.tag) else null }
                s.await() to b.await()
            }
        }
        var recentDecks = battle?.getOrNull()?.decks.orEmpty()
        if (recentDecks.isEmpty()) {
            recentDecks = BattleLog.currentDeckFallback(stats.deckCards)
            if (recentDecks.isNotEmpty()) ctx.log("battle: using current deck from the official player API as fallback")
        }
        return LookupResult(
            query = ctx.name,
            clanQuery = ctx.clan,
            hit = found.hit,
            strategy = strategy,
            confidence = found.score,
            stats = stats,
            alternatives = alternatives,
            needsVerification = ctx.cloudflareBlocked,
            strongMatch = strong,
            hint = ctx.hint,
            note = note,
            lastBattle = battle?.getOrNull()?.last,
            recentDecks = recentDecks,
            lastBattleError = battle?.exceptionOrNull()?.message,
            fetchedAt = clock(),
            log = ctx.log,
        ).also { r ->
            // Only real stats are cached; a fallback (network failed) must not replace a good entry.
            // A best guess is kept as a player (history) but not as the answer for this screen
            // reading, so the next tap searches again instead of repeating the guess.
            if (r.stats != null && !r.stats.source.startsWith(FALLBACK_SOURCE)) cache?.putResult(r, ctx.queryKey.takeIf { strong }, clock())
            else if (r.stats != null) ctx.log("not caching: stats came from the search result only")
        }
    }

    /** Decks the deck view needs: the newest battle plus up to [MAX_DECKS] unique recent decks. */
    data class DeckInfo(val last: LastBattle, val decks: List<RecentDeck>)

    /**
     * Official battle log (25 battles) with a token; otherwise the royaleapi.com battles page (newest
     * 5 battles), topped up from the player's Decks tab when that gives fewer than [MAX_DECKS].
     */
    private suspend fun fetchDecks(ctx: Ctx, tag: String): Result<DeckInfo> {
        ctx.battles[tag]?.takeIf { it.isNotEmpty() }?.let { battles ->
            val fromBattles = BattleLog.uniqueDecks(battles, MAX_DECKS)
            val decks = supplementFromDecksTab(ctx, tag, battles, fromBattles)
            ctx.log("battle: reused the ${battles.size} battles read for the recency check (${decks.size} unique decks)")
            return Result.success(DeckInfo(battles.first(), decks))
        }
        ctx.token?.let { token ->
            try {
                val battles = BattleLog.fromApiAll(api.battleLog(tag, token), tag)
                if (battles.isNotEmpty()) {
                    val fromBattles = BattleLog.uniqueDecks(battles, MAX_DECKS)
                    val decks = supplementFromDecksTab(ctx, tag, battles, fromBattles)
                    ctx.log("battle: official API ok (${battles.size} battles, ${decks.size} unique decks)")
                    return Result.success(DeckInfo(battles.first(), decks))
                }
                ctx.log("battle: official API battle log empty")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ctx.log("battle: official API failed: ${e.message}")
            }
        }
        return try {
            // Load the battle history and the Decks tab together. The latter is also a useful
            // standalone source: preserve its decks when the battle page is unavailable or empty.
            coroutineScope {
                val tabTask = async {
                    try {
                        Result.success(BattleLog.parseRoyaleApiDecksTab(http.getHtml(RoyaleApiWeb.decksUrl(tag))))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure<List<BattleLog.TabDeck>>(e)
                    }
                }
                val battleResult: Result<List<LastBattle>> = try {
                    Result.success(BattleLog.parseRoyaleApiBattles(http.getHtml(RoyaleApiWeb.battlesUrl(tag)), tag))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e)
                }

                val battles = battleResult.getOrNull().orEmpty()
                if (battles.isEmpty()) {
                    val tabResult = tabTask.await()
                    val tab = tabResult.getOrElse { error ->
                        if (error is CloudflareBlockedException) ctx.cloudflareBlocked = true
                        ctx.log("battle: decks tab failed: ${error.message}")
                        emptyList()
                    }
                    val fallback = deckTabFallback(tab)
                    if (fallback != null) {
                        val failure = battleResult.exceptionOrNull()
                        if (failure is CloudflareBlockedException) ctx.cloudflareBlocked = true
                        ctx.log("battle: no battle history; showing ${fallback.decks.size} decks from the Decks tab")
                        Result.success(fallback)
                    } else {
                        val failure = battleResult.exceptionOrNull()
                        if (failure is CloudflareBlockedException) {
                            ctx.cloudflareBlocked = true
                            ctx.log("battle: blocked by Cloudflare and no Decks-tab fallback was available")
                            Result.failure(IllegalStateException("RoyaleAPI needs verification"))
                        } else {
                            val error = failure ?: IllegalStateException("No recent battles or decks found")
                            ctx.log("battle: no battle history or usable Decks-tab fallback (${error.message})")
                            Result.failure(error)
                        }
                    }
                } else {
                    var decks = BattleLog.uniqueDecks(battles, MAX_DECKS)
                    if (decks.size < MAX_DECKS) {
                        val tabResult = tabTask.await()
                        val tab = tabResult.getOrElse { error ->
                            if (error is CloudflareBlockedException) ctx.cloudflareBlocked = true
                            ctx.log("battle: decks tab failed: ${error.message}")
                            emptyList()
                        }
                        decks = BattleLog.uniqueDecks(battles, MAX_DECKS, tab)
                        ctx.log("battle: decks tab added ${tab.size} decks")
                    } else {
                        tabTask.cancel()
                    }
                    ctx.log("battle: royaleapi.com battles ok (${battles.size} battles, ${decks.size} unique decks, newest ${battles.first().mode})")
                    Result.success(DeckInfo(battles.first(), decks))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ctx.log("battle: failed: ${e.message}")
            Result.failure(e)
        }
    }

    private suspend fun fetchStats(ctx: Ctx, hit: PlayerHit): PlayerStats {
        if (ctx.token == null) ctx.profiles[hit.tag]?.let { ctx.log("stats: profile from the tie-break"); return it }
        ctx.token?.let { token ->
            try {
                return api.player(hit.tag, token).toStats().also { ctx.log("stats: official API ok") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ctx.log("stats: official API failed: ${e.message}")
            }
        }
        if (!ctx.cloudflareBlocked) {
            try {
                val p = RoyaleApiWeb.parseProfile(http.getHtml(RoyaleApiWeb.playerUrl(hit.tag)), hit.tag)
                if (p != null) {
                    ctx.log("stats: royaleapi.com profile ok")
                    return p
                }
                ctx.log("stats: profile page had no player header")
            } catch (e: CancellationException) {
                throw e
            } catch (e: CloudflareBlockedException) {
                ctx.cloudflareBlocked = true
                ctx.log("stats: profile blocked by Cloudflare")
            } catch (e: Exception) {
                ctx.log("stats: profile failed: ${e.message}")
            }
        }
        return PlayerStats(
            name = hit.name, tag = hit.tag, clanName = hit.clanName, clanTag = hit.clanTag,
            source = "$FALLBACK_SOURCE (add an API token for full stats)",
        )
    }

    companion object {
        /**
         * Deck retrieval is independent of presentation. Both compact-deck and stats layouts
         * need the same player data so switching the display setting never suppresses a lookup.
         */
        fun wantsDecks(origin: LookupOrigin, deckOnlySetting: Boolean): Boolean = true

        /** Only the compact Android overlay uses the one-request current-deck fast path. */
        fun shouldUseFastCurrentDeck(origin: LookupOrigin, deckOnlySetting: Boolean, hasOfficialApiToken: Boolean): Boolean =
            origin == LookupOrigin.Overlay && deckOnlySetting && hasOfficialApiToken

        const val MAX_DECKS = 3

        /**
         * A RoyaleAPI Decks tab can still provide usable deck cards when battle history is blocked.
         * Its newest tab deck is labelled as "Recent decks" (not a fabricated battle timestamp).
         */
        fun deckTabFallback(tab: List<BattleLog.TabDeck>): DeckInfo? {
            val decks = BattleLog.uniqueDecks(emptyList(), MAX_DECKS, tab)
            val newest = decks.firstOrNull() ?: return null
            return DeckInfo(
                LastBattle("Recent decks", null, newest.cards, "RoyaleAPI decks tab"),
                decks,
            )
        }

        /** Candidates within this score of the best are treated as tied. */
        const val TIE_MARGIN = 0.02
        const val MAX_TIE_PROFILES = 4
        /** Tied candidates whose battle logs are read for the recency tie-break. */
        const val MAX_RECENCY_CHECKS = 12
        const val RECENCY_CONCURRENCY = 4
        /** A last battle at most this old (s) means the player is probably the opponent on screen. */
        const val ACTIVE_WINDOW_SEC = 15 * 60L
        /** Phone and server clocks may disagree a little: battles this far "in the future" still count. */
        const val CLOCK_SKEW_SEC = 5 * 60L

        /** [ordered]: newest last battle first, unknown times last; [active]: last battle within the window. */
        data class Recency(val ordered: List<Scored>, val active: List<Scored>, val times: Map<String, Long?>)

        fun byRecency(cands: List<Scored>, times: Map<String, Long?>, nowSec: Long, windowSec: Long = ACTIVE_WINDOW_SEC): Recency {
            val ordered = cands.withIndex()
                .sortedWith(
                    compareBy<IndexedValue<Scored>> { times[it.value.hit.tag] == null }
                        .thenByDescending { times[it.value.hit.tag] ?: 0L }
                        .thenBy { it.index }
                )
                .map { it.value }
            val active = ordered.filter { c ->
                val t = times[c.hit.tag] ?: return@filter false
                nowSec - t <= windowSec && t - nowSec <= CLOCK_SKEW_SEC
            }
            return Recency(ordered, active, times)
        }

        /** "#A 2 min ago, #B 3 h ago, #C ?; 1 active in the last 15 min" for the lookup log. */
        fun describeRecency(r: Recency, nowSec: Long): String =
            r.ordered.joinToString { "#${it.hit.tag} " + (BattleLog.relative(r.times[it.hit.tag], nowSec) ?: "?") } +
                "; ${r.active.size} active in the last ${ACTIVE_WINDOW_SEC / 60} min"
        const val TROPHY_TOLERANCE = 30
        const val FALLBACK_SOURCE = "search result only"
        const val STRONG_NAME_SIM = 0.85
        /** Name-only matches need near-exact OCR similarity because there is no clan to corroborate them. */
        const val STRONG_NAME_ONLY_SIM = 0.92
        const val STRONG_CLAN_SIM = 0.75
        const val STRONG_EXACT_CLAN = 0.95
        /** Below this OCR confidence, ask the user to confirm the detected text before showing decks. */
        const val MIN_OCR_CONFIDENCE_FOR_AUTO_MATCH = 0.45f
        /** Short (<= 4 characters) or emoji-decorated names: the name search is hopeless, check many clans. */
        /** Profiles read at most to find the namesake with the trophies on screen. */
        private const val TROPHY_CHECKS = 40
        const val MAX_CLAN_PAGES_WIDE = 20
        const val CLAN_PAGE_CONCURRENCY = 4
        const val DEFAULT_CLAN_PAGE_CONCURRENCY = 2
        const val FALLBACK_SEARCH_CONCURRENCY = 2
        const val MIN_NAME_SIM = 0.72
        const val MAX_CLAN_PAGES = 6
        /** A clan tag written in the clan slot, e.g. "Klan: #GORGQPCJ" or "Clan #GVGVVGUO". */
        private val CLAN_TAG_RE = Regex("#\\s*([0289PYLQGRJCUVO]{6,10})\\b", RegexOption.IGNORE_CASE)

        /**
         * Search variants for names with symbols or mixed scripts: symbols replaced by spaces, and
         * a space inserted between Latin and CJK/Hangul/kana runs ("Zodiac™是传奇" -> "Zodiac 是传奇").
         */
        fun symbolVariants(name: String): List<String> {
            val base = name.trim()
            val spaced = base.map { if (it.isLetterOrDigit() || it.isWhitespace()) it else ' ' }.joinToString("")
                .replace(Regex("\\s+"), " ").trim()
            val sb = StringBuilder()
            for (ch in spaced) {
                if (sb.isNotEmpty() && sb.last() != ' ' && ch != ' ' && isLatin(sb.last()) != isLatin(ch) &&
                    (sb.last().isLetter() && ch.isLetter())
                ) sb.append(' ')
                sb.append(ch)
            }
            val split = sb.toString()
            return listOf(spaced, split).filter { it != base && isPlausibleText(it) }.distinct()
        }

        private fun isLatin(c: Char) = UScript.of(c) == UScript.LATIN

        private val TAG_RE = Regex("#[0289PYLQGRJCUV]{3,14}", RegexOption.IGNORE_CASE)

        /**
         * Search prefixes for names RoyaleAPI did not find: Hangul/CJK and other non-Latin names
         * 8, 5 and 3 characters; Latin names longer than 10 characters 10, 7 and 5. Spaces and
         * decorations are dropped first (the game shows "동덕여대…황나☠", OCR may read "… 문지기…").
         */
        fun progressivePrefixes(name: String): List<String> {
            val s = StringSim.searchable(name)
            // Mixed names count as non-Latin as soon as they contain CJK/Hangul/kana.
            val latin = s.none { isCjkLike(it) } &&
                s.count { UScript.of(it) == UScript.LATIN } * 2 >= s.length
            val lengths = when {
                !latin && s.length >= 4 -> listOf(8, 5, 3)
                latin && s.length > 10 -> listOf(10, 7, 5)
                // Shorter Latin names still get prefixes: small-caps OCR slips ("Kiappen" for
                // "Klapper") are usually late in the name.
                latin && s.length >= 8 -> listOf(7, 5, 4)
                else -> emptyList()
            }
            return lengths.filter { it < s.length }.map { s.take(it) }.filter { isPlausibleText(it) }.distinct()
        }

        private fun isCjkLike(c: Char) = when (UScript.of(c)) {
            UScript.HAN, UScript.HANGUL, UScript.HIRAGANA,
            UScript.KATAKANA -> true
            else -> false
        }

        /** lowercase, UPPERCASE and Capitalised spellings other than [name] itself. */
        fun caseVariants(name: String): List<String> {
            val t = name.trim()
            return listOf(t.lowercase(), t.uppercase(), t.lowercase().replaceFirstChar { it.uppercase() })
                .distinct().filter { it != t }
        }

        /** Rows the site shows at most for one search. */
        const val SEARCH_CAP = 98

        /** At least two letters and not mostly digits ("4858", "E4858", "的4858-" are rejected). */
        fun isPlausibleText(s: String): Boolean {
            val letters = s.count { it.isLetter() }
            val digits = s.count { it.isDigit() }
            return letters >= 2 && digits < letters
        }

        /** Strip OCR noise around a name: surrounding quotes/stars/pipes and extra spaces. */
        fun cleanOcrName(s: String): String =
            s.replace(Regex("\\s+"), " ")
                .trim()
                .trim('|', '*', '★', '☆', '•', '·', '_', '-', '~', '"', '\'', '“', '”')
                .trim()

        /**
         * Players among [checked] whose profile agrees with the screen: same ranked league, else
         * trophies within [TROPHY_TOLERANCE]. Players without a fetched profile do not agree.
         */
        fun tieBreak(checked: List<Scored>, profiles: Map<String, PlayerStats>, hint: ScreenHint): List<Scored> {
            if (hint.league == null && hint.trophies == null) return emptyList()
            return checked.filter { c ->
                val p = profiles[c.hit.tag] ?: return@filter false
                when {
                    hint.league != null && p.league != null -> p.league == hint.league
                    hint.trophies != null && p.trophies != null -> kotlin.math.abs(p.trophies - hint.trophies) <= TROPHY_TOLERANCE
                    else -> false
                }
            }
        }

        fun score(hit: PlayerHit, name: String, clan: String?, noClan: Boolean): Scored {
            if (!noClan || clan != null) return score(hit, name, clan)
            // The screen showed "No Clan": players without a clan agree, players in one cannot.
            val base = score(hit, name, null)
            val cs = if (hit.clanName.isNullOrBlank()) 1.0 else 0.0
            return base.copy(clanSim = cs, score = base.nameSim * 0.6 + cs * 0.4)
        }

        fun isStrong(
            s: Scored,
            clan: String?,
            noClan: Boolean,
            nameUnique: Boolean = false,
            ocrConfidence: Float? = null,
        ): Boolean {
            val identityMatches = when {
                noClan && clan == null -> s.nameSim >= STRONG_NAME_ONLY_SIM && s.clanSim >= 1.0
                clan == null -> s.nameSim >= STRONG_NAME_ONLY_SIM
                // A known clan must match exactly unless no other candidate has this name.
                else -> s.nameSim >= STRONG_NAME_SIM &&
                    (s.clanSim >= STRONG_EXACT_CLAN || nameUnique && s.clanSim >= STRONG_CLAN_SIM) ||
                    nameUnique && s.clanSim >= 1.0 && s.nameSim >= 0.8
            }
            // Weak OCR must not silently turn a plausible spelling into a confirmed identity.
            // A user-selected text line and typed lookups have null confidence and keep the normal path.
            return identityMatches && allowsAutomaticConfirmation(ocrConfidence)
        }

        fun allowsAutomaticConfirmation(ocrConfidence: Float?): Boolean =
            ocrConfidence == null || ocrConfidence >= MIN_OCR_CONFIDENCE_FOR_AUTO_MATCH

        fun score(hit: PlayerHit, name: String, clan: String?): Scored {
            // Also try without a possible junk first letter from the clan badge, at a small penalty.
            val ns = maxOf(
                StringSim.similarity(hit.name, name),
                if (name.length >= 4) StringSim.similarity(hit.name, name.substring(1)) * 0.9 else 0.0,
            )
            val cs = if (clan != null) StringSim.clanSimilarity(hit.clanName, clan) else 0.0
            val score = if (clan != null) ns * 0.6 + cs * 0.4 else ns
            return Scored(hit, ns, cs, score)
        }

        fun isStrong(s: Scored, clan: String?) =
            s.nameSim >= (if (clan == null) STRONG_NAME_ONLY_SIM else STRONG_NAME_SIM) &&
                (clan == null || s.clanSim >= STRONG_CLAN_SIM)

        /** Best candidate among [rows] for a name/clan; used by tests and the chain. */
        fun best(rows: List<PlayerHit>, name: String, clan: String?): Scored? =
            rows.map { score(it, name, clan) }.maxByOrNull { it.score }

        /** Clan cards ranked: normalised-exact name first, then case-exact, then by member count and trophies. */
        fun rankClanCards(cards: List<RoyaleApiWeb.ClanCard>, clan: String): List<Pair<String, String>> =
            cards.map { it to StringSim.clanSimilarity(it.name, clan) }
                .filter { it.second >= 0.8 }
                .sortedWith(
                    compareByDescending<Pair<RoyaleApiWeb.ClanCard, Double>> { it.second >= 1.0 }
                        .thenByDescending { it.first.name.trim() == clan.trim() }
                        .thenByDescending { it.second }
                        .thenByDescending { it.first.members ?: 0 }
                        .thenByDescending { it.first.trophies ?: 0 }
                )
                .map { it.first.tag to it.first.name }

        /** Clans whose name matches the OCR'd clan, exact (case-sensitive) matches first. */
        fun rankClans(clans: List<Pair<String, String>>, clan: String): List<Pair<String, String>> =
            clans.map { it to StringSim.similarity(it.second, clan) }
                .filter { it.second >= 0.8 }
                .sortedWith(compareByDescending<Pair<Pair<String, String>, Double>> { it.first.second.trim() == clan.trim() }.thenByDescending { it.second })
                .map { it.first }

        /** Name variants that undo typical ML Kit misreads of the game font. */
        /**
         * Small-caps digits: a trailing "lo"/"lO"/"lD"/"IO" is often "10" ("williaMMelolo" ->
         * "williaMMelo10"). Variants with the last 1-3 confusable characters turned into digits.
         */
        fun trailingDigitVariants(name: String): List<String> {
            val conf = mapOf('l' to '1', 'I' to '1', 'i' to '1', '|' to '1', 'o' to '0', 'O' to '0', 'D' to '0', 'Q' to '0')
            val t = name.trim()
            var run = 0
            while (run < t.length && t[t.length - 1 - run] in conf) run++
            if (run == 0 || run == t.length) return emptyList()
            return (minOf(run, 3) downTo 1).map { k -> t.dropLast(k) + t.takeLast(k).map { conf.getValue(it) }.joinToString("") }
                .filter { it != t }
        }

        fun ocrVariants(name: String): List<String> {
            val subs = listOf("v" to "y", "V" to "Y", "rn" to "m", "0" to "O", "1" to "l", "I" to "l", "l" to "I", "5" to "S", "u" to "v", "c" to "e")
            val fixes = subs.mapNotNull { (a, b) -> if (name.contains(a)) name.replace(a, b) else null }
            // The clan badge left of the name is often read as an extra first letter ("CROYale King").
            val dropFirst = if (name.length >= 4 && !name[1].isWhitespace()) listOf(name.substring(1)) else emptyList()
            return (trailingDigitVariants(name).take(2) + fixes.take(2) + dropFirst + fixes.drop(2))
                .filter { it != name && isPlausibleText(it) }
                .distinct()
        }

        private fun describe(s: Scored) =
            "'${s.hit.name}' #${s.hit.tag} (${s.hit.clanName ?: "no clan"}) name=${fmt2(s.nameSim)} clan=${fmt2(s.clanSim)} score=${fmt2(s.score)}"
    }
}
