# Architecture Decision Records (ADRs)

Append-only. Each ADR records a binding choice and *why*, so it isn't re-litigated. Format: Status · Context · Decision · Consequences.

---

## ADR-001 — Use Kotlin Multiplatform + Compose Multiplatform as the cross-platform stack
- **Status:** Accepted (2026-06-16)
- **Context:** App is AI-built native Android (~19.5k LOC). Goal is iOS-first cross-platform, optimized for *AI-assisted maintainability*. Candidates: KMP+Compose MP, Rust core + native UI, Flutter, React Native, .NET MAUI.
- **Decision:** KMP + Compose Multiplatform. It uniquely maximizes the two properties that matter most for AI maintenance: (1) one language for logic *and* UI across all targets (no FFI glue boundaries), and (2) a strong typed compiler as a guardrail. It also keeps the most existing code viable.
- **Consequences:** Tor/secure-storage/media/camera become thin `expect`/`actual` adapters written per platform. Compose-on-iOS maturity is an accepted, monitored risk (SwiftUI escape hatch available). See `STRATEGY.md`.

## ADR-002 — iOS is a "leaf" node; an always-on "Home HUB" is required
- **Status:** Accepted (2026-06-16)
- **Context:** iOS suspends apps and closes sockets shortly after backgrounding; a reliable Tor hidden service / inbound listener is not possible in the background. This is an OS limit, independent of language.
- **Decision:** iOS connects *outbound* to an always-on Home HUB (a desktop/server build) that holds its hidden service and relays inbound traffic. The desktop build (Phase 3) is therefore part of making iOS viable, not optional.
- **Consequences:** Mesh design must support leaf↔HUB relaying. Desktop is prioritized right after iOS. Pure-mobile (no HUB) iOS operation is degraded by design.

## ADR-003 — Fork-based workflow; merge upstream via PR when Gabor approves
- **Status:** Accepted (2026-06-16, updated same day)
- **Context:** Authenticated GitHub account `kufton` has **READ-only** permission on `gaborkukucska/NoSlop`. Owner (Gabor) is actively committing to `main` and is hands-off on the migration.
- **Decision:** Use the standard fork → PR flow. Forked to **`kufton/NoSlop`**. Remotes: `origin` = the fork (`git@github.com:kufton/NoSlop.git`, push), `upstream` = Gabor's repo (fetch, for syncing). Work pushes to the fork; when Gabor is happy, open a PR from `kufton:<branch>` → `gaborkukucska:main`. **Gabor performs the merge** (only he has write on his repo) — nothing lands without his approval.
- **Consequences:** Work is now backed up to the fork. Must periodically `git fetch upstream && rebase`/merge to stay current with Gabor's active `main`. PR can be opened as a draft early for visibility.

## ADR-004 — Phase 0 (decompose + test) before any platform work
- **Status:** Accepted (2026-06-16)
- **Context:** Monolith files (up to 1,474 lines) are the biggest obstacle to AI-maintainability and safe refactoring. The crypto/protocol core is AI-written and unverified.
- **Decision:** No KMP conversion or iOS code until files are decomposed (~300-line rule) and the crypto/wire-protocol core is locked behind golden-vector tests. Tests are written *before* refactoring so equivalence is provable.
- **Consequences:** Slower start, but every later phase is safer and AI can work on small, tested units. Tests double as the conformance suite for an optional future Rust/Arti port (Phase 5).

## ADR-006 — Ship the migration as small, phase-scoped PRs (not one mega-PR)
- **Status:** Accepted (2026-06-16)
- **Context:** Gabor's `main` is moving (active development). A single 19k-line refactor PR would be near-impossible to review and would constantly conflict with his changes.
- **Decision:** Open small, self-contained PRs scoped to a stage/unit (e.g. "Phase 0: golden-vector tests", "Phase 0: split NoSlopRepository"). Each is behavior-preserving and independently reviewable/mergeable. Keep the branch rebased on `upstream/main`.
- **Consequences:** More PRs, but each is digestible and low-conflict. The migration docs can land first as their own PR so Gabor has the plan before the code arrives.

## ADR-005 — The JSON wire protocol is the immutable interop contract
- **Status:** Accepted (2026-06-16)
- **Context:** Mesh is signed JSON over TCP/Tor. Existing Android nodes are already on this network.
- **Decision:** The wire format and crypto scheme are not changed without an ADR + passing conformance tests. New clients (iOS, desktop, a future Rust HUB) must interoperate with existing Android nodes.
- **Consequences:** Stack/language choices are reversible at the component level; the network is never broken by a refactor. This is what makes ADR-001 low-risk and Phase 5 possible.

