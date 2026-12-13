# 03 — Parent app (`net.seih.family`)

Status: normative. Read `01-protocol.md` first. The parent app runs on the parents' phones only (Ethan's and Sayaka's Pixel 11). It **must never be installed on a child's phone**; the family-role rule is enforced by procedure (04 §5), not by code.

## 1. Purpose and scope

Show where each watch is, how fresh that is, and the watch's battery; let a parent ask a watch for a fresh position (Locate); keep 30 days of history per watch on the phone with a route view; define safe zones and alert on arrival/departure; alert on low watch battery and on a watch that has gone silent.

In scope (decided with the owner on 2026-12-13): live map, watch list, Locate, history + route (30 days), safe zones + alerts, low-battery / charging / silent-watch alerts, diagnostics upload trigger.

Out of scope (do not build): sharing the parent phone's own location, Ring/SOS (reserved command names only), sign-in/accounts/pairing/approval, ads/analytics/Advertising ID, cloud history, multiple families, iOS, tablets/landscape polish.

Two parents run independent copies. Everything a parent stores is local except `ZONES`, which is synchronised through the relay (01 §7). Both parents receive all alerts independently.

## 2. Platform and build facts

| Item | Value |
|---|---|
| Package / applicationId | `net.seih.family` |
| minSdk / targetSdk / compileSdk | 30 / 34 / 34 |
| Language / UI | Kotlin, Jetpack Compose (Material 3), single Activity, Navigation-Compose |
| Maps | **Google Maps SDK for Android** via `com.google.maps.android:maps-compose` + `play-services-maps`. API key from the secrets file (`mapsApiKey`) is injected as manifest placeholder `com.google.android.geo.API_KEY`. The key must be restricted in Google Cloud to: Maps SDK for Android only, package `net.seih.family`, SHA-1 of the release keystore (`3050e81e2f2fff2700bd2f1fa96fdeb243a64f6f`). The vendor's key is never reused. |
| Storage | Room (KSP) database `seih_parent.db` for devices/locations/zones; `SharedPreferences("seih_prefs")` for settings. |
| Libraries | `:core` module, Room, WorkManager (`CatchUpWorker`), `firebase-messaging` (no analytics/ads), `play-services-maps`, maps-compose, Navigation-Compose, Material 3, `kotlinx-coroutines`. |
| Firebase | Same project, the Firebase app registered for `net.seih.family`; analytics disabled as for the watch. |
| Permissions | `INTERNET`, `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, `WAKE_LOCK` (merged from FCM). **No** location, contacts, SMS, mic, camera, ad-ID. `allowBackup="false"`, no cleartext. |

### 2.1 Components
`MainActivity` (single, LAUNCHER) · `SeihMessagingService` (FCM) · `CatchUpWorker` (periodic 15 min) · `PurgeWorker` (daily) · `BootReceiver` is not needed (WorkManager and FCM survive reboot) · `SeihApp.onCreate`: init `DiagLog`, subscribe to `parentTopic`, create notification channels, schedule workers, publish `ZONES` (rate-limited, 01 §7.1).

## 3. Navigation map

```
MapHome ──► WatchSheet (bottom sheet, part of MapHome)
   │            ├──► HistoryScreen(kidId)
   │            ├──► RenameDialog
   │            └──► (Locate action)
   ├──► ZonesScreen ──► ZoneEditScreen(zoneId?)
   └──► SettingsScreen
```
Start destination `MapHome`. Back from any screen returns to the previous one; back from `MapHome` exits.

## 4. Data layer

### 4.1 Room entities

```
Device(kidId PK, customName?, reportedName, hidden:Boolean=false, colorIdx:Int,
       lastTs:Long, lastFixTs:Long, lastLat:Double, lastLng:Double, lastAcc:Float,
       lastBat:Int, lastChg:Boolean, lastSrc:String, lastFix:String, lastNet:String,
       lastVer:String, lastZrev:Long, lastSeenMs:Long,        // lastSeenMs = local clock when ingested
       lowBatArmed:Boolean=true, lastLowBatAlertMs:Long=0, lastSilentAlertMs:Long=0, zonesSentMs:Long=0)

