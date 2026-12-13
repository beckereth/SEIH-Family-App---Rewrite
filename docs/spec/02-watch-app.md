# 02 — Watch app (`net.seih.family.watch`)

Status: normative. Read `01-protocol.md` first; this file uses its names (`LOC`, `CMD`, `ZONES`, `watchTopic`, outbox, signing) without redefining them.

## 1. Purpose and non-goals

The watch app turns a Pixel Watch (Wear OS, LTE or Wi-Fi) into a quiet location beacon:
it decides **when** to take a fix, takes a **fresh** one, encrypts it, and sends it to the family relay; it answers **Locate** commands within seconds; it uploads its own diagnostics.

Non-goals (do not build, do not leave stubs that look functional): sign-in or accounts, pairing/approval flows, a map, history on the watch, ads/analytics, a pause/off switch for the wearer, SOS/ring (reserved command names only), Ongoing Activity / watch-face chip, tiles, complications.

## 2. Platform and build facts

| Item | Value |
|---|---|
| Package / applicationId | `net.seih.family.watch` |
| minSdk / targetSdk / compileSdk | 30 / 34 / 34 (only `android-34` is installed on the build machine; the test watch runs Android 17, which runs a targetSdk-34 app normally) |
| Language / UI | Kotlin, Jetpack Compose for Wear OS (`androidx.wear.compose:compose-material`, `-foundation`), single Activity |
| Libraries | `play-services-location`, `firebase-messaging` (via Firebase BoM; **no** analytics, no ads, no crashlytics), `androidx.work:work-runtime-ktx` (retry only), `:core` module (protocol, crypto, relay client, outbox, diag log). No OkHttp, no Retrofit, no JSON library beyond `org.json`. |
| Native code | None. (The Pixel Watch 5 userspace is 32-bit ARM only; a pure-JVM app is immune. If any dependency ships `.so` files, it must include `armeabi-v7a`.) |
| Manifest feature | `<uses-feature android:name="android.hardware.type.watch"/>`, `<meta-data android:name="com.google.android.wearable.standalone" android:value="true"/>` (works without a paired phone: the LTE watches here run phoneless) |
| Firebase | Existing Firebase project `wearbro-family-fleet`; the watch uses the Firebase app registered for `net.seih.family.watch`. `google-services.json` is copied in by `tools/new-app-config.ps1` (04 §1); Analytics collection disabled with `firebase_analytics_collection_deactivated=true`, `google_analytics_adid_collection_enabled=false`, `firebase_messaging_auto_init_enabled=true`. |
| Process model | One process. State lives in `SharedPreferences("seih_state")` plus two files (`files/outbox.json`, `files/seih-dbg.log`). Nothing else is persisted. |

### 2.1 Permissions (manifest)

`ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`, `ACTIVITY_RECOGNITION`, `POST_NOTIFICATIONS`, `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`, `RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK`, `com.google.android.c2dm.permission.RECEIVE` (merged from FCM). **Not** requested: contacts, SMS, microphone, camera, `READ_PHONE_STATE`, `SCHEDULE_EXACT_ALARM`/`USE_EXACT_ALARM`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `ACCESS_WIFI_STATE`, `ACCESS_ADSERVICES_*`, `AD_ID`. `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`.

### 2.2 Components (manifest)

| Component | Type | Exported | Purpose |
|---|---|---|---|
| `MainActivity` | activity | yes (LAUNCHER) | Glance screen (§8). |
| `SeihMessagingService` | `FirebaseMessagingService` | no (FCM filter) | Receives topic pushes (§7). |
| `TrackerService` | service, `foregroundServiceType="location"` | no | Runs jobs (JOB mode) and continuous tracking (TRACKING mode) (§5, §6). |
| `HeartbeatReceiver` | receiver | no | Alarm target; runs the heartbeat job (§5.2). |
| `ActivityTransitionReceiver` | receiver | no | Activity Recognition transitions (§6.2). |
| `GeofenceReceiver` | receiver | no | Zone enter/exit (M2, §6.5). |
| `BootReceiver` | receiver | yes | `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`: re-arm everything, run `BOOT` job. |
| `SeihApp` | `Application` | – | `onCreate`: init diag log, ensure FCM subscriptions, register the network callback (§6.3) and power receiver (§6.4), `Scheduler.rearm()`. |

