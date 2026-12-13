# 04 — Build, secrets, diagnostics, relay and rollout

Status: normative for the parts the apps depend on. Read `01-protocol.md` first.

## 1. Repository layout and build

New code lives in `app/` (a Gradle multi-project) beside the existing patch pipeline, which stays untouched until cut-over.

```
app/
  settings.gradle.kts           include(":core", ":watch", ":parent")
  build.gradle.kts, gradle/libs.versions.toml, gradlew(.bat), gradle/wrapper/
  core/    Android library (Kotlin). Everything both apps share; JVM unit tests for all pure logic.
    src/main/kotlin/net/seih/family/core/
       Crypto.kt        HKDF, channel/topic names, AES-GCM seal/open, request signing (01 §2-4)
       Envelope.kt      envelope model, rules 1-5 (01 §3), LRU
       Messages.kt      LOC/CMD/ZONES data classes + JSON encode/decode (org.json)
       Relay.kt         publish / fetch / debugLog over HttpsURLConnection (01 §4)
       Outbox.kt        persistent outbox + retry policy (01 §4.5)
       DiagLog.kt       ring file + upload + snapshot (§2)
       DeviceId.kt      id derivation (01 §1)
       Geo.kt           distance, zone state machine (03 §7.2), battery slope (03 §8)
    src/test/kotlin/...   vectors from 01 §9, schema round trips, zone state machine table tests, outbox policy tests
  watch/   Wear OS app (02)
  parent/  phone app (03)
tools/
  new-app-config.ps1       generates app/secrets.properties and copies google-services.json (§1.2)
  release-v2.ps1           builds unsigned release APKs, zipaligns, stamps versions (§1.4)
  install-watch-v2.ps1     adb install + pm grant + launch for one watch (§5)
  deploy-v2.ps1            fleet deploy with skip-if-current and rollback (§5)
  spec-vectors/main.go     reference crypto vectors (exists)
```

### 1.1 Toolchain
Android SDK `C:\Android\Sdk` (platform `android-34`, build-tools `37.0.0`), JDK 17, Gradle wrapper (Gradle 8.9, Android Gradle Plugin 8.5.x, Kotlin 2.0.x, Compose BOM current for that Kotlin; exact versions pinned in `libs.versions.toml`, chosen by the implementer at start and then frozen). Gradle needs internet on first build to fetch Maven artifacts; thereafter `--offline` works. `org.gradle.jvmargs=-Xmx2g`. **No** build step may require a password; signing is a separate, human step (§1.4).

### 1.2 Secrets and config injection (nothing secret in git)
Source of truth: `C:\Users\ethan\.wearbro-secrets\family-secrets.json` (outside the repo; already holds `passphrase`, `hmacKey`, `urlToken` from the patched fleet). v2 adds fields: `familySecret` (43-char base64url of 32 random bytes) and `mapsApiKey`. `tools/new-app-config.ps1`:
1. Reads the JSON; if `familySecret` is missing, generates 32 bytes with `RandomNumberGenerator`, writes it back as base64url (no padding), and prints only "familySecret generated" (never the value).
2. Writes `app/secrets.properties` (git-ignored) with `RELAY_URL=https://relay.seih.net/<urlToken>/`, `HMAC_KEY`, `FAMILY_SECRET`, `MAPS_API_KEY`.
3. Copies the canonical `build/phase2/google-services.json` (contains the Firebase apps for both packages) to `app/watch/google-services.json` and `app/parent/google-services.json` (git-ignored).
4. Verifies `.gitignore` contains `app/secrets.properties`, `app/**/google-services.json`, `app/**/build/`, `*.keystore`, `*.jks`, and fails otherwise. `tools/backup.ps1` must additionally refuse to commit `app/secrets.properties` (add to its forbidden list) and must scan for the `familySecret` value like it does for the other secrets.
Gradle reads `app/secrets.properties` and exposes `BuildConfig.RELAY_URL`, `HMAC_KEY`, `FAMILY_SECRET`, `APP_ID` (the `X-WearBro-App-Id` value), `VERSION_FULL` (e.g. `2.0.0+b7`), and the manifest placeholder `${MAPS_API_KEY}` for the parent. A build without `secrets.properties` must fail with a clear message, not produce an app with empty keys.

### 1.3 Versioning
`VERSION.txt` (repo root, currently `1.2.0` for the patched line) is not reused: v2 uses `app/VERSION` containing `2.0.0`. `versionName = <VERSION>+b<N>` where `N` increments in `app/build-number.txt` on every `release-v2.ps1` run. `versionCode = 20000 + N`. **Rule:** `versionCode` must exceed the installed patched apps' versionCode so the in-place upgrade is accepted; verify with `adb shell dumpsys package net.seih.family | findstr versionCode` before the first install and raise the base if needed.