Location(id PK autogen, kidId, ts, fixTs, lat, lng, acc, bat, chg, src, fix, net)
   UNIQUE(kidId, ts); INDEX(kidId, fixTs)

Zone(id PK, name, lat, lng, r:Int, enabled:Boolean, watchesJson:String)      // watchesJson: JSON array of kidIds, "[]" = all
ZoneState(kidId, zoneId, state:String /*INSIDE|OUTSIDE|UNKNOWN*/, sinceMs:Long, lastAlertMs:Long)  PK(kidId, zoneId)
Meta(key PK, value)      // keys: zonesRev, lastFetchMs, lastCatchUpMs, zonesPublishedMs
```
Display name = `customName ?: reportedName ?: kidId`. `colorIdx` = index into a fixed 8-colour palette assigned in order of first appearance (never reused while the device exists). `Device.last*` is updated only from a LOC whose `fixTs > lastFixTs` (or equal with a later `ts`); older LOCs are still stored in `Location` (history) but do not move the pin.

### 4.2 Retention
`PurgeWorker` (daily): delete `Location` rows older than 30 days by `fixTs`, and keep at most 20,000 rows per watch (delete oldest). "Clear history" (per watch) deletes that watch's `Location` and `ZoneState`. Removing a device ("Hide") sets `hidden=true`; a hidden device is still ingested so history is not lost; "Show hidden watches" in Settings unhides.

### 4.3 Ingest pipeline `Ingest.process(envelope: JSONObject, via: String)`
1. Validate/decrypt/de-duplicate per 01 §3. Drop `from`/`kidId` that does not start with `watch-` for `LOC`.
2. If `kidId` unknown → create `Device` (colorIdx next; `reportedName` from LOC.name). Update `reportedName` and `lastVer` on every LOC.
3. Insert `Location` (ignore on unique conflict). Update `Device.last*` per §4.1 rule.
4. If `LOC.zrev != currentZonesRev` and `now − zonesSentMs ≥ 30 min` → publish `ZONES` to `watchTopic(kidId)` (01 §7.1 rule 4) and set `zonesSentMs`.
5. Run `AlertEngine.onLocation(prevDeviceState, newLocation)` (§7).
6. Emit through a `Flow` so open screens update. Log one `ingest` diag line (`kid`, `src`, `fix`, `fixAgeMs`, `via`, `res=new|dup|old`).
`via` ∈ `poll`, `push`, `catchup`.

## 5. Screens

### 5.1 MapHome
* `GoogleMap` fills the screen (`MapType.NORMAL`, compass on, my-location layer **off**, zoom controls off, rotate gestures allowed). Top app bar: title "SEIH Family" and three icon buttons: Zones (shield), Settings (gear). (History is per watch, reached from the watch sheet.)
* One **marker per visible watch**: a 44 dp circle in the watch colour with the first letter of its display name (custom `BitmapDescriptor` drawn with `Canvas`, cached per (letter,colour,stale)). A watch whose fix age > 30 min is drawn at 55 % opacity with a small clock badge; whose `lastFix == "CACHED"` additionally dashed outline. A translucent accuracy circle (`Circle`, radius `lastAcc` clamped to 20..500 m, fill 12 % alpha of the watch colour) is drawn under the marker only for the selected watch.
* Zones are drawn as circles (stroke 2 dp, fill 8 % alpha, colour grey-blue; disabled zones dashed) with the zone name as a small label at the centre.
* On first data after launch the camera fits all visible watch positions with 64 dp padding (single watch: zoom 16). After that the camera moves only when the user selects a watch (animate to it, zoom ≥ 15) or taps "Fit all" (floating button, bottom-right above the sheet).
* **Watch list** is a `ModalBottomSheet`-style persistent bottom sheet (peek height shows one row per watch up to 3 rows; drag up to see all). Each row: colour dot + display name; second line "Updated 3 min ago · ±12 m" (fix age, accuracy); right side battery chip "87 %" (bolt icon if charging; red when ≤ 15 % and not charging) and a **Locate** icon button. Tap row = select watch (camera to it, row expands into the sheet below). Long-press = rename.
* **WatchSheet (expanded row):** large age text ("Updated 3 min ago", plus "Position as of 10:42" when `fixTs` differs from `ts` by > 2 min), accuracy, source label ("Heartbeat", "Moving", "Locate", "Left Wi-Fi", "Charger", "Zone", "Started", "Send now", "Health check - last known position"), network label, battery %, charging state, estimated time left (§8), app version, buttons: **Locate now**, **History**, **Rename**, **Hide**. A banner "No update for 3 h 20 min" (amber) when silent > the silent threshold.
* **Empty state** (no watch has ever been seen): centred card "Waiting for a watch... Install the SEIH Family watch app and open it once." with the channel tag (last 4 hex of `channel`) so the parent can confirm both apps belong to the same family.
* **Locate flow:** tapping Locate publishes `CMD LOCATE` to `watchTopic(kidId)` (the top-bar overflow item "Locate all" publishes one `CMD LOCATE` to `pingTopic` with `target:"*"` instead). The row shows a spinner. While waiting, the foreground poll interval drops to 3 s (back to 15 s after the result or 30 s). Completion: a LOC from that watch with `src == PING` and `fixTs ≥ tapTimeMs − 5000` → camera animates to it, spinner → check for 2 s. Timeout 30 s without such a LOC → snackbar "No answer from {name}. It may be asleep or offline." (the CMD was still delivered by the relay/FCM if the watch wakes later within 10 min; that is acceptable and not cancelled).
* Pull-to-refresh is not provided; polling is automatic (§6).

### 5.2 HistoryScreen(kidId)
* Header: watch name; **day chips** for the last 30 days (today first, horizontally scrollable; days with data show a dot). Selected day = local calendar day (device timezone).
* Map shows the **route** for that day: polyline through points with `fix == "FRESH"` ordered by `fixTs` (colour = watch colour, width 5 dp, round joints), start marker (green dot "Start hh:mm") and end marker (flag "End hh:mm"), small dots (6 dp) at each point with `acc > 150 m` drawn hollow. Points with `fix == "CACHED"` are listed but not drawn. If more than 2,000 points in the day, draw every ⌈n/2000⌉-th point plus first and last. Camera fits the route with 48 dp padding.
* Below the map a list (newest first): "10:42 · Moving · ±8 m · 87 %". Tapping a row moves a highlighted marker to that point and centres the camera. A slider under the map scrubs through the day in time order and moves the same marker.
* Overflow menu: "Clear history for {name}" (confirmation dialog: "Delete all stored positions for {name} on this phone? This cannot be undone.").
* Empty day: "No updates recorded on this day."

### 5.3 ZonesScreen and ZoneEditScreen
* **ZonesScreen:** list of zones (name, radius "150 m", applies-to "All watches" or names, enable switch); FAB "Add zone"; tap = edit; swipe-to-delete with undo snackbar. Max 20 zones (FAB disabled with a message at the limit). Top note: "Alerts are calculated on this phone. Both parents see the same zones."
* **ZoneEditScreen:** map (initially centred on the current selection or the first watch or last camera), a draggable centre pin (long-press map to place it, drag to move), live circle preview, **name** text field (suggestion chips: Home, School, Practice, Grandparents), **radius** slider 50–2,000 m in steps of 10 m (default 150), "Applies to" multi-select (default All), Enabled switch, Save/Cancel. Save validates: name non-empty (≤ 24 chars), radius range. Saving sets `zonesRev = max(now, zonesRev+1)` and publishes `ZONES` (01 §7.1 rule 1).
* Receiving a newer `ZONES` replaces the local zone set entirely (zones are a single versioned document, not merged) and resets `ZoneState` rows for removed zones.

### 5.4 SettingsScreen
Sections, each a list item:
1. **Notifications** — master "Allow alerts" shortcut to system settings if the permission/channels are off; switches: "Arrivals and departures" (default on), "Low battery" (default on) with threshold selector 10/15/20/30 % (default 20), "Watch stopped reporting" (default on) with selector 2/3/6/12 h (default 3).
2. **Watches** — "Show hidden watches" toggle/list to unhide; per-watch rename lives in the sheet.
3. **Diagnostics** — "Send diagnostics now": publishes `CMD FLUSH_DIAG` target `*` and flushes this phone's own log; text shows the last flush time and result.
4. **About** — version (`2.0.0+b7`), family channel tag (last 4 hex), relay host (hostname only), "Zones revision", counters (ingested/duplicates/dropped/push/poll). No secrets are ever displayed.

## 6. Receiving updates

### 6.1 Foreground poll
`MainActivity` collects while `Lifecycle.State.STARTED`: loop { `Relay.fetch(parentTopic, sinceMs = lastFetchStartMs − 60_000)`; ingest every envelope oldest first; `lastFetchStartMs = start of this fetch`; sleep 15 s ± 2 s jitter (3 s while a Locate is pending) }. On failure back off 30 s, then 60 s (cap) and show a small "Offline" chip in the top bar after 2 consecutive failures; clear it on success. On the very first fetch after app start use `sinceMs = 0` (everything the relay still holds). Also fetch once immediately on every `ON_START`.

### 6.2 Background push
`SeihApp.onCreate` calls `FirebaseMessaging.subscribeToTopic(parentTopic)` when `subscribedAtMs` is unset or older than 7 days (and re-checks on every cold start). `SeihMessagingService.onMessageReceived`: `data["envelope"]` → `Ingest.process(.., "push")`; `data["wake"]=="1"` → fetch as in 6.1 once. Alerts are evaluated inside `Ingest`, so notifications appear with the app closed. Work happens on the FCM thread within its budget (decrypt + DB insert + notification ≪ 1 s).

### 6.3 Catch-up worker
`CatchUpWorker` every 15 minutes (`PeriodicWorkRequest`, network required): fetch `parentTopic` since `lastFetchStartMs − 60_000`, ingest (`via=catchup`), then run `AlertEngine.onTick()` (silent-watch check, §7.3) and flush the diagnostic log if due. With the 30-minute relay retention (04 §3 R1) this recovers anything a missed push dropped.

## 7. Alerts (`AlertEngine`)

Evaluated on the parent that ingests the data; each parent alerts independently.

### 7.1 Notification channels (created in `SeihApp`)
| Channel id | Name | Importance | Use |
|---|---|---|---|
| `seih_zones` | "Arrivals and departures" | HIGH | zone alerts |
| `seih_battery` | "Watch battery" | DEFAULT | low battery |
| `seih_health` | "Watch status" | DEFAULT | silent watch |

Tapping any notification opens `MainActivity` with extra `kidId`, selecting that watch. Notification ids: stable hash of `(type, kidId, zoneId)` so a repeat replaces rather than stacks. Group key per type.

### 7.2 Zone arrive/leave
For each ingested LOC with `fix == "FRESH"`, `acc ≤ 150`, and `now − fixTs ≤ 15 min` (ignore CACHED/old/poor fixes for alerts), and for each **enabled** zone that applies to this watch:
```
d = distance(zone.centre, fix)
if d <= zone.r - 0.5*acc : observed = INSIDE
else if d >= zone.r + 0.5*acc : observed = OUTSIDE
else : observed = null           // ambiguous, no state change
if observed != null and observed != state:
     if state == UNKNOWN: state = observed, sinceMs = fixTs      // first observation is silent
     else: state = observed, sinceMs = fixTs;
           alert if now - lastAlertMs >= 2 min for this (watch, zone)
