# SEIH Family v2 — specification (watch app + parent app)

Written 2026-12-13 for a clean rewrite. Goal: a capable programmer or AI agent can implement both apps from these files without asking questions. If something is unspecified, that is a spec bug: write the decision into the relevant file (keep the spec true) instead of guessing silently.

## Read order
1. This file — decisions, glossary, scope.
2. [01-protocol.md](01-protocol.md) — crypto, topics, envelopes, relay HTTP, message schemas, test vectors. **Shared by both apps; implement in `:core` once.**
3. [02-watch-app.md](02-watch-app.md) — the watch: triggers, fix and publish rules, state machine, FCM, UI, battery.
4. [03-parent-app.md](03-parent-app.md) — the phone: data model, screens, polling/push, history, zones, alerts.
5. [04-build-diagnostics-ops.md](04-build-diagnostics-ops.md) — repo layout, secrets injection, versioning, signing hand-off, diagnostics format, relay config, rollout.
6. [05-acceptance-tests.md](05-acceptance-tests.md) — unit tests, device tests, validation spikes, definition of done.

Related, not part of the spec: `REBUILD-FROM-SCRATCH-PLAN.md` (why, effort, platform facts), `PLAN-OF-WORK.md` (history and standing rules), `build/phase3/relay/main.go` (the live relay), `tools/spec-vectors/main.go` (reference crypto).

## Decisions (made with the owner, 2026-12-13)

| # | Decision |
|---|---|
| D1 | **Clean v2.** New protocol with proper keys; both apps replaced together; the patched fleet is retired after cut-over. No wire compatibility with the vendor-derived format. |
| D2 | Package names `net.seih.family` (parent) and `net.seih.family.watch` (watch); signed with the existing release key (cert SHA-1 `3050e81e…a64f6f`) so they install over the patched apps. Internal code namespace is new (`net.seih.family.*`); nothing from the vendor code base is reused. |
| D3 | **Features in:** live map, Locate, history + route (30 days, on the parent phone), safe zones with arrive/leave alerts, low-battery alerts, charging state, silent-watch alert, diagnostics upload. |
| D4 | **Features out (non-goals):** sharing a phone's own location, Ring, SOS/check-in, accounts/sign-in/pairing/approval, ads/analytics, tiles/complications, pause switch for the wearer, cloud history, iOS. Command/type names for Ring/SOS are reserved but unimplemented. |
| D5 | **Map:** Google Maps SDK with a restricted key from the owner's Google Cloud project; fallback to osmdroid if S6 fails. |
| D6 | **Watch UI:** one "glance" screen (+ a Details screen); no Ongoing Activity chip. |
| D7 | Tech: Kotlin, Compose (Wear Compose on the watch, Material 3 on the phone), min/target SDK 30/34, shared `:core` module, no OkHttp/Retrofit, R8 off for v2.0. |
| D8 | Relay unchanged (v1.1.0, plus `RELAY_TTL=30m`); FCM push by topic; HMAC enforced; secret URL path. |
| D9 | Identity is a single random family secret baked into both builds at build time (not derived from any email or passphrase). |
| D10 | Signing stays a human step: agents build with `-NoSign`; the owner runs the signing script and types the keystore password. |

## Glossary
* **Watch / kid** — a tracked Pixel Watch; identified by `watch-xxxxxx`. **Parent** — a phone running the parent app (`parent-xxxxxx`); Ethan's and Sayaka's phones.
* **LOC / CMD / ZONES** — the three message types (01 §5–7).
* **Fix** — one GPS/fused location reading. **FRESH** — taken within 120 s of publish by a request made in this run. **CACHED** — last known, never presented as fresh.
* **Job** — one fix-and-publish run (02 §5). **Heartbeat** — periodic job while stationary. **TRACKING** — continuous mode while moving.
* **Family secret `S`** — 32 random bytes from which topics and the payload key are derived. **Channel** — 16-hex name derived from `S`.
* **Outbox** — persisted queue of already-encrypted envelopes awaiting a successful publish.
* **Relay** — the Go service on the GCP VM `wearbro-relay` (stores envelopes for minutes, pushes FCM topics).

## Implementation order (each step is independently testable)
1. **`:core`** with unit tests U1–U3, U7 (crypto vectors, envelope rules, schemas, outbox) + `tools/new-app-config.ps1` + `release-v2.ps1 -NoSign`.
2. **Spikes S1, S2, S6** (small throwaway apps) — results recorded in `PLAN-OF-WORK.md`.
3. **Watch M1:** heartbeat + Locate + Send now + boot + outbox + FCM + glance screen + diagnostics. Verify A1–A3, A6, A9, A12 against the live relay with a test decrypt tool before the parent exists.
4. **Parent M1:** poll + push ingest, database, map, list, Locate, Settings (diagnostics). Verify A2, A4, P1, P7.
5. **Watch M2:** Wi-Fi loss, charger, Activity Recognition + TRACKING, geofence. Verify A7, A8, A10, A11, A13 and spikes S3–S5.
6. **Parent M2:** history/route, zones (+ sync), alerts (zone, battery, silent). Verify P2–P6.
7. **Hardening and battery:** B1–B3, A5, A14, A15, then the rollout in 04 §5.

## Conventions
* Time: epoch milliseconds in UTC everywhere on the wire and in the database; local time only for display and diagnostic line prefixes.
* JSON: UTF-8, `org.json`, numbers as JSON numbers, no trailing data; unknown fields are ignored on read, never invented on write.
* Logging: only through `DiagLog`; never `Log.d` of coordinates, keys, tokens or payloads (release builds must have no such calls).
* Errors: never crash on bad input from the network; count and drop.
* Secrets: never printed, never committed, never in a log line, never in a screenshot. The spec itself contains only the public TEST secret in 01 §9.
* Process rules inherited from the project: confirm device serials before installing; don't drive phone UIs; the owner pushes to GitHub; every commit ends with the `Co-Authored-By` trailer; battery impact is reviewed with every behaviour-changing release.
