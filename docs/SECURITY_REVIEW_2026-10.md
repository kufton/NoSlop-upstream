# NoSlop Security Review - October 2026

Scope: Android app `app/` (com.noslop.app, versionName 0.4.8-alpha), HEAD 5146e2f, including a re-check of the fixes in Gabor's hardening commit 6923e78. Read-only static review; nothing was built or run on a device. Where something would need a device to confirm, it is marked "could not verify".

Status tags: [FIXED] verified in code, [OPEN] still exploitable, [PARTIAL], [UNVERIFIED] needs runtime confirmation.
Secrets are truncated in this report on purpose.

## Executive summary

The 6923e78 pass fixed several real things (frame cap, proxy token, zip-slip, TLS trust anchors, OTA hash comparison, fallback-key encryption of burnables, unlock lockout). It did not touch the part of the mesh that matters most: the packet *envelope* is unauthenticated, and `MEDIA_*` packets skip both the trust firewall and the rate limiter. Combined with an unvalidated `mediaId` used as a file path, that gives a remote, unauthenticated attacker who knows only your onion address a way to read files out of the app's private directory.

Top issues, most severe first:

1. [OPEN][Critical] Remote unauthenticated file read via `MEDIA_REQUEST` path traversal (`MediaManager.findLocalFile`). Attacker-chosen reply onion. Gossip forwarding also amplifies it to your peers.
2. [OPEN][High] Tor ControlPort 9051 is still open and unauthenticated (`Mode.AUTO`). The persistent identity key is sent over it in `ADD_ONION`. Gabor documents this honestly; it is still the single largest local deanonymisation hole.
3. [OPEN][High] Unsigned fields in signed packets (media pointers, clearnet URL, onion in `ANNOUNCE_PEER`, `privacy`, `author_name`) let any relay re-point or retarget content under someone else's valid signature. Media bytes have no hash.
4. [OPEN][High] Replay/resurrection: `POST` uses `REPLACE`, has no freshness window, and the dedup set can be flushed, so deleted/edited posts can be re-injected. Envelope `sender_id` (used for the trust firewall) is unauthenticated, so the "trusted peers only" gate is spoofable.
5. [OPEN][High] OTA: hash and APK come from the same channel, no signature check; update URL is not pinned to a host. Android's own signing-key continuity is the only real barrier (it is a real one, see section 2).
6. [OPEN][High] Hub deploy auto-accepts any SSH host key and then sends the main identity private keys plus the sudo password.
7. [OPEN][High] `ArticleWebViewDialog` loads arbitrary URLs (including mesh-post `clearnet_url`) in a JS-enabled WebView that bypasses Tor. Deanonymises on tap.
8. [OPEN][Medium] Hardcoded proxy secret still the Gradle default (`NoSlopRo...`), still in `tests/`, `docs/`, and git history. Commit message "Proxy secret moved to a Gradle property" overstates the fix.
9. [OPEN][Medium] Fallback identity encryption key is derived from a constant plus ANDROID_ID; not a secret.
10. [OPEN][Medium] Several GossipService thread-safety and logic bugs, including buffered-message flush that can never succeed.

Claims in README / PRIVACY_AND_SECURITY_PROPOSAL that do not hold against code are collected in section 9.

---

## 1. Mesh packet handling

### 1.1 [OPEN][Critical] MEDIA_REQUEST path traversal gives remote file read, reply to attacker-chosen onion
Files: `mesh/MediaManager.kt:869-885` (`findLocalFile`), `:782-861` (`handleMediaRequest`), `mesh/GossipService.kt:301-343` (media bypass), `mesh/MediaPacketHandler.kt:19-23`.

- `findLocalFile` builds `File(File(baseDir,"NoSlop"), mediaId)`. `mediaId` is a raw JSON string from the packet. There is no separator/`..` check and no canonical-path containment anywhere on this path (the only `canonicalPath` uses in the file are at `:256` and `:275`, which are local copy paths).
- `GossipService.processIncoming` exempts every `MEDIA_*` type from the trust firewall (`:319,323`) and from rate limiting (`:301,304`). So no trusted-peer requirement.
- Reply goes to `peer.onionAddress` if the claimed `sender_id` is a known peer, otherwise to `payload.originOnion` if it ends in `.onion` (`MediaManager.kt:785-786`). The attacker supplies both.
- `byteLength`/`chunkSize` are attacker-controlled and `ByteArray(actualLength)` is allocated from them (`:822`), so the same endpoint is also a memory-exhaustion lever.
- `accessKey` in `MediaRequestPayload` is never checked, so any caller who knows an id gets friends-only media too.

Exploit: attacker knows your onion address (public in announcements). Sends `{"type":"MEDIA_REQUEST","sender_id":"x","payload":{"media_id":"../../databases/mesh.db","chunk_index":0,"chunk_size":65536,"origin_onion":"<attacker>.onion"}}`. If `getExternalFilesDir()` is null, base is `filesDir` and two `..` land in `databases/` and `shared_prefs/`; with external storage the traversal needs more `..` but resolves the same way at the kernel. The app answers with `MEDIA_CHUNK` base64 of the file. Reachable targets: `mesh.db` (peer list, social graph, group DMs stored as plaintext, `app_settings` incl. hub status), `noslop-debug.log`, `noslop_identity_fallback.xml`, `noslop_api_keys_fallback.xml`. The Keystore-sealed files are opaque without the Keystore, but the fallback files are not (see 5.1).
Because `MEDIA_REQUEST` falls into the generic "process locally AND forward" branch (`GossipService.kt:431-445` region), the victim also re-broadcasts the request to its trusted peers (hops-1), each of whom will answer the attacker. Not tested on device (could not verify the external-storage `..` case).

