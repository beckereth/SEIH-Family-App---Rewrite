# SEIH Family (v2 rewrite)

Private family location tracker: a Wear OS watch app and an Android parent app, written from the specification in [docs/spec](docs/spec/README.md).

| Module | What it is | applicationId |
|---|---|---|
| `core` | Shared Kotlin library: crypto, protocol, relay client, outbox, diagnostics | - |
| `watch` | Wear OS app | `net.seih.family.watch` |
| `parent` | Phone app | `net.seih.family` |

Status: project skeleton. `core` has the crypto/derivation code with the spec test vectors passing; `watch` and `parent` are placeholder screens.

## Build
Open this folder in Android Studio (JDK 17, Android SDK platform 34), or:

```
gradlew.bat :core:testDebugUnitTest :watch:assembleDebug :parent:assembleDebug
```

Release signing is done by the owner, never by scripts that hold the keystore password. Secrets (`secrets.properties`, `google-services.json`, keystores) are git-ignored and must never be committed; see `docs/spec/04-build-diagnostics-ops.md`.

`tools/spec-vectors` is the Go reference that generates the published crypto test vectors.

Note: the spec was written for a repo layout with an `app/` folder; here the Gradle root is the repository root, so read `app/<x>` as `<x>`.
