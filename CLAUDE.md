# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Working across two machines

This repo is worked on from two machines: Kaleb's MacBook Air, and an always-on Linux laptop at home ("PaddyPantry", `~/dev`) where Claude keeps working while the Mac travels. **GitHub is the only sync channel between them.**

- **Start of a session:** run `git fetch && git status`, then `git pull --ff-only` before editing. If the pull fails (local changes, or the branches have diverged), stop and report it. Don't force-push, reset, or merge your way around it.
- **End of a piece of work:** commit and push so the other machine can pick it up. Work-in-progress goes on a branch and still gets pushed. Never leave work only on one machine.
- **Secrets:** `.env*` files are copied between machines by hand and must never be committed. If you add a new variable, update `.env.example` (create one if it's missing).
- **Big files:** raw footage, renders, datasets, build output, virtualenvs and `node_modules` stay out of git (`.gitignore`). GitHub rejects files over 100 MB, and huge pushes stall. Keep media in Drive/Dropbox and reference it.
- **Claude worktrees:** `.claude/worktrees/` is gitignored. Before ending a session in a worktree, commit and push its branch, or merge it back. Uncommitted work in a worktree exists on one machine only.
- **The Linux laptop cannot build this project** (checked 2026-11-10: JDK 16 only, no Android SDK, no `gradle`, no Xcode). Gradle 9 will not even start there. Re-check with `java -version` and `echo $ANDROID_HOME` before assuming otherwise, and when you edit Kotlin there, say plainly that it is uncompiled and untested. Builds and device runs happen on the Mac.

## Repo relationships

- `origin` is `kufton/NoSlop`, Kaleb's fork. Upstream is `gaborkukucska/NoSlop` (Gabor is the original author and merges to upstream `main`). An `upstream` remote may not be configured on a given machine.
- Changes reach upstream as small PRs from the fork. `docs/HANDOFF_GABOR.md` lists the open security items waiting on Gabor; `docs/SECURITY_REVIEW_2026-10.md` is the review behind it.
- `merge/upstream-*` branches are snapshots of upstream merges. `feat/cross-platform-migration` is fully contained in `main`.

## Two codebases, two Gradle builds

| | `app/` | `mvp/` |
|---|---|---|
| What | The shipping native Android app (`com.noslop.app`) | Kotlin Multiplatform + Compose Multiplatform port (`com.noslop.mvp`): Android, iOS, headless JVM hub |
| Build | Root Gradle build; `settings.gradle.kts` includes `:app` only | **Separate** Gradle build rooted at `mvp/` (`:composeApp`) |
| Stack | Room, OkHttp, Gson, Jetpack Compose, tor-android | SQLDelight, Ktor, kotlinx.serialization, `expect`/`actual` |
| Status | Where active feature development happens | Core (crypto, wire protocol, mesh, feeds) is ported and tested; UI is far short of parity. Migration is paused (`docs/KMP_PARITY_PLAN.md`) |

The docs disagree about which is canonical. `README.md` and the pause notice at the top of `docs/MIGRATION.md` are current: `app/` ships. The body of `docs/MIGRATION.md` ("`app/` is read-only reference") and its all-green status table are not.

The two must stay **wire-compatible**: an iOS/JVM node from `mvp/` talks to Android nodes from `app/`. A change to packet JSON keys or to a signed-string format has to land in both `Packets.kt` files and both sets of wire tests, and needs an ADR in `docs/archived/migration/DECISIONS.md`.

## Commands

Toolchain: Gradle 9.4.1, AGP 9.2.1, Kotlin 2.2.10, daemon JVM 21 (auto-provisioned via foojay), compileSdk 35, minSdk 24. `docs/BUILD.md` still says JDK 17; the draft CI uses 21.

### `app/` (run from the repo root)

```bash
./gradlew :app:assembleDebug            # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testGithubDebugUnitTest  # JVM unit tests (JUnit4, MockK, Robolectric); flavours are github and play
./gradlew :app:testGithubDebugUnitTest --tests "com.noslop.app.crypto.CryptoKeyParsingTest"
./gradlew :app:testGithubDebugUnitTest --tests "com.noslop.app.mesh.WireProtocolTest.someMethod"
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

- No lint, detekt or ktlint is configured.
- No keystore is needed for debug builds or tests. Release signing reads `NOSLOP_STORE_FILE`, `NOSLOP_STORE_PASSWORD`, `NOSLOP_KEY_ALIAS`, `NOSLOP_KEY_PASSWORD` from `~/.gradle/gradle.properties`; without them `assembleRelease` produces an unsigned APK.
- Optional build inputs: `NOSLOP_PROXY_URL` / `NOSLOP_PROXY_SECRET` / `NOSLOP_PROXY_LEGACY_SECRET` (Gradle properties), `GITHUB_PAT` / `GITHUB_ASSIGNEE` (`local.properties`, for the in-app issue reporter).
- Root `gradle.properties` deliberately caps memory (2 GB heap, 2 workers, in-process Kotlin compiler, no parallel) for 8 GB machines. Don't raise it.
- The debug variant installs side by side with release: `.debug` application id suffix and different local ports (mesh 9998 vs 9999, media proxy 8081 vs 8080, Tor SOCKS 9052 vs 9050, control 9053 vs 9051). Read ports from `BuildConfig` / `Constants`, never hardcode them.

### `mvp/` (run from `mvp/`)

`mvp/gradle/wrapper/gradle-wrapper.jar` is not committed, so `./gradlew` fails there. Use a system `gradle` 9.4.1 (or generate the wrapper locally with `gradle wrapper`).

```bash
gradle :composeApp:jvmTest                                   # commonTest + jvmTest on the JVM; fastest loop
gradle :composeApp:jvmTest --tests "com.noslop.mvp.MeshNodeTest"
gradle :composeApp:testDebugUnitTest                         # Android unit tests
gradle :composeApp:iosSimulatorArm64Test                     # Mac only
gradle :composeApp:compileKotlinIosArm64                     # Mac only; cheap "does commonMain still compile for iOS" check
gradle :composeApp:assembleDebug

gradle :composeApp:runHub --args="9876"                      # desktop hub, plain TCP
gradle :composeApp:runHub --args="9876 tor"                  # hub publishing an onion (downloads a pinned Tor bundle to build/tor)
gradle :composeApp:runBridge --args="9876 <peer>.onion <peerBase64Id>"   # iOS leaves <-> an Android node
gradle :composeApp:runLeaf --args="9876"                     # second test node against a local hub
gradle :composeApp:runInteropNode                            # desktop stand-in for the iPhone, via the bridge
```

The iOS app is `mvp/iosApp` (xcodegen `project.yml` + CocoaPods for `Tor.framework`); open `iosApp.xcworkspace`. Regenerate the Xcode project with xcodegen after adding a Swift file.

### CI

There is none running. A draft workflow sits at `docs/ci/ci.yml.txt` (it could not be pushed to `.github/workflows/` by a bot token) and has never been executed.

## Architecture of `app/`

Three subsystems share one Room database and one identity:

1. **Clearnet aggregator** (`feeds/`): RSS/Atom plus per-service API clients in `feeds/api/`, dispatched by `PublicApiService`, with the built-in catalog in `SourceLibrary`.
2. **Mesh / social layer** (`mesh/`, `crypto/`, `tor/`): a gossip network between Tor v3 onion services carrying posts, comments, reactions, DMs, group chats and chunked media.
3. **Clearnet-to-mesh bridge**: reacting to or commenting on a clearnet item creates a mesh `POST` whose id is derived deterministically (SHA3-256) from the URL, so every peer converges on the same anchor post.

Wiring is manual, with no DI framework. `NoSlopApp` holds `NoSlopApp.repository` (`NoSlopRepository`) as a process-wide singleton; `GossipService` and `HttpClientProvider` are Kotlin `object`s. `NoSlopViewModel` is the single ViewModel that exposes everything to Compose as `StateFlow`. `NoSlopRepository`, `MeshSocialRepository`, `NoSlopViewModel` and `UnifiedFeedTab` are 1,400 to 2,500 lines each; search within them, don't read them whole.

**Inbound packet path:** `MeshTransport` (newline-delimited Gson JSON, one `NetworkPacket` per line, listener bound to loopback and reachable only through the onion service) → `MeshPacketHandler.handleIncomingPacket` → `GossipService.processIncoming` (hop TTL of 6, dedup by packet id, per-sender rate limit, trusted-peer firewall, relay with the sender id re-stamped to the local node) → dispatch by `packet.type` to one of `Post`/`Comment`/`Reaction`/`Dm`/`Handshake`/`Sync`/`MediaPacketHandler`. Each handler verifies its own Ed25519 signature over a type-specific pipe-joined string. `docs/WIRE_PROTOCOL_REFERENCE.md` is the catalog of types, payloads and signed strings.

**Network routing invariant:** mesh traffic always goes through Tor. Clearnet traffic must go through `HttpClientProvider.activeClearnetClient`, which honours the user's "route clearnet through Tor" setting (on by default). Creating a bare `OkHttpClient`, or loading a URL in a WebView without the proxy, is a privacy leak. Tor-dependent work waits for bootstrap and aborts; it never falls back to a direct connection.

**Media:** `MediaManager` transfers files as chunks over the mesh and stores them under the app's files dir; `MediaProxyService` serves them to ExoPlayer and Coil over a local HTTP port. Media ids arrive from remote peers and become filenames, so every id→`File` conversion must go through `MediaManager.isValidMediaId` and its `isPathInDirectory` check.

**Identity:** an Ed25519 signing key plus an X25519 key, a derived onion address and a tripcode. Keys live in `EncryptedSharedPreferences` via `IdentityRepository`. DMs are X25519 → SHA3-256 → ChaCha20-Poly1305 with no ratchet; group messages are fanned out per member.

## Architecture of `mvp/`

Almost everything is in `composeApp/src/commonMain`, in a flat `com.noslop.mvp` package: `Packets.kt` (wire format), `MeshNode` + `MeshFirewall` (routing), `MeshClient` (leaf behaviour), `MeshStore` over the SQLDelight `.sq` files, `SocketTransport`, `TorControl`. Platform code sits behind `expect`/`actual` in `androidMain`, `iosMain` (calling Swift bridges in `iosApp/iosApp/*.swift`) and `jvmMain` (the `HubMain`, `BridgeMain`, `LeafMain`, `InteropNodeMain` entry points).

iOS cannot host an always-on onion service, so iOS devices are **leaves** that dial into a **hub** (the JVM target); the **bridge** relays between leaves and existing Android nodes and caches their media.

Rules from `docs/MIGRATION.md` and `docs/migration/README.md`:

- No `android.*` or `androidx.*` imports in `commonMain`; it must compile for iOS as well as Android.
- New logic gets a test in `commonTest` (HTTP clients are tested against pinned fixtures with Ktor's mock engine, never the live network).
- New or refactored files get a file-level KDoc, KDoc on public symbols, `// WHY:` comments for non-obvious decisions, one responsibility per file, about 300 lines at most.
- Read the top entry of `docs/migration/PROGRESS_LOG.md` when resuming migration work and add a dated entry when you finish; binding choices go in `DECISIONS.md` as ADRs.

## Conventions and gotchas

- **`NOSLOP_<NAME>_V<n>` markers.** Non-obvious fixes in `app/` carry a comment tag such as `NOSLOP_CONDITIONAL_SIGNING_V1` that is cross-referenced from `docs/TECHNICAL_REFERENCE.md` (§16 and §17). Grep the tag to find the rationale, keep the tag when editing that code, and add one for a new fix of the same kind.
- **Translations.** Every user-facing string goes through `LanguageManager`: `"Text".tr` in Compose, `LanguageManager.translate("Text")` elsewhere. Add each new key to every `app/src/main/assets/languages/content_*.json` (21 languages; sorted keys, 2-space indent). Never put a Kotlin string template inside the key; use `"{count} members".tr.replace("{count}", n.toString())`.
- **Room migrations.** The database is at version 21 (SQLCipher-encrypted) with explicit migrations in `NoSlopDatabase.kt`. A schema change needs a version bump and a new `Migration`. A destructive fallback wipes the user's peers and posts.
- **`.gitignore` ignores `*.py` and `*.sh`.** The tracked scripts were force-added; a new script needs `git add -f` or it silently stays on one machine.
- **Device logs** (`tmp_logs/`, `*.logcat`) contain onion addresses and peer keys and must never be committed. `SHOW_SENSITIVE_LOGS` is on in debug builds only.
- **`tests/` at the repo root is not a test suite.** It holds ad hoc YouTube/proxy probe scripts. Real tests are in `app/src/test` and `mvp/composeApp/src/*Test`.
- **`fix.py`** is a one-off documentation patch script from an earlier session, not tooling. `_workspace/` holds reference notes on the wider HAI-Net / gChat ecosystem this protocol is modelled on.
- **Doc drift.** `docs/TECHNICAL_REFERENCE.md` is the deepest reference but lags the code in places (it says Room v5, for example) and tracks its own known discrepancies in §14. `docs/PROJECT_STATUS.md` is a historical milestone log. When a doc and the code disagree, the code wins, and the doc should be fixed in the same change.