Fix: validate `mediaId` against `^[A-Za-z0-9_-]{8,64}(\.[A-Za-z0-9]{1,5})?$` at the packet boundary; after building the `File`, require `canonicalPath` to start with the canonical media dir; require a trusted/known requester (or the per-media access key) for non-public media; do not take the reply onion from the packet, use the stored peer onion only; cap `byteLength` at e.g. 1 MiB; do not forward `MEDIA_REQUEST`.

### 1.2 [OPEN][High] Envelope `sender_id` is unauthenticated, so the firewall is spoofable
Files: `mesh/Packets.kt:171-178` (`NetworkPacket.signature` exists but is never produced or checked), `GossipService.kt:324-341`.

The trust firewall keys on `packet.senderId`, a free field in the unsigned envelope, and public keys of your contacts are public. Any attacker can claim to be a trusted peer. Only payload types that carry their own signature are protected afterwards. Unsigned and therefore effectively open: `TYPING`, `READ_RECEIPT`, `MEDIA_*`, `SYNC_REQUEST`, `INVENTORY_SYNC_REQUEST`, `ANNOUNCE_INVIDIOUS_INSTANCE`, `SUBSCRIBE` (verifies but stores nothing), plus the unsigned fields listed in 1.3.
The mvp/ README-level claim "every mesh broadcast is signed" is only true per payload, not per packet.

Fix: sign the envelope (id, hops excluded, type, target, payload hash, timestamp) with the sender key and verify before the firewall. Hops must stay outside the signature (and be clamped, see 1.6).

### 1.3 [OPEN][High] Signed payloads leave security-relevant fields unsigned
- `POST` (`PostPacketHandler.kt:143-147`) signs only `id|authorId|content|timestamp[|avatar]`. Unsigned: `media_id`, `media_metadata` (incl. `origin_node`, `access_key`, `size`, `thumbnail_b64`), `origin_node`, `clearnet_url`, `clearnet_title`, `clearnet_thumbnail_url`, `privacy`, `author_name`, `hashtags`. A relay can attach a hostile `clearnet_url` (feeds finding 7), re-point `origin_node` to its own onion, flip `privacy` from "friends" to "public" (which controls forwarding, `GossipService.kt:416-420`), or change the displayed name, all while the signature still verifies.
- `ANNOUNCE_PEER` (`HandshakePacketHandler.kt:282-300`) signs only `authorId|timestamp`; `onion_address` is unsigned yet is written to the stored peer (`:296`). Any relay can replay a fresh announce (5-min window) with its own onion and take over delivery of DMs, handshakes and media for a known peer.
- `ANNOUNCE_DISCOVERABLE` (`:306-340`) signs the onion address but never checks it is derived from `authorId`. Anyone can announce their own key with a victim's onion and become a peer entry pointing at the victim's address.
- No domain separation: `POST`, `EDIT_POST`, and `GROUP_*` payloads are all `a|b|c|ts` strings with `|` separators and no type tag; `content` may contain `|`. A `POST` signature is byte-identical to an `EDIT_POST` signature for the same `id/author/content/ts` (`PostPacketHandler.kt:143` vs `:211`), and a post whose content contains `|` can be re-parsed with a shifted field boundary against the avatar variant.
- Media has no content hash anywhere in `MediaMetadata`. `handleMediaChunk` (`MediaManager.kt:622-692`) accepts bytes from any sender for an active download, so media under a valid signature can be swapped in transit.

Fix: sign a canonical encoding (length-prefixed or JSON canonical form) with a type tag covering every field that affects behaviour; add `sha256` to media metadata and verify on finish; bind `origin_node` to the author via `deriveOnionAddress`.

### 1.4 [OPEN][High] Replay, resurrection, and dedup poisoning
- `PostDao.insertPost` is `REPLACE` (`data/Daos.kt:132-133`) and `handlePost` never checks for an existing/orphaned/edited row or a timestamp window. Replaying an old signed `POST` (new packet id, so dedup does not help) overwrites an edited post with the original and flips `isOrphaned` back to false, undoing `DELETE_POST` and `EDIT_POST`. Same pattern for comments (REPLACE inserts). Requires only the firewall spoof from 1.2.
- Dedup (`GossipService.kt:281-297`) records the id before verification and before the firewall, so a junk packet that reuses a victim's real packet id (public once seen) burns it. The set holds 1000 ids and evicts 100 at a time; critical types (`MESSAGE`, `DELETE_*`, `ANNOUNCE_DISCOVERABLE`, `IDENTITY_UPDATE`) and all `MEDIA_*`/`SYNC_*` are exempt from rate limiting (`:301-304`), so an attacker can cycle 1000 ids in seconds and then replay anything.
- No freshness window on `POST`, `COMMENT`, `REACTION`, `VOTE`, `DELETE_*`, `FOLLOW`, group packets. Only the two announce types check a 5-minute window.

