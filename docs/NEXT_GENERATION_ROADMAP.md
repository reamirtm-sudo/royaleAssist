# RoyaleAssist — next-generation rebuild

## Goal
Build a dependable Android-first Clash Royale companion using the useful parts of the existing project, while separating screen detection, opponent identity, player lookup, deck retrieval, and overlay presentation into testable stages.

## Product rules
- The automatic VS flow must identify the opponent, never the local player.
- Automatic VS detection scans the full screen; the manual battle scan region remains a separate setting.
- A player is treated as confirmed only when the identity match is strong. Ambiguous results stay selectable and are not silently pinned as truth.
- The floating panel must stay movable, dismissible, and must not block normal touch or text input.
- The lookup pipeline should prefer cache, parallelize independent requests, and show an explicit status instead of hanging.
- No scan failure should be phrased as a region-setting problem when the automatic VS flow did not use that region.

## Delivery slices
1. **Foundation and VS scan correctness (current 15%)** — isolate VS capture from the manual scan region, pick the upper opponent banner, add regression tests, and produce a uniquely named build.
2. **OCR diagnostics** — record detected text, bounding boxes, confidence, chosen candidate, and failure reason in a user-shareable debug report.
3. **Opponent identity** — improve name/clan extraction, multilingual handling, and safe candidate confirmation.
4. **Lookup reliability** — harden API/browser session state, request timeouts, retries, and cancellation; never report success until the player data is actually returned.
5. **Deck retrieval** — prioritize recent battle decks, validate eight unique cards, and expose clear loading/empty/error states.
6. **Overlay and app UX** — replace the old setup flow with a clear compact panel, accessible controls, explicit Start/Stop, and a visible scan-state indicator.
7. **Stability and release** — regression tests, Android compatibility checks, performance profiling, and a clean versioned APK.

## Current known limitation
The VS flow can be unit-tested, but recognition still needs validation with real screenshots from the current Clash Royale build and on the target Android device. The first release is not called fully tested until that device check passes.