```
Alert text: title "Safe zone", body "{watch} arrived at {zone}" or "{watch} left {zone}", `setWhen(fixTs)`, subtext shows the time. Alerts triggered by LOCs processed out of order (older `fixTs` than `ZoneState.sinceMs`) are ignored. When zones are edited, the `ZoneState` of changed/removed zones is reset to UNKNOWN. A disabled zone raises no alerts.

### 7.3 Battery and silence
* **Low battery:** on each LOC with `chg == false` and `bat ≤ threshold` while `lowBatArmed`: notify "{watch} battery {bat}%" (title "Low battery") and set `lowBatArmed=false`, `lastLowBatAlertMs=now`. Re-arm when `bat ≥ threshold + 10` or when `chg == true`. A second alert at `bat ≤ 5` fires once per discharge cycle regardless of arming (`lowBatCritical` flag, re-armed with the same rule).
* **Charging** is shown in the UI only (no notification), except that a watch that reaches 100 % while charging does not notify. (Charging alerts are deliberately limited to UI state: the owner's requirement is "low-battery + charging info", not noise.)
* **Silent watch** (`onTick`, from `CatchUpWorker` and also from a 5-minute timer while the app is in the foreground): if `now − lastSeenMs ≥ silentThreshold` and `now − lastSilentAlertMs ≥ 6 h` → notify "{watch} hasn't reported for {h} h" (title "Watch status") and set `lastSilentAlertMs`. Reset (and optionally post "Reporting again") when a new LOC is ingested after the alert. A watch that is `hidden` never alerts.

## 8. Derived values

* **Fix age** = `now − fixTs`; relative text: `< 60 s` "just now"; `< 60 min` "N min ago"; `< 24 h` "N h M min ago"; else date and time. Tick every 30 s.
* **Accuracy label** "±N m" using `acc` rounded to nearest 5 m (≥ 100 m shows amber; ≥ 500 m red with the note "Approximate").
* **Estimated time left:** from `Location` rows of the last 8 h with `chg == false` for that watch (`bat` vs `fixTs`): need ≥ 4 samples spanning ≥ 90 min; least-squares slope `m` (% per hour); show only if `m ≤ −0.3`; `hours = bat / (−m)`; display "~N h left" (nearest 0.5 h, "> 48 h" when larger). Never show when charging.

## 9. Concurrency and lifecycle rules

* All DB and network calls run on `Dispatchers.IO`; ingest is serialized through a single `Mutex` so a push and a poll never interleave on the same device.
* Dedupe: the in-memory LRU (01 §3 rule 5) plus the DB unique index, so replays and overlapping fetch windows are harmless.
* The app keeps no foreground service and no wake lock. Process death only costs unfetched envelopes still within relay retention.
* Rotation/config changes keep state through `ViewModel` + `rememberSaveable`; Locate-pending state survives rotation (stored in the ViewModel with its start time).
* Locale/time: use the device's locale and time zone for all formatting; store UTC milliseconds only.

## 10. Failure and empty states

| Situation | Behaviour |
|---|---|
| Relay unreachable | Top-bar "Offline" chip after 2 failures; data on screen stays, with its true ages. |
| HTTP 401/429 | Same chip; diag line `http401`/`http429`; back off ≥ 60 s. Settings → About shows "Check that the phone's clock is correct" when 401 persists > 10 min. |
| Undecryptable envelope | Dropped, counter only (shown in About). Persistent growth of this counter implies a key mismatch between builds. |
| Maps key rejected | Map shows grey tiles; a banner "Map key problem - check the Google Cloud key restrictions" if `GoogleMap` reports load failure (log `maps_key_error`); the list and alerts keep working. |
| Notifications denied | Banner on MapHome: "Alerts are off - allow notifications" with a button to the system settings. |
| No watches yet | Empty state card (§5.1). |

## 11. What the parent app logs (diagnostics, 04 §2)
`ingest` (per envelope), `poll` summary every 10 min (counts, HTTP codes), `push` (envelope vs wake), `alert` (type, kid tag, zone tag - not names), `locate` (tap → first PING reply latency), `http`, `snap` every 30 min (battery %, plugged, doze, standby bucket, network, counters). Never coordinates, names, keys or payloads.
