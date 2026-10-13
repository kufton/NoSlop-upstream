# Handoff for Gabor: open items from the October 2026 security review

Source: `docs/SECURITY_REVIEW_2026-10.md` (section numbers below point into it). Static read only, nothing
run on a device. Branch: `claude/ecstatic-dirac-3a1chq` = your hardening branch + `merge/upstream-2026-06-25`
(merged cleanly apart from `app/build.gradle.kts` and the deleted `MeshSocialRepository.kt`) + a media-id path
traversal fix. **None of this is in `main` yet.**

## Done on this branch
- [x] Remote file read/write via `media_id` (review 1.1): `util/MediaIds.kt`, applied at every id->File sink.
      `MediaIdsTest` passes standalone; `MediaManager.kt`/`GossipService.kt` edits are **uncompiled** (no Android
      SDK where this was done), so build before trusting.

## Needs you (Worker / wire protocol / device)
1. **Rotate the proxy secret** (review 6). It is in git history, so removing the line is not enough.
   Then drop the default from `app/build.gradle.kts:41`, `tests/test_yt.sh:3`,
   `docs/PRIVACY_AND_SECURITY_PROPOSAL.md:84,96`. Check `tests/test_youtube_proxy.py:5` is not the live value.
2. **Tor control port** (4.1): `TorControlChannel.kt:112` is still `Mode.AUTO`; `TorService.kt:524-530` writes
   `CookieAuthentication 0` and TCP 9051 stays open. The persistent identity key goes out in `ADD_ONION`
   (`TorService.kt:775-790`) over whichever channel opens first. Needs a device run to pick unix-socket only.
3. **Replay / resurrection** (1.4): `PostDao.insertPost` is `REPLACE` (`data/Daos.kt:132-133`) with no freshness
   window or existing-row check; dedup records ids before verification (`GossipService.kt:281-297`).
4. **Unsigned fields + spoofable envelope** (1.2, 1.3): `NetworkPacket.signature` is never produced/checked
   (`Packets.kt:171-178`); POST signs only `id|authorId|content|timestamp` (`PostPacketHandler.kt:143-147`);
   `ANNOUNCE_PEER` signs only `authorId|timestamp` so a relay can swap `onion_address`
   (`HandshakePacketHandler.kt:282-300`). Wire change, needs iOS/Android agreement (add a type tag too).
5. **OTA** (2.1, 2.2): hash and APK both come from `content.json` (`UpdateChecker.kt:116-124`); no signature,
   no versionCode compare (`UpdateChecker.kt:256-269`).
6. **Article WebView bypasses Tor** (4.2): `ui/MediaComponents.kt:706-709` (+ "Open in Browser" `:690-697`).
7. **Hub SSH deploy** (8): `net/SshDeployer.kt:48-58` auto-accepts any host key, then sends identity keys + sudo password.
8. **Decision:** `MEDIA_*` packets skip the trust firewall and rate limiter (`GossipService.kt:301-343`) and
   replies go to the sender-supplied `origin_onion` (`MediaManager.kt:785-786`). Intentional relay? If so, cap it.
9. **Decision:** ANNOUNCE_PEER hops were 3 in your `MeshSocialRepository.kt`, which upstream deleted as dead
   code. Confirm the live announce path uses the hop count you want.

## Smaller (review sections 1.5-1.9, 3, 5)
Hop clamp (1.6), gossip firewall races (1.7), undeliverable buffered messages (1.8), unsigned Invidious
instance gossip (1.9), media proxy `id`/port squatting (3), fallback-mode key is `SHA-256(salt+ANDROID_ID)`
(5.1), weak backup KDF (5.3), mnemonic does not recover identity but README says it does (5.4).

## Tooling
- No CI existed. Draft at `docs/ci/ci.yml.txt` (the bot token cannot push to `.github/workflows/`):
  `mkdir -p .github/workflows && git mv docs/ci/ci.yml.txt .github/workflows/ci.yml`.
  Jobs: `:app:testDebugUnitTest`, `:app:assembleDebug` with no signing props, `mvp` `jvmTest`. Unverified.
- `mvp/` has no `gradle-wrapper.jar` committed; `./gradlew` fails there.
- Merge order suggestion: this branch -> `main`, then the 06-20/06-22 merge branches are already contained in 06-25.
