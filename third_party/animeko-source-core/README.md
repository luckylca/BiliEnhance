# Animeko portable source core

Imported from OpenAni/Animeko, revision `5bc9006ba4aea2b4ebc9e25899755bc51153fdc0`.
Copyright notices remain in the Kotlin files. The upstream AGPLv3 license is included
in `LICENSE` and packaged with the app assets. These files are upstream-derived code,
not a clean-room implementation.

`scripts/sync-animeko-source-core.py` generates the Kotlin files under
`app/src/main/kotlin/me/him188/ani` and records input/output SHA-256 in `provenance.json`.
Run with `--check` to verify the checked-in copy against the pinned checkout.

Reused production code:

- `StringMatcher`: unchanged upstream edit distance and similarity.
- `MediaListFilters`: upstream title normalization, protected words, conditional number
  conversion and comparison. Model-dependent filter declarations are omitted; `IntSet`
  storage is replaced with Kotlin `Set<Int>` to avoid pulling UI dependencies.
- `MediaSourceEngineHelpers`: upstream search-keyword generation and first-word handling;
  unrelated platform/player and Ktor URL helpers are omitted.
- `FallbackSearchKeywords`: upstream season aliases and series-base construction; model
  imports used only in documentation are omitted, the function is exposed to Java.
- `Strings`: upstream string-builder helpers, with `IntSet` represented by `Set<Int>`.
- `EpisodeSort` / `EpisodeType`: upstream value and string-parser code. Serialization
  annotations are omitted and the unused arbitrary-precision overload uses an integer
  boundary; source IDs continue to be host provider-scoped IDs.
- `UpstreamEpisodeParsing`: extracted upstream movie conversion and whole-work-label
  functions. The host bridge returns a numeric projection for its existing source models;
  unknown names remain unknown instead of being assigned their row position.
- `BlockingKeywordSearchChain`: upstream ordering block with generic blocking callbacks
  replacing `DefaultMedia`, Flow and telemetry. Existing adapters handle HTTP pacing,
  cancellation and immediate candidate publication.

Host integration remains in Java: private metadata persistence, exact catalog/source IDs,
HTML/JSON HTTP and parsing, per-episode candidate selection, continuous-series numbering,
split-season adaptation, extraction, captcha/browser handling and Bilibili playback. These
parts are **not** the complete upstream modules.

Since v1.578 HTML and JSON discovery retain complete page metadata per catalog subject,
source revision and query, apply subject/episode filtering afterwards, and use matching subject
resources rather than the selected episode as the keyword-chain stop predicate. JSON playback
extraction is deferred until selection. Passing ordinary resources are retained and deduplicated
by source subject, channel and episode identity; distinct channels sharing a player URL survive.
Continuous/split-season label evidence remains an explicit host adaptation.
Java `AutomaticSourceSelection` is an upstream-derived
boundary port of the preferred-source, instant/exact/fuzzy and match-quality/tier decision order;
the native entry point now uses that policy. The WEB discovery and native whole-round deadlines
were removed; each extraction is bounded and the session still cancels on navigation/manual selection.
HTTP connects/reads allow 30s with one network retry after 1s. Known-duration Media3 HLS routes
defer their first playlist fetch to the player. Source fetch cancellation, bounded extraction,
numeric model projection, split-season adaptation, challenge sessions and the player remain
host integrations. JSON page cache is in memory and excludes direct signed media URLs;
HTML page metadata has bounded private persistence. These differences remain explicit.

The CSS1 public subscription was pinned again on 2026-12-12 (25 definitions), including
three added sources and three configuration updates. Provenance and hashes are recorded in
`subscription-2026-12-12.json`. A remote feed cannot expand the compiled source allowlist.

v1.579 keeps the source pipeline and separates Media3 buffering from the legacy IJK stall
heuristic: an owned Media3 item needs a real remote error to authorize source recovery.