`PendingIntent`s for Activity Recognition and Geofencing must be `FLAG_MUTABLE | FLAG_UPDATE_CURRENT` (Play services fills extras). Others use `FLAG_IMMUTABLE`.

## 3. First-run and permissions

A fresh install must reach "Sharing" with **zero typing and no sign-in**. Required runtime grants, in this order:
1. Location (`ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION`): system dialog, answer "While using the app" first.
2. Background location (`ACCESS_BACKGROUND_LOCATION`): on API 30+ it cannot be requested together with 1; the app opens `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` for its package when the user taps the chip, where "Allow all the time" is chosen.
3. `ACTIVITY_RECOGNITION` (system dialog).
4. `POST_NOTIFICATIONS` (system dialog; only matters for the tracking notification's visibility).

`MainActivity.onResume` recomputes which are missing and shows one chip "Allow location" / "Allow all the time" / "Allow activity" / "Allow notifications" for the first missing step; when none are missing it shows the normal status. Missing 1 or 2 puts the status in the red "Needs location permission" state; missing 3 only disables MOVING-by-activity (fallback in §6.2 still works, status stays green with a note in Details); missing 4 has no functional effect.

Fleet installs grant all four with `adb shell pm grant` **before first launch** (a `pm grant` kills the process; that is harmless on a not-yet-started app). The install script is `tools/install-watch-v2.ps1` (04 §5).

## 4. State, configuration constants, persisted keys

All tunables live in one Kotlin object `Cfg` so they can be changed in one place and printed in Details. Defaults:

| Constant | Value | Meaning |
|---|---|---|
| `HEARTBEAT_STATIONARY_MS` | 30 min | Alarm period while STATIONARY. |
| `HEARTBEAT_CHARGING_MS` | 60 min | Alarm period while charging. |
| `HEARTBEAT_MOVING_SAFETY_MS` | 15 min | Safety alarm while TRACKING (if the service dies). |
| `STATIONARY_PUBLISH_MAX_AGE_MS` | 60 min | Publish a heartbeat at least this often even if nothing changed. |
| `MOVED_MIN_M` | 100 | "Moved" if distance to last published ≥ `max(100, 1.5·acc)`. |
| `BAT_DELTA_PUBLISH` | 10 | Publish if battery changed ≥ 10 points since last publish. |
| `FRESH_MAX_AGE_MS` | 120 000 | A fix older than this is never FRESH. |
| `HEARTBEAT_FIX_TIMEOUT_MS` | 20 000 | Fused balanced request. |
| `PING_FIX_TIMEOUT_MS` | 12 000 | Fused high-accuracy request for Locate/Send now. |
| `GPS_RETRY_TIMEOUT_MS` | 15 000 | One GPS-provider retry. |
| `GPS_RETRY_MIN_GAP_MS` | 5 min | At most one retry per this period (not for PING/MANUAL). |
| `MOVE_INTERVAL_MS` / `MOVE_MIN_INTERVAL_MS` / `MOVE_MIN_DIST_M` | 60 000 / 30 000 / 25 | TRACKING location request. |
| `MOVE_PUBLISH_MIN_GAP_MS` | 60 000 | Never publish MOVE more often. |
| `MOVE_PUBLISH_MIN_DIST_M` / `MOVE_PUBLISH_MAX_AGE_MS` | 25 / 5 min | Publish MOVE if moved ≥ 25 m, or 5 min elapsed. |
| `STILL_STOP_MS` | 3 min | Activity STILL this long ends TRACKING. |
| `MOVE_IDLE_STOP_MS` | 6 min | No ≥ 25 m displacement this long ends TRACKING. |
| `MOVE_MAX_MS` | 2 h | Hard cap on one TRACKING session. |
| `MOVE_LOWBAT_STOP` | 5 % | TRACKING stops (after a final publish) at or below this while not charging. |
| `FALLBACK_MOVE_HOLD_MS` | 15 min | Heartbeat detected displacement ≥ 100 m → TRACKING this long. |
| `WIFI_MIN_UP_MS` / `WIFI_TRIGGER_GAP_MS` / `WIFI_MAX_PER_HOUR` | 60 s / 120 s / 6 | Wi-Fi-loss trigger limits. |
| `WIFI_FOLLOWUP_MS` | 5 min | One extra `MOVE` fix after a Wi-Fi-loss publish. |
| `SAME_SRC_MIN_GAP_MS` | 120 000 | CHARGER/GEOFENCE/WIFI_LOSS publish at most once per 2 min each. |
| `NOFIX_HEALTH_AFTER` | 3 consecutive no-fix heartbeats, or 90 min since last publish | Send `HEALTH`. |
| `RESUBSCRIBE_MS` | 7 days | Re-issue FCM topic subscriptions. |
| `JOB_BUDGET_MS` | 40 000 | Hard limit for a job that runs inline (no foreground service). |

`SharedPreferences("seih_state")` keys: `deviceId`, `state` (`STATIONARY|TRACKING`), `trackingUntilMs`, `lastPubOkMs`, `lastPubLat`, `lastPubLng`, `lastPubBat`, `lastPubChg`, `lastPubSrc`, `lastFixLat/Lng/Acc/Ts` (last known, for HEALTH), `noFixCount`, `lastGpsRetryMs`, `wifiUpSinceMs`, `lastWifiTriggerMs`, `wifiTriggerHour` (+count), `lastSrcPubMs_<SRC>`, `zonesRev`, `zonesJson`, `subscribedAtMs`, `lastCmdFetchMs`, `seenCmdIds` (last 32), counters (`cFix`, `cPub`, `cSkip`, `cHttpOk`, `cHttpErr`, `cPush`, `cDrop`), `bootMs`.

## 5. Job model

A **job** is `Job(src: Src, reason: String)`; `Src` is the `LOC.src` enum (`MOVE, HEARTBEAT, PING, WIFI_LOSS, CHARGER, GEOFENCE, BOOT, MANUAL`; `HEALTH` is generated internally). Every trigger in §6 ends as `JobRunner.submit(job)`.

### 5.1 JobRunner
* Single-threaded executor, jobs queue FIFO; a job with the same `src` as one already queued is merged. A `PING` or `MANUAL` job jumps the queue.
* Execution context: first try `ContextCompat.startForegroundService(TrackerService, JOB)`; the service calls `startForeground` within 5 s with a notification on channel `seih_tracking` (importance **MIN**, no sound/vibration/badge, title "SEIH Family", text "Updating location", `setOngoing(true)`, `setShowWhen(false)`, `setForegroundServiceBehavior(FOREGROUND_SERVICE_IMMEDIATE)`; **no** `OngoingActivity` API) and stops itself when the queue is empty. If `startForegroundService` throws (`ForegroundServiceStartNotAllowedException`/`IllegalStateException`), run the job **inline** in the caller's context (alarm receiver with `goAsync()`, FCM service thread) with `JOB_BUDGET_MS` as the deadline and skip the GPS retry if less than 20 s remain.
* A `PARTIAL_WAKE_LOCK` named `seih:job` is held for the duration (timeout 60 s, always released in `finally`).
* A job never throws to the caller: all exceptions are caught, logged as `err` with class name and first 80 chars of the message, and the job result is `FAILED`.

### 5.2 Fix acquisition `acquireFix(src, timeoutMs, highAccuracy) → Fix?`
1. If location permission is missing → log `fix src=… res=NOPERM`, return null.
2. `FusedLocationProviderClient.getCurrentLocation(CurrentLocationRequest)` with priority `PRIORITY_HIGH_ACCURACY` if `highAccuracy` else `PRIORITY_BALANCED_POWER_ACCURACY`, `setDurationMillis(timeoutMs)`, `setMaxUpdateAgeMillis(10_000)` (PING/MANUAL) or `0` (others), `setGranularity(GRANULARITY_PERMISSION_LEVEL)`. Await with a latch (not on the main thread).
3. Age = `(SystemClock.elapsedRealtimeNanos() − loc.elapsedRealtimeNanos) / 1e6`. `fixTs = System.currentTimeMillis() − age`. Fix is **FRESH** iff `age ≤ FRESH_MAX_AGE_MS`.
4. If the result is null or not FRESH, and the watch is not charging, and (`src ∈ {PING, MANUAL}` or `now − lastGpsRetryMs ≥ GPS_RETRY_MIN_GAP_MS`): one retry through `LocationManager.getCurrentLocation(GPS_PROVIDER, null, executor, consumer)` bounded by `GPS_RETRY_TIMEOUT_MS` (cancel the `CancellationSignal` on timeout). Record `lastGpsRetryMs` for non-PING. Same freshness test.
5. Log one `fix` line (04 §2.3) with `src`, `res` (`FRESH|STALE|NONE|NOPERM`), `age`, `acc`, `via` (`fused|gps`), `ms` (elapsed). Persist `lastFix*` when FRESH.
6. **Never** substitute `getLastLocation()` for a fresh fix, and never present a stale fix as fresh. (Root cause of the 2026-12-13 walk-test failure: a cached fix looked fresh and the stationary rule skipped real movement.)

### 5.3 Publish decision `decide(job, fix?) → PUBLISH | SKIP | HEALTH`

```
if fix == null or !fix.fresh:
    noFixCount += 1
    if job.src in (PING, MANUAL, BOOT) and lastFix exists: return HEALTH   // user asked: answer with what we have, flagged CACHED
    if job.src == HEARTBEAT and (noFixCount >= 3 or now - lastPubOkMs >= 90 min) and lastFix exists: return HEALTH
    return SKIP(reason="nofix")
noFixCount = 0
switch job.src:
  PING, MANUAL, BOOT:            PUBLISH
  WIFI_LOSS, CHARGER, GEOFENCE:  PUBLISH if now - lastSrcPubMs[src] >= SAME_SRC_MIN_GAP_MS else SKIP("gap")
  MOVE:                          PUBLISH if now - lastPubOkMs >= MOVE_PUBLISH_MIN_GAP_MS and
                                          (dist(lastPub, fix) >= MOVE_PUBLISH_MIN_DIST_M or now - lastPubOkMs >= MOVE_PUBLISH_MAX_AGE_MS)
                                 else SKIP("move_gap")
  HEARTBEAT:                     moved   = dist(lastPub, fix) >= max(100, 1.5*fix.acc)
                                 batMove = abs(bat - lastPubBat) >= 10 or chg != lastPubChg
                                 old     = now - lastPubOkMs >= STATIONARY_PUBLISH_MAX_AGE_MS
                                 if moved: also start TRACKING for FALLBACK_MOVE_HOLD_MS (§6.2)
                                 PUBLISH if moved or batMove or old  else SKIP("stationary")
```
`dist` is great-circle metres (`Location.distanceBetween`). If there is no `lastPub*` yet (first run) the answer is PUBLISH. Every SKIP logs `skip reason=… dist=… sinceMs=… batD=…` (04 §2.3) so the diagnostics can prove why nothing was sent.

`HEALTH` publishes a `LOC` with the last known position, `fix:"CACHED"`, `src:"HEALTH"`, `fixTs` = that fix's original time (so the parent shows a true age), and updates `lastPubOkMs` but **not** `lastPubLat/Lng`.

### 5.4 Publishing
Build `LOC` JSON (01 §5), encrypt (01 §3), enqueue to the outbox, call `Relay.flushOutbox()` immediately on the job thread (publish to `parentTopic`). `net` is read from the active `NetworkCapabilities` (`TRANSPORT_WIFI`→`WIFI`, `TRANSPORT_CELLULAR`→`CELL`, `TRANSPORT_BLUETOOTH`→`BT`, none→`NONE`). On success update `lastPub*`, `lastSrcPubMs[src]`, counters. When the outbox is non-empty after the attempt, arm the retry (01 §4.5).

### 5.5 Heartbeat
* `Scheduler.scheduleHeartbeat()` sets `AlarmManager.setAndAllowWhileIdle(RTC_WAKEUP, now + period, PendingIntent→HeartbeatReceiver)` where `period` = `HEARTBEAT_CHARGING_MS` if charging, `HEARTBEAT_MOVING_SAFETY_MS` if TRACKING, else `HEARTBEAT_STATIONARY_MS`. One alarm exists at any time (same request code, `FLAG_UPDATE_CURRENT`).
* `HeartbeatReceiver.onReceive`: first re-schedule the next alarm, then `goAsync()` and submit `Job(HEARTBEAT)`; also re-assert the Activity Recognition registration and FCM subscription age (§6.2, §7.1), also flush the diagnostic log if due (04 §2.2).
* The log records `late=<actual − scheduled>` for every heartbeat (Doze/standby evidence).
* Exact alarms are deliberately not used (permission and battery cost). Heartbeats may drift under Doze; the other triggers exist so that movement does not depend on the heartbeat.

## 6. Triggers

### 6.1 Summary

| # | Trigger | Source mechanism | Job | Milestone |
|---|---|---|---|---|
| T1 | Heartbeat alarm | §5.5 | `HEARTBEAT` | M1 |
| T2 | Locate command (FCM) | §7 | `PING` | M1 |
| T3 | "Send now" button | UI | `MANUAL` | M1 |
| T4 | Boot / app update | `BootReceiver` | `BOOT` | M1 |
| T5 | Charger connected/disconnected | dynamic receiver, §6.4 | `CHARGER` | M2 |
| T6 | Wi-Fi lost | network callback, §6.3 | `WIFI_LOSS` | M2 |
| T7 | Activity transition (moving / still) | Activity Recognition, §6.2 | starts/stops TRACKING | M2 |
| T8 | Zone enter/exit | Geofencing, §6.5 | `GEOFENCE` | M2 |
| T9 | Flush-diag command | FCM | none (uploads log) | M1 |

### 6.2 Activity transitions and TRACKING (T7)
* Register with `ActivityRecognition.getClient(ctx).requestActivityTransitionUpdates(request, pendingIntent)`; request contains `ENTER` transitions for `WALKING, RUNNING, ON_BICYCLE, IN_VEHICLE, STILL`. Re-issue the registration on app start, boot, package replace and at every heartbeat (idempotent). If registration fails (no permission, no sensor): log `ar res=UNAVAILABLE code=…`; the fallback below still works.
* `ActivityTransitionReceiver`: on ENTER of a moving type and not charging and `state == STATIONARY` → `Tracking.start(reason="ar")`. On ENTER `STILL` → record `stillSinceMs = now`; the TRACKING loop applies `STILL_STOP_MS`. Moving-type ENTER clears `stillSinceMs`.
* This receiver event is an Android-documented exemption for starting a foreground service from the background. If the start is refused anyway, log `err fgs_denied` and run a single `MOVE` job inline instead (degrades to periodic fixes while the process lives).
* **TRACKING** = `TrackerService` in TRACKING mode: `state=TRACKING`; heartbeat re-armed with the safety period; `FusedLocationProviderClient.requestLocationUpdates(LocationRequest.Builder(PRIORITY_BALANCED_POWER_ACCURACY, MOVE_INTERVAL_MS).setMinUpdateIntervalMillis(MOVE_MIN_INTERVAL_MS).setMinUpdateDistanceMeters(MOVE_MIN_DIST_M).build(), callback, Looper)`; notification channel `seih_tracking` text "Sharing location". Each callback location: compute age/fixTs/FRESH as in §5.2 (updates arriving this way are FRESH if age ≤ 120 s), then `decide(Job(MOVE), fix)` → publish.
* TRACKING ends (final `MOVE` fix is attempted first, then `removeLocationUpdates`, `state=STATIONARY`, heartbeat period restored) when any of: `stillSinceMs` older than `STILL_STOP_MS`; no location ≥ 25 m from the TRACKING anchor (the position at start, updated whenever a location moved ≥ 25 m) for `MOVE_IDLE_STOP_MS`; `trackingUntilMs` reached (`MOVE_MAX_MS` after start, or `FALLBACK_MOVE_HOLD_MS` for fallback starts); charger connected; battery ≤ `MOVE_LOWBAT_STOP` and not charging; permission revoked.
* **Fallback start (no Activity Recognition):** a heartbeat that finds `moved == true` starts TRACKING with `trackingUntilMs = now + FALLBACK_MOVE_HOLD_MS` (extended while displacement continues). A Wi-Fi-loss trigger (T6) that publishes a position ≥ 100 m from the previous one does the same.
* If the process is killed while TRACKING, the next heartbeat/boot finds `state=TRACKING` with `trackingUntilMs` in the past and resets to STATIONARY.

### 6.3 Wi-Fi lost (T6)
* In `SeihApp.onCreate` (and in every wake path that finds it unregistered) call `ConnectivityManager.registerNetworkCallback(NetworkRequest.Builder().addTransportType(TRANSPORT_WIFI).addCapability(NET_CAPABILITY_INTERNET).build(), callback)`.
* `onAvailable`: if `wifiUpSinceMs == 0` set it to now. `onLost`: let `up = now − wifiUpSinceMs`; set `wifiUpSinceMs = 0`; if `up ≥ WIFI_MIN_UP_MS` and `now − lastWifiTriggerMs ≥ WIFI_TRIGGER_GAP_MS` and fewer than `WIFI_MAX_PER_HOUR` triggers in the current clock hour → `lastWifiTriggerMs = now`, submit `Job(WIFI_LOSS)`, and arm a one-shot alarm `WIFI_FOLLOWUP_MS` later that submits `Job(MOVE)`.
* Known limit: the callback lives in the process; if Android kills the process the loss goes unseen until the next wake. This is accepted and measured (acceptance test A10). Do **not** switch to the `PendingIntent` network-callback variant without first proving on the device that it delivers `onLost`.
* Verified on 2026-12-13 with the patched watch: Wi-Fi must have been up for ≥ 60 s for the trigger to count (otherwise short joins create noise).

### 6.4 Charger (T5)
Dynamic `BroadcastReceiver` registered in `SeihApp.onCreate` for `ACTION_POWER_CONNECTED` and `ACTION_POWER_DISCONNECTED` (manifest registration does not work for these). On connect: stop TRACKING, set heartbeat period to 60 min, submit `Job(CHARGER)`. On disconnect: restore heartbeat period, submit `Job(CHARGER)`. While charging, activity transitions are ignored (§6.2) and the GPS retry is disabled (§5.2 step 4).

### 6.5 Geofence (T8, M2)
When `ZONES` is received or at boot, (re)register zones applicable to this watch (`watches` empty or contains our id, `on == true`) with `GeofencingClient.addGeofences`: `Geofence.Builder().setRequestId(zone.id).setCircularRegion(lat,lng,r).setTransitionTypes(ENTER|EXIT).setNotificationResponsiveness(60_000).setExpirationDuration(NEVER_EXPIRE)`, `GeofencingRequest.INITIAL_TRIGGER_ENTER` off (no initial trigger). First `removeGeofences(pendingIntent)`. `GeofenceReceiver`: on any transition submit `Job(GEOFENCE)`; on EXIT also `Tracking.start(reason="geofence")` if not charging. The parent still decides arrive/leave alerts from the published positions (03 §7); the geofence only makes the watch report promptly at a boundary.

## 7. FCM (commands and zones)

### 7.1 Subscriptions
On `SeihApp.onCreate`, if `now − subscribedAtMs > RESUBSCRIBE_MS` or `subscribedAtMs == 0` (and at boot): `FirebaseMessaging.getInstance().subscribeToTopic(pingTopic)` and `subscribeToTopic(watchTopic(myId))`; on both success callbacks set `subscribedAtMs`. Log `fcm sub res=ok|fail`. No device token is ever sent anywhere (the relay pushes to topics). `onNewToken` just logs `fcm token_refresh` (no token value) and re-subscribes.

### 7.2 Receiving
`SeihMessagingService.onMessageReceived(msg)`:
1. `cPush++`. If `msg.data["envelope"]` is present: parse it as an envelope JSON and process it (§7.3). Else if `msg.data["wake"] == "1"`: `Relay.fetch(pingTopic)` and `Relay.fetch(watchTopic)` with `sinceMs = lastCmdFetchMs − 60_000`, process each envelope oldest first, set `lastCmdFetchMs = fetch start`.
2. Everything runs on a worker thread; heavy work (fix) is handed to `JobRunner` and `onMessageReceived` returns. A high-priority FCM message is an Android-documented exemption that lets `JobRunner` start the foreground service.

### 7.3 Processing an envelope
Apply 01 §3 rules 1–5. Then by `type`:
* `CMD`: check `target` (`*` or own id) and `id` not in `seenCmdIds`; add `id`; `LOCATE` → `JobRunner.submit(Job(PING), highPriority)`; `FLUSH_DIAG` → `DiagLog.flushNow()` (does not take a fix); anything else → `cUnknown++`.
* `ZONES`: if `rev > zonesRev`: persist `zonesJson`, `zonesRev`, re-register geofences (§6.5). (A watch that is M1-only stores the zones and sets `zrev` honestly but registers no geofences.)
* `LOC` (another watch's) and unknown types: ignore.

### 7.4 Catch-up at start
At app start and boot, fetch `pingTopic` and `watchTopic` once (relay history ≤ 5–30 min) to pick up a `ZONES` that was published while the watch was off; commands older than 10 min are dropped by §3 rule 4, so a late Locate is not executed.

## 8. UI — the glance screen

One screen, no navigation drawer. Dark theme (black background, Wear Compose Material defaults). Text sizes: Wear `Typography` defaults. Vertically scrolling list (`ScalingLazyColumn`) so it works on 41 mm and 45 mm round displays.

| Row | Content | Behaviour |
|---|---|---|
| 1 | Title "SEIH Family" | static |
| 2 | Status line | One of: green "Sharing" (all four conditions true: location + background location granted, last successful publish ≤ 3 h ago or no publish needed yet in first 5 min, outbox empty); amber "Offline - N queued" (outbox non-empty); red "Needs location permission" (§3); amber "Waiting for first update" (until the first successful publish). |
| 3 | "Last sent: 4 min ago" and the source in small text, e.g. "Heartbeat" / "Moving" / "Locate" | Recomputed every 30 s (`LaunchedEffect` ticker) from `lastPubOkMs`/`lastPubSrc`. "Never" if none. |
| 4 | Battery "87 %" with "Charging" if `chg` | from `BatteryManager`. |
| 5 | Chip "Send now" | Submits `Job(MANUAL)`; chip shows a spinner and "Sending..." for up to 15 s, then the result: "Sent" or "No GPS fix" or "No network" for 3 s. Disabled while a job is running. |
| 6 | Permission chip (§3) | Visible only while something is missing. |
| 7 | Chip "Details" | Opens the Details screen (below). |

**Details screen** (plain `ScalingLazyColumn` of two-line items, back = swipe): version (`2.0.0+b7`), device id, display name, state (STATIONARY/TRACKING + until), next heartbeat time and last `late`, last fix (acc, age, via), last publish (time, src, result), outbox size, FCM topics (last 4 chars of each), zones rev + count, permissions (4 ticks), Activity Recognition status, battery % and standby bucket, clock skew warning, today's counters (fixes, publishes, skips, HTTP ok/err, pushes, drops). This screen is the on-device substitute for a debugger; it never shows coordinates, keys or the relay URL.

There are no confirmation dialogs, no onboarding, no toasts other than the chip states above, and **no way for the wearer to stop sharing**. Back from the glance screen exits the app.

Strings are literal English in `strings.xml`; no localization in v2.0.

## 9. Resilience rules (summary of behaviours that must be tested)

1. Process death at any point loses at most the in-flight job; the outbox and prefs survive; the next alarm/boot resumes (A8).
2. Airplane mode / no network: fixes still run; LOC go to the outbox (≤ 20, drop-oldest, 30-min TTL); on reconnect the newest are sent (A7).
3. Clock set wrong: relay returns 401; log `http401` once per hour; do not hammer (01 §4.1).
4. Permission revoked while running: jobs log `NOPERM`, status turns red; TRACKING stops.
5. Duplicate triggers (Wi-Fi loss + charger + heartbeat within seconds) must not produce more than one publish per 2 minutes from the same `src`, and PING/MANUAL are exempt.
6. Re-install of the same APK must not change `deviceId`, topics, or create a second device on the parent (A6).
7. Memory: no unbounded lists; the dedupe LRU, `seenCmdIds`, the outbox and the log file are all capped as stated.

## 10. Battery budget (standing rule)

* Budget: ≤ 3 % of battery per day attributed to this app in a typical day (≈ 15 mAh on the 498 mAh watch), and ≤ 10 mAh per hour while TRACKING. Reference from the patched fleet: ~11 mAh/h for the whole watch at rest (the app itself 2.6 mAh in 15 h).
* The `snap` diagnostic line (04 §2.3) every 30 minutes carries battery %, plugged, temperature, voltage, charge counter, standby bucket, Doze and counters so any release can be compared with `tools/battery-report.ps1`.
* Behaviour-changing releases must carry a before/after battery review (project standing rule, `PLAN-OF-WORK.md`).
* Cheap by construction: no wake locks beyond 60 s per job; GPS-provider retry is rate-limited and disabled on the charger; TRACKING is bounded to 2 h and only entered on evidence of movement; no periodic work faster than the 30-minute heartbeat while stationary.