## ADR-007 — Golden-vector test strategy: independent reference + a pure-JVM / Robolectric split
- **Status:** Accepted (2026-06-16)
- **Context:** Stage 0.2 locks the crypto + wire-protocol core before refactoring (ADR-004/005). Two frictions surfaced: (1) parts of `CryptoService`/`MnemonicGenerator` call Android APIs (`android.util.Base64`, `android.os.Build`, and `Logger` → `android.util.Log`) that don't exist in a plain JVM unit test; (2) "golden" values are only trustworthy if they come from outside the code under test.
- **Decision:**
  1. **Independent reference values.** Expected tripcode/onion/seed vectors are computed by a second implementation (Python `hashlib`: SHA3-256 + the same custom Base32, and `pbkdf2_hmac`), then pinned in Kotlin. This is also the cross-language conformance vector a future non-Kotlin client must satisfy (ADR-005).
  2. **Split tests by Android coupling.** Pure functions (`deriveTripcode`, `deriveOnionAddress`, `MnemonicGenerator.deriveSeed`, all Gson wire round-trips, and the `GossipService` TTL/dedup/rate-limit pipeline) run as fast plain-JUnit tests. Functions that genuinely need framework APIs (`sign`/`verify`, `encryptDM`/`decryptDM`, `generateIdentity`, `deriveSeedB64`) run under **Robolectric** pinned to `@Config(sdk=[34])` so the modern (API 33+, JDK-default Ed25519) code path is exercised.
  3. **`unitTests.isReturnDefaultValues = true`** so incidental `android.util.Log` calls from `Logger` no-op instead of throwing "not mocked", letting core logic be tested without dragging Robolectric into every suite.
- **Consequences:** The suite is fast where it can be and faithful where it must be. The Android coupling these tests had to work around is precisely the surface Phase 1 must move behind `expect`/`actual` (`Base64`, `Build`, logging) — the test split is an early, concrete inventory of that work. First-run Robolectric downloads an `android-all` jar (network needed once).

## ADR-008 — First iOS deliverable is a scoped MVP: identity + clearnet feed reader (no mesh)
- **Status:** Accepted (2026-06-16)
- **Context:** Owner set a concrete goal — "an iOS MVP I can test on my iPhone." Build env is ready (Xcode 26.5, Swift 6.3, CocoaPods). The repo is still a pure single-module Android app; no KMP scaffolding exists. ADR-002 establishes that mesh/Tor on iOS needs an always-on Home HUB (a separate sub-project), so it is **out of scope** for a first runnable MVP.
- **Decision:** The first iOS target is a minimal **Compose Multiplatform** app doing exactly two things: (1) **generate/show a real cryptographic identity** (Ed25519 keypair → tripcode + Tor-v3 onion), and (2) **browse the clearnet feed** (HTTP-fetched). Decisions agreed with the owner:
  1. **Scope:** identity + feed reader only. No mesh, DMs, Tor, or media transfer in the MVP.
  2. **Stack:** KMP + Compose Multiplatform (per ADR-001) — one shared core + one Compose UI for iOS & Android. Targets: `androidTarget`, `iosArm64` (device), `iosSimulatorArm64` (Apple-silicon sim).
  3. **Provisioning:** free personal Apple ID — Xcode sideload to the physical iPhone (7-day expiry, re-install as needed). No paid account required for the MVP.
- **Consequences:** This starts Phase 1, scoped. The golden-tested derivations (`deriveTripcode`/`deriveOnionAddress` — pure SHA3-256 + Base32) port directly into `commonMain` and are pinned in `commonTest` against the SAME golden vectors (ADR-007) — cross-platform conformance for free. Ed25519 keypair generation and HTTP become `expect`/`actual` seams (JVM/Android: BouncyCastle + OkHttp; iOS: CryptoKit + Ktor Darwin). The existing Android monolith keeps running untouched; the MVP is the cross-platform seed we port verified pieces into. Detailed build/run steps live in `IOS_MVP_PLAN.md`.