### 1.4 Release and signing (human-in-the-loop, as today)
`tools/release-v2.ps1 [-NoSign]`: runs `app\gradlew.bat :watch:assembleRelease :parent:assembleRelease` (unsigned release variants, R8 minify **off** for v2.0 so stack traces and diagnostics stay readable; resource shrinking off), `zipalign -P 4 -f` each APK, copies to `build\v2\<name>-aligned.apk`, and (without `-NoSign`) calls `apksigner sign` with the owner's keystore, **prompting the owner for the password at the console**. Claude/agents always run with `-NoSign` and tell the owner to run `BUILD-AND-SIGN-V2.cmd` and reply "signed". The expected signing certificate SHA-1 is `3050e81e2f2fff2700bd2f1fa96fdeb243a64f6f` (same key as the patched apps, so the new apps install over them); the script verifies the signed APK's cert digest and fails on mismatch. Never rewrite an APK with .NET `ZipArchive`; v2 has no post-build dex injection at all (diagnostics are compiled in).

## 2. Diagnostics (both apps, shared `DiagLog`)

Purpose: remove guessing. Every behaviour decision leaves a one-line, privacy-safe trace that can be read from anywhere via Cloud Logging.

### 2.1 Storage
Ring file `files/seih-dbg.log`, capped at 128 KB (when exceeded, drop the oldest half at a line boundary). Line format:
```
MM-dd HH:mm:ss <tag> key=value key=value ...
```
(local time, one line ≤ 400 chars, values contain no spaces; strings are `_`-escaped, never quoted JSON). No coordinates, names, keys, tokens, topics, relay URL, or payload content, ever. Device and kid references use the short id (`watch-a1b2c3`).

### 2.2 Upload
Via `Relay.debugLog` (01 §4.4): `dev` = device id, `role` = `watch`/`phone`, `name` = display name, `ver` = version string, `lines` = oldest unsent lines (≤ 500 per call, ≤ 40 KB per call; chunk if more). Upload triggers:
* piggy-back: after any successful relay publish/fetch, if (on Wi-Fi and (unsent ≥ 8 KB or last upload ≥ 2 h ago)) or unsent ≥ 48 KB or (off Wi-Fi and last upload ≥ 12 h ago), **and** at least 10 min since the last upload;
* Wi-Fi comes up (same conditions);
* `CMD FLUSH_DIAG` (or the parent Settings button): upload immediately, ignoring the 10-minute floor;
* a heartbeat/catch-up tick finds the conditions true.
Sent lines are marked via a persisted offset only after a 200 `ok:true` reply. If the relay reports `dropped > 0` (daily budget 256 KB per device) log `dbg_budget`, stop uploading until the next UTC day.
Relay side everything lands in Cloud Logging (log `relay_journal`, project `wearbro-family-fleet`) as `dbg dev=… role=… name="…" ver=… <line>`; read with `tools/relay-logs.ps1 -Dbg -Device <id>` (existing).