Fix: reject packets older than a window (e.g. 10 min) except in sync paths; make `INSERT` for posts/comments `IGNORE` and have explicit edit/delete tombstones that win over re-inserts; keep per-author highest-seen timestamps for state-changing packets.

### 1.5 [PARTIAL] Frame size cap (4 MB) - [FIXED] for the stated bug
`MeshTransport.kt:35,89-102`: verified. The cap is in characters, the loop drops the connection when a frame exceeds it, and raw frames are no longer logged (`:117`). Residual:
- [Medium] Cap is 4M chars, and each in-flight frame is a `StringBuilder` of UTF-16 chars (up to ~8 MB, doubling during growth ~16 MB transient) times up to 16 concurrent connections. Reasonable on 4 GB phones; `largeHeap` is on. Consider a lower cap for non-media frames and a byte-based cap.
- [Medium] `soTimeout=30000` is per-read, not per-connection. One byte every 29 s holds one of 16 connection slots (`MAX_SIMULTANEOUS_CONNECTIONS`, `:30`) indefinitely. 16 slow connections lock the node out of all inbound mesh traffic. Fix: an overall per-connection deadline and a per-frame deadline.
- [Low] The reader decodes with `InputStreamReader.read()` per char; a lone surrogate or invalid UTF-8 from a peer is replaced silently. Harmless.
- Note: the listener accepts on 127.0.0.1, so any local app can inject packets directly, bypassing Tor (Low; same capabilities as a remote attacker after 1.2).

### 1.6 [OPEN][Medium] Hop handling
`GossipService.kt:275-279,141-164`: `hops` is attacker-controlled and unclamped. A packet with `hops=2147483647` is forwarded as hops-1 and is only stopped by the 1000-entry dedup ring. Clamp to `DEFAULT_MAX_HOPS` on receipt. `forwardRelayChunk` (`:249-253`) mints a fresh UUID per forwarded chunk "to bypass dedup", so relayed media chunks are never deduped (loops possible between two relays).

### 1.7 [OPEN][Medium] Thread safety of the gossip firewall
There is no class named `MeshFirewall` in `app/`. The Android firewall is the `GossipService` object. A Mutex-guarded `MeshFirewall` exists only in `mvp/composeApp/.../MeshFirewall.kt` (it is correctly locked, but its `rates` map never prunes idle senders, so it grows unboundedly per distinct `sender_id`). In `GossipService`:
- `senderRateLimits` lists are mutated under `synchronized(limitList)` in `processIncoming` (`:307`) but pruned without that lock in `cleanupRateLimitsAndFirewall` (`:211`), and `getOrPut` on the ConcurrentHashMap can add to a list the cleaner has just removed. Risk: `ConcurrentModificationException` in the cleanup coroutine (kills the cleanup loop, since the exception is not caught inside `while (isActive)`), lost rate-limit entries.
- `flushFirewallBuffer` (`:132-141`) iterates a `Collections.synchronizedList` without holding its monitor: CME risk.
- `peerDao`, `transport`, `localPublicKeyB64`, `getMeshFilterSettings` are plain `var`s read on IO threads, written in `initialize()`: no visibility guarantee.
- `senderRateLimits`/`firewallBuffer` are keyed by attacker-chosen `sender_id`, so memory grows between 60-second cleanups (`firewallBuffer` entries per sender are bounded to 10, number of senders is not).

### 1.8 [OPEN][Medium] Buffered messages from untrusted senders can never be delivered
`processIncoming` adds the packet id to `processedPacketIds` (`:296`) before the firewall decision (`:328-337` buffers `MESSAGE`). `flushFirewallBuffer` later calls `processIncoming(packet)` again (`:138`), which hits the duplicate check at `:283` and returns false. The 15-second buffer feature is therefore a no-op functionally and only costs memory. Fix: bypass the dedup step on replay, or record ids after the firewall.

### 1.9 [OPEN][Medium] ANNOUNCE_INVIDIOUS_INSTANCE is unsigned and unvalidated
`HandshakePacketHandler.kt:449-468` accepts any `http(s)://` string from any (spoofable-trusted) sender and adds it to the instance list (`InvidiousApiClient.addGossipedInstance`, no host validation, `:68-72`). The app then trusts that host for video metadata and stream URLs. Includes `http://192.168.x.x`/internal hosts (SSRF to LAN when Tor is off). Fix: signed allowlist, https-only, or drop gossip for this entirely.

### 1.10 [Low] DM details (verified fine unless noted)
- DM sender auth is via the stored X25519 key of the claimed sender (`DmPacketHandler.kt:43-45`); a spoofer without that private key cannot produce valid ciphertext. Verified OK.
- Group DMs store plaintext in `ciphertext` (`:110`) - at rest in Room, see 1.1 for why that matters.
- `ChatMessage` insert is `REPLACE` by `msgPay.id`; a trusted peer who learns a message id can overwrite it (Low).

---

## 2. OTA update path

Files: `util/UpdateChecker.kt`, `util/UpdateManager.kt`, `util/Constants.kt:32`.

