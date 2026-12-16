package com.macle.royaleassist.engine

import com.macle.royaleassist.lookup.LastBattle
import com.macle.royaleassist.lookup.PlayerHit
import com.macle.royaleassist.lookup.RecentDeck

/** One OCR reading that may represent the opponent's name. */
data class NameHypothesis(
    val text: String,
    val confidence: Float,
    val source: String,
) {
    val normalizedText: String get() = text.trim()
}

/** Evidence collected from the opponent area before any player lookup starts. */
data class OpponentClues(
    val names: List<NameHypothesis>,
    val clan: String? = null,
    val noClan: Boolean = false,
    val league: Int? = null,
    val trophies: Int? = null,
)

/** A player candidate scored against all OCR hypotheses and the visible clan clue. */
data class ScoredPlayer(
    val hit: PlayerHit,
    val nameScore: Double,
    val clanScore: Double?,
    val totalScore: Double,
)

/** Player matching is allowed to abstain; ambiguity is a first-class result. */
sealed interface CandidateResolution {
    data class Found(val player: ScoredPlayer) : CandidateResolution
    data class Ambiguous(val candidates: List<ScoredPlayer>) : CandidateResolution
    data class NoMatch(val candidates: List<ScoredPlayer>) : CandidateResolution
}

enum class LookupStage {
    SEARCHING_PLAYERS,
    SEARCHING_CLAN,
    LOADING_LATEST_DECK,
    LOADING_EXTRA_DECKS,
    COMPLETE,
}

enum class LookupProblem {
    NO_READABLE_NAME,
    PLAYER_NOT_FOUND,
    PLAYER_AMBIGUOUS,
    CLOUDFLARE_VERIFICATION_REQUIRED,
    NETWORK_ERROR,
    DECK_UNAVAILABLE,
}

/** The latest-deck request returns independently of profile/statistics requests. */
sealed interface LatestDeckResult {
    data class Found(
        val battle: LastBattle,
        val decks: List<RecentDeck>,
    ) : LatestDeckResult

    data class Unavailable(
        val reason: String,
        val needsVerification: Boolean = false,
    ) : LatestDeckResult
}

data class PlayerSearchResponse(
    val candidates: List<PlayerHit>,
    val needsVerification: Boolean = false,
    val errors: List<String> = emptyList(),
)

/** Timings are kept separate so network latency cannot be confused with OCR processing time. */
data class EngineTimings(
    val searchMs: Long = 0,
    val firstDeckMs: Long = 0,
    val extraDecksMs: Long = 0,
) {
    val totalMs: Long get() = searchMs + firstDeckMs + extraDecksMs
}

sealed interface LookupEvent {
    data class StageChanged(val stage: LookupStage) : LookupEvent
    data class PlayerFound(val player: ScoredPlayer) : LookupEvent
    data class CandidatesAmbiguous(val candidates: List<ScoredPlayer>) : LookupEvent
    data class PlayerNotFound(val candidates: List<ScoredPlayer>, val needsVerification: Boolean) : LookupEvent
    data class DeckReady(val tag: String, val battle: LastBattle, val decks: List<RecentDeck>, val final: Boolean) : LookupEvent
    data class DeckUnavailable(val tag: String, val reason: String, val needsVerification: Boolean) : LookupEvent
    data class Failed(val problem: LookupProblem, val message: String) : LookupEvent
    data class TimingsUpdated(val timings: EngineTimings) : LookupEvent
}
