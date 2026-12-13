# 05 — Acceptance tests and validation spikes

The v2 apps are accepted when every **Must** test passes on the real fleet (Pixel Watch LTE + Pixel 11) and every unit-test set passes in CI-less local Gradle runs (`app\gradlew.bat test`). Evidence for each test is a Cloud Logging excerpt (`tools/relay-logs.ps1 -Dbg`) or a screenshot description recorded in `PLAN-OF-WORK.md`. Tests marked **Spike** answer a platform question the spec could not settle from documentation; each states the fallback already designed in, so a failed spike changes behaviour, not scope.

## 1. Unit tests (JVM, no device) — Must

| # | Subject | Checks |
|---|---|---|
| U1 | Crypto vectors | 01 §9 channel, topics, `K_env`, ciphertext decrypts, tamper of `type`/`from`/`ts`/`ct` fails, signature vector. |
| U2 | Envelope rules | Each rejection in 01 §3 (bad `v`, bad iv length, own `from`, stale CMD, stale LOC > 6 h, duplicate). |
| U3 | Schemas | Round trip of LOC (all `src`/`fix`/`net` values), CMD, ZONES (0, 1, 20 zones; reject 21, `r` out of range). |
| U4 | Decide table (watch) | A table test of `decide()` (02 §5.3) covering: first run, no fix, stale fix, each `src`, moved/not moved with accuracy 5 m and 120 m, battery delta, charging change, `HEALTH` after 3 no-fix and after 90 min, gap limits. |
| U5 | Zone state machine | Table test of 03 §7.2: first observation silent, enter/leave, ambiguous band, poor accuracy ignored, 2-minute debounce, out-of-order LOC ignored, edit resets. |
| U6 | Battery alerts and slope | Arming/re-arming, critical alert, time-left regression (needs ≥ 4 samples/90 min, slope threshold). |
| U7 | Outbox | Cap 20 drop-oldest, TTLs (30 min LOC, 10 min CMD), replacement rule for HEARTBEAT/MOVE, back-off sequence, 4xx drops, 5xx keeps. |
| U8 | Retention | Purge 30 days and 20,000-row cap. |
| U9 | Formatting | Fix-age and accuracy strings across boundaries (59 s, 60 s, 59 min, 24 h). |

## 2. Device tests

Preconditions: both apps built from the same `secrets.properties`; relay live; watches and phones installed per 04 §5.

### Functional — Must
| # | Test | Pass criteria |
|---|---|---|
| A1 | Install and open with no sign-in, no disclaimer, no onboarding | Watch reaches "Sharing" after the permission chips only; parent reaches the map. |
| A2 | Auto-link | A new watch appears on both parents within 60 s of its first publish, with no approval step. |
| A3 | Locate | Tapping Locate returns a `PING` LOC with `fix=FRESH` and tap-to-reply ≤ 10 s on LTE and ≤ 15 s on Wi-Fi-only with the screen off, 9 of 10 attempts. |
| A4 | Locate all | One command from the overflow item makes all four watches reply. |
| A5 | End-to-end privacy | A relay capture of 20 envelopes contains no readable coordinates, names or emails; decrypting with a wrong secret fails; a forged envelope (right fields, wrong key) is dropped and counted by the parent. |
| A6 | Single device per watch | First run, reinstall (`adb install -r`) and `pm clear` + relaunch each yield exactly one device record per watch on the parent. |
| A7 | Offline outbox | Airplane mode for 20 min with a walk: after reconnect the parent shows the most recent position within 60 s; the outbox never exceeds 20; nothing older than 30 min is sent. |
| A8 | Process death | `adb shell am kill` / force-stop during TRACKING: the watch resumes with the next alarm/boot, state resets correctly, no duplicate publishes (only force-stop is expected to stop everything until the user opens the app or reboots). |
| A9 | Stationary schedule | A watch on a desk (not charging) publishes within every 60 minutes, and skips are logged with `reason=stationary` and the measured `dist`/`sinceMs`; no publish more often than needed. |
| A10 | Wi-Fi loss | Leaving a known Wi-Fi after ≥ 60 s connected produces a `WIFI_LOSS` LOC within 60 s of the loss (10 trials: ≥ 8 pass; failures must be explained by process death in the log). |
| A11 | Short walk | A two-block walk (about 400 m, 6-8 min) produces at least 3 position updates on the parent, the first within 3 minutes of leaving, on both an LTE-only watch (phone left behind) and a watch with its phone nearby. (This is the 2026-12-13 failure case; **Must** for v2.0.) |
| A12 | Stale-fix honesty | With GPS unavailable (indoors, deep-sleep) the watch never publishes `fix=FRESH` for a position older than 2 minutes; a `HEALTH` LOC after 3 misses shows its true age on the parent. |
| A13 | Charging | On a charger the watch heartbeat period is 60 minutes, TRACKING never starts, the parent shows "Charging", and the charger connect/disconnect each produce one `CHARGER` LOC. |
| A14 | No chip, no ads, no analytics | No Ongoing Activity chip on the watch face; `aapt dump permissions` shows none of: `AD_ID`, `ACCESS_ADSERVICES_*`, contacts, SMS, mic, camera; no connection to `app-measurement.com` or ad hosts (verify with `adb shell dumpsys netstats`/router DNS log over 24 h). |
| A15 | Coexistence | With the old patched apps still installed on other devices and Haru's Pixel 7 running the original WearBro, v2 operation does not alter them (their data and relay topics are unaffected). |