## ADR-009 — Tor layer is reached through a SOCKS5 proxy seam; daemon/onion are separate, platform-specific steps
- **Status:** Accepted (2026-06-17)
- **Context:** Phase 1 step 8 has a real iOS leaf gossiping to a real desktop HUB over **plain TCP**. The privacy story (ADR-002) needs that link to run over Tor: the HUB exposes a v3 **onion hidden service**; the leaf dials it through Tor's **SOCKS5 proxy** (Tor resolves the `.onion` and tunnels). The Android app already does exactly this (`Proxy(SOCKS, 127.0.0.1:9050)` + `TorService` hidden service). Three sub-problems have very different cost/risk: the SOCKS5 *client* is pure protocol code; running a Tor *daemon* on desktop needs a bundled `tor` binary; Tor on *iOS* needs a native framework (Tor.framework/iCepa, or an Arti/Rust path).
- **Decision:** Decompose Tor into three independently-shippable pieces, behind the existing `Transport` seam:
  1. **SOCKS5 client dialing** *(buildable + unit-testable now, no Tor needed).* Add optional SOCKS5 (RFC 1928, CONNECT, domain ATYP for `.onion`) support to `SocketTransport.connect(host, port, proxy)`. Test against a mock SOCKS5 server in-process. This is the mechanism every later piece relies on; it's the part we build first.
  2. **Desktop HUB Tor daemon + onion registration** *(needs a bundled/installed `tor` binary + control-port wiring).* The HUB launches/locates Tor, registers an ephemeral v3 hidden service (ADD_ONION over the control port) pointing at its `SocketTransport.listen()` port, and prints the onion address. **Owner decision (2026-06-17): BUNDLE `tor` with the HUB** (ship per-OS binaries — zero user friction vs. requiring a system install). The control-port client (`TorControl.addOnion`) is built + tested (step 9c); remaining = vendor + spawn the binary, then verify a live onion.
  3. **iOS Tor.** iOS can't run `tor` as a plain binary. **Owner decision (2026-06-17): use Tor.framework / iCepa** (battle-tested CocoaPods/SwiftPM; fastest path to a working onion — Arti/Rust revisitable later). Integration = start Tor on launch, read its SOCKS port, feed `SocksProxy(127.0.0.1, torSocksPort)` + the `.onion` to `MeshClient.connect` (dialing side already done, steps 9a/9b). Done interactively (Xcode/CocoaPods + device + Tor bootstrap), not unattended.
- **Consequences:** The SOCKS5 client lands and is tested now, so the leaf can already dial *any* SOCKS5 proxy (incl. a system Tor) — proving the path end-to-end against a mock proxy. Plain-TCP and SOCKS/Tor coexist (the `proxy` arg is optional), so loopback/LAN demos keep working while Tor is added. Pieces 2 and 3 are gated on external dependencies and are flagged for the owner rather than guessed at.

## ADR-012 — mvp links prove their node id (link handshake), layered on the existing id line
- **Status:** Accepted (2026-11-24). Security finding F-08 of the 2026-11-23 sweep.
- **Context:** A `SocketTransport` link between two mvp nodes (leaf and hub, leaf and bridge) was labelled with whatever node id the peer wrote as its first line. Anyone who could reach a hub or bridge could claim any id, replace that id's live link, and on the bridge collect its queued DMs and re-point known Android peers with `DIAL_PEER`. Upstream's envelope signature (wire reference §1.1) does not close this: it authenticates the signer of a packet, the hub re-signs every packet it relays, and a hijacker does not need to send anything.
- **Decision:** Add a challenge-response to link-up without changing the first line. After `<nodeId>\n` each end sends `NOSLOP_LINK_V1 CHALLENGE <64 hex nonce>` and answers the peer's challenge with `NOSLOP_LINK_V1 PROOF <base64 signature>`, where the signature is Ed25519 by the node's identity key over `encodeForSigning("noslop-link-v1", peerNonce, ownNodeId, peerNodeId)`. A node with no identity key answers `NOSLOP_LINK_V1 DECLINE`. The control lines are plain text, not JSON: a node built before this parses each line after the id as a packet and skips what does not parse, so it never sees them, whereas a JSON packet of an unknown type would be flooded by an older hub. Policy is per transport (`requireLinkAuth`): hubs and bridges require proof; leaves accept an older hub that offers none. Only a proven newcomer may replace an existing link with the same id.
- **Compatibility:** The Android app and the Android wire protocol are untouched (Android peers use the handshake-less mode). A current leaf links to an older hub. **An older leaf does not link to a current hub or bridge** unless the operator sets `NOSLOP_ALLOW_LEGACY_LINKS=1`; that is the one break, and it is the point of the change, because accepting unproven leaves is the vulnerability.
- **Consequences:** A link id on a current hub or bridge is a proven key, so directed delivery, the bridge backlog and `DIAL_PEER` can rely on it. The exchange does not encrypt or bind the stream; protection against an on-path attacker still comes from Tor. Leaves remain open to an impostor hub that pretends to predate the handshake until `MeshClient` is switched to `requireLinkAuth = true`, which should happen once no older hubs remain. Details: TECHNICAL_REFERENCE.md §25.20, WIRE_PROTOCOL_REFERENCE.md §9.

