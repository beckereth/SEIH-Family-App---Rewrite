# 01 — Shared protocol, crypto and relay usage (v2)

Status: normative. Both apps implement this file identically. Where a number is given, use it.
Test vectors are in §9 and are reproduced by `tools/spec-vectors/main.go`; unit tests in both apps must match them.

The relay (`build/phase3/relay/main.go`, live v1.1.0) is **not changed** for v2 milestone 1 (one config value, see 04 §3).
Everything below is expressed in terms of what that relay already accepts.

## 1. Identities

| Thing | Format | Notes |
|---|---|---|
| Family secret `S` | 32 random bytes, stored as base64url without padding (43 chars) | Provisioned at build time (04 §1). One per family. Never derived from an email or passphrase. |
| Device id | `watch-` + 6 lowercase hex, or `parent-` + 6 lowercase hex | The 6 hex are the first 6 hex chars of `SHA-256(ANDROID_ID as UTF-8)` where `ANDROID_ID = Settings.Secure.ANDROID_ID`. Stable across app reinstall of the same signing key. Computed once and cached in prefs (`deviceId`). |
| Display name | free text, ≤ 40 chars | Watch reports `Settings.Global.DEVICE_NAME` (fallback `Settings.Secure "bluetooth_name"`, then `"Watch"`) in each LOC. The parent keeps a local override per device (03 §5). |

There are **no accounts, no sign-in, no email, no pairing, no approval step**. Any watch built with the same `S` is part of the family; the parent auto-creates a device record the first time it decrypts a valid LOC from a new `kidId`.

## 2. Key and name derivation

HKDF is RFC 5869 HKDF-SHA256 with `salt = 32 zero bytes`, `IKM = S (the 32 raw bytes, not the base64 text)`.

```
channel      = lowercase_hex( HKDF(S, info="seih/v2/channel",      L=8)  )   // 16 hex chars
K_env        =                HKDF(S, info="seih/v2/key/envelope", L=32)     // AES-256 key
parentTopic  = "wearbro-parent-" + channel                                    // watches -> parents
pingTopic    = "wearbro-ping-"   + channel                                    // parents -> all watches
watchTopic(id) = "wearbro-watch-" + channel + "-" + <6 hex of id>             // parents -> one watch
```

All topic names match the relay's `^wearbro-(parent|watch|ping|pair)-[A-Za-z0-9_-]{4,128}$` and FCM's topic charset.
Android has no HKDF in the platform API: implement it with `javax.crypto.Mac("HmacSHA256")` (about 15 lines; the Go reference is `hkdf()` in `tools/spec-vectors/main.go`).

## 3. Envelope (what crosses the relay)

An envelope is one JSON **object**:

```json
{
  "v": 2,
  "type": "LOC",
  "from": "watch-a1b2c3",
  "kidId": "watch-a1b2c3",
  "ts": 1797201975368,
  "e2ee": true,
  "iv": "<base64 std, 12 bytes>",
  "ct": "<base64 std, ciphertext || 16-byte GCM tag>"
}
```