### Parent app — Must
| # | Test | Pass criteria |
|---|---|---|
| P1 | Map and list | Markers, ages, accuracy, battery, charging, stale styling (> 30 min) and the empty state render as specified (03 §5.1). |
| P2 | History | After a day of use, the route for today draws, day chips show dots only for days with data, scrubber moves the marker, "Clear history" deletes. Day 31 data is purged by `PurgeWorker` (test by inserting an old row). |
| P3 | Zones | Create "Home" (150 m), edit radius/name/applies-to, disable, delete. The second parent receives the same zone set within 60 s (and after the second parent was offline 20 minutes, thanks to R1 and the start-up republish). |
| P4 | Zone alerts | Walking out of and back into a zone produces one "left" and one "arrived" notification each on **both** phones, within 3 minutes of the crossing; no alert on first observation; no duplicates within 2 minutes; a poor-accuracy fix (> 150 m) raises none. |
| P5 | Battery alerts | A watch discharging through 20 % raises one "Low battery" alert on both phones; charging then discharging re-arms; ≤ 5 % raises the critical alert once. |
| P6 | Silent watch | Powering a watch off for > 3 h raises "hasn't reported" once per 6 h; the next LOC clears it. |
| P7 | Background delivery | With the parent app swiped away and the phone idle for 30 minutes, a watch Locate triggered from the *other* parent appears on this phone's notification/next open and zone alerts still fire (FCM topic push works). |
| P8 | Diagnostics | "Send diagnostics now" makes all watches and the phone upload within 2 minutes; lines appear in Cloud Logging with `ver=` and no sensitive content (grep for `lat`, `lng`, the secret and topic names must return nothing). |
| P9 | Maps key | With a deliberately wrong key the app shows the banner and keeps alerts working; with the restricted key it renders. |

### Battery — Must (standing rule)
| # | Test | Pass criteria |
|---|---|---|
| B1 | 24 h watch baseline | `tools/battery-report.ps1 -Save` before and after 24 h of ordinary wear: app-attributed ≤ 3 % of the battery for the day (≈ 15 mAh on the 498 mAh watch) and TRACKING ≤ 10 mAh per hour measured over a 1-hour walk. Results appended to `build/battery-history.csv` and summarised in `PLAN-OF-WORK.md`. |
| B2 | Parent phone | ≤ 5 % of battery per day attributed to the parent app on the Pixel 11 with the screen mostly off. |
| B3 | Regression rule | Any later behaviour change repeats B1 against the previous build's numbers. |

## 3. Validation spikes (do first, in this order; each ≤ half a day)

| # | Question | Method | If it fails → built-in fallback |
|---|---|---|---|
| S1 | Does a pure-Kotlin watch app with FCM topic subscription receive high-priority topic pushes on the Pixel Watch (Android 17, LTE, screen off, Doze) within 10 s? | Minimal APK: subscribe to `wearbro-ping-<channel>`, log arrival times; publish via the live relay 20× over an hour. | If > 20 % are late (> 60 s): shorten nothing — document the p50/p95 latency, and rely on the heartbeat and Locate button; consider the optional parent-initiated retry (re-send the CMD once after 20 s). |
| S2 | Can `startForegroundService(location)` start from (a) high-priority FCM, (b) an Activity Recognition transition, (c) a geofence event, (d) boot, and run `getCurrentLocation` / continuous updates with background-location permission granted? | Log `ForegroundServiceStartNotAllowedException` occurrences per path over a day. | Inline execution budget (02 §5.1) and the periodic fallback (02 §6.2). |
| S3 | Does the Activity Recognition Transition API deliver WALKING/STILL transitions on the Pixel Watch, and with what latency? | Register transitions, walk 10 min, record receiver times. | Fallback start by displacement at the heartbeat and by Wi-Fi loss (02 §6.2). |
| S4 | Are Wi-Fi `onLost` callbacks delivered to the in-process callback often enough for the departure trigger, and how often is the process dead at the time? | 10 departures from home Wi-Fi. | Same trigger plus the 5-minute follow-up fix; decide later whether to move to a `PendingIntent` callback after proving it delivers `onLost`. |
| S5 | What does `setAndAllowWhileIdle` heartbeat lateness look like for a stationary watch overnight (standby bucket, Doze)? | `hb late=` lines over a night. | Use a 15-minute WorkManager periodic job as a second heartbeat source; accept coarser stationary cadence. |
| S6 | Does Google Maps SDK + maps-compose work on the target phone with the restricted key, and what is the billing/usage state of the Cloud project? | Minimal map screen on the Pixel 11. | Switch to the OpenStreetMap SDK (`osmdroid`) behind the same `MapView` composable interface; the rest of the app is unaffected. |

Record each spike's result (a few lines) in `PLAN-OF-WORK.md` before relying on the behaviour.

## 4. Definition of done for v2.0
All Must tests pass or have an owner-accepted written exception; U1–U9 green; S1–S6 recorded; battery B1/B2 recorded; `spec/` updated for any behaviour that changed during implementation (the spec is kept true, not left stale); signed builds installed on all six family devices as in 04 §5; the patched fleet retired only after one week of clean operation.