## ADR-013 — Signed CREATOR_CARD record for creator discovery (discovery plan Phase 2)
- **Status:** Accepted for implementation (2026-11-24, Kaleb via supervisor: "choose the more secure
  option at each choice"). Open owner questions below are marked **[OPEN]** and do not block.
- **Context:** Creator discovery rides on `ANNOUNCE_DISCOVERABLE`: colon-joined signed strings in four
  accepted forms, no record type or domain separation, a 30-minute freshness window, no revision, and
  relays that must keep the author's envelope. Older forms leave the fund (payment) link, avatar and bio
  unsigned (TECHNICAL_REFERENCE §16.69). A cached announcement is useless after 30 minutes, so discovery
  cannot survive an outage (plan §3, §7), and a replay inside the window rolls profile fields back.
- **Decision:** add a new packet type `CREATOR_CARD` whose payload is a self-contained, creator-signed
  record:
  1. **Fields** (`CreatorCardPayload`): `v` (=1), `creator_pub`, `handle`, `onion_address`,
     `enc_public_key`, `is_creator`, `fund_link`, `avatar_b64`, `bio`, `mirror_policy`, `revision`,
     `issued_at`, `expires_at`, `signature`. Absent optional fields are sent as empty strings.
  2. **Signature:** Ed25519 by `creator_pub` over
     `encodeForSigning("noslop-creator-card-v1", v, creator_pub, handle, onion_address, enc_public_key,
     is_creator, fund_link, avatar_b64, bio, mirror_policy, revision, issued_at, expires_at)`.
     Length-prefixed and domain-separated; it covers **every field that is displayed or stored**.
  3. **Validation** (receiver, before anything is stored): `v == 1` (any other version is refused, no
     fallback); signature valid; onion derived from `creator_pub`; `issued_at` at most 10 minutes in the
     future; `expires_at` in the future and at most 7 days after `issued_at`; size bounds (handle 64,
     bio 1,000, fund link 512 chars and `https://` only, avatar 96 KiB base64, mirror policy one of
     `none`); a creator card names a creator, so `is_creator` must be true.
  4. **Replay / rollback:** `revision` is a strictly increasing number per creator (senders use
     `max(last + 1, issued_at)`). The receiver keeps the highest verified revision per creator and refuses
     anything lower. The same revision with different content is a conflict: the stored card is kept and
     the conflict is logged. Revisions are kept after a card expires, so an old card cannot come back.
  5. **No downgrade:** once a creator has a verified card, `ANNOUNCE_DISCOVERABLE` from that creator no
     longer changes anything about them. Payment links come **only** from a verified card:
     `ANNOUNCE_DISCOVERABLE` never sets or changes `fundMeLink` again, in any signed form. Links already
     stored from legacy announcements are backed up (`legacy_fund_link_<key>`) and cleared by
     `MIGRATION_20_21`, and links restored from a creator-identity archive are dropped. The official node's
     link is a constant in the app and stays. The newest card is authoritative: an empty `fund_link`
     clears the link.
  6. **Relay and sharing:** the card authenticates itself, so a relay re-stamps the envelope as itself
     (unlike `ANNOUNCE_DISCOVERABLE`, it is not in `preservesOriginalSender`). That lets a cached card be
     shared after the author's envelope would have gone stale; the card's own `expires_at` bounds it.
     Sharing onward follows the sprint-2 policy (`DiscoveryPolicy.mayShareOnward`: untrusted creators yes,
     trusted only with the per-creator opt-in). Cards get their own rate limit (20 per minute per sender),
     since one relay may pass on several.
  7. **Senders** emit `CREATOR_CARD` next to `ANNOUNCE_DISCOVERABLE` (manual broadcast and the creator
     presence heartbeat) during a compatibility window, so builds without this change still discover.
- **Compatibility:** additive. Older Android builds ignore the unknown type (and older relays forward it
  within the hop limit, as any unknown type). `mvp/` implements no creator discovery, so it has no
  `CREATOR_CARD` counterpart; if it ever does, it must implement this record exactly.
- **Consequences:** discovery survives outages for up to the card lifetime; payment links are always
  creator-signed; rollback is refused. Cost: one extra packet per manual announcement and at most one per 6 hours from the heartbeat
  (or on change), and a `creator_cards` table (schema v21). Code: `mesh/CreatorCard.kt`,
  `mesh/CreatorCardHandler.kt`; TECHNICAL_REFERENCE §16.72; WIRE_PROTOCOL_REFERENCE `CREATOR_CARD`.
- **[OPEN] owner questions:** (a) card lifetime: 7 days chosen as conservative, needs a measured value;
  (b) `mirror_policy` values beyond `none` (public permission vs named mirrors, plan §12.1);
  (c) when to stop sending `ANNOUNCE_DISCOVERABLE` and refuse it entirely; (d) creator key rotation and
  burnable-identity continuity (plan §12.7); (e) clearing legacy payment links hides every current
  creator's donation button until that creator runs a build that sends cards; chosen as the secure
  default, reversible from the `legacy_fund_link_` backups; (f) the card does not carry an avatar yet
  (senders omit it, as they already did in `ANNOUNCE_DISCOVERABLE`); an avatar hash plus fetch could come later.