Claim in README/commit: "OTA now verifies the published SHA-256 and refuses on mismatch". Verified true for the comparison itself (`UpdateManager.kt:173-190`, constant-time compare, file deleted, installer not launched, streaming digest, refuses when no digest unless `allowUnverified`; no UI path passes `allowUnverified`, grep confirms).

### 2.1 [OPEN][High] The checksum is fetched from the same channel as the APK, and nothing authenticates either
- Primary: `https://noslop.me/content.json` supplies both `hero.apkUrl` and `hero.apkSha256` (`UpdateChecker.kt:116-124`). Whoever controls that JSON controls both.
- Fallback: GitHub release `.sha256` asset on the same release as the APK, or the first 64-hex string in the release body (`:143-153`), or `<apkUrl>.sha256` on the same host (`:166-168`). Anyone with release-write access can change the asset and the hash together.
- `apkUrl` is not pinned to a host or prefix. A tampered `content.json` can point at any HTTPS host.
- No detached signature, no pinned signing certificate digest in the app.
Scenario: noslop.me or its CDN account compromised, or an attacker who can publish a GitHub release asset. Result is an attacker-controlled APK is fetched with a matching hash. Mitigating fact: Android refuses to install an update signed by a different key than the installed app, and refuses version-code downgrade for non-debuggable apps, so the realistic impact is a forced/installed app signed with the real key only, i.e. the attacker needs the signing key too, unless the user has uninstalled the real app or installs the debug variant side-by-side (different applicationId `.debug`, not affected). This is why this is High rather than Critical. It still makes the "SHA-256 verified" message misleading and enables targeted DoS via bogus updates.
Fix: embed an Ed25519 release public key in the app, publish a signature over (versionCode, sha256, size) and verify before install; pin allowed download hosts; verify the APK's signing cert fingerprint with `PackageManager.getPackageArchiveInfo(..., GET_SIGNING_CERTIFICATES)` against the running app's before launching the installer.

### 2.2 [OPEN][Medium] Downgrade / version confusion
`isNewer` (`UpdateChecker.kt:256-269`) compares a version *string extracted from the URL* (`extractVersion`, `:243-248`), not from the APK. Nothing compares the APK's own `versionCode`/`versionName` to the running app before handing over. An attacker-influenced URL such as `.../v9.9.9/old.apk` plus a matching hash makes the app present an "update" that is actually an older release. Android's installer should reject lower versionCode, so this is limited to nuisance/prompt-spam, but do the check in-app. Suffix comparison (`remoteSuffix > localSuffix`, `:268`) is lexicographic (`"rc10" < "rc2"`).

### 2.3 [Low] Other
- APK stored in `getExternalFilesDir(DOWNLOADS)` (`UpdateManager.kt:69`, FileProvider path `file_paths.xml:4`). On API < 30 other apps with storage permission can swap the file between hash and install (small TOCTOU). Move to `cacheDir` (FileProvider already has a `cache-path`) or re-hash immediately before `launchInstaller`.
- `version` flows into a file name (`:68`) from remote JSON; a `/` makes the open fail. Sanitize.
- `force=true` skips only the install-permission pre-check (`:48`), not the checksum.
- Cached `UpdateInfo` (including URL and hash) is stored in Room `app_settings` and trusted by `loadCachedState` without revalidation.

---

## 3. Media proxy (`mesh/MediaProxyService.kt`)

Verified fixed ([FIXED]):
- Loopback only: `ServerSocket(port, 100, 127.0.0.1)` at `:56`.
- Per-session 128-bit token, constant-time compare, 404 on mismatch (`:27-43,124-128`). Token is regenerated every process start.
- `onion` param must match `^[a-z2-7]{56}\.onion$` (`:34,136-140`). Not an open proxy for arbitrary hosts, and no path-controlled upstream URL: the only upstream is the mesh via `MediaManager.startDownload`.

Residual:
- [Medium] `id` is not validated (`:111-115,130`). `MediaManager.getLocalFile(mediaId)` -> `findLocalFile` has the traversal from 1.1. The token gate stops other apps, but the app itself builds proxy URLs from mesh-controlled `media_id` (`noslop://<onion>/<id>` in `PostPacketHandler.kt:178`), so a hostile post can make the player stream an arbitrary private file into ExoPlayer/Coil. Not exfiltrating by itself, but it hits the same bug. Same fix as 1.1; also URL-decode and validate `id` here.
- [Medium] Port squatting: fixed ports (release 8080, debug 8081, `build.gradle.kts:100,119`). If another app binds 127.0.0.1:8080 first, `start()` fails (`:64-67`) and all ExoPlayer URLs, which carry the session token, go to the squatter. Pick a random free port at start and put it in the URL; verify ownership of the socket.
- [Low] `readHttpHeaders` (`:304-318`) reads unbounded header data per connection with no timeout (local DoS). `Content-Type` is taken from remote `mimeType` and written unescaped into the response header (`:157,196`): CR/LF in `mime_type` splits the response into the local player. Validate to `type/subtype`.
- [Low] `Cache-Control: public, max-age=3600` on a token URL is harmless but unnecessary.

---

## 4. Tor control channel and clearnet leaks

