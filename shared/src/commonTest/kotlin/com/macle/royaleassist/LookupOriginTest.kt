package com.macle.royaleassist

import com.macle.royaleassist.lookup.LookupChain
import com.macle.royaleassist.lookup.LookupOrigin
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Deck retrieval is independent of the selected card presentation mode. */
class LookupOriginTest {
    @Test
    fun overlayAlwaysLoadsDecksForItsResult() {
        assertTrue(LookupChain.wantsDecks(LookupOrigin.Overlay, deckOnlySetting = true))
        assertTrue(LookupChain.wantsDecks(LookupOrigin.Overlay, deckOnlySetting = false))
    }

    @Test
    fun appLookupsAlwaysLoadDecks() {
        assertTrue(LookupChain.wantsDecks(LookupOrigin.App, deckOnlySetting = false))
        assertTrue(LookupChain.wantsDecks(LookupOrigin.App, deckOnlySetting = true))
    }

    @Test
    fun compactOverlayUsesCurrentDeckFastPathOnlyWithOfficialApiToken() {
        assertTrue(LookupChain.shouldUseFastCurrentDeck(LookupOrigin.Overlay, true, true))
        assertFalse(LookupChain.shouldUseFastCurrentDeck(LookupOrigin.Overlay, false, true))
        assertFalse(LookupChain.shouldUseFastCurrentDeck(LookupOrigin.Overlay, true, false))
        assertFalse(LookupChain.shouldUseFastCurrentDeck(LookupOrigin.App, true, true))
    }
}