### 2.3 Events (tags and fields)
Watch: `job src= q=` (start), `fix src= res=FRESH|STALE|NONE|NOPERM age=ms acc=m via=fused|gps ms=`, `skip reason=nofix|stationary|gap|move_gap dist=m sinceMs= batD=`, `pub src= res=ok|queued|err code= ms= bytes= fix=FRESH|CACHED`, `state from= to= why=`, `hb late=ms next=ms period=ms`, `ar res=ok|UNAVAILABLE code=`, `net event=wifi_up|wifi_lost upMs= trig=y|n why=`, `chg event=connected|disconnected`, `geo event=enter|exit zone=<id8>`, `fcm sub|msg|token_refresh res= kind=cmd|zones|wake`, `cmd type= id= res=run|dup|ignored|stale`, `perm loc= bg= ar= notif=`, `err where= cls= msg=`, `clock skewMs=`, `outbox n= oldestMs=`, `dbg_flush res= lines=`, `boot why=`.
Parent: `ingest kid= src= fix= ageMs= via= res=new|dup|old`, `poll n= newN= http=… ms=` (10-minute summary), `push kind=envelope|wake`, `alert type=zone_arrive|zone_leave|lowbat|silent kid=`, `locate kid= tapToReplyMs=|timeout`, `zones rev= n= from=local|remote`, `http code= ms=`, `maps_key_error`, `err …`.
Both: `snap` every 30 min: `batt= plugged= tempC= mV= cc= cap= doze= saver= interactive= bucket= net= wifi= buf= fixes= trig= http= ups= pushes= drops=` (the same field set the patched fleet's `snap` lines carry, so `tools/battery-report.ps1` keeps working), and `up ver= boot=` once at process start.
`http` counters are aggregated per code and flushed as one `http200=12 http401=1 ...` line every 10 minutes; any non-200 is also logged immediately.

## 3. Relay changes

The relay is unchanged for M1 except one config value. Keep `relayVersion` bumped by hand if code changes.

| # | Change | Why | Where | Risk |
|---|---|---|---|---|
| R1 | `RELAY_TTL=30m` (was 5 m) | Lets the parent catch up after missed pushes and lets a watch fetch a recent `ZONES`; in-memory only, ≤ 200 envelopes per topic, so RAM impact is negligible. | systemd unit env on the VM (`wearbro-relay`) | None; confirm with `/stats`. Requires the owner's OK to change the live VM. |
| R2 (optional, later) | Return the relay's wall clock as JSON field `now` in every reply | Replace the `Date` header skew estimate. | `main.go` | Low. |

Do **not** add an allow-list on `X-WearBro-App-Id`; both v2 ids are accepted today because the relay only uses the value inside the signature.
Operational facts the apps rely on: HMAC enforce mode, 5-minute skew window, nonce replay cache, 300 requests/min/IP, bans after 20 failures in 10 minutes, `/health` GET for monitoring, FCM topic push of every publish.

## 4. Firebase

Existing project `wearbro-family-fleet` (project number `588119357205`), Firebase apps already registered for `net.seih.family` and `net.seih.family.watch` with SHA-1/256 of the release keystore. The relay's service account sends the pushes. Do not enable App Check enforcement. No Firebase Auth, Analytics, Crashlytics, Remote Config, Firestore or Realtime Database is used or required.

## 5. Rollout and cut-over (fleet)

Fleet: Ethan Watch, Haru Watch, Sayaka Watch, Izumi Watch; parent phones: Ethan's Pixel 11, Sayaka's Pixel 11. **Haru's own Pixel 7 runs the original WearBro and is never touched. The parent app never goes on a child's phone.** Always confirm the serial/IP before each install (`tools/adb-devices.ps1`), and don't drive phone UIs by tapping.

1. **Dry run on an emulator/AVD** (parent) and on one watch (Ethan Watch) with `installOnly` — v2 uses new topics, so it is invisible to the patched fleet and cannot disturb it.
2. **Watch first:** `tools/install-watch-v2.ps1 -Device <ip:port>` does: `adb install -r` of the signed APK (same key → in-place upgrade over the patched watch app), `pm clear net.seih.family.watch` **before** first launch (wipes the vendor-era data; v2 keeps nothing from it), `pm grant` of `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`, `ACTIVITY_RECOGNITION`, `POST_NOTIFICATIONS`, launches the activity once, then polls the relay (`FETCH_RECENT` on the v2 parent topic via the test tool, decrypting field names only) until a LOC from the new device id appears, and prints PASS/FAIL. Wi-Fi power-save and changing wireless-adb ports apply as before (`adb mdns services`; see `SMALI-PATCHING-COOKBOOK.md` §10).
3. **Parent next** (Ethan's phone, then Sayaka's): install signed APK `-r`, `pm clear net.seih.family`, launch; verify the watches appear. Old 30-day history from the patched parent is **not migrated** (v2 stores its own `seih_parent.db`); the owner accepted this by choosing "clean v2".
4. During the overlap, patched watches still publish to the old topics and the old parent still reads them; both generations coexist because topics differ. The cut-over is complete when every watch and both parents run v2; the patched apps are never reinstalled afterwards.
5. `tools/deploy-v2.ps1` mirrors `tools/deploy-all.ps1` (skip a device whose installed `base.apk` SHA-256 equals the local APK, known-good rollback, crash detection, `-Force`, `-DryRun`) but installs v2 packages and runs the grant/clear steps for watches. Keep the previous build's APKs in `build\v2\known-good\`.
6. Rollback of a device = reinstall the last known-good APK of the same package (same key); data may need `pm clear`.
7. Rotating `S`/`urlToken`/`HMAC_KEY`: 01 §10.

## 6. Repo hygiene
Keep `tools/backup.ps1` as the only push path; GitHub must never receive `app/secrets.properties`, `google-services.json`, keystores, APKs, screenshots, decoded vendor code. The user runs pushes (GitHub sign-in); commit messages end with the `Co-Authored-By` trailer given in the project rules. The v2 code is original work, written from this spec and the observed wire protocol; no vendor source or decoded vendor code is copied into `app/`.
