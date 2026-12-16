# royaleAssist Next — rebuild plan

## Why a rebuild

The current flow mixes capture, OCR selection, player search, tie-breaking, profile loading and deck loading in one large lookup chain. That makes slow stages difficult to isolate, makes false OCR readings look like real players, and can leave the UI with a player but no useful deck.

The rebuild keeps proven platform pieces where they are not the source of the defects, but replaces the decision and data flow with small, testable components.

## Keep and reuse

- Android MediaProjection and the floating overlay permission/lifecycle code.
- The current app icon, theme palette, card image URLs and deck presentation assets.
- ML Kit recognizers and Tesseract language data as OCR providers, not as the final name decision.
- RoyaleAPI HTML parsers and the official Clash Royale API client, behind a new repository interface.
- Existing screenshot corpus, sample screenshots, expected boxes and HTML fixtures.
- Cloudflare verification and the shared HTTP client, with explicit network failure states.

## Replace

1. **OCR result contract.** Keep several plausible readings for the same name box, including recognizer source, confidence and coordinates. Never collapse uncertain readings into one irreversible string too early.
2. **Player resolution.** Score candidates against every OCR hypothesis and clan clue. A close tie is an explicit ambiguous result, not a guessed player.
3. **Deck retrieval.** Make the latest battle deck the first deliverable. Profile statistics and optional extra decks must not block it.
4. **Pipeline state.** Emit explicit stages and typed outcomes: searching, player resolved, loading deck, deck available, deck unavailable, ambiguous, not found, verification required, network failure.
5. **Diagnostics.** Record capture, OCR, search and deck timings separately, along with cache/source outcomes. Do not log secrets or full screenshots outside the existing debug-only corpus recorder.
6. **Caching.** Cache only high-confidence player resolutions and validated deck payloads. Never cache a weak guess as a confirmed answer.

## Quality gates

- An uncertain player match must never be shown as confirmed.
- The app must show a useful state when the deck endpoint fails; it must not silently return an empty card.
- The first available deck is rendered immediately; optional historical decks and profile data load later.
- Candidate ranking, OCR hypothesis handling, cache policy and deck parsing have deterministic unit tests.
- Run the existing sample/corpus suite and all parser fixtures before switching the overlay to the new engine.
- Measure p50/p95 for OCR, player search, first-deck fetch and total tap-to-deck on real devices. Network timings are reported separately from local processing.
- Keep the current app/branch available as fallback until the replacement passes the gates.

## Delivery sequence

### Phase 1 — clean core
Add typed clues, candidate scoring, explicit ambiguity and a progressive event stream. This phase is isolated from the current UI so it can be tested without breaking the installed app.

### Phase 2 — data sources
Implement the new RoyaleAPI/official-API repository. Parallelize only independent requests, bound concurrency and timeouts, retain partial successful responses, and map Cloudflare/network errors to explicit states.

### Phase 3 — OCR hypotheses
Build candidate readings from overlapping recognizer boxes, preserve source confidence, and validate against the screenshot corpus. Prefer abstaining over returning a wrong nickname.

### Phase 4 — integration
Switch the Android overlay to the event stream. Show the first deck as soon as it arrives, then update the card if more decks are available. Keep retry and manual candidate correction.

### Phase 5 — performance and release
Profile on-device, remove unnecessary work, verify cache behavior across repeated battles, and publish a new APK only after automated tests and manual smoke checks pass.

## Non-goals

- Do not claim a fixed speed before measuring it on a device and network.
- Do not bypass Cloudflare or other provider protections.
- Do not remove multilingual recognition just to make the Latin happy path look faster.
- Do not silently substitute a different player when evidence is weak.