### 4.1 [OPEN][High] TCP 9051 control port still open and unauthenticated
`TorControlChannel.kt:112` (`MODE = Mode.AUTO`), `:194-201` writes both `ControlSocket` and `ControlPort 9051`; `TorService.kt:524-530` still writes `CookieAuthentication 0`. So the pre-hardening hole is intact: any installed app with INTERNET can connect to 127.0.0.1:9051 (release) / 9053 (debug), send bare `AUTHENTICATE`, and use `GETINFO circuit-status`, `GETINFO onions/detached` (links the device to its onion address), `SETCONF`, `SIGNAL`, `ADD_ONION`. Gabor states this honestly (PRIVACY_AND_SECURITY_PROPOSAL.md:42, status PARTIAL); the commit message line "Tor control access centralised... pending one diagnostic run" is accurate; listing it under "Security" fixes is not.
Additional consequences:
- [High] `registerHiddenService` sends `ADD_ONION ED25519-V3:<expanded private scalar>` for the persistent identity (`TorService.kt:775-790`) over whichever channel `open()` returns. In AUTO, `open()` tries the unix socket and then TCP (`TorControlChannel.kt:306-321`). A hostile app that binds 9051 before Tor does (Tor's bind then fails, or a race at boot) is handed the identity's Tor secret. There is no check that the peer on 9051 is our tor.
- [Medium] `SocksPort 9050` is likewise reachable by any local app: free use of the user's Tor circuits, and a way to correlate timing with the user's own traffic.
Fix: ship `UNIX_ONLY` once `transport=unix:` is confirmed in a log; as an interim, make AUTO verify tor identity (e.g. `GETINFO version` then a nonce-based `SETEVENTS`/hidden-service round trip) before sending any key, or send `ADD_ONION` only over the unix socket and fail closed. Also add `SocksPort ... IsolateClientAddr IsolateSOCKSAuth` and `SocksPolicy accept 127.0.0.1` is not enough on Android (shared loopback); consider an auth-protected SOCKS (user:pass per app run) if tor-android allows it.

### 4.2 [OPEN][High] Un-gated WebView bypasses Tor
`ui/MediaComponents.kt:706-709`: `ArticleWebViewDialog` creates a plain `WebView` with `javaScriptEnabled = true` and `loadUrl(url)`. There is no `ProxyController` use anywhere in the tree (grep `ProxyController|PROXY_OVERRIDE` is empty, though `androidx.webkit` is a dependency), no `useTorForClearnet` gate, and no navigation restriction. `url` is the article URL, which for mesh posts comes from the unsigned `clearnet_url` field (1.3). Scenario: a relay or author posts a signed post with `clearnet_url=https://tracker.example/x`, user taps "Read Full Article", the WebView connects directly with the real IP, user agent, and JS fingerprinting, defeating the Tor design. The sibling embed WebView in `VideoPlayer.kt:278-281` is correctly blocked when Tor routing is on (verified), and its `shouldOverrideUrlLoading` limits hosts (`:1507-1527`), but it sets `MIXED_CONTENT_ALWAYS_ALLOW` (`:1480`) and exposes a JS bridge (`NoSlopJS`, `:1494-1503`) that only writes playback position (low impact).
The "Open in Browser" button (`MediaComponents.kt:690-697`) hands the URL to the system browser, also clearnet and also unconditional.
Fix: when `useTorForClearnet`, either refuse, show a confirmation that says clearly "this will use your real IP", or use `ProxyController.setProxyOverride` with `socks5://127.0.0.1:<port>` plus `WebViewFeature.PROXY_OVERRIDE` check and disable JS by default.

### 4.3 Other leak checks
- [FIXED/verified] `torClient` uses `Proxy.SOCKS` (no local DNS resolution) and `torGuardInterceptor` blocks when Tor is not READY (`HttpClientProvider.kt:191-202`, `:209-218`). `activeMediaClient` has no direct fallback. Coil is pointed at `activeClearnetClient` (`NoSlopApp.kt`), and the three per-screen GIF loaders use it too.
- [Medium] `InvidiousApiClient.probeClientDirect` (`feeds/api/InvidiousApiClient.kt:32-38`) is a direct client with system+DoH DNS; it is only selected when `useTorForClearnet=false`, so by design. Fine as long as nothing else flips the flag. The DoH bootstrap (`HttpClientProvider.kt:38-45`) is also direct and leaks DNS names to 1.1.1.1 and 8.8.8.8 in non-Tor mode (by design but undisclosed in UI copy).
- [Medium] `NoSlopRepository.invokeHubApi` (`:162`) and the QR flows in `NoSlopViewModel.kt:2337,2397,2426` use `Proxy.NO_PROXY` for private-LAN hub addresses (intended). With the new network_security_config these cleartext LAN calls are now blocked (the config says so); functionality, not a leak. The private-range test is string-prefix based (`startsWith("10.")`), so `hub_deployment_status` content decides what counts as LAN; an `Active at 10.attacker.example` string would pass, but that value is local-only.
- [Low] `mvp/` code and the hub path are out of scope here.

---

## 5. Crypto / identity / backup

### 5.1 [OPEN][Medium] Fallback "encryption" key is not secret
`data/IdentityRepository.kt:46-53`: AES key = `SHA-256("NoSlopSecureSalt_" + ANDROID_ID)`. ANDROID_ID is readable by adb/root and by anyone holding a filesystem image (it lives in `/data/system/users/0/settings_secure.xml`), the constant is in the open-source tree. This is obfuscation. Specific problems:
- `secureFallbackWrite` swallows any exception and writes the key in plaintext (`:64`); `secureFallbackRead` swallows any exception and returns the stored string (`:81`). Both fail open and silently.
- Fallback triggers on *any* exception from `EncryptedSharedPreferences.create` (`:40`), including transient Keystore errors. Next launch may succeed and read the other file, so the user's identity "disappears" (files are `noslop_identity_secure` vs `noslop_identity_fallback`). This is data-loss and a downgrade-to-weak-storage vector.
- The fix claim in the commit ("Burnable private keys encrypted in fallback mode") is verified ([FIXED]) at `:252-253,271-272`.
Fix: use a Keystore-wrapped key even in fallback (StrongBox/TEE where available), or require a user passphrase (Argon2id) for the fallback store; fail closed on write; do not silently re-route to a different file.

### 5.2 [FIXED] Unlock lockout in fallback mode
`IdentityRepository.kt:184-201` now decrypts before comparing. Verified. [Low] comparison is `==` on strings (not constant-time); irrelevant locally. [Low] "lock" is only a Room flag (`session_locked`), keys stay loaded and the mesh keeps running; do not describe it as encryption-at-lock.

### 5.3 [Medium] Backup KDF is weak for the threat model; legacy CBC path unauthenticated
- `MnemonicGenerator.deriveSeed` (`:256-262`): PBKDF2-HMAC-SHA512, 2048 iterations, fixed salt `"mnemonicnoslop"`. Entropy of the 12-from-2053-word phrase is ~132 bits (the file's own header says so), so brute force is infeasible and the weak KDF is acceptable *only because* the secret is a generated phrase. If a user can ever choose their own phrase (check UI) or a short passphrase is accepted, it is trivially crackable. No checksum word, so typos silently fail.
- `BackupManager.importData` still accepts AES-CBC archives with no MAC (`:216-220`): malleable, and a PKCS#5 padding failure is distinguishable from a corrupt zip. An attacker who holds a backup cannot forge without the key, so this is Medium/Low; remove the CBC path after a migration window.
- Nonce reuse: GCM export uses a fresh 12-byte `SecureRandom` IV per file with a key reused across backups (`:158-160`). Birthday bound ~2^32 backups; not a practical issue. DM nonces: random 96-bit under a static key per pair (`CryptoService.kt:263`), same bound; no AAD, no sender/receiver binding, no forward secrecy (documented as deferred).
- [FIXED] Zip-slip: `isSafeEntryName` + canonical `isInside` checks on media and `api_keys/` entries (`BackupManager.kt:263-294,347-363`). Verified. The fixed named entries (`database.db`, `preferences*.xml`) are fixed paths. One observation: `api_keys/<name>` may name *any* file in `shared_prefs/` (e.g. `noslop_identity_secure.xml`), so a crafted (key-holder-made) archive can overwrite other prefs. Requires the backup key, so Low. Restrict to the two known file names.
- [FIXED] Streaming both ways and tag-before-unzip ordering: verified (`:224-241`).
- [UNVERIFIED] The Room DB is restored as a plain file over the live DB; the app says restart required. No integrity check that `database.db` is a valid Room schema; a mismatched DB could crash at start (availability).

### 5.4 [Medium] "Identity recovery from Word Cloud" is not implemented
`BackupManager.kt:303-309` tells the UI the identity "must be re-derived from the Word Cloud mnemonic" after a cross-device restore. In code the mnemonic is *only* used as the backup password: `deriveSeed` is called from `BackupManager` alone (grep), and `CryptoService.generateIdentity` uses random keys (`:107-117`), not the mnemonic. After a cross-device restore the Keystore-sealed private keys are gone and cannot be re-derived. The README sentence "your identity is backed up by a 12-word mnemonic" and the BackupManager comment are therefore wrong. Either derive Ed25519/X25519 from the mnemonic seed (breaking for existing users, as the header notes) or tell users plainly that a cross-device restore creates a new identity and loses the onion address.

### 5.5 Other crypto observations
- [Low] `CryptoService.getEd25519PrivateKeyParams/PublicKeyParams` fall back to "take the last 32 bytes" on any parse failure (`:71-73,84-86`); malformed keys are accepted silently as something. `verify` still fails closed on bad signature or length, so not exploitable, but it hides data-corruption bugs.
- [Low] `sign()` returns `""` on error (`:223`) and callers may broadcast packets with empty signatures that peers will reject; make it throw.
- [Info] Ed25519 via BC/lazysodium, ChaCha20-Poly1305 via BC, SHA3-256 of raw X25519 output as KDF (no context/salt/info). Acceptable but non-standard; use HKDF with both public keys in `info`.
- `deriveOnionAddress` pads the base32 string with `a` to 56 chars (`:202`), which can never trigger for a 35-byte payload; harmless.

---

## 6. Secrets in the repo

All findings are in files tracked by git. Values truncated.

| Severity | Location | What |
|---|---|---|
| Medium | `app/build.gradle.kts:41` | Default for `NOSLOP_PROXY_SECRET` is the hardcoded string `NoSlopRo...26` (15 chars). Any clean clone, and any CI without the property, ships it. `BuildConfig.PROXY_SECRET` is then an HMAC key and (default `PROXY_SEND_LEGACY_SECRET=true`, `:46-49`) is also sent raw as `X-Proxy-Secret` (`YouTubeInternalClient.kt:143`, `RedditApiClient.kt:85`, `JamendoApiClient.kt:40`). |
| Medium | `tests/test_yt.sh:3` | Same secret in an `X-Proxy-Secret` header. Same line 6 contains a Google API key `AIzaSyA8...M39w`. |
| Low | `tests/test_youtube_proxy.py:5` | Placeholder-looking `NOSLOP_SUPER...` value; confirm it is not the live secret. |
| Low | `app/.../feeds/api/YouTubeInternalClient.kt:28` | `API_KEY = "AIzaSyA8...M39w"`. This is the well-known public InnerTube web client key (it is also in test_yt.sh), not a private credential. |
| Low | `docs/PRIVACY_AND_SECURITY_PROPOSAL.md:84,96` | Quotes the full secret in prose. |
| Medium | git history | The secret appears in history since at least commit 62209db (`git log -S`); removing it from HEAD does not remove it. |

Notes:
- The commit message "Proxy secret moved to a Gradle property" and the Proposal's own caveat ("not closed") disagree; the second is accurate. The shipped *release* build can be clean only if the maintainer sets `NOSLOP_PROXY_SECRET`; nothing enforces it. Add a Gradle guard that fails `assembleRelease` when the property is absent, and remove the string literal.
- A key compiled into a public APK is not secret (Gabor already says this). Treat the Worker as unauthenticated; rotate the value anyway, since it has been public.
- No private keys, keystores, or `.env` files are tracked (`git ls-files | grep` for jks/keystore/pem/p12/.env/local.properties is empty; `local.properties` is git-ignored). The earlier 41 MB logcat is gone from HEAD but remains in history (ee2cce5 removed it); if it contained onion addresses or pubkeys, consider history rewrite.
- Repo hygiene: `fix.py`, `get-git.sh`, `test_bc.kts`-style scratch files at root/tests remain tracked (`fix.py` is a doc-writing script). Not a vulnerability.
- mvp/ was grepped for `PROXY_SECRET` and the secret prefix: no hits. Test fixtures in `mvp/.../TorControlTest.kt:50` use `password = "s3cret"` (test only).

---

## 7. Manifest and network security config

`AndroidManifest.xml`
- [FIXED/OK] Only `MainActivity` is exported (launcher only, no browsable/VIEW intent filters, no deep links). `NoSlopForegroundService`, `org.torproject.jni.TorService`, `androidx.startup`, and `FileProvider` are `exported=false`. No exported receivers or providers. `allowBackup="false"` (`:34`). The `backup_rules.xml` and `data_extraction_rules.xml` resources are unreferenced templates (harmless; if someone later adds `android:dataExtractionRules`, nothing is excluded, so remove them or fill them in).
- [Low] `REQUEST_INSTALL_PACKAGES` plus the OTA path make this an installer app; see section 2. If you ever move to F-Droid/Play, review policy exposure.
- [Low] `RECORD_AUDIO`, `CAMERA` requested up front; `FOREGROUND_SERVICE_SPECIAL_USE` for two services. Appropriate for features; ensure runtime prompts only on use.
- [Low] No `android:usesCleartextTraffic` attribute, relying on the network config. No `android:debuggable` in manifest (debug build sets it). `largeHeap="true"` raises the DoS ceiling in 1.5.
- [Info] `FileProvider` path `apk_updates` maps the whole external `Download/` dir; narrow it to the single file.

`network_security_config.xml`
- [FIXED] `base-config` is `cleartextTrafficPermitted="false"` with system trust anchors only; user CAs removed (verified). Cleartext allowed for `onion`, `localhost`, `127.0.0.1` (`includeSubdomains` on `onion` is correct).
- [Medium] No certificate pinning. The OTA, `noslop.me`, GitHub API, and proxy Worker are trusted via the full system CA set. A pin set for `noslop.me` and the proxy host would meaningfully harden section 2 and 6 (with an operational plan for rotation).
- [Info] Android's NSC does not apply to Tor-routed SOCKS target resolution; the `.onion` cleartext entry is only needed for in-app HTTP clients that hit onion hosts (Hub).
- Side effect: LAN hub (`http://192.168.x.x:8080`) now fails; Hub fast-path code in `NoSlopRepository.kt:150-170` and `NoSlopViewModel.kt:2337-2426` is dead for LAN addresses.

---

## 8. Hub deployment (outside the numbered scope, but severe)

### [OPEN][High] SSH deploy auto-accepts any host key, then sends identity secrets
`net/SshDeployer.kt:48-58`: `promptYesNo` returns true unconditionally ("Auto-accepting for deployment..."), with `StrictHostKeyChecking=ask` and a known_hosts file in `java.io.tmpdir`. Then `:103-115` sends `identity.privateKeyB64` and `encPrivateKeyB64`, and `:143-146` passes the sudo password (base64, trivially reversible) to the remote host. Scenario: user deploys to a LAN or VPS IP; an on-path attacker (or wrong IP) terminates SSH, receives the user's main Ed25519/X25519 private keys and root password. Fix: show the fingerprint and require explicit confirmation (or pin via QR/out-of-band), never auto-accept; provision the hub with a *separate* hub identity rather than the user's main keys; use SSH keys instead of password where possible.

---

## 9. Claims vs code (README / PRIVACY_AND_SECURITY_PROPOSAL.md / commit message)

| Claim | Reality | Verdict |
|---|---|---|
| "Mesh frames capped at 4MB; raw frames no longer logged" | Cap present and raw-frame logging removed (`MeshTransport.kt:89-117`). Slow-connection DoS remains (1.5). | True, incomplete |
| "Media proxy requires a per-session token; onion param validated" | True (section 3). `id` unvalidated. | True, incomplete |
| "OTA now verifies the published SHA-256" | Comparison is real; the hash is not independent of the APK channel; no signature (2.1). | True but gives false confidence; the code header says so honestly |
| "Proxy secret moved to a Gradle property" | Default literal remains in `build.gradle.kts:41`, `tests/`, `docs/`, history. | Misleading |
| "Tor control access centralised... unix socket preferred" | TCP 9051 still declared and unauthenticated (`Mode.AUTO`). | Accurate in the Proposal (PARTIAL); commit message lists it under fixes |
| "network_security_config: system trust anchors only, cleartext scoped to .onion and loopback" | True. | Verified |
| "Fix silent permanent lockout in unlock() fallback mode" | True. | Verified |
| "Burnable private keys encrypted in fallback mode" | True, but the fallback key is derivable (5.1). | Verified, weak |
| "Backup... zip-slip guard" | True (5.3). | Verified |
| "Mesh traffic always goes over Tor - there is no clearnet path" (README:22,106) | True for `MeshTransport`. False for app-level: `ArticleWebViewDialog`, "Open in Browser", and system browser links are direct (4.2); SSH/Hub LAN calls are direct by design. | Partly false |
| "Every mesh broadcast is signed" (README:68) | Per payload, for most types; not envelope, and key fields (1.3) are outside the signatures. Media and sync control packets are unsigned. | Overstated |
| "Cryptographically signed posts... receivers reject anything whose signature doesn't reconstruct" | True for the signed fields only; replay accepted (1.4). | Overstated |
| "Your identity is backed up by a 12-word mnemonic" (README:99) | Mnemonic is only a backup password; identity keys are random and cannot be re-derived (5.4). | False |
| "Group-chat family signed" | `GROUP_UPDATE` verifies via `resolveUpdateSigner` (candidate-key signature loop, `HandshakePacketHandler.kt:554`); `GROUP_QUERY` is unsigned; membership enforcement exists. | Mostly true |
| "MeshFirewall (thread-safe)" | Only in `mvp/`, Mutex-guarded. Android `GossipService` has the races in 1.7. | Not applicable to app/ |

---

## 10. Suggested order of work

1. Validate `mediaId` at the wire boundary and in `findLocalFile`; stop trusting `origin_onion` for replies; do not forward `MEDIA_REQUEST` (1.1). Ship as a hotfix.
2. Move Tor control to `UNIX_ONLY` after one diagnostic run, or fail closed on `ADD_ONION` unless the unix socket is used (4.1).
3. Gate/proxy the article WebView and the browser hand-off (4.2).
4. Authenticate the envelope and sign the missing fields; add media hashes and freshness windows; change post insert to ignore/tombstone (1.2-1.4).
5. Add release signature verification and host pinning to OTA (2.1); compare APK versionCode in-app (2.2).
6. Fix SSH host-key handling and stop sending the main identity to the hub (8).
7. Remove the default secret literal, rotate the proxy secret, purge docs/tests (6).
8. Harden the fallback key store and decide the truth about mnemonic recovery (5.1, 5.4).
9. GossipService concurrency/logic fixes: lock the cleaner, fix flush-vs-dedup, clamp hops (1.6-1.8).
10. Medium/Low items: slow-connection deadline, proxy port selection, CBC removal, pins.

Could not verify (needs a device or the Hub/Worker side): exact `..` depth needed on external-storage layouts for 1.1; whether tor-android honours a `ControlSocket` in this torrc (the reason AUTO exists); whether the Cloudflare Worker accepts HMAC-only requests; Worker-side behaviour of the shipped secret; whether any UI lets a user choose a weak backup phrase.


---
## Status update (same day)

**Finding 1 (remote file read via `media_id`): fixed on this branch.**
`util/MediaIds.kt` now validates every media id (single plain path component, no separators/NUL/`.`/`..`, <=255 chars) and `resolveInside()` also checks the canonical path stays in the media dir (symlink-safe). Applied at every id-to-File sink: `findLocalFile`, `getLocalFile`, part-file creation/resume, `finishDownload` (previously an arbitrary file *write* via a peer-supplied `metadata.id`), `startDownload`, `handleMediaRequest`, and `GossipService.handleRelayRequest`.
`MediaIdsTest` (4 tests) passes in isolation on a JVM. The edits to `MediaManager.kt`/`GossipService.kt` could not be compiled here (no Android SDK), so CI is their first compile.
Not changed: `MEDIA_*` packets still bypass the trust firewall and rate limiter, and replies still go to the attacker-supplied `origin_onion`. That is a behaviour decision (relay for untrusted peers), not a bug fix.