* `type` ∈ `LOC`, `CMD`, `ZONES` (§5–§7). Unknown types are ignored (never an error).
* `from` is the sender device id. `kidId` is present **only on watch-originated envelopes** and equals `from` (the live relay's per-watch statistics read that field; do not rename it).
* `ts` is the sender's `System.currentTimeMillis()` at send time. It is authenticated (part of the AAD).
* `e2ee` is always `true`; the relay's stats read it. There is no plaintext mode.
* Cipher: `AES/GCM/NoPadding`, 128-bit tag, key `K_env`, **random 12-byte IV from `SecureRandom` per message, never reused**.
* AAD = UTF-8 of `"seih2|" + type + "|" + from + "|" + ts` (decimal ts, no padding). Decryption must pass the AAD rebuilt from the plaintext fields, so tampering with `type`, `from` or `ts` makes decryption fail.
* Plaintext = UTF-8 JSON object, schema per type below.
* Maximum envelope size 3,000 bytes serialized (so the relay can inline it in the FCM push: `RELAY_PUSH_MAX_BYTES=3500`). All schemas here stay far below that; if `trail`-like growth is ever added, cap it.

Receiver rules for every envelope, in order; on any failure **drop silently and increment a counter** (never crash, never log content):
1. `v == 2`, `type` known, `iv` decodes to 12 bytes, `ct` decodes to ≥ 17 bytes.
2. `from` matches `^(watch|parent)-[0-9a-f]{6}$`. `from` must not be our own id.
3. AES-GCM decrypt with the rebuilt AAD succeeds.
4. Freshness: `|now − ts| ≤ 10 min` for `CMD`; `|now − ts| ≤ 6 h` for `LOC` and `ZONES` (the parent may be offline; the relay keeps data 5 min by default but 30 min after 04 §3 R1).
5. Duplicate suppression: keep an in-memory LRU of the last 256 `(from, ts, iv)` tuples; drop repeats. (The parent also de-duplicates stored LOC by `(kidId, ts)` in its database.)

## 4. Relay transport (HTTP)

Base URL `RELAY_URL = "https://relay.seih.net/" + urlToken + "/"` (from the secrets file; ends with `/`). All calls are `POST`, `Content-Type: application/json; charset=utf-8`, body = UTF-8 JSON. Use `HttpsURLConnection`; connect timeout 8 s, read timeout 10 s; no redirects; TLS defaults (no custom trust manager).

### 4.1 Request signing (mandatory on every call)

Headers:
```
X-WearBro-App-Id:    net.seih.family   (parent)  |  net.seih.family.watch (watch)
X-WearBro-Timestamp: <ms since epoch, decimal>
X-WearBro-Nonce:     <16 random bytes as 32 lowercase hex>
X-WearBro-Signature: lowercase_hex( HMAC-SHA256( key = HMAC_KEY as UTF-8, msg = signString ) )
signString = appId + ":" + timestamp + ":" + nonce + ":" + lowercase_hex( SHA-256(bodyBytes) )
```
The relay rejects skew > 5 min, a repeated nonce, a missing header (HTTP 401), and bans a client IP after repeated failures (15 min, HTTP 429/401). A device with a wrong clock therefore stops working: on HTTP 401 the app logs `http401` and retries with back-off (§4.5); it must **not** retry faster than 60 s on 401/429.

### 4.2 Publish

```
POST <RELAY_URL>
{"targetTopics":["<topic>", "..."],"envelope":{ ...envelope object... }}
→ 200 {"ok":true,"delivered":<n valid topics>}
```
The relay stores the envelope under each topic (≤ 200 per topic, TTL below) **and** sends an FCM topic message with the same name (`data.envelope` = the envelope JSON string if ≤ 3,500 bytes, else `data.wake = "1"`). `delivered` is the number of topics that passed validation, not the number of devices that received it.

### 4.3 Fetch

```
POST <RELAY_URL>
{"action":"FETCH_RECENT","targetTopic":"<topic>","sinceMs":<long>}
→ 200 {"envelopes":[ {envelope}, ... ]}      // oldest first
```
`sinceMs` is compared against the **relay's receive time**, not `ts`. Callers pass `lastFetchStartMs − 60_000` (local clock) to absorb clock difference, and rely on duplicate suppression (§3 rule 5). Passing `0` returns everything still stored.

### 4.4 Debug log upload (both apps)

```
POST <RELAY_URL>
{"action":"DEBUG_LOG","dev":"watch-a1b2c3","role":"watch","name":"Ethan Watch","ver":"2.0.0+b7","lines":["...","..."]}
→ 200 {"ok":true,"accepted":<n>,"dropped":<n>,"relay":"1.1.0"}
```
`dev` must match `^[A-Za-z0-9_-]{3,40}$`; ≤ 500 lines per call, each ≤ 400 chars (clipped); budget 256 KB per device per UTC day (excess lines are dropped and counted). `role` ∈ `watch`, `phone`. Details in 04 §2. Content rules: **never** coordinates, keys, tokens, payloads, names of places; decisions, counters, HTTP codes and battery/network states only.

### 4.5 Retry and outbox (watch and parent publishes)

* Publishes go through a persistent **outbox** (file `files/outbox.json`, ≤ 20 envelopes, already encrypted/serialized). A publish attempt sends the oldest entries first. Entries older than **30 min** (LOC) or **10 min** (CMD) are discarded unsent.
* On a network error, timeout, or HTTP 5xx: leave the entry, schedule a retry with exponential back-off 30 s, 60 s, 2 min, 4 min, 8 min, then every 8 min (`AlarmManager.setAndAllowWhileIdle` or WorkManager one-time work with `NetworkType.CONNECTED`; also retry immediately when the default network becomes available).
* On HTTP 4xx other than 429: drop the entry (it will never succeed) and log `http<code>`.
* A new LOC for the same watch **replaces** an unsent LOC with the same `src` of `HEARTBEAT` or `MOVE` (keep the newest); other sources are never merged.
* Success = HTTP 200 and `ok:true`. Update `lastPublishOkMs`.

## 5. Plaintext schema: `LOC` (watch → parent, topic `parentTopic`)

```json
{
  "lat": 39.5000000, "lng": -105.0000000,
  "acc": 12.5,
  "fixTs": 1797201974000,
  "fix": "FRESH",
  "bat": 87, "chg": false,
  "src": "PING",
  "net": "WIFI",
  "zrev": 1797200000000,
  "name": "Ethan Watch",
  "ver": "2.0.0+b7"
}
```

| Field | Type | Rules |
|---|---|---|
| `lat`,`lng` | double, degrees, ≤ 7 decimals | WGS84. |
| `acc` | float, metres | `Location.accuracy` (68% radius). If the platform reports none, 9999. |
| `fixTs` | long ms | `Location.time` (wall-clock time the fix was **taken**). Never replaced by the publish time. |
| `fix` | `"FRESH"` \| `"CACHED"` | `FRESH` iff `now − fixTs ≤ 120 s` at publish time **and** the fix came from a request made in this run. `CACHED` is the last known fix, sent only for the health case in 02 §5.4. |
| `bat` | int 0..100 | `BatteryManager.BATTERY_PROPERTY_CAPACITY`. |
| `chg` | bool | `BatteryManager.isCharging()`. |
| `src` | enum | `MOVE` (moving-mode update), `HEARTBEAT`, `PING` (Locate), `WIFI_LOSS`, `CHARGER`, `GEOFENCE`, `BOOT`, `MANUAL` (Send now button), `HEALTH` (no fresh fix; cached position). |
| `net` | enum | `WIFI`, `CELL`, `BT` (proxied through the phone), `NONE` at the moment of publish, from `NetworkCapabilities` of the active network. |
| `zrev` | long | The revision of the zone set this watch currently holds (0 if none). Lets the parent self-heal a stale watch (§7.3). |
| `name`,`ver` | string | Display name and app version string (`VERSION.txt` + `+b<N>`). |

The parent treats `ts` (envelope) as "received/sent at" and `fixTs` as "position as of". UI shows the **fix age** `now − fixTs`, not the envelope age.

## 6. Plaintext schema: `CMD` (parent → watch)

Topics: `pingTopic` (all watches, `target:"*"`) or `watchTopic(id)` (one watch, `target:"watch-xxxxxx"`).

```json
{ "cmd": "LOCATE", "target": "watch-a1b2c3", "id": "9f31c2a4" }
```
* `cmd` ∈ `LOCATE` (take a fresh fix and publish now; watch replies with `src:"PING"`), `FLUSH_DIAG` (upload the device debug log now; does **not** take a fix).
* `target` is `"*"` or a single watch id; a watch ignores commands whose target is neither `*` nor its own id (check after decryption).
* `id` is 8 random hex chars for correlation in logs only.
* Unknown `cmd` values are ignored and counted. (Reserved for later, not implemented in v2.0: `RING`, `SOS`.)
* A watch executes the same `id` at most once.

## 7. Plaintext schema: `ZONES` (safe-zone set)

Sent parent → parent (`parentTopic`) and parent → watches (`pingTopic`, delivered by FCM topic push; the watch also finds it with FETCH_RECENT on `pingTopic` at app start).

```json
{
  "rev": 1797200000000,
  "zones": [
    { "id": "0b8f6c1e", "name": "Home", "lat": 39.5, "lng": -105.0, "r": 150, "on": true, "watches": [] }
  ]
}
```
* `rev` = ms timestamp of the last edit (monotonic per parent: `max(now, previousRev + 1)`). **Highest `rev` wins**; equal revs: keep the one already held.
* `id` = 8 random hex. `r` metres, integer, 50..2000. `on` = enabled. `watches` = list of watch ids the zone applies to; empty = all watches.
* ≤ 20 zones (Android geofence limit is 100 per app; 20 keeps this cheap).
* Parents are the only authors. A watch never publishes `ZONES`.

### 7.1 Propagation rules
1. On every edit a parent publishes `ZONES` to `parentTopic` (so the other parent adopts it) **and** to `pingTopic`.
2. On parent app start and every foreground resume (rate-limited to once per 10 min) it publishes `ZONES` to `parentTopic` again, because relay retention is short and the other parent may have been offline.
3. A parent applies a received `ZONES` iff `rev` is higher than its own.
4. **Self-heal:** when a parent decrypts a LOC whose `zrev ≠ currentRev` and it has not re-sent to that watch within 30 min, it publishes `ZONES` to `watchTopic(that id)`.

## 8. Relay behaviours the apps may rely on (and must tolerate losing)

* Storage is in RAM, TTL 5 min (30 min after R1), ≤ 200 envelopes per topic, ≤ 500 topics; a relay restart empties it. The relay is **not** a database; apps must never assume an envelope will be fetchable later.
* FCM topic pushes are best-effort and may be delayed in Doze; they are never the only path for something that matters (the parent's foreground poll and its next-update-wins design cover a missed push).
* The relay may answer 429 (rate limit 300 req/min per IP) or 401 (auth). Both are logged and back off.
* Time: all devices use network-synchronised wall clock. The watch logs a `clock` warning in its snapshot if `abs(now − relay Date header)` exceeds 2 min, using the HTTP `Date` response header of any successful call.

## 9. Test vectors (generated by `tools/spec-vectors/main.go`; secret below is a public TEST value)

```
TEST family secret (hex)    : 000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f
TEST family secret (b64url) : AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8
channel                     : 642b931b9ccaee80
parent topic                : wearbro-parent-642b931b9ccaee80
ping topic                  : wearbro-ping-642b931b9ccaee80
watch topic (watch-a1b2c3)  : wearbro-watch-642b931b9ccaee80-a1b2c3
K_env (hex)                 : 53586d4521bbcc13e08c6064a67f81b164e5f59f9edd4d185d025d6297832fc2

Envelope encryption (iv FIXED for the vector only; real code uses a random iv):
  type=LOC from=watch-a1b2c3 ts=1797201975368
  AAD        : seih2|LOC|watch-a1b2c3|1797201975368
  plaintext  : {"lat":39.5,"lng":-105,"acc":12.5,"fixTs":1797201974000,"bat":87,"chg":false,"src":"PING","fix":"FRESH"}
  iv (b64)   : AAECAwQFBgcICQoL
  ct||tag(b64): 6agjDq3lDEqqgsyKr3o9xBoHGW0u2JKFIj3aaFjEcAEHtohBm/aC9VI114qeqi7uNZ9gG3sQhstwy6Kyrj5oEZEany5iftdkCdIuaVsWQC4Zsi6tChkibnr+s/YTXkhPngqx7mS/eF87nji5mlUmzOoihjDpFYXP

Relay signature (test HMAC key = "test-hmac-key"):
  appId     : net.seih.family.watch
  timestamp : 1797201975368
  nonce     : 00112233445566778899aabbccddeeff
  body      : {"targetTopics":["wearbro-parent-642b931b9ccaee80"],"envelope":{"v":2}}
  signString: net.seih.family.watch:1797201975368:00112233445566778899aabbccddeeff:c664d97890cfb6ba3021fd25c5f82d95c485825cff82245ab9afe010a4918034
  signature : c570d239520d27176bca8839068490c4b281222a570ebab8c7dcea7cda7381e4
```
Required unit tests (both apps, JVM tests, no device): (1) the channel/topic/K_env values above from the test secret; (2) decrypt the vector's `iv`/`ct` with the AAD and get the plaintext; (3) a flipped bit in `type`, `from`, `ts`, `ct` each makes decryption fail; (4) the signature above; (5) round-trip of every plaintext schema through encode/decode.

## 10. Security properties and honest limits

* Confidentiality and integrity of every payload and command: AES-256-GCM under a 256-bit random family key; routing names are one-way derivations, so knowing a topic does not reveal `S`. A passive observer (including the relay operator) sees only ciphertext, `type`, `from`/`kidId`, `ts`, sizes and timing.
* Authenticity: only holders of `S` can create a valid envelope. Replay of a command is bounded by the 10-minute freshness window plus duplicate suppression.
* Relay access: the secret URL path plus the HMAC key keep strangers off the relay; both are baked into the APKs.
* Known limits, accepted for a private six-device family fleet: the secrets are inside the APKs (anyone who extracts an APK from a family device obtains them; rotate by rebuilding and reinstalling all six devices); one shared key for the family (a compromised watch can read the others' locations); no forward secrecy; timing/size metadata is visible to the relay.
* Rotation procedure: generate new `S` (and optionally `urlToken`/`HMAC_KEY` with the relay env updated), rebuild both apps, reinstall every device. Old and new families cannot talk to each other, which is the intent.
