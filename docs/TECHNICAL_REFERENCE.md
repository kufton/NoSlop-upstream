# NoSlop — Technical Reference

**Scope**: This document is a purely technical reference for the NoSlop
Android application as it exists in the codebase (`com.noslop.app`,
versionName `0.8.3-alpha`, Room schema version 21 — see §10, compileSdk 37.1,
targetSdk 36, minSdk 24). It is intended to complement — not replace — `README.md` and
`docs/PROJECT_STATUS.md`. Where this document and those files overlap, this
document goes deeper into implementation detail (file paths, function names,
data flow, constants).

**Wire protocol detail lives elsewhere**: §4 and §5 below cover mesh
networking and the packet envelope at a *mechanism* level (the gossip
pipeline, dispatch architecture, transport). For the full packet-type
catalog, every payload's JSON field shape, and all signed-string formats,
see [WIRE_PROTOCOL_REFERENCE.md](WIRE_PROTOCOL_REFERENCE.md) — that document
is the single source of truth for "what packet types exist and what's in
them," kept in sync with `Packets.kt` every time a new type ships. This
document's job is everything around that protocol: identity/crypto
derivation, Tor, the clearnet aggregator, media storage, build config.

---


## 1. System Overview

NoSlop is a single APK with three largely independent subsystems sharing one
Room database and one identity:

1. **Clearnet Aggregator** (`feeds/`) — fetches RSS/Atom feeds and public API
   content over a direct (non-Tor) `OkHttpClient`, stores results in
   `feed_items`/`feed_sources`, and renders them in a TikTok-style vertical
   feed.
2. **HAI-Net Mesh / Social Layer** (`mesh/`, `crypto/`, `tor/`) — a Tor-v3
   hidden-service-addressed gossip network for posts, comments, reactions,
   direct messages, and media, modeled on gChat's protocol and partially
   aligned with the `hainet-social` Rust crate's packet definitions.
3. **Clearnet-to-Mesh Bridge** — the glue layer that lets a clearnet feed item
   become a mesh `POST` anchor (via a deterministic SHA3-256-derived post ID),
   so likes/comments/reactions on aggregated content flow through the same
   gossip pipeline as native mesh posts.

All three sit on top of a shared `NoSlopRepository` (the single Room-backed
data access point) and a shared `IdentityRepository` (Ed25519/X25519 keypair,
mnemonic, onion address).

```
┌─────────────────────────────────────────────────────────────────┐
│ UI Layer (Jetpack Compose, tabs/*)                                  │
│  UnifiedFeedTab │ DMsTab │ SettingsTab │ ProfileScreen │ ContentPreferencesScreen  │
└───────────────────────────┬───────────────────────────────────────┘
                             │ NoSlopViewModel (StateFlow)
┌───────────────────────────▼───────────────────────────────────────┐
│ NoSlopRepository                                                    │
│  ├─ IdentityRepository (keys, mnemonic, onion, lock state)          │
│  ├─ MeshPacketHandler  (incoming packet dispatch)                   │
│  ├─ FeedDao / PostDao / PeerDao / MessageDao / CommentDao /         │
│  │   MeshVoteDao / CommentVoteDao (Room, v5)                       │
│  │   ReactionDao / AppSettingDao (Room, v5)                        │
│  └─ ApiKeyRepository (user-supplied API keys, EncryptedSharedPrefs) │
└──────┬─────────────────────────────┬───────────────────────────────┘
       │                              │
┌──────▼─────────────┐      ┌─────────▼──────────────────────────────┐
│ feeds/              │      │ mesh/ + crypto/ + tor/                  │
│  FeedParser          │      │  GossipService (TTL, dedup, firewall,   │
│  PublicApiService     │      │     rate limit, relay)                  │
│  SourceLibrary        │      │  MeshTransport (SOCKS5 TCP :9999)        │
│  api/*Client (10x)     │      │  MediaManager / MediaProxyService        │
│  -> clearnetClient     │      │  CryptoService (Ed25519/X25519/ChaCha20) │
│     (no proxy)          │      │  TorService (embedded tor-android)       │
└─────────────────────┘      │  -> torClient (SOCKS5 127.0.0.1:TOR_SOCKS_PORT) │
                              └─────────────────────────────────────────┘
```

---

## 2. Package Layout

```
com.noslop.app
├── MainActivity.kt              Activity host, navigation graph entry
├── NoSlopApp.kt                 Application subclass — singleton init order
├── crypto/
│   ├── CryptoService.kt         Identity keys, signing, DM encryption, onion derivation
│   └── MnemonicGenerator.kt      BIP39 12-word mnemonic (full 2048-word list per milestone 85)
├── data/
│   ├── ApiKeyRepository.kt       User API keys (EncryptedSharedPreferences)
│   ├── BackupManager.kt           AES-256-CBC encrypted export/import (DB + media) via SAF streams
│   ├── Daos.kt                    Room DAOs (Feed, Peer, Post, Message, Comment, Reaction, Vote, AppSetting)
│   ├── Entities.kt                Room @Entity data classes
│   ├── IdentityRepository.kt      Identity persistence (EncryptedSharedPreferences + Room)
│   ├── MediaSettings.kt           Auto-download policy: trust-based (friends/public), file exclusion (JSON in app_settings)
│   ├── MeshFilterSettings.kt      Mesh broadcast filter toggles (JSON in app_settings)
│   ├── NoSlopDatabase.kt          Room database, version 5
│   ├── NoSlopRepository.kt        Central data/business logic facade (~1,470 LOC — large; LOC will keep drifting, treat as approximate)
│   └── UserProfile.kt             Display name / bio / avatar data class
├── debug/
│   └── Logger.kt                  Ring-buffer + async file-backed structured logger
├── feeds/
│   ├── FeedParser.kt              RSS/Atom parsing, HTML sanitization, RSS auto-discovery
│   ├── FeedSyncWorker.kt           WorkManager periodic sync (15 min)
│   ├── PublicApiService.kt         Category -> API client dispatch/orchestration
│   ├── SourceLibrary.kt            Built-in source catalog (16 categories)
│   └── api/                        10 API client implementations (see §7)
├── mesh/
│   ├── GossipService.kt            TTL, dedup, firewall, rate limit, relay routing
│   ├── MediaCaptureManager.kt       CameraX/MediaRecorder capture
│   ├── MediaManager.kt              Chunked media download/cache/auto-download
│   ├── MediaProxyService.kt         Local HTTP proxy (127.0.0.1:MEDIA_PROXY_PORT, §16.54) for ExoPlayer/Coil
│   ├── MeshPacketHandler.kt         Incoming packet type dispatch + persistence
│   ├── MeshTransport.kt             SOCKS5 TCP transport, send retries
│   └── Packets.kt                   NetworkPacket + all payload data classes
├── net/
│   ├── HttpClientProvider.kt        clearnetClient vs torClient OkHttpClient instances
│   └── SshDeployer.kt               HAI-Net Hub SSH deployment (JSch + JSONObject config injection)
├── tor/
│   └── TorService.kt                Embedded Tor lifecycle, hidden service registration
├── ui/
│   ├── ContentPreferencesScreen.kt  Content filtering/categories/genres/languages/sources/mix ratios
│   ├── HaiNetTab.kt                 Home Hub deployment + control interface (delegates to HubSetupScreen)
│   ├── MeshFiltersScreen.kt         Granular incoming/outgoing mesh filter toggles
│   ├── MediaUtils.kt                Top-level media resolution utility (formerly MainScreen)
│   ├── MediaComponents.kt           Shared media UI helpers
│   ├── NoSlopViewModel.kt            ViewModel exposing repository as StateFlow
│   ├── OnboardingScreen.kt           9-step onboarding flow (includes Content Mix step)
│   ├── ProfileScreen.kt              Standalone profile editor (avatar, name, bio)
│   ├── PreloadManager.kt             ExoPlayer preload pool
│   ├── QRScanScreen.kt / QRShareSheet.kt  CameraX+MLKit QR pairing
│   ├── TorWarningPanel.kt            Tor-not-ready UI card + F-Droid/Orbot deep links
│   ├── UnifiedFeedTab.kt             VerticalPager feed (mesh + clearnet unified)
│   ├── components/                  FeedCard, VideoPlayer, AudioPlayer, ChatThreadScreen,
│   │                                 CommentsBottomSheet, PeerItem
│   ├── tabs/                        ApiKeysScreen, DMsTab, FeedMixSettingsSection, HubSetupScreen, LogsViewerScreen, ReportIssueScreen, SettingsTab
│   └── theme/                       Color.kt, Theme.kt, Type.kt (Material3 + custom palette)
└── util/
    └── Constants.kt                 MESH_PORT = 9999
```

---

## 3. Identity & Cryptography

### 3.1 Key Material

`CryptoService.IdentityKeys` holds seven fields:

| Field | Format | Purpose |
|---|---|---|
| `publicKeyB64` | Base64, X.509 SubjectPublicKeyInfo | Ed25519 signing public key — also the node's primary identifier (`sender_id`, `author_id`, etc.) |
| `privateKeyB64` | Base64, PKCS#8 | Ed25519 signing private key — never logged, stored only in `EncryptedSharedPreferences` |
| `tripcode` | 8-char lowercase Base32 | `Argon2id(raw Ed25519 pubkey bytes)` → Base32 → first 8 chars (§3.3; 6-char SHA3 before D10b) |
| `onionAddress` | 56-char `.onion` + suffix | Tor v3 address derived from the same Ed25519 key (see §3.3) |
| `displayName` | `"<handle>.<tripcode>"` | Human-facing identity string |
| `encPublicKeyB64` | Base64, X.509 | X25519 public key, used for DM key agreement |
| `encPrivateKeyB64` | Base64, PKCS#8 | X25519 private key |

### 3.2 Key Generation (`CryptoService.generateIdentity`)

- **Bouncy Castle Pure Engine**: Keypairs are generated natively using Bouncy Castle's lightweight `Ed25519KeyPairGenerator` (`KeyPairGenerator.getInstance("Ed25519", BC_PROVIDER)`). Raw 32-byte public keys and seeds are manually wrapped in standard ASN.1 PKCS#8 / X.509 headers before Base64 encoding to ensure 100% backwards compatibility with historical mesh peers without external native C/JNA dependencies.
- X25519 keys are always generated via Bouncy Castle
  (`KeyPairGenerator.getInstance("X25519", BC_PROVIDER)`), regardless of API
  level.
- `BC_PROVIDER` is a singleton `org.bouncycastle.jce.provider.BouncyCastleProvider`
  instance held as an `object` property.

### 3.3 Tripcode and Onion Address Derivation

Both derivations strip the 12-byte X.509 SubjectPublicKeyInfo header when the
encoded key is 44 bytes (`encodedPubKeyBytes.copyOfRange(12, 44)`), leaving
the raw 32-byte Ed25519 public key.

**Tripcode** (`deriveTripcode`, Round D10b):
```
raw_pubkey (32 bytes)
  -> Argon2id(password = raw_pubkey, salt = "noslop-tag-v2" (UTF-8),
              t = 2, m = 19456 KiB, p = 1, version 0x13, 16-byte output)
  -> Base32 encode (lowercase alphabet "abcdefghijklmnopqrstuvwxyz234567", no padding)
  -> take first 8 characters            (golden: bytes 0x00..0x1F -> "wdbuab42")
```
Results are cached per key (LRU, 4096 entries) and only one Argon2 run happens
at a time (~19 MiB). The pre-D10b tag (`deriveLegacyTripcode`: SHA3-256 →
Base32 → first 6 characters, golden `aufeq4`) is used only to recognise stored
tags and handle suffixes: `isTripcodeOf` accepts either form on restore,
`stripIdentityTag` removes either from incoming handles, and
`NoSlopRepository.migrateIdentityTagsV2` rewrites stored contacts and posts once.

**Onion address** (`deriveOnionAddress`), following the Tor v3 spec:
```
version    = 0x03
prefix     = ".onion checksum" (UTF-8 bytes)
checksum_input = prefix + raw_pubkey + version
checksum   = SHA3-256(checksum_input)[0:2]
payload    = raw_pubkey + checksum + version
address    = Base32(payload).take(56) + ".onion"
```
If the Base32 encoding of `payload` is shorter than 56 characters it is
right-padded with `'a'` before truncation (defensive — in practice a 35-byte
payload Base32-encodes to exactly 56 characters, so this is a no-op safety
net).

### 3.4 Signing & Verification

- `sign(payload: String, privateKeyB64)` — Uses Bouncy Castle's lightweight `Ed25519Signer` directly (bypassing the JCA `Signature` API). Signs the **UTF-8 bytes of the literal
  string** `payload`, returns Base64 (no-wrap).
- `verify(payload, signatureB64, publicKeyB64)` — Also uses `Ed25519Signer`; returns
  `false` (never throws) on any exception.
- **Signed payload formats are pipe-delimited string concatenations**, not
  the JSON object itself. Examples found in `NoSlopRepository`:
  - Post: `"$id|${authorPublicKeyB64}|$content|$timestamp"`
  - Comment: `"$postId|$id|$content|$timestamp"`
  - Reaction: `"$postId|$reactionType|${authorPublicKeyB64}|$timestamp"`
  - Vote: `"$targetId|$voteType|${authorPublicKeyB64}|$timestamp"`

  This means signature verification must reconstruct the exact same
  pipe-delimited string from the received payload fields — any reordering or
  additional fields in a payload do **not** automatically invalidate or
  validate the signature; the verifier must know the precise format per
  packet type. `MeshPacketHandler` reconstructs these strings explicitly in
  `handlePost`, `handleComment`, `handleReaction`, `handleVote`, and `handleSyncResponse`.

### 3.4.1 Safety Fingerprints, Verification & Key Changes (review C11/D10, Round D10b, 2026-10-11)

- **Derivation.** `CryptoService.deriveSafetyFingerprint(edPub, encPub)` =
  first 20 Base32 characters of SHA3-256(`"noslop-safety-fp-v1"` ‖ raw Ed25519
  public key ‖ raw X25519 public key), upper case, in five groups of four
  (`ABCD-EFGH-IJKL-MNOP-QRST`). Both keys are reduced to their raw 32 bytes
  first, so raw and X.509/SPKI encodings agree. Returns `null` when a key is
  missing or unreadable.
- **Check code.** `CryptoService.deriveCheckCode(edPub, encPub)` = the first
  two groups of the fingerprint (`ABCD-EFGH`). People compare it, with the
  name.tag, before approving a request.
- **Display.** Own fingerprint and check code: `QRShareSheet` ("My ID" and the
  Creator Contact Card, each for the identity it shows). A contact:
  `SafetyFingerprintPanel` in `ContactCardDialog` ("Verified in person" / "Not
  verified in person" / "Changed since you verified it"; "Compare keys" shows
  the fingerprint), computed from the stored `publicKeyB64` and
  `encPublicKeyB64`. A pending request: `ConnectionRequestIdentity` (name.tag,
  check code, camera-scan note, same-name warning) in the request dialog
  (`UnifiedFeedTab`), the notification card and the contact card. A scanned
  code before sending: `ScannedPeerChecks` in `QRScanScreen` (name with the tag
  derived from the key, check code, source note or warning, edited-tag and
  same-name warnings).
- **Verification (D10b).** `peers.verifiedFingerprint` holds the fingerprint
  that was verified in person; a contact counts as verified only while it equals
  the current fingerprint, so any key change makes it stale without a write.
  It is set in two places only. (1) The scanner:
  `MeshSocialRepository.sendConnectionRequest(…, intro = ContactIntro.QR_CAMERA)`
  pins the fingerprint of the scanned code (for an `INCOMING_PENDING` or
  `ACCEPTED` row only if the code's keys equal the stored ones). (2) The
  approver: `NoSlopRepository.acceptConnectionRequest(peer, replyVia,
  confirmedByUser = true)` when the request carried the signed
  `intro = "qr_camera"` (stored by `HandshakePacketHandler` as
  `request_intro_<pub>`, removed on accept) and the fingerprint still equals
  the one shown. Pictures, pasted IDs, network requests, creator auto-accept and
  crossing requests never verify anyone. The pending-request probes re-send the
  same intro (`outgoing_intro_<pub>`).
- **Key changes (D10b).** A changed encryption key from an `ACCEPTED` contact,
  in a `CONNECTION_REQUEST` or a `USER_HANDSHAKE` refresh, is signed by their
  Ed25519 key and is applied at once. `verifiedFingerprint` is cleared,
  `pendingEncKey` is set to null, and `NoSlopRepository.recordKeyChange` stores
  `key_changed_at_<pub>`. `ChatThreadScreen` shows a one-line, dismissible
  `KeyChangeNotice`. Encodings are compared with `sameX25519PublicKey`, so a raw
  copy of the same key is not a change. Keys still held in `pendingEncKey` from
  D10 are applied once by `migrateIdentityTagsV2` (`PeerDao.applyEncKeyChange`).
- **Matching.** Removing a contact (`MeshSocialRepository.deletePeer`,
  `NoSlopViewModel.removePeer`), the orphan clean-up
  (`purgeOrphanedPeerContent`) and the contact card's post list match posts by
  author key only, never by handle.
- **Unverified media (D08).** `NoSlopRepository.isMeshPostMediaVerified(post)`
  re-verifies the stored post signature in the v2 form
  (`encodeForSigning(id, author, content, timestamp, avatar, privacy, mediaId,
  clearnetUrl, sha256)`) for each digest recorded for the media; the feed labels
  other authors' mesh media "Unverified media" when none verifies.

### 3.5 Direct Message Encryption

`encryptDM(plaintext, theirEncPubB64, myEncPrivB64) -> Pair<ciphertextB64, nonceB64>`:

```
shared_secret = X25519(my_priv, their_pub)        // KeyAgreement "X25519", BC provider
chacha_key    = SHA3-256(shared_secret)            // 32 bytes
nonce         = 12 random bytes (SecureRandom)
ciphertext    = ChaCha20-Poly1305(chacha_key, nonce, plaintext_utf8)
```

`decryptDM` mirrors this; returns `null` on any failure (never throws).

This is the legacy v1 form. Current senders use `encryptDMV2` (directional
HKDF key, AAD binding sender, recipient, message id, group id and timestamp;
see WIRE_PROTOCOL_REFERENCE §3 MESSAGE). Since 2026-10-10 (review D05) a
receiver reads v1 only from a key never seen speaking v2
(`app_settings["dm_v2_seen_<key>"]`, set by `DmPacketHandler.markDmV2Seen`).
`DM_ACK` uses AAD label `CryptoService.DM_AAD_ACK` (`noslop-dm-ack-v3`),
distinct from `DM_AAD_MESSAGE` (`noslop-dm-v2`), and must open to `"ACK"`.

If a DM carries media, the plaintext is actually a JSON object
`{"content": "<text>", "media": <MediaMetadata>}` before encryption — see
`sendDirectMessage` and `MeshPacketHandler.handleDirectMessage`, which
attempts to parse decrypted plaintext as JSON and falls back to treating it
as raw text if parsing fails.

### 3.5.1 Group Message Fan-Out

There is no group-wide symmetric key. `NoSlopRepository.sendGroupMessage`
encrypts the message body once per member using **that member's** X25519
public key and the sender's own X25519 private key
(`IdentityKeys.encPrivateKeyB64` — note this is a different key from the
Ed25519 `privateKeyB64` used for signing), then sends N separate `MESSAGE`
packets. Each leg carries the same `EncryptedPayload.groupId` and the same
message `id`.

```
for member in group.members - self:
    ciphertext, nonce = encryptDM(bodyJson, member.encPub, my.encPriv)
    send MESSAGE { id, ciphertext, nonce, groupId, timestamp } -> member
```

The trade-off is the same one gChat makes: O(N) encryption work per message,
in exchange for never having to rotate a shared key when membership changes.

Encryption failure is not silent. `encryptDM` returns `Pair("", "")` rather
than throwing on any failure, so `sendGroupMessage` checks for a blank
ciphertext or nonce and skips that recipient with an error log instead of
transmitting an empty payload.

**Known limitation.** DM encryption is static-static X25519: the shared
secret between any two identities is the same for every message they ever
exchange. There is no forward secrecy and no ratchet, so compromise of one
long-term private key retroactively decrypts that pair's entire history.
Group messages inherit this, once per member.

### 3.5.2 Group Message Deletion

`DELETE_MESSAGE` packets carry an optional `group_id` field. When present,
the handler runs group-specific authorization:

```
if groupId present:
    verify signature against deletePay.authorId
    existing = getGroupChatById(groupId) or reject
    if authorId == message.senderPub:  # author deleting own message
        delete message
    elif authorId == existing.adminPublicKeyB64:  # admin deleting any message
        delete message
    else:
        reject
else:
    # DM path: only the original sender can delete
    if authorId != packet.senderId: reject
    deleteMessageByIdAndSender(messageId, authorId)
```

The sender broadcasts the `DELETE_MESSAGE` packet to every group member
individually (same fan-out pattern as `sendGroupMessage`), not via gossip
broadcast — ensuring only group members receive deletion instructions.

`clearGroupChat()` is a local-only operation: it deletes all messages in a
group thread from the device's database without sending any packets. This
is the "Clear Chat" action in the group menu.

### 3.6 Tor Hidden Service Key Expansion

`getRawEd25519Seed(privKeyB64)` converts the app's PKCS#8 Ed25519 private key
into the 64-byte `ED25519-V3` key blob format Tor's control-port `ADD_ONION`
command expects:

```
1. Parse PKCS#8 PrivateKeyInfo (Bouncy Castle ASN1)
2. Extract inner OCTET STRING -> 32-byte seed
3. expanded = SHA-512(seed)                      // 64 bytes
4. Clamp per Ed25519 spec:
     expanded[0]  &= 0b11111000   (and 248)
     expanded[31] &= 0b01111111   (and 127)
     expanded[31] |= 0b01000000   (or 64)
5. Base64-encode the 64 bytes -> "ED25519-V3:<base64>"
```

> **Critical Implementation Note:** Tor explicitly expects the 64-byte *expanded secret scalar + PRF secret*. It does **not** accept the 64-byte `libsodium` format (`seed || pubkey`). Passing the `libsodium` format to `ADD_ONION` will cause Tor to re-expand the key incorrectly, resulting in a completely mismatched public key and `.onion` address that breaks all peer routing.
This produces a **persistent** onion address tied to the same key used for
post signatures — i.e., a node's mesh identity and its network address are
cryptographically the same key.

### 3.7 Storage Boundaries (`IdentityRepository`)

| Data | Storage | Notes |
|---|---|---|
| `ed25519_private_key`, `enc_private_key`, `mnemonic` | `EncryptedSharedPreferences` (`"noslop_identity_secure"`), AES-256-SIV keys / AES-256-GCM values, Keystore-backed `MasterKey` | Falls back to plaintext `SharedPreferences` (`"noslop_identity_fallback"`) if Keystore init throws; sets `isUsingInsecureStorage = true` (surfaced as a red UI banner per milestone 151) |
| `local_handle`, `local_pub_ed25519`, `local_pub_enc`, `local_tripcode`, `local_onion`, `local_display_name` | Room `app_settings` table | Public/displayable identity data |
| `session_locked` | Room `app_settings` | `"true"`/`"false"` string flag for `logout()`/`unlock(mnemonic)` |
| `onboarding_complete` | Room `app_settings` | Gates onboarding flow |

`isEncryptionActive()` checks `prefs.javaClass.name.contains("EncryptedSharedPreferences")`
to determine which backend is actually active at runtime.

**Stored Word Cloud (`mnemonic`), R6.** Written when the account is created (`saveIdentity`, from
`NoSlopViewModel.completeOnboarding` only) and never changed afterwards. Rules in `WordCloudGuard`:
- A restore keeps the archive's phrase as it is; the words typed to open the backup are stored only
  when the archive carries none and they derive the restored Ed25519 key. Otherwise no phrase is stored.
- An export puts the stored phrase (never the typed words) in `identity_backup.json`, or none if it
  can't be read.
- The legacy cross-device rebuild stores the typed words only when the archive's database names the
  key they derive.
- Version 1 accounts (before 2026-09-11) have random keys, so no phrase derives them.
`WordCloudWritePathsTest` fails on any other write site.

### 3.7.1 Creator Identity Separation (`IdentityRouter`, review D04, 2026-10-09)

The creator (burnable) identity has its own keys and onion address and is never sent with the personal ones. By default it shows the personal profile; the Studio page can give it a different one.

- **Profile (D10d, user decision 2026-10-13).** Every identity uses the personal username, picture and bio by default. In creator mode, a field set on the Studio page replaces the personal one for the creator identity only; a blank field falls back to the personal one. On a node that is not a creator, the secondary identity (used to follow discovered creators) always uses the personal profile. The Studio fields are stored in `app_settings` under `creator_profile` (`CREATOR_PROFILE_KEY`, `UserProfile` JSON) and edited on the Studio page (*Creator Profile* card → *Edit*); the card says which fields come from the personal profile. The rule is `resolveSecondaryProfile` (`UserProfile.kt`), used by `IdentityRepository` (`getBurnableIdentity().displayName`, `generateBurnableIdentity`), `IdentityRouter.creator()`, `NoSlopRepository.secondaryIdentityProfile()` and the discoverable announcement. Anyone who sees both identities can match the fields left blank; keys are never shared. This replaces D04's separate creator profile with the default name `Creator` (followers saw "Creator" until a name was set) and D10c's personal-handle-only rule. *Burn ID* clears the Studio fields.
- **Name updates (D10c).** `announceCreatorPresence` sends the secondary identity's current name (`IDENTITY_UPDATE`, signed by that identity) to the contacts that know it, whenever the name differs from the last one sent (`creator_identity_name_sent`) and one of those contacts is online.
- **A post's identity follows its privacy (D10c).** In creator mode, public posts are signed by the creator identity and friends-only posts by the personal identity (`composeAndBroadcastPost`). A signed post's author cannot change, so an edit that crosses that line moves the post (`MeshSocialRepository.identityMoveFor`, `moveMeshPostToOtherIdentity`): it is published again by the other identity, with a new id and the same time, attachment and clearnet link, and the old copy is deleted. Likes and comments stay with the old copy. The edit sheet explains this; a personal post made public offers *Move to creator* (default) or *Keep personal*. New posts default to Public in creator mode.
- **Attachments name the sending identity (D10c).** `MediaMetadata.originNode` and `ownerId` are set to the identity that sends the post, comment, DM or group message. The UI fills in the personal ones, which put the personal onion and key into creator posts. These fields are not signed.
- **Burning or replacing (D10e).** After the old identity's `USER_EXIT`, the contacts bound to it are forgotten (`NoSlopRepository.dropCreatorContacts`), so the new identity never talks to them and links the two. On a replace by import, contacts in the file are kept.
- **`IdentityRouter`** (`data/IdentityRouter.kt`, `NoSlopRepository.identityRouter`) is the one place that decides which identity and profile a packet for a given peer is built from:
  - `knowsUsAsCreator(peer)`: `contact_identity_<peer>` = burnable; otherwise, before the user decides, `requested_identity_<peer>` = burnable. A peer with neither setting counts as a creator contact only when it is a temporary row we never accepted (a discoverable node, a stranger). An accepted contact without a binding knows the personal identity.
  - `forPeer(peer)`: the creator identity for creator contacts, the personal identity otherwise. **Null** when a creator contact remains but the creator identity is gone (creator mode off). Callers then send nothing. They used to fall back to the personal identity.
  - `forKey(pub)`: one of our identities with its own profile. `forPostAuthor(author)`: the creator identity on our own creator posts and on posts by creator contacts.
- **Users** (all sends towards a specific peer): handshakes (request, probe, accept: creator handle, bio, avatar), DMs, DM sync answers (now look up the messages we sent *as that identity*, and resend as it), chat reactions, typing, follow, peer removal, inventory sync requests, sync answers, media requester/responder identity, creator posts and edits (creator handle and avatar), comments (`forPostAuthor`), comment edits, and the group member handle for our own keys (`NoSlopRepository.ownHandleFor`).
- **Sync to a creator contact** (`SyncPacketHandler`, `requestInventorySync`) leaves out everything the personal identity wrote: its posts, comments on them, and its own comments and reactions. The answer's envelope is the routed identity. In creator mode it used to be the creator key for everyone, so friends also dropped the friends-only posts in the answer.
- **Presence.** The personal `ANNOUNCE_PEER` goes only to contacts of the personal identity. The creator identity sends its own `ANNOUNCE_PEER` (creator contacts never had one before) and, when discoverable, the `ANNOUNCE_DISCOVERABLE` with the creator profile. Both go out from `announceCreatorPresence`, a random 5–50 s after the personal announce, so the two never arrive together.
- **Reactions and votes (E4, 2026-10-13).** Reactions and votes on posts and comments are made by the identity that comments on that post (`forPostAuthor`): the creator identity on our own creator posts and on posts by creator contacts, the personal identity otherwise. Taking one back goes out from the identity that made it (`MeshSocialRepository.ownIdentityWith`), so reactions made by the personal identity before E4 are still removed correctly. Before E4 they were always made by the personal identity, and third-party relays could carry them to creator contacts.
- **"Share Permanent Identity" (E4).** In a temporary chat (a contact bound to the secondary identity), the request comes from the personal identity (`sendConnectionRequest(..., shareMainIdentity = true)`); its nonce is kept in `main_share_nonce_<key>`. The contact stays bound to the secondary identity until the `USER_HANDSHAKE` answering that nonce arrives; `completeMainIdentityShare` then removes the binding and clears `isTemporary`. A pending request is probed from the personal identity too.
- **Not changed:** group traffic keeps its own identity rules (`groupMemberIdentity`). With a Hub linked, broadcasts are handed to the Hub, which applies its own relaying (still open from D04).
- Tested (unit: `CreatorIdentityCaptureTest`, `IdentityRoutingTest`, `CreatorPostIdentityD10cTest`, `CreatorIdentityArchiveD10dTest`).

### 3.7.2 Creator Identity File (`CreatorIdentityArchive`, D10d/D10e, 2026-10-13)

The creator identity can be backed up, and restored or moved to another node, on its own.

- **Where.**
  - *Back up:* the Studio page, *Back Up Creator Identity*. The passphrase is typed twice and needs at least 10 characters; spaces at either end are ignored.
  - *Import:* the Studio page, *Import Creator Identity*, on a creator node. A warning comes first (with *Back Up First*), and the file's identity then replaces this node's creator identity.
  - *Restore:* Settings, Creator Node, *Restore Creator Identity*, on a node that is not a creator yet. A different secondary identity already on the node is replaced only after the user confirms.
- **Contents.** The creator keys, the Studio profile and donation link, the contacts bound to the creator identity, the creator's posts and their media files, and each file's recorded SHA-256. Rows are written as explicit JSON fields, so R8 renaming cannot break the file.
- **Format "NSC1"** (integers big-endian):
  - `header` = `"NSC1"` | version (1 byte, 1) | Argon2id iterations (1 byte, 3) | Argon2id memory in KiB (4 bytes, 65536) | salt (16) | nonce prefix (7).
  - `key` = Argon2id(passphrase, salt, iterations, memory, parallelism 1), 32 bytes.
  - `body` = chunks, each: last flag (1 byte) | length (4) | AES-256-GCM of at most 1 MiB of plaintext. The nonce is the nonce prefix, the chunk number (4) and the last flag; the associated data is the header.
  - The last chunk is always written (it may be empty) and nothing may follow it, so a truncated, reordered, modified or extended file is refused. The plaintext is a zip: `manifest.json`, `contacts.json`, `posts.json`, `media/<media id>`.
  - Each chunk is authenticated on its own, so a large video never has to fit in memory. Since round E3 the full backup uses the same chunk records (NSG2, §17.8).
- **Restore rules.**
  - Everything is staged and authenticated before anything on the node changes. The burnable-key checks are the full backup's (`IdentityRepository.burnableIdentityProblem`).
  - The restore installs the keys, Studio profile and donation link, and turns creator mode on. It then adds contacts (bound to the creator identity), posts (if not present) and media (marked as our own), and registers the creator onion with Tor.
  - A contact the node already knows by its personal identity is left alone and counted.
  - Restoring the same file again changes nothing.
  - The result dialog reminds the user to turn creator mode off on the old device: two devices with one creator identity compete for one onion address.

### 3.8 BIP39 Mnemonic

`MnemonicGenerator.kt` generates a 12-word mnemonic using a 2053-word
BIP-39-shaped wordlist providing ~132 bits of entropy (see `NOSLOP_WORDLIST_TRUTH_V1`
and [PROJECT_STATUS.md](PROJECT_STATUS.md)). While shaped like BIP-39, it is not
strictly BIP-39 compatible (25 custom words, 20 canonical words omitted, and no
checksum word). The mnemonic seeds the PBKDF2-HMAC-SHA512 key used by
`BackupManager` for encrypted export/import using Android's Storage Access Framework.

---

## 4. Mesh Networking

### 4.1 Transport (`MeshTransport.kt`)

- **Listener**: `ServerSocket(MESH_LISTEN_PORT, backlog=50,
  InetAddress.getByName("127.0.0.1"))` — bound **strictly to loopback**.
  Inbound connections only reach this socket via the Tor hidden service
  mapping (port 9999 on the `.onion` → `127.0.0.1:MESH_LISTEN_PORT` locally, one
  port per build variant, §16.54), enforcing a
  "hidden-service-only" architecture (milestone 13).
- **Wire format**: newline-delimited JSON. Each line is one `NetworkPacket`
  serialized via Gson (`packet.toJson()` / `NetworkPacket.fromJson(line)`).
  Framing lives in `mesh/MeshFraming.kt` (`FrameReader`: strips `\r`, skips
  blank lines, drops an unterminated trailing frame, throws
  `FrameTooLargeException` past `MAX_PACKET_CHARS` = 4 M chars). At most 16
  inbound connections are served at once; read timeout 45 s.
- **Envelope signature (review C09, round E2, 2026-10-13; hard protocol
  break).** Every packet on the wire carries `env_v`, `env_ts` and `env_sig`
  (`mesh/EnvelopeAuth.kt`; format in WIRE_PROTOCOL_REFERENCE.md §1.1).
  Outbound, `prepareForWire` signs with whichever of our identities is the
  `senderId`; a relay that keeps someone else's sender
  (`GossipService.preservesOriginalSender`) travels with that sender's own
  envelope, which stays valid because `hops` is not covered; anything else is
  not sent. Inbound, the listener and the handshake reply path call
  `acceptEnvelope` before `handleIncomingPacket`: a packet that is unsigned,
  of another version, more than `MAX_SKEW_MS` (1 h) from our clock, badly
  signed, or a replay is dropped. A packet is recorded as processed (replay
  guard, 20,000 entries, kept for twice the clock window) only after a
  handler accepted it, so one dropped earlier (firewall, not yet trusted) is
  judged afresh next time. Packets built inside the app (Hub pulls, Hub web-UI
  DMs) never cross the socket and are not checked (known gap).
- **Reply channel (2026-10-07, Round A2)**: every inbound connection gets a
  write-serialised `ReplyChannel = suspend (NetworkPacket) -> Boolean`, passed
  through `NoSlopRepository.handleIncomingPacket(packet, reply)` →
  `MeshPacketHandler` → handlers. Only `HandshakePacketHandler.handleConnectionRequest`
  uses it (after authentication, once per request timestamp). The requester
  side is `exchangeOverSocket`, which keeps a `CONNECTION_REQUEST` socket open
  for `HANDSHAKE_REPLY_WINDOW_MS` (6 s), and `probeConnectionRequest` (own
  2-slot pool, 30 s connect timeout) used by
  `MeshSocialRepository.startOutgoingRequestPoll` (every 15 s for 10 min while
  a request is pending). Protocol detail: WIRE_PROTOCOL_REFERENCE.md §3.1.
- **Current send policy (2026-10-07, regression restore R1)** — the numbered
  steps below are the original design; the code today does:
  - **Tor gate**: sends only when `TorService` is `READY`; handshakes and
    DM-priority packets wait up to 60 s (`awaitReady`, which returns `false`
    at once when Android refused to start Tor in the background); everything
    else is not sent during bootstrap.
  - **Cooldown gate**: only `ANNOUNCE_PEER`, `ANNOUNCE_DISCOVERABLE` and
    `USER_EXIT` are skipped for a peer in failure cooldown
    (`respectsPeerCooldown`). User content and sync are always attempted.
  - **Pools**: `dmSemaphore(4)` (blocking acquire) for `MESSAGE`,
    `DELETE_MESSAGE`, `DM_SYNC_REQUEST`, `DM_ACK`, `CHAT_REACTION`, `GROUP_*`
    **and** `CONNECTION_REQUEST` / `USER_HANDSHAKE` (`usesPrioritySlot`);
    `mediaSemaphore(3)` (blocking) for `MEDIA_*`; `bulkSemaphore(4)` for the
    rest — background presence and typing/read receipts are dropped if no
    permit is free, other bulk packets wait up to 4 s.
  - **Attempts / connect timeouts**: handshakes 2 × 35 s, DM-priority 2 × 25 s,
    media 2 × 28 s, typing/read receipts 1 × 10 s, everything else 1 × 15 s.
  - **Failure accounting**: a failed send counts toward the peer's cooldown
    unless it is `TYPING`, `READ_RECEIPT` or `DM_ACK` (`countsAsPeerFailure`).
- **Outbound sends** (`sendPacket(onionAddress, port, packet)`, original design):
  1. `TorService.waitForProxy(timeoutSeconds = 5)` — abort if SOCKS5 not
     reachable.
    2. Up to **3 attempts** (for critical packets; 2 for background). Each attempt opens a fresh
     `Socket(Proxy(SOCKS, 127.0.0.1:TOR_SOCKS_PORT))`, calls
     `socket.connect(InetSocketAddress.createUnresolved(onionAddress, port), 30000)`
     (30s connect timeout — forces a fast-fail so we can fallback to Gossip Relay if the HSDir hasn't propagated yet), writes one
     line via `PrintWriter(autoFlush=true)`, then closes the socket.
  3. Backoff between attempts: `delay(attempt * 4000L)` ms for critical packets, or `2000L` otherwise.
  4. Returns `true` on first successful write, `false` if all attempts fail.

### 4.2 Gossip Protocol (`GossipService.kt`)

`GossipService` is a Kotlin `object` (process-wide singleton), initialized via
`initialize(peerDao, transport, localPublicKeyB64, getMeshFilterSettings, checkEntityExists)` from
`NoSlopRepository.saveLocalIdentity` and `NoSlopApp.onCreate`.

**`processIncoming(packet)` pipeline** (returns `true` if the packet should be
processed locally by `MeshPacketHandler`):

1. **TTL check**: `hops = packet.hops ?: 6`. If `hops <= 0`, drop.
2. **Dedup**: `processedPacketIds: LinkedHashSet<String>` keyed by
   `packet.id`. If already present, drop (debug log only). Capped at 1000
   entries — when full, the **oldest 100** entries are removed
   (`repeat(100) { iterator.next(); iterator.remove() }`), i.e. eviction is
   batched, not strictly LRU-per-insert.
3. **Rate limiting**: `senderRateLimits: ConcurrentHashMap<String,
   MutableList<Long>>` per `senderId`. Sliding 10-second window
   (`now - it > 10000` entries are pruned), max **20** packets per window. If
   exceeded, drop with a `FIREWALL`-tagged warning log.
4. **Firewall**: For any packet that is **not**
   `CONNECTION_REQUEST`/`USER_HANDSHAKE` (connection packets) and **not** a
   `MEDIA_*` packet (plus the other exemptions in the code), the
   sender must exist in `peerDao` **and** have `isTrusted == true`, or the
   packet is dropped with a `FIREWALL BLOCKED` warning. `MEDIA_*` packets from
   an untrusted sender are capped at 2 MB per 60 s, except a `MEDIA_CHUNK` for
   a download this node has in progress (Round B).
5. **Routing decision**:
   - `MEDIA_*` packets (`isPointToPointMediaType`, Round B) are never
     forwarded: addressed to another node → dropped (`false`);
     `MEDIA_RELAY_REQUEST` → `MediaManager.handleRecoveryRequest(...)`, return
     `false`; anything else → return `true` (process locally only).
   - If `packet.targetUserId != null` and `!= localPublicKeyB64` → call
     `forwardPacket(packet)` and return `false` (not for us, just relay).
   - Else (public broadcast addressed to us or untargeted) → `forwardPacket(packet)`
     **and** return `true` (process locally *and* relay).

**`forwardPacket(packet)`**:
- No-op if `hops <= 1` (would hit zero on next hop and be dropped anyway).
- Builds a **new** `NetworkPacket` with:
  - same `id`, `type`, `payload`, `signature`, `targetUserId`
  - `hops = currentHops - 1`
  - the original envelope fields when the sender is kept (see §4.1, Envelope
    signature); otherwise MeshTransport signs the new envelope
  - **`senderId` re-stamped to the local node's public key** — this is the
    "sender re-stamping" privacy mechanism: a peer receiving a forwarded
    packet sees *you* as the sender, not the original (possibly
    untrusted-to-them) author. This is the same mechanism gChat documents as
    "Link Identity" in its architecture doc.
- Sends to every peer in `peerDao.getAllPeersList()` where
  `publicKeyB64 != packet.senderId && publicKeyB64 != localPublicKeyB64 &&
  isTrusted`. Each send is launched independently via
  `scope.launch { tx.sendPacket(...) }` — fire-and-forget, no error
  aggregation.

**`broadcast(packet)`** (used for locally-originated content): sends to every
`isTrusted && publicKeyB64 != localPublicKeyB64` peer (friends only for
friends-only packets), each in its own coroutine. Since 2026-10-09 (D04) each
copy goes through `outboundFor(packet, peerKnowsCreator, mainPub, creatorPub)`:
- written by the personal identity, for a creator contact → **not sent**;
- written by the creator identity, for a contact of the personal identity →
  sent the way a relay of someone else's packet looks (hops one lower; envelope
  = the relaying node, or the original sender for the types a relay keeps it
  for: `MESSAGE`, `ANNOUNCE_DISCOVERABLE`, `CHAT_REACTION`, `DELETE_MESSAGE`,
  `GROUP_*`). `ANNOUNCE_PEER`, `IDENTITY_UPDATE`, `USER_EXIT`, `FOLLOW`,
  `UNFOLLOW` and `PEER_REMOVED` are never sent across identities;
- anything else → the envelope names the identity the peer knows.
Group and friends-only packets keep their existing envelope rule, except
`GROUP_QUERY` (E4, 2026-10-13): it names its requester in the payload, and the
answering node requires requester = sender (G1, round E2), so it takes the
`outboundFor` route above instead of being re-stamped per peer. Before, every
copy was re-stamped per peer, so creator contacts received our personal posts,
comments, reactions, presence (with the personal onion) and profile from the
creator node, and friends received creator posts stamped with the personal key.

`forwardPacket` likewise stamps relays to creator contacts with the creator key
(it used the personal key for everyone).

### 4.3 Media Recovery (relay state machine removed, Round B)

`GossipService.RelayState`, `relayStates`, `handleRelayRequest`,
`handleRecoveryFound`, `forwardRelayChunk`, `delegateUnknownMediaRequest`,
`removePeerFromRelays` and the stale-route sweeper were removed (review
finding D03). Any node could register as a listener for any media id and be
sent copies of its chunks, and recovery requests carried the media id 6 hops
across the mesh.

Recovery is now one hop:
- **`MediaManager.attemptMeshRecovery`** (when a download has no reachable
  source) sends `MEDIA_RELAY_REQUEST {media_id}` (hops=1, `targetUserId` set)
  to each direct peer that has an onion, is not BLOCKED, and is trusted or a
  member of the group owning the media. Each request goes out as the identity
  that peer knows (`requesterIdentity` for group members, `responderIdentity`
  otherwise).
- **`MediaManager.handleRecoveryRequest(senderId, payload)`** answers
  `MEDIA_RECOVERY_FOUND {media_id, onion_address}` (hops=1, as
  `responderIdentity`) only if the file is held locally, the asker's onion is
  stored, and `isMediaAuthorizedForSender` allows the asker. Otherwise it is
  silent.
- **`MediaManager.handleRecoveryFound`** switches the download to the
  answering peer's **stored** onion; the onion in the payload is not trusted.

See [WIRE_PROTOCOL_REFERENCE.md §6.1](WIRE_PROTOCOL_REFERENCE.md#61-recovery-direct-peers-only--round-b).

### 4.4 Incoming Packet Dispatch (`MeshPacketHandler.kt`)

`handleIncomingPacket(packet)`:
1. Fetches local identity (`repo.getLocalIdentity()`) — bails (`false`) if no
   identity yet.
2. Delegates to `GossipService.processIncoming(packet)` — if it returns
   `false`, stop here (packet was forwarded-only, deduped, rate-limited, or
   firewalled).
3. `when (packet.type)` dispatches to one of seven single-responsibility
   handler classes (`SyncPacketHandler`, `PostPacketHandler`,
   `CommentPacketHandler`, `ReactionPacketHandler`, `DmPacketHandler`,
   `HandshakePacketHandler`, `MediaPacketHandler`) — `MeshPacketHandler`
   itself only owns steps 1–2 plus the dispatch `when`; the per-type logic
   was extracted into those classes in a "Phase 0, Stage 0.3" refactor (ADR-004,
   method bodies moved verbatim). For the full, current 21-case dispatch
   table (type → payload class → handler class.method → signature format →
   persistence), see
   [WIRE_PROTOCOL_REFERENCE.md §2](WIRE_PROTOCOL_REFERENCE.md#2-full-packet-type-catalog-24-distinct-type-strings).

Notably: **`CONNECTION_REQUEST` and `USER_HANDSHAKE` packets are not
signature-checked** in `HandshakePacketHandler` even though both
`PeerHandshakePayload`s carry a `signature` field populated by the sender
(`NoSlopRepository.sendConnectionRequest`/`acceptConnectionRequest` both call
`CryptoService.sign(...)` before sending). This is a latent verification gap —
the signature is computed and transmitted but never checked on receipt. This
is still an open issue.

### 4.5 Sync Protocol

`INVENTORY_SYNC_REQUEST` (hash-based diffing — `{id, hash}` pairs, only the
diff is returned) is the primary reconciliation mechanism; the older
timestamp-based `SYNC_REQUEST`/`SYNC_RESPONSE` flow is still present and is
used as the *reply vehicle* for both strategies. Full detail — diffing
algorithm, the extended `SyncResponsePayload` with `comments`/`reactions`,
and verification rules — is in
[WIRE_PROTOCOL_REFERENCE.md §4](WIRE_PROTOCOL_REFERENCE.md#4-inventory-based-sync-inventory_sync_request).

### 4.6 Mesh Broadcast Filters

User-configurable content-type filters that gate which packets are pushed to
and pulled from the mesh network. Filters operate **exclusively at the network
sync layer** — all local database writes (reactions, comments, votes, posts)
always succeed regardless of filter state.

**Data model** (`MeshFilterSettings.kt`): 12 boolean flags (6 content types ×
2 directions). Persisted as JSON in `app_settings["mesh_filter_settings"]` via
`SettingsRepository`, exposed reactively as a `StateFlow<MeshFilterSettings>`.

| Filter | Default | Outgoing gate | Incoming gate |
|---|---|---|---|
| Reactions | **off** | Unrestricted (broadcasts freely to preserve organic network score) | `GossipService.processIncoming`: step 4.5, checks `allowIncomingReactions` (exempt if anchor tracked locally) |
| Comments | on | Unrestricted (broadcasts freely to preserve conversational continuity) | `GossipService.processIncoming`: step 4.5, checks `allowIncomingComments` (exempt if anchor tracked locally) |
| Text Posts | on | Unrestricted (native mesh broadcasts always sent) | `GossipService.processIncoming`: step 4.5, checks `allowIncomingTextPosts` |
| Clearnet Shares | on | `MeshSocialRepository.composeAndBroadcastPost`: gated by `allowOutgoingClearnetShares` | `GossipService.processIncoming`: step 4.5, checks `allowIncomingClearnetShares` |
| Image Posts | on | Unrestricted (native mesh broadcasts always sent) | `GossipService.processIncoming`: step 4.5, checks `allowIncomingImagePosts` |
| Video Posts | on | Unrestricted (native mesh broadcasts always sent) | `GossipService.processIncoming`: step 4.5, checks `allowIncomingVideoPosts` |

**"Already shared" exemption** (incoming): When a reaction, vote, or comment
packet targets a post or comment that **already exists** in the local database
(verified via `NoSlopRepository.checkEntityExistsLocally(type, id)` → queries
`postDao.hasPost` / `commentDao.hasComment` / `messageDao.hasMessage`), the
packet is exempt from the incoming filter and is always accepted. This ensures
engagement on tracked content is never silently dropped.

**Clearnet bridging guard** (outgoing): `reactToMeshPost` accepts an
`isBridging: Boolean` parameter. When `reactToFeedItemWithType` calls it for a
newly-created clearnet anchor post (`existingCount == 0`), `isBridging = true`
causes the reaction broadcast to respect `allowOutgoingReactions`. For
reactions on posts already in the database, `isBridging = false` and the
broadcast always fires.

**DM chat exemption**: `CHAT_REACTION` packets are completely excluded from
both the incoming firewall filter check in `GossipService.processIncoming` and
the outgoing gate in `MeshSocialRepository.reactToChat`. Direct messages and
their reactions are never affected by mesh filter settings.

**UI**: `MeshFiltersScreen.kt` (Material 3) — accessible from Settings →
Content tab → Filtering & Content Mix → Mesh Filters button. 6 content-type cards, each with
Incoming/Outgoing toggle columns.

---

## 5. Wire Protocol — `NetworkPacket` and Payloads

The envelope shape, the full 24-type packet catalog, every payload's
JSON field table, and all signed-string formats now live in one place:
[WIRE_PROTOCOL_REFERENCE.md](WIRE_PROTOCOL_REFERENCE.md). That document is
kept in sync with `Packets.kt` directly; this section intentionally doesn't
duplicate it.

Two conventions worth calling out here since they apply project-wide, not
just to the wire protocol:
- `toJson()`/`fromJson()` use a fresh `Gson()` instance each call (no shared
  configured instance — default Gson settings apply).
- All JSON wire fields use `snake_case` via `@SerializedName`, while Kotlin
  properties use `camelCase` — consistent across every payload class.

---

## 6. Media Pipeline

### 6.1 Chunking Constants (`MediaManager.kt`)

```kotlin
const val MIN_CHUNK_SIZE = 128 * 1024        // 128 KB (Tor-optimized minimum)
const val MAX_CHUNK_BYTES = 256 * 1024       // C03: largest request a sender serves
const val MAX_CHUNK_SIZE = MAX_CHUNK_BYTES   // downloader window cap (was 1 MB)
const val DOWNLOAD_TIMEOUT_MS = 90000L       // per-chunk inflight timeout
private const val MAX_CONCURRENCY = 2        // Max 2 concurrent chunk requests
private const val MAX_OUTBOUND_BYTES_PER_WINDOW = 16L * 1024 * 1024 // per requester per 60 s
```
The window starts at 256 KB, grows by 32 KB per received chunk
(`grownChunkSize`, capped at `MAX_CHUNK_SIZE`) and halves on a timeout (not
below `MIN_CHUNK_SIZE`). **The cap must never exceed `MAX_CHUNK_BYTES`**: until
2026-10-07 it was 1 MB, so from the third request on every request was
rejected by the sender and re-queued unchanged — recorded videos stopped at
about 9 % (2 of 21 chunks). Pending ranges above 256 KB are split with
`splitToServable`; the sender-side bounds check is `chunkRequestRejection`.
`MediaChunkWindowTest` ties the two sides together. The outbound limit was
raised from 5 MB to 16 MB per 60 s per requester (≈ 270 KB/s), since 5 MB was
below normal Tor throughput and tripped mid-transfer; requests over it are
dropped and retried after the 90 s chunk timeout.

**AIMD Congestion Control.** Each download tracks a per-download AIMD state
machine tuned for Tor's characteristics:

- `currentChunkSize` starts at `128 KB`, `currentConcurrency` starts at `1.0`,
  `ssthresh` starts at `2.0`.
- **Slow start**: while `currentConcurrency < ssthresh`, each received chunk does
  `currentConcurrency += 1`.
- **Congestion avoidance**: once `currentConcurrency >= ssthresh`, each received
  chunk does `currentConcurrency += 1 / currentConcurrency` (sub-linear growth).
- **Multiplicative decrease**: on a chunk timeout, `ssthresh = max(1.0,
  currentConcurrency * 0.5)` and `currentConcurrency` resets to `1.0`.
- `currentConcurrency` is capped at `2.0` (the `MAX_CONCURRENCY` constant).
- `currentChunkSize` dynamically grows on success (up to `MAX_CHUNK_SIZE`) and
  shrinks on timeout (down to `MIN_CHUNK_SIZE`).
- New `MEDIA_REQUEST`s for additional chunks are only issued while
  `inflight.size < currentConcurrency.toInt()`.

This mirrors the algorithm documented for `hainet-social/src/congestion.rs`
and directly resolves the gap flagged in
[GAP_ANALYSIS.md §7](archived/GAP_ANALYSIS.md#7-congestion-control-for-media-chunks--absent-in-noslop).
For full detail see
[WIRE_PROTOCOL_REFERENCE.md §5](WIRE_PROTOCOL_REFERENCE.md#5-media-packet-family-6-types).

### 6.1.1 Media Access Control (`MediaManager.isMediaAuthorizedForSender`)

Evaluated for every `MEDIA_REQUEST` and every recovery request. **Deny by
default (Round B, D02).** Own identities (main and burnable) are always
allowed. Everyone else is decided only by the `media_owner` index
(`isAuthorizedByOwnerIndex`); a BLOCKED peer is refused outright. For each
owner row of the media id:
- `POST`/`COMMENT` with privacy `public` → anyone;
- `private` → the author only;
- anything else (friends) → the author and direct friends (`isFriend`:
  accepted and not temporary, and the contact is not bound to our burnable
  identity);
- `DM` → `ownerId == sender`;
- `GROUP` → members and admin of that group, minus `getBannedMembers()`.

Any match allows. Media with no owner row is refused. The legacy post, DM and
group table scans, the `.mine` sentinel check and the "any trusted peer"
fallback were removed; the index already covers every attachment the DAOs
store. Comment media had no allow path from `5f9a127` until the index.

**`accessKey` decision.** D02 also suggested issuing and requiring a per-media
`accessKey`. This is deliberately not done. Every request is now decided by
who the requester is, and a bearer key would not narrow that: anyone allowed
to see the post or message already receives the key with it, and anyone not
allowed is refused by identity regardless. Adding it would mean a new field in
signed post/comment/DM payloads, back-fill for existing media, and refusing
older clients' requests, for no extra protection. `MediaRequestPayload.access_key`
is accepted and ignored; `MediaOwnerDao.attachSecrets` still stores a key if
one ever arrives.

**Who the reply goes to (`replyOnionFor`, R6b/C03).** A requester stored as a
peer gets the reply at its stored onion. A requester that is not a contact
(e.g. a reader of a public post re-shared by someone else) is served only if
its `MEDIA_REQUEST` is signed (`mediaRequestSigningString`, domain
`noslop-media-req-v1`, see WIRE §6), the `timestamp` is within ±5 min, the
request has not been seen before (LRU of 4096), and the signature verifies
against `senderId`. The reply then goes to `deriveOnionAddress(senderId)`,
which only the key holder can host. Every refusal is logged at WARN (R6c).

**Which identity answers (`responderIdentity`).** Metadata, chunks and
`MEDIA_RECOVERY_FOUND` are sent as the local identity the request was
addressed to (`targetUserId`), else the identity the peer knows
(`IdentityRouter.knowsUsAsCreator`, §3.7.1), else main. The responder rate limit (16 MB per requester
per 60 s) now waits for the window to reset, up to 3 attempts, instead of
dropping the request.

**Requesting side.** `MediaManager.requesterIdentity` picks the identity a `MEDIA_REQUEST`, its `origin_onion` and the final `MEDIA_TRANSFER_ACK` are sent as:
- group media → our member key in that group (`groupMemberIdentity`);
- DM media → the identity bound to the contact (`contact_identity_*`);
- holder is not a peer at all → the burnable key (main if none);
- anything else → the burnable key towards a creator contact (`IdentityRouter.knowsUsAsCreator`, §3.7.1), else the main key.

Requests are addressed (`targetUserId` = the source peer, or the media's
`ownerId`) with hops=1 and are never gossiped. `startDownload` no longer sends
`ANNOUNCE_DISCOVERABLE` for any media; when no source onion is known it goes
straight to recovery. The download address for message media is the
authenticated sender's peer onion, falling back to `originNode`. Group
attachments are stamped with the sender's member identity
(`groupSenderIdentity`).

**Still open.** `handleMediaChunk` accepts any offset of a download in
progress from the source; the C17 whole-file SHA-256 check is what rejects a
corrupted result.

The `media_owner` table is maintained by the DAOs (`PostDao.insertPost`,
`CommentDao.insertComment`, `MessageDao.insertMessage`, edit/orphan/delete
paths), so every attachment is registered without callers having to remember.
Comment media inherits the parent post's privacy; unknown privacy is stored as
`friends`. `MediaOwnerDao.attachSecrets` adds an `accessKey`/`sha256` without
ever overwriting one. `NoSlopRepository.recordMediaDigest` stores a verified
C17 digest on all owner rows; `mediaDigestFor` returns it (or hashes the local
file and caches it) for re-serving v2-signed posts/comments through sync and
for `reissueLocalPostsWithCanonicalSignatures`, which keeps a valid v2
signature and upgrades a legacy one to v2 when the digest is known.

### 6.2 Storage Layout

`getMediaDirectory(type)` resolves to
`context.getExternalFilesDir(<Pictures|Movies|Music|Downloads>)/NoSlop/`
based on a `type` prefix match (`"image"`, `"video"`, `"audio"`, else
Downloads). Falls back to `context.filesDir` if external storage is
unavailable.

**Temporary Processing Cache.** Media compression and stream copy buffers created
prior to post creation use `context.externalCacheDir ?: context.cacheDir`. Writing
large temporary files (> 20 MB) directly to internal `context.cacheDir` causes
Android's `installd` daemon to purge them during active operations when internal storage
quotas are reached. `externalCacheDir` is exempt from `installd` internal quota purging,
ensuring compressed media persists long enough to be moved to permanent `NoSlop` media directories.

### 6.3 Auto-Download Policy (`MediaManager.checkAndAutoDownload`)

Gated by `MediaSettings` (JSON in `app_settings["media_settings"]`):
- `settings.enabled` — global kill switch (UI label: "Automatic Media Download").
- `metadata.type == "file"` — **file attachments are never auto-downloaded**.
  They must be manually tapped by the user to initiate sync. This guard runs
  before any trust or size checks.
- **Trust-based hierarchy** (replaces the earlier context-string approach):
  1. Look up `repo.peerDao.getPeerByPublicKey(authorId)` to determine trust.
  2. If `peer?.isTrusted == true` (a contact): requires
     `settings.autoDownloadFriends` to be enabled.
  3. If the peer is unknown or untrusted (a public broadcast): requires
     `settings.autoDownloadPublic` to be enabled. Toggling this ON in the
     Settings UI triggers a confirmation dialog warning the user that they
     will download 3rd-party media.
- `settings.maxFileSizeMB` — if `metadata.size > maxBytes && size > 0`, skip
  (a `size == 0` placeholder, as used by `MediaProxyService`'s synthetic
  metadata, bypasses this check). The Settings UI slider allows values from
  1MB to 1000MB (1GB), defaulting to 250MB.

### 6.4 Local Streaming Proxy (`MediaProxyService.kt`)

- Binds `ServerSocket(MEDIA_PROXY_PORT, backlog=100, 127.0.0.1)` (one port per build
  variant, §16.54) — a minimal hand-rolled
  HTTP/1.1 server (no framework) used so ExoPlayer/Coil/WebView can request
  `noslop://` content via ordinary `http://127.0.0.1:<MEDIA_PROXY_PORT>/stream?onion=...&id=...`
  URLs.
- Request handling:
  1. Parse request line manually (`readHttpHeaders` reads bytes until
     `\r\n\r\n`), reject non-`GET`/non-`/stream` with 400/404.
  2. Extract `onion` and `id` query params via naive `split("&")`/`split("=")`
     (no URL-decoding — query values must not contain `&` or `=`).
  3. **Disk-cache fast path**: if `MediaManager.getLocalFile(mediaId)` exists,
     stream it directly via `streamFile()` with a `Content-Length` header.
  4. **Mesh streaming path**: if not cached, calls
     `MediaManager.startDownload(...)` (creating placeholder `MediaMetadata`
     with `chunkCount=999` if no metadata is known yet — a sentinel meaning
     "unknown, terminate on completion flag instead of count"), then:
     - Subscribes to chunk arrivals via `MediaManager.subscribeToChunks`.
     - **Waits for chunk 0 specifically** before sending HTTP headers (so
       `Content-Type` sniffing by ExoPlayer/Coil sees real data from byte 0),
       polling with a 10s timeout per attempt.
     - Once chunk 0 arrives, sends `200 OK` headers with
       `Connection: close`, `Accept-Ranges: none`, `Cache-Control:
       public, max-age=3600` (no `Content-Length` — chunked/streamed
       indefinitely until close).
     - Sequentially writes chunks in order using a `TreeMap<Int,
       ByteArray>` reorder buffer + `LinkedBlockingQueue` for out-of-order
       arrivals, with a **120-second** poll timeout per subsequent chunk.
- `buildProxyUrl(onionAddress, mediaId)` is the single function other layers
  call to get a consumable `http://127.0.0.1:<MEDIA_PROXY_PORT>/stream?...` URL.

### 6.5 Thumbnail Pipeline (Milestone 49)

Mesh posts with media generate a small, high-compression Base64 thumbnail
(`MediaMetadata.thumbnailB64`) embedded directly in the `POST` gossip packet —
peers can render a preview immediately without waiting for the full chunked
transfer.

The `BlurredImageBackground` composable (in `MediaComponents.kt`) renders
this thumbnail as both a blurred background fill and a centered foreground
image. The `error` and `fallback` painters are explicitly set to the Base64
thumbnail bitmap, ensuring the preview persists permanently if the high-res
clearnet URL is empty or fails to load (common for mesh-native posts).

### 6.6 Download Resume (`MediaManager.startDownload`)

Downloads survive app restarts. When `startDownload()` is called for a media
item that already has an existing `.part` file on disk:

1. If `0 < partFile.length() < totalBytes` — the download resumes from the
   existing byte offset. `contiguousBytes` and `nextRequestOffset` are set to
   `partFile.length()`, and the progress bar immediately shows the correct
   percentage.
2. If `partFile.length() >= totalBytes` — the part file is already complete
   and is finalized immediately without re-downloading.
3. If the part file is zero bytes — it is deleted and the download starts
   fresh.

This replaced the previous behavior where `startDownload()` unconditionally
called `dl.partFile.delete()`, forcing every download to restart from 0%
after an app kill/restart.

### 6.7 Media Compression Pipeline

Media attachments are automatically compressed before being stored in the
mesh media directory and broadcast to peers. This runs in both the feed post
composer (`UnifiedFeedTab.kt`) and the DM composer (`ChatThreadScreen.kt`):

**Video transcoding** (threshold: > 20MB):
- Uses `VideoCompressor.compressVideo()` (Media3 Transformer) to transcode
  the video into a smaller format.
- A "Compressing... X%" progress indicator is shown during transcoding.
- The compressed file replaces the original attachment before
  `copyFileToMediaDirectory` is called.

**Image compression** (threshold: > 500KB):
- The image is decoded into a bitmap and proportionally scaled down to fit
  within a 1280×1280 pixel bounding box.
- Re-compressed as JPEG at 75% quality.
- The compressed file is only used if it is actually smaller than the
  original (failsafe for already-optimized images).

In the DM composer, `buildMediaMetadata()` is a `suspend` function that runs
on `Dispatchers.IO`, with a coroutine launched from `rememberCoroutineScope()`
on the send button click. This prevents the UI from freezing during
compression of large files.

---

## 7. Clearnet Aggregator

> **Role:** the aggregator is a built-in, user-controlled way to read open-web content inside the same app (routed over Tor by default) and to bring it onto the mesh. It can be switched off (`enable_aggregator`). As creators join the mesh it may become off by default and remain for public open sources.
>
> **Planned:** upgrades to the aggregator (proxy secret, official-API routes, source terms, default policy) are listed under "Clearnet aggregator" in `docs/PROJECT_STATUS.md`, Work Remaining.

### 7.1 HTTP Client Separation (`net/HttpClientProvider.kt`)

Per the `01-clearnet-aggregator.md` architecture proposal (now implemented):
- `rawClearnetClient: OkHttpClient` — no proxy, used for direct network fetches avoiding Tor (such as background update checks). Configured with a cascading DNS (System -> Cloudflare DoH -> Google DoH) to avoid DNS resolution failures.
- `torClient: OkHttpClient` — SOCKS5 proxy `127.0.0.1:TOR_SOCKS_PORT` (one port per build variant, §16.54), used by `MeshTransport` and mesh data paths.
- `activeClearnetClient: OkHttpClient` — dynamic proxy client. Returns `torClient` if the user has enabled "Use Tor for Clearnet" (default: true), otherwise returns `rawClearnetClient`. Used by `FeedParser` and `feeds/api/*Client` classes.

*Note on the optional API proxy:* YouTube, Reddit and Jamendo sometimes refuse Tor exits. When a proxy URL and secret are set (Settings, or `NOSLOP_PROXY_URL` and `NOSLOP_PROXY_SECRET` at build time), `YouTubeInternalClient` search, `RedditApiClient` and `JamendoApiClient` try it first and fall back to a direct request. Official builds set neither, so they always go direct (`NOSLOP_OPTIONAL_PROXY_V1`). The Worker is in `proxy/`; see §15.1.

### 7.2 Source Library (`SourceLibrary.kt`)

16 categories: Technology, Privacy & Security, Self-Hosting, Science, World
News, Open Source, Video Platforms, Social Clearnet, Lifestyle, Gaming,
Health, Automotive, Art, Photography, Music, Reddit.

~50 hardcoded RSS/Atom sources (`feedType ∈ {"rss","atom"}`) plus 14
API-backed virtual sources (`feedType = "api"`, `url` field is a service
identifier like `"youtube:trending"`, `"reddit:multi"`, `"nasa:apod"` —
**not** an actual URL).

### 7.3 API Client Roster (`feeds/api/`)

`PublicApiService.fetchItemsForCategory` is a big `when(category)` dispatcher
using a `supervisorScope` with `async/awaitAll` — each category launches
concurrent `fetchAsync(sourceId) { ... }` calls, where `fetchAsync` is a
no-op if `sourceId` is not in `activeApiSourceIds` and catches/logs
exceptions so one client failure doesn't block the others. Results are
`distinctBy { it.id }` deduplicated.

**Search recency filtering**: All user-initiated search categories
(`Search Videos`, `Search Audio`, `Search Images`, `Search Articles`, and
the `else` fallback) pass `recentOnly = true` to their respective API
clients, applying native date filters (YouTube: this year via protobuf
`params`; Reddit: `t=year`; Guardian: last 3 months via date
params). Category-based feeds (Technology, Science, etc.) are unaffected
and continue using natural trending/hot sorting.

| Client | Auth | Notes |
|---|---|---|
| `YouTubeInternalClient` | none | Primary YouTube integration via InnerTube API. Marked `requiresUserKey = false` in `ApiKeyRepository.SERVICES` (InnerTube proxy & direct fallbacks). Bypasses PoToken using TVHTML5 and native Android/iOS client spoofing. Prioritizes HLS streams for native ExoPlayer playback. |
| `InvidiousApiClient` | none | Last-resort stream resolver on a direct connection: `resolveStreamUrl` races Piped and Invidious instances when YouTube's own clients could not play a video. Not used over Tor. Searches through it were removed on 2026-11-06, because no public instance answered them. |
| `RedditApiClient` | none | `fetchSubreddit(sub, sort)`, `searchReddit(query, recentOnly)`, `searchRedditPage`. Reddit refuses its JSON listings on direct and Tor connections, so `fetchRss` reads the same listing's RSS address (`rssUrlOf`, `parseRssListing`): posts, links, images and thumbnails, no video stream. JSON, with HLS video, is used only through a configured proxy. Reddit has flagged RSS as a scraping target, so this may need revisiting. |
| `InternetArchiveClient` | none | `getPopularVideos()`, `getPopularAudio()`, `searchAudio(query)` — supports keyless MP3/FLAC music and podcast browsing. Each fetch has its own limit of 10 metadata lookups, and logs one INFO line: `fetched N of M results (dropped: reason count, ...)`. |
| `OpenverseApiClient` | none | `searchAudio(query)`, `searchImages(query)` — CC-licensed audio and photography, 5 min rate-limit cooldown |
| `NasaApiClient` | optional | `fetchAPOD()`, `searchImageLibrary(query)`. The image library needs no key. APOD uses the user's key, or `DEMO_KEY` on a direct connection; `DEMO_KEY` is blocked over Tor, so APOD is skipped there without a key. |
| `JamendoApiClient` | user client ID required | `searchTracks(query)` — CC-licensed music. Its terms require crediting the artist and Jamendo and a link to each track's Jamendo page: `author`, the excerpt, the card's source label and `url` do that. |
| `PexelsApiClient` | user key required | photos and videos, skipped silently if no key. Pexels Videos runs in Video Platforms and video search. Each item names the creator and links to its Pexels page, as Pexels asks. |
| `GuardianApiClient` | user key required | `searchArticles(recentOnly)`, `searchSection` |
| `VimeoApiClient` | user token required | `fetchFeatured(query, ...)`. Vimeo's video search requires a query. An Unauthenticated token is enough. |
| `PodcastIndexClient` | user key and secret required | `searchEpisodes`, supports `language`. Search finds shows, which have no audio, so the latest 3 episodes of up to 5 shows are fetched next, one request per show. |

`ApiKeyRepository.SERVICES` lists what each key unlocks, the sign-up page and the
steps to get it. Settings → Content → API Keys shows them in a sheet
(`ConfigureKeySheet`), with a Test key button (`ApiKeyTester`: one small real
request, and an answer that tells a refused key from a limit, a network failure
or a 403 that may just be Tor). Saving a key switches on the sources that use it
(`FeedRepository.enableSourcesFor`). Podcast Index takes a key and a secret in
two fields; the old combined `key:secret` form is still read. Keys left from
retired services (NewsAPI, Instagram, TikTok) are cleared on start.

**Saved sources (`data/SavedSources.kt`).** A `feed_sources` row holds its own
copy of a built-in source's address, title, type and category. On start and
before every sync, `savedSourceChanges` brings built-in rows in step with
`SourceLibrary`, keeping `isActive`, and deletes rows in
`SourceLibrary.retiredSourceIds`. Remove a source by moving its id to that list.
Sources the user added have ids of their own and are left alone.

**On and off.** A source runs only when it is on, in the feed and in searches
(`withoutSwitchedOff`). `isActive = false` on a saved row is off, and a source with
no row is not. Keyless sources used to run whatever their switch said, and the
next sync switched them back on.

**Hacker News search** is skipped when `useTorForClearnet` is set, because
Algolia answers 403 to Tor exits. The Hacker News RSS feed is not affected.

**Channel dates.** `ChannelMetadataResolver` gets a YouTube channel's id from
search results (`rememberChannelId`) or a channel search (`findChannelId`), and
the date from the feed-level `<published>` of the channel's Atom feed
(`YouTubeInternalClient.channelCreatedAt`). Only YouTube items are looked up.

### 7.4 Feed Sync Pipeline (`NoSlopRepository.refreshFeeds`)

1. Abort early if `isAggregatorEnabled() == false` (`app_settings["enable_aggregator"]`,
   default `true`).
2. Build the merged negative-keyword blocklist:
   `OFFICIAL_NEGATIVE_KEYWORDS` (hardcoded: `nude, porn, murder, rape, gore,
   nsfw, sex, kill`) `+ getUserNegativeKeywords()` (comma-separated string in
   `app_settings["negative_keywords"]`), `.distinct()`.
3. Pick a random language from `getLanguagePreference()` (comma-separated
   codes, default `"en"`) — milestone 79 notes this is randomized per sync
   when multiple languages are selected.
4. **RSS/Atom pass**: for each `feedDao.getActiveSourcesList()` entry where
   `feedType != "api"`, call `FeedParser.fetchAndParse(url, sourceId)`,
   filter items whose `"${title} ${excerpt}"` (lowercased) contains any
   blocklist term, insert survivors via `feedDao.insertItems` (Room
   `OnConflictStrategy.IGNORE` per `Daos.kt` — duplicates by primary key are
   silently dropped), update `source.lastFetchedAt` and `unreadCount`.
5. **API pass**: for each category in
   `(activeSources.mapNotNull{it.category} + userCategories).distinct()`:
   - Load per-category user keywords (`app_settings["keywords_$category"]`),
     prepending selected music/video genres for `"Music"`/`"Video Platforms"`.
   - Determine `categoryApiSourceIds`: explicit API sources the user enabled
     for this category, **or**, if the user selected the category but enabled
     zero API sources for it, **all built-in API sources for that category**
     (milestone 84, "Smart Source Fallback").
   - Call `PublicApiService.fetchItemsForCategory(...)`, apply the same
     negative-keyword filter, insert.

### 7.5 RSS Parsing & Sanitization (`FeedParser.kt`, 484 LOC)

- `resolveRssUrl(url)` (milestone 59): given a bare site URL, checks
  `<link rel="alternate" type="application/rss+xml|atom+xml">` tags in the
  fetched HTML first, then probes a fallback list of well-known paths
  (`/feed`, `/rss`, `/feed.xml`, etc.).
- `stripHtml` (milestone 66, rewritten from regex to `Html.fromHtml()`):
  removes `<code>`/`<pre>` blocks (milestone 35, "no slop") and uses
  Android's native C-backed HTML parser to avoid main-thread ANRs on large
  articles (e.g. ScienceDaily).
- Supports YouTube's `media:group` RSS extension (milestone 33) for
  thumbnail/description extraction without the YouTube Data API.
- Extracts the first content image for article previews (milestone 36).

### 7.6 Feed item retention (`NOSLOP_FEED_RETENTION_V1`, `data/FeedRetention.kt`)

`feed_items` only ever grew. A test device reached 31,521 rows, and every row
was reloaded after each write and walked again for each feed batch.

NoSlop has no server to ask what a user has seen, so the device must remember
it. The windows are ordered to keep that memory intact:

| Constant | Value | Meaning |
|---|---|---|
| `FRESHNESS_MAX_AGE_MS` | 60 days | What the Live Feed will show |
| `RETENTION_MS` | 75 days | How long a dated item stays stored, seen or not |
| `ENGAGEMENT_RETENTION_MS` | 90 days | How long the viewed and swiped records last |
| `FETCH_GRACE_MS` | 7 days | Nothing leaves this soon after being fetched |
| `MAX_UNREAD_ITEMS` | 10,000 | Unread items kept at most, oldest fetched removed first |
| `RUN_INTERVAL_MS` | 1 day | Minimum gap between runs (`feed_retention_last_run` in `app_settings`) |

An item can't leave storage while it is still young enough to be served, and
the viewed and swiped records outlive the item. `FETCH_GRACE_MS` exists because
search can bring in older items.

`FeedRepository.pruneFeedItemsIfDue` runs four `FeedDao` queries in order:

1. `deleteStaleItems`: dated items past `RETENTION_MS` and past the fetch grace,
   skipping `ARCHIVAL_SOURCES`.
2. `deleteStaleUnreadItems`: unread items fetched more than `RETENTION_MS` ago, from
   any source. This is what clears undated and archival rows nobody opened.
3. `getRemovableUnreadCount`, then `deleteOldestUnreadItems` for anything over
   the cap, ordered by `createdAt`, then `publishedAt`.

Every query exempts `isSaved` rows and ids in `viewed_history`, which the
History tab needs. A `viewed_history` row lasts `ENGAGEMENT_RETENTION_MS`, and after
that its item is treated like any other. Undated items and `ARCHIVAL_SOURCES` have no age filter, so
a refetch can bring them back at any time. For those the stored read flag is
the memory, so a read row stays.

It runs 45 s after the view model starts and after each `FeedSyncWorker` sync.
`FeedRetention.isDue` also treats a clock set backwards as due. A run logs one
`FEED` line:

```
Feed retention: 31538 rows, removed 3416 stale, 3030 unread and 4011 over the cap, 21081 left, in 1115ms
```

Tests: `FeedRetentionTest`.

---

## 8. Clearnet-to-Mesh Bridge

### 8.1 Deterministic Anchor IDs

`NoSlopRepository.reactToFeedItemWithType(item, reactionType)`:
```kotlin
val urlBytes = clearnetUrl.toByteArray()
val hash = SHA3-256(urlBytes)                       // org.bouncycastle SHA3Digest(256)
val anchorId = "clearnet_" + hash.hexString().take(16)
```
This 16-hex-char-suffixed ID is **deterministic per URL** — any node that
shares the same clearnet URL converges on the same `anchorId`, so reactions/
comments from different users on the same article land on the same mesh
`POST` (matches the "canonical post-ID derivation scheme" called out as a
"needs to be built" item in the README's Phase 2 section, but **is** already
implemented in the current `reactToFeedItemWithType`).

### 8.2 Anchor Creation Flow

1. `postDao.hasPost(anchorId)` — if `0` (doesn't exist locally yet):
2. `composeAndBroadcastPost(content = "🔥 Shared Clearnet Post: ${item.title}",
   clearnetUrl, clearnetTitle = item.title, clearnetThumbnailUrl =
   item.thumbnailUrl, postIdOverride = anchorId)` — this both inserts a local
   `MeshPost` row **and** broadcasts a `POST` packet (hops=6) carrying the
   `clearnet_*` fields.
3. `reactToMeshPost(anchorId, reactionType)` — signs and broadcasts a
   `REACTION` packet against `anchorId`, toggling add/remove based on whether
   `reactionDao.getReactionById("${anchorId}_${myPubKey}_${reactionType}")`
   already exists.

Note: step 2 only runs if the anchor doesn't exist **locally** — there is no
network round-trip to check whether some *other* peer has already created
the anchor for this URL before broadcasting a new `POST`. In practice this is
fine because `anchorId` is deterministic, so even if two peers both broadcast
a `POST` with the same `id` for the same URL, `postDao.insertPost` (REPLACE
or IGNORE per the entity's conflict strategy) converges them to one row
either way — but it does mean the same anchor `POST` payload may be
gossiped multiple times by different originating peers.

### 8.3 UI-Level Wiring

- `UnifiedFeedTab.kt`'s `FullScreenMeshCardV2` renders Like/Share/Comment overlays
  for both `UnifiedItem.Mesh` and `UnifiedItem.Feed` (clearnet) variants.
- For clearnet items, `onShare = onShareToMesh` opens the "Share to Mesh"
  confirmation dialog (`showShareDialog` state), which calls
  `composeAndBroadcastPost(clearnetUrl=..., clearnetTitle=...)` directly
  (a user-initiated share, separate from the like/comment anchor flow above).
- Mesh posts carrying `clearnetUrl` render a "View on Clearnet" button that
  fires `Intent.ACTION_VIEW` with the original URL.
- Per milestone 90, clearnet feed items themselves have Like/Comment buttons
  **removed** from the unified feed — engagement is funneled through the
  mesh anchor post instead ("Interaction Isolation").
- Mesh broadcasts in the composer default to `friends` privacy. Explicitly selecting `public` triggers a warning dialog to educate the user that public posts will be gossiped over daisy-chained peers beyond direct friends.

---

## 9. Tor Integration

### 9.1 Embedded Daemon Lifecycle (`TorService.kt`)

State machine: `IDLE -> STARTING -> PROXY_READY -> READY` (or `-> FAILED` from
any state). `IDLE` is the deliberate initial state (a documented fix —
initializing to `STARTING` caused the start-guard to bail on the first cold
launch).

`startTor(context, privateKeyB64?)`:
1. Guard: no-op if already `READY`/`STARTING`/`PROXY_READY` (but always
   updates `currentPrivateKeyB64` even when skipping).
2. `writeTorrc(context)` — writes `ControlPort 9051\nCookieAuthentication 1\n`
   to the `tor-android`-managed torrc path. (Note: `docs/ANALYSiS.md` item 6
   says `CookieAuthentication 0` is used; the code as read sets
   `CookieAuthentication 1`. `registerHiddenService`'s `AUTHENTICATE` command
   sends no cookie/password regardless, which would only succeed under
   `CookieAuthentication 0` — **this is a discrepancy worth re-verifying
   against the actual running torrc**, since `1` would require reading the
   auth cookie file to authenticate successfully.)
3. Registers a `BroadcastReceiver` for `org.torproject.jni.TorService.ACTION_STATUS`,
   mapping `STATUS_ON -> READY` (+ `triggerRegistration()`), `STATUS_OFF ->
   FAILED`, `STATUS_STARTING -> STARTING`.
4. Starts `org.torproject.jni.TorService` via `Intent(ACTION_START)`.
5. **Self-healing bootstrap loop** (coroutine): waits for SOCKS5 (`waitForProxy`,
   45s timeout) → `PROXY_READY`; then up to 20 attempts × 5s delay calling
   `checkTorConnection()` (fetches `https://check.torproject.org/` through the
   SOCKS5 proxy, looks for the string "Congratulations. This browser is
   configured to use Tor.") → `READY` + `triggerRegistration()`. This loop
   exists as a fallback for missed `STATUS_ON` broadcasts.
6. **Connectivity blip resilience**: transient network interruptions (e.g.,
   Wi-Fi ↔ mobile data switches) no longer force the Tor state to `FAILED`.
   Previously, the `STATUS_OFF` broadcast handler would set `FAILED` and
   trigger a full daemon restart, which caused `SIGABRT` crashes in
   `libtor.so` (the native Tor library does not tolerate being forcefully
   killed mid-circuit). The handler now allows the daemon to recover
   gracefully on its own, only surfacing `FAILED` if it cannot re-establish
   circuits after the bootstrap loop's timeout.

### 9.2 Hidden Service Registration

`registerHiddenService(privateKeyB64?, onAddressReady)`:
1. `waitForControlPort(10s)` — polls TCP connect to `127.0.0.1:9051`.
2. Opens a raw `Socket` to the control port, sends `AUTHENTICATE\r\n`.
3. Builds key parameter:
   - If `privateKeyB64` provided: `getRawEd25519Seed(privateKeyB64)` →
     `"ED25519-V3:<seed>"` (persistent address tied to identity key).
   - Else: `"NEW:ED25519-V3"` (ephemeral — used during onboarding before an
     identity exists).
4. Sends `ADD_ONION <keyParam> Flags=Detach Port=9999,127.0.0.1:<MESH_LISTEN_PORT>` (§16.54).
5. Reads multi-line response (`250-...` lines until `250 ` or a `5xx` line).
6. Extracts `ServiceID=<...>` → `<ServiceID>.onion`.
7. **Collision handling** (milestone 47): if response contains `"550 Onion
   address collision"` (the hidden service is already registered from a
   previous app session) and `privateKeyB64` is available, **derives** the
   onion address locally via `deriveOnionAddress` and still fires
   `onAddressReady` — so the UI updates even though `ADD_ONION` itself
   didn't return a fresh `ServiceID`.
8. **Re-registration after a daemon restart (2026-10-07)**: services added
   with `ADD_ONION` live only inside one Tor process, so
   `forgetRegisteredHiddenServices(reason)` clears `activeMainServiceId` /
   `activeBurnableServiceId` on `STATUS_OFF`, in `stopTor` and when a daemon
   starts. Previously the "already active" bookkeeping survived the restart,
   `ADD_ONION` was skipped and the node's onion stayed unreachable until the
   app was killed. `registeredServiceIds()` exposes the bookkeeping for
   diagnostics.

**Other lifecycle fixes (2026-10-07).** When Android refuses to start the Tor
service from the background, `startBlockedInBackground` is set (state stays
`IDLE`) and `awaitReady` returns `false` immediately instead of waiting out its
timeout; the flag clears on the next successful start. The connectivity
callback now also handles `PROXY_READY`: a Tor started while offline parks
there, and when a network becomes available (and no bootstrap job is running)
`confirmBootstrapThenPromote()` re-checks and promotes it to `READY`. Tor still
stops in the background when `NoSlopForegroundService` is not running (it runs
only with the background-mesh setting on); this is a known limitation, not a
regression.

### 9.3 Onboarding-to-Identity Transition

During onboarding, Tor is started with `privateKeyB64 = null` (ephemeral
onion). Once the user's permanent identity is generated and saved
(`NoSlopRepository.saveLocalIdentity`), `TorService.updateKeyAndRegister(keys.privateKeyB64)`
is called — if `_torState.value == READY`, this immediately
`triggerRegistration()`s again, this time with the persistent key, replacing
the ephemeral onion with the identity-derived one.

---

## 10. Data Model (Room, version 21)

| Entity / Table | Primary Key | Notable Fields | Indices |
|---|---|---|---|
| `feed_sources` | `id` | `url` (unique), `title`, `feedType`, `category`, `lastFetchedAt`, `unreadCount`, `isActive`, `addedDuringOnboarding`, `channelCreatedAt` | unique on `url` |
| `feed_items` | `id` | `sourceId`, `title`, `url`, `excerpt`, `thumbnailUrl`, `publishedAt`, `isRead`, `isSaved`, `fullContent`, `mediaUrl`, `mediaType`, `apiSource`, `channelCreatedAt` | on `sourceId` |
| `peers` | `publicKeyB64` | `handle`, `tripcode`, `onionAddress`, `encPublicKeyB64`, `isTrusted`, `lastSeenAt`, `customFolder`, `isTemporary`, `isDiscoverable`, `isCreator`, `fundMeLink`, `bio`, `relationship` (`PeerRelationship`: `NONE`/`OUTGOING_PENDING`/`INCOMING_PENDING`/`ACCEPTED`/`BLOCKED`), `pendingNonce`, `pendingEncKey`, `verifiedFingerprint` | — |
| `media_owner` | (`mediaId`, `ownerType`, `ownerId`) | `ownerType` `POST`/`COMMENT`/`DM`/`GROUP`; `ownerId` post id / comment id / counterparty key / group id; `privacy` (`public`/`friends`/`private`/`group`); `authorPub`; `accessKey`?; `sha256`?; `createdAt` | on `mediaId` |
| `mesh_posts` | `id` | `authorPublicKeyB64`, `authorHandle`, `authorTripcode`, `content`, `timestamp`, `signature`, `mediaUrl`, `mediaType`, `gossipCount`, `privacy`, `thumbnailB64`, `clearnetUrl`, `clearnetTitle`, `clearnetThumbnailUrl`, `clearnetMediaType`, `mediaSize`, `deletionBroadcasts` | — |
| `chat_messages` | `id` | `chatWithPeerPub`, `senderPub`, `ciphertext`, `nonce`, `timestamp`, `isRead`, `mediaId`, `mediaType` | on `chatWithPeerPub`, on `timestamp` |
| `mesh_comments` | `id` | `postId`, `authorPublicKeyB64`, `authorHandle`, `content`, `timestamp`, `signature`, `parentCommentId`, `mediaId`, `mediaType` | on `postId` |
| `mesh_reactions` | `id` (format `"${postId}_${authorPubKey}_${reactionType}"`) | `postId`, `authorPublicKeyB64`, `reactionType`, `timestamp`, `signature` | — |
| `mesh_votes` | `id` (format `"${postId}_${authorPubKey}_${voteType}"`) | `postId`, `authorPublicKeyB64`, `voteType`, `timestamp`, `signature` | Separates upvotes/downvotes from emoji reactions |
| `comment_votes` | `id` (format `"${commentId}_${authorPubKey}_${voteType}"`) | `commentId`, `authorPublicKeyB64`, `voteType`, `timestamp`, `signature` | Votes scoped to comments |
| `viewed_history` | `id` (auto-gen) | `itemId`, `itemType`, `viewedAt` | `itemId` |
| `swipe_tracker` | `itemId` | `swipeCount`, `lastSwipedAt` | — |
| `app_settings` | `key` | `value` (string, often JSON) | — |

`app_settings` is the catch-all KV store for: identity public data
(`local_*`), onboarding/session flags, `media_settings` (JSON),
`mesh_filter_settings` (JSON — see §4.6), per-category
keyword lists (`keywords_<Category>`), `selected_categories`,
`selected_music_genres`, `selected_video_genres`, `negative_keywords`,
`pending_dm_outbox` / `pending_dm_outbox_meta` (§19.2),
`group_admin_sync_ts_<groupId>` (last applied admin `GROUP_SYNC`, replay guard),
`language_preference`, `creator_keywords`, `banned_channels` (comma-separated blacklist),
`channel_cutoff_enabled`, `channel_cutoff_year`, `channel_cutoff_month`,
`enable_aggregator`, `user_profile` (JSON), `dm_all_tab_hidden` (`"true"`/`"false"`).

**Peer trust invariant (review D01, 2026-10-07).** `relationship` is the only
source of truth. `PeerDao.insertPeer` is the only write path and stores
`Peer.withNormalizedTrust()`, so `isTrusted == (relationship == ACCEPTED)` on
every row (`insertPeerRow` is the raw REPLACE). `Peer.isFriend` (`ACCEPTED &&
!isTemporary`) is the friends-only rule used by sync and the gossip filters.
Presence changes go through `updatePresence` / `markOffline` /
`setDiscoverableFlag`, never a whole-row re-insert. Related `app_settings`
keys: `requested_identity_<pub>` (identity a pending requester addressed),
`contact_identity_<pub>` (bound only on accept), `declined_request_<pub>`
(nonce of a request the user declined).

Database migrations (`MIGRATION_1_2` through `MIGRATION_20_21`) safely preserve data across schema updates. `MIGRATION_20_21` added `creator_cards` and backed up then cleared legacy payment links (§16.72, `Migration20To21Test`). `MIGRATION_19_20` added `subscriptions`, `followers`, `creator_prefs` and `discovery_cache` (§16.70, `Migration19To20Test`). `MIGRATION_15_16` added `group_chats.revision`; `MIGRATION_16_17` added `peers.relationship`, `pendingNonce`, `pendingEncKey`; `MIGRATION_17_18` added `chat_messages.isLegacy` and `deliveryStatus`; `MIGRATION_18_19` added `peers.verifiedFingerprint` and the `media_owner` table (back-filled from all existing attachments), forced burnable-identity contacts to `isTemporary = 1` and re-derived `isTrusted` from `relationship` (`Migration18To19Test`). `MIGRATION_12_13` introduced `pending_group_messages` and Keystore message encryption, `MIGRATION_13_14` re-encrypted legacy group messages with mandatory AAD binding (`$groupId|$msgId`), and `MIGRATION_14_15` added `bannedMembersJson` to `group_chats` for decentralized group moderation.

---

## 11. Background Work

- **`NoSlopForegroundService`** (`mesh/NoSlopForegroundService.kt`): an Android 8+ compliant Foreground Service bound to `TorService`. It posts an ongoing "Mesh Sync" notification to prevent the OS from aggressively killing the Tor daemon and mesh networking listeners when the app goes into the background. Its content intent uses `FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_SINGLE_TOP`, so returning through the notification reaches the running activity rather than recreating the task (§16.33).
- **`FeedSyncWorker`** (`feeds/FeedSyncWorker.kt`): a `CoroutineWorker`
  registered via `WorkManager` as a `PeriodicWorkRequest` with a **15-minute**
  interval, constrained to `NetworkType.CONNECTED`. Calls
  `repository.refreshFeeds()`, then `pruneFeedItemsIfDue()` (§7.6).
- Mesh listener (`MeshTransport.startListening()`) and
  `MediaProxyService.start()` are started once from `NoSlopApp.onCreate()` as
  application-lifetime singletons (milestone 17 — previously these were
  re-initialized per-repository-instance, causing port-rebind exceptions when
  `FeedSyncWorker` spun up a new repository in the background).

---

## 12. Build Configuration

| Setting | Value |
|---|---|
| `applicationId` | `com.noslop.app` (`github` flavor) / `com.noslop.me.app` (`play` flavor) |
| `compileSdk` / `targetSdk` | 37.1 (`release(37) { minorApiLevel = 1 }`, required by `tor-android` 0.4.9.13+) / 36 |
| `minSdk` | 24 (`app/build.gradle.kts`) — matches [BUILD.md](BUILD.md), which previously stated 26; that doc has been corrected to 24. |
| `versionCode` / `versionName` | 83 / `0.8.3-alpha` |
| ABIs | `armeabi-v7a, arm64-v8a, x86, x86_64` (`useLegacyPackaging = true` for jniLibs — required by `tor-android`) |
| Java/Kotlin target | 11 |
| Compose | enabled, via Compose BOM |
| Signing | `release` build type reads `NOSLOP_STORE_FILE`/`NOSLOP_STORE_PASSWORD`/`NOSLOP_KEY_ALIAS`/`NOSLOP_KEY_PASSWORD` Gradle properties; `debug` uses the default debug keystore |
| ProGuard | `release` has `isMinifyEnabled = true`, `isShrinkResources = true` (R8 full mode). Rules in `app/proguard-rules.pro`: `tor-android`; Bouncy Castle **provider packages only** (`org.bouncycastle.jce.provider.**`, `org.bouncycastle.jcajce.provider.**`, `org.bouncycastle.pqc.jcajce.provider.**`, plus `-dontwarn org.bouncycastle.**`; round E5 — the app calls the lightweight API directly, so R8 keeps what it uses, and nothing asks the provider for an algorithm by name); Gson's `TypeToken` rules (E2b; app code uses no `TypeToken`); Room, mesh packets and settings models. Unit tests run the unshrunk debug build, so check a release build with [BUILD.md §8](BUILD.md#8-releasing-an-update) after any rule or dependency change. `ReleaseBuildRulesE5Test` fails if the Bouncy Castle keep-all rule returns. |

### Key Dependencies

- **Tor**: `info.guardianproject:tor-android:0.4.9.14` (jtorctl and netcipher
  were removed, C24; control goes through `TorControlChannel`, §17.1)
- **Crypto**: `org.bouncycastle:bcprov-jdk15to18:1.78.1` (Lazysodium and JNA were removed, C13)
- **Networking**: `okhttp` and `okhttp-dnsoverhttps` 4.12.0, both from
  `gradle/libs.versions.toml` (§14 item 8), `gson:2.10.1`
- **Media**: `androidx.media3` **1.11.1** (`exoplayer`, `transformer`,
  `effect`, `exoplayer-hls`, `exoplayer-dash`, `ui`, `datasource-okhttp`; all
  seven on one version, round E5). Since 1.4 the player calls the
  `LoadControl` methods that take a `PlayerId` / `Parameters`, and the old
  ones throw by default, so `AdaptiveTorLoadControl` (`ui/PreloadManager.kt`)
  implements the ten methods `DefaultLoadControl` does (`onPrepared`,
  `onTracksSelected`, `onStopped`, `onReleased`, `getAllocator`,
  `getBackBufferDurationUs`, `retainBackBufferFromKeyframe`,
  `shouldContinueLoading`, `shouldStartPlayback`, `shouldContinuePreloading`):
  lifecycle calls go to both inner controls (preload and on-screen),
  decisions to the active one. A player built on screen keeps 60 s of back
  buffer and a preload keeps none. A claimed warm player stays at none, because
  ExoPlayer reads both back-buffer settings once, when the player is built.
  Media3 1.9+ needs API 23; minSdk is 24. Tested (unit: `AdaptiveTorLoadControlE5Test`, `ReleaseBuildRulesE5Test`).
- **Security**: `androidx.security.crypto` (alpha, per `libs.versions.toml`)
- **Persistence**: Room (`runtime`, `ktx`, `ksp` compiler)
- **QR**: `zxing:core` 3.5.3 (ML Kit removed, C12)
- **Camera**: `androidx.camera.*` (`core`, `camera2`, `lifecycle`, `view`)
- **Background**: `androidx.work.runtime.ktx`
- **Testing**: JUnit, MockK, `kotlinx-coroutines-test`, Robolectric

### Permissions (`AndroidManifest.xml`)

`INTERNET`, `ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS` (API 33+; asked for
at run time since 2026-11-11, §16.39), `CAMERA` (optional feature, for QR scanning),
`RECEIVE_BOOT_COMPLETED` (WorkManager rescheduling), `FOREGROUND_SERVICE` and
`FOREGROUND_SERVICE_DATA_SYNC` (required for `NoSlopForegroundService`, see
§11). `android:allowBackup="false"` — OS-level backup is disabled in favor of
the app's own encrypted export. Two services are declared, both
non-exported: `org.torproject.jni.TorService` and
`.mesh.NoSlopForegroundService` (`foregroundServiceType="dataSync"`). A
custom `network_security_config.xml` is referenced for strict TLS with
whitelisted cleartext exceptions (milestone 8).

---

## 13. Future Architecture: HUBs / HAI-Net Hub Client

While NoSlop currently operates as a standalone, self-contained node running its own embedded Tor daemon, future iterations of the HAI-Net ecosystem conceptualize a "Local Hub" mesh (e.g., desktops or NAS devices acting as always-on master nodes).

In this architecture, NoSlop serves as a `SLAVE_FRONTEND` client to a user's **HUB**. This Home HUB acts as the primary sovereign backup for the user's mesh Identity, encrypted data, and media library. Instead of maintaining a full local mesh stack and embedded Tor daemon on mobile, the app connects directly to the user's remote HUB via a private, authenticated onion address. This model aligns with gChat's dual hidden service architecture and is the planned avenue for long-term scalability and data persistence. The concrete, phased implementation plan for this transition lives in [HUB_INTEGRATION_PLAN.md](archived/HUB_INTEGRATION_PLAN.md); Phases 1 and 2 (Headless Deployment, Authentication, and Active-Passive Tor Routing) are fully implemented:
- **Active-Passive Identity**: NoSlop dynamically disables its local Tor hidden service when a Hub is linked, falling back to treating its embedded Tor daemon purely as an outbound SOCKS5 proxy to reach the Hub's persistent `.onion` API endpoint (`invokeHubApi`).
- **Intelligent Edge Relay**: The Hub is *not* a dumb buffer. NoSlop periodically pushes its Contacts list to the Hub (`sync_push_peers`). The Hub listens on Port 9999, runs incoming traffic through its native `GossipEngine` and `TrustFirewall` (dropping spam and expired TTLs at the edge), and holds only valid packets in memory for the mobile app to securely poll (`sync_pull_packets`).
- **Phase 3 (Active)**: SQLite persistence is now active on the Hub (`social.db`). NoSlop performs bi-directional sync, pushing live mesh packets and pulling historical DMs, Posts, and Contacts down to the mobile client on connect. The mobile app automatically injects an `Admin AI` peer contact mapped to the Hub's node ID, allowing seamless E2EE interaction with the Hub's persona agent.

---

## 14. Known Discrepancies Between Documentation and Code

(Cross-referenced in more detail in [GAP_ANALYSIS.md](archived/GAP_ANALYSIS.md).)

Several discrepancies previously tracked here have since been **resolved in
the code or in the relevant doc** — kept below, struck through, so the fix
is traceable rather than silently disappearing:

1. ~~README's "End-to-end encrypted DMs" prose says AES-256-GCM; Tech Stack
   table says ChaCha20-Poly1305.~~ **Fixed** — the README prose now also says
   ChaCha20-Poly1305; both sections agree.
2. ~~`CryptoService.kt`'s class KDoc says DM crypto is "ECDH (P-256) ... ->
   SHA-256 -> AES-256-GCM".~~ **Fixed** — the KDoc now correctly reads
   "X25519 key agreement -> SHA3-256 -> ChaCha20-Poly1305", matching §3.5.
3. `docs/archived/PROJECT_STATUS_HISTORY.md` milestone 14 describes MeshTransport retries as
   "up to 3 times with 2s/4s backoff"; the code implements 5 attempts with
   `attempt*3000ms` backoff (see §4.1). **Still open** — the history file's
   milestone log is a historical record of what shipped *at the time* and
   isn't being retroactively edited; §4.1 above is the authoritative current
   description.
4. ~~`docs/archived/ANALYSiS.md` item 6 states `CookieAuthentication 0`;
   `TorService.writeTorrc` writes `CookieAuthentication 1`, while
   `registerHiddenService` authenticates with a bare `AUTHENTICATE\r\n` (no
   cookie).~~ **Resolved 2026-09-02** — the torrc did write
   `CookieAuthentication 0`, and the bare `AUTHENTICATE` matched it, which is
   why control worked and why any app on the device could also use it. All
   control access now goes through `TorControlChannel`; see §17.1. Empty
   authentication is retained deliberately, with socket file permissions as the
   access control.
5. ~~`docs/BUILD.md` states `minSdk = 26`; `app/build.gradle.kts` sets
   `minSdk = 24`.~~ **Fixed** — BUILD.md now states 24.
6. ~~`docs/PACKET_SCHEMA.md`'s `POST` field table omits
   `clearnet_thumbnail_url`.~~ **Fixed** — PACKET_SCHEMA.md now includes it
   (and `author_avatar_b64`, which was also missing).
7. README's "Implemented" callout under Clearnet-to-Mesh Broadcasts now
   correctly states that the `REACTION`/anchor-ID pipeline is live — this
   item, previously flagged as the README being out of date, **is fixed**.
8. ~~The `okhttp` (4.10.0) vs `okhttp-dnsoverhttps` (4.12.0) version
   mismatch noted in §12.~~ **Fixed 2026-09-02** — the catalog is aligned on
   4.12.0 and `okhttp-dnsoverhttps` is declared there rather than hardcoded.
9. The `mvp/` tree is not in `settings.gradle.kts` and does not build. README
   previously called it the canonical codebase; that claim is corrected, but
   the directory is still 2.8MB of dead weight in the repo. **Open.**
9. ~~This document's §2 package-layout table and architecture diagram listed
   `NoSlopDatabase.kt` as Room "version 16" / "version 20" in two places,
   while §10 and the header correctly said v5.~~ **Fixed** — both now read
   v5, matching `@Database(version = 5, ...)`.
10. ~~§4.4's dispatch table and §5.2's payload-type table described an
    earlier ~11-handler, single-file version of `MeshPacketHandler` and were
    marked "Superseded" pointing elsewhere for current info, while
    `docs/PACKET_SCHEMA.md` separately duplicated a partial (8-type) field
    catalog.~~ **Fixed** — `docs/PACKET_SCHEMA.md` has been merged into
    `WIRE_PROTOCOL_REFERENCE.md` (now the single complete catalog, 24 types),
    and §4.4/§5.2 here were rewritten as short pointers to it instead of
    maintaining a second, drifting copy. The merge also corrected several
    factual errors carried by both old docs: the `IDENTITY_UPDATE` signed
    string uses the payload's actual `handle` field, not `displayName`;
    `EDIT_POST`/`DELETE_POST` signed strings include `authorId`, which both
    docs previously omitted; `ANNOUNCE_PEER`'s signed string
    (`authorId|timestamp`) is directly resolvable from `MeshSocialRepository`
    and isn't actually "unconfirmed" as previously written; and the presence
    heartbeat *does* actively flip `Peer.isOnline = false` on a 3-minute
    timeout sweep, contrary to a prior claim that Room was never written back
    to on timeout.
11. ~~GAP_ANALYSIS.md §6 stated relay nodes have no zero-copy chunk
    forwarding.~~ Chunk forwarding was later implemented and then **removed
    in Round B** (D03): media is now point-to-point only. See
    [WIRE_PROTOCOL_REFERENCE.md §6.2](WIRE_PROTOCOL_REFERENCE.md#62-chunk-forwarding--removed-round-b).
12. ~~`GossipService.broadcast` discards the return value of `pushPacketToHub`
    and has no direct-Tor fallback.~~ **Fixed** — `GossipService.broadcast`
    checks `pushed` from `pushPacketToHub` and explicitly logs a warning and
    falls through to the direct Tor peer broadcast loop if the Hub is offline
    or unreachable.

---

## 15. Privacy & Security Architecture & Implemented Hardening Measures

An architectural audit of the legacy Android app codebase (`app/`) evaluated the privacy and security guarantees of key components, resulting in comprehensive security hardening implementations across the framework:

### 15.1 Optional Cloudflare Worker API Proxy (`proxy/`)
- **Purpose**: When a proxy URL and secret are set, API clients (`YouTubeInternalClient` search, `RedditApiClient`, `JamendoApiClient`) send search requests to it, so API providers don't see a Tor exit. `ProxyAuth.isConfigured` needs both; official builds set neither and go direct (`NOSLOP_OPTIONAL_PROXY_V1`). The Worker's allow list, rate limits and key rotation are described in `proxy/README.md`. The owner's own Worker (`yt-proxy.megadreamland.workers.dev`) was deleted on 2026-11-11.
- **Dynamic HMAC Request Signing**: Standard requests generate dynamic HTTP headers `X-Proxy-Timestamp` and `X-Proxy-Signature` (`HMAC-SHA256(timestamp:payload, PROXY_SECRET)`), eliminating reliance on raw static secrets.
- **Tor Circuit Cycling & Fallbacks**: If proxy requests return HTTP 403 or 429 rate limit responses over Tor, `YouTubeInternalClient` moves to a new circuit by bumping the video's stream nonce (§18.3). No process-wide `SIGNAL NEWNYM` is sent. When `useTorForClearnet = true`, all direct fallbacks strictly execute through `activeClearnetClient` (routed over Tor SOCKS5).
- **API Metadata vs. Media Stream Bytes**: Cloudflare Worker only proxies API JSON queries. Actual video/audio stream playback bytes (`googlevideo.com`, `jamendo.com`, `v.redd.it`) bypass `yt-proxy` and are fetched directly via `activeMediaClient` (`activeClearnetClient`).

### 15.2 OTA Update Check & Release Integrity Validation
- **Source (`NOSLOP_GITHUB_UPDATES_V1`)**: `UpdateChecker` reads `/repos/DeveLooped-INC/NoSlop/releases/latest` on the GitHub API and nothing else (the public repository since 0.8.3-alpha; 0.8.2-alpha and older read `gaborkukucska/NoSlop`). Only the `github` flavour runs it. The website is not consulted: it runs on a laptop behind a 5G link, and while it listed the APK, the release's file list was never read. Pure rules are in `UpdatePolicy`. Tests: `UpdatePolicyTest`.
- **Rate limits**: unauthenticated API calls are limited per IP, which an exit shares with everyone on it. Each call therefore gets up to three tries (`GITHUB_ATTEMPTS`), each on its own isolated circuit, and a check runs at most once an hour (`MIN_CHECK_INTERVAL_MS`) unless a known update still has no checksum.
- **Fresh release and checksum on every download (`NOSLOP_FRESH_CHECKSUM_V1`)**: `UpdateManager.startDownload(context, info, destination)` ignores the `UpdateInfo` it is handed. It forces a new check (`checkForUpdate(force = true)`) and uses only the APK link and checksum that check returns. If the release or its checksum can't be read, the download is cancelled and the empty destination file is removed. A release replaced after the app read it, or a stale cached checksum, can't pair a good APK with the wrong digest. The release call, the checksum call and the APK download all send `CacheControl.FORCE_NETWORK`.
- **Save-as picker (`NOSLOP_SAVE_AS_PICKER_V1`, `ui/components/UpdateStarter.kt`)**: on Android 10+ the Start Update, Download Update and Download Again buttons call `rememberUpdateStarter()`, which opens the system `CreateDocument` picker and starts the download once a place is chosen. NoSlop writes bytes into the file the system created (`saveToDownloads(..., destination)`). Cancelling the picker cancels the update. **Why:** a file NoSlop creates itself through MediaStore is recorded as NoSlop's. NoSlop has no `REQUEST_INSTALL_PACKAGES` on purpose, so the system installer refused to open that APK from the Files app, silently. Moving or renaming it in Files made it open. Android 9 and older keep the app-folder path and start straight away.
- **Stale update notice (`NOSLOP_STALE_UPDATE_INFO_V1`)**: the cached "update available" result is used only while its version is still newer than `BuildConfig.VERSION_NAME`; otherwise it is cleared (`UpdateChecker.loadCachedState`, `checkForUpdate`). The ongoing notification (`NotificationHelper.cancelUpdateNotification`, id `UPDATE_NOTIFICATION_ID`) is cancelled on start when nothing is on offer, and by `UpdateCheckWorker` when a check finds nothing newer. Before this, an installed update left the banner and notification saying "you have 0.7.5" on 0.7.6 until the next check was due.
- **After the download (`NOSLOP_UPDATE_READY_V1`)**: `UpdateChecker.markSaved` records a `SavedUpdate` in `app_settings`, so it survives a restart. `UpdateReadyPrompt` sits beside `MainScreen`, stays until dismissed, and shows a green shield when `checksumVerified` is set. It replaces the old toast, and the Settings banner stops offering the same download as new. **Open Downloads** opens the system Downloads screen (`ACTION_VIEW_DOWNLOADS`), not the APK, because Android won't open its installer for an app without `REQUEST_INSTALL_PACKAGES`. The checksum is compared against the same GitHub release, so the shield shows the file arrived intact, not who published it.
- **Integrity Checks**: `UpdateManager.kt` verifies the full SHA-256 digest and the signing certificate of the downloaded APK in private cache. Only a verified file is copied to the public Download folder (`saveToDownloads`, `NOSLOP_SAVE_TO_DOWNLOADS_V1`), and the user installs it from there. The app no longer holds `REQUEST_INSTALL_PACKAGES`. Only the `github` flavour has the updater (`ENABLE_IN_APP_UPDATER`).
- **Network Path & Tor Routing**: `UpdateChecker.kt` and `UpdateManager.kt` use `HttpClientProvider.activeClearnetClient` (routed over Tor SOCKS5 when "Route Clearnet via Tor" is enabled, after waiting for Tor bootstrap).
- **User Toggle**: An "Automatic Update Checks" switch in Settings allows users to completely disable automatic update checking.

### 15.3 Identity Key Isolation & Fallback Storage Hardening
- **Primary Storage**: Private Ed25519 signing keys, X25519 encryption keys, and BIP39 mnemonics are stored in `EncryptedSharedPreferences` (AES-256-GCM encrypted, MasterKey in Android Keystore).
- **Hardened Fallback Storage**: On devices where Android Keystore fails (e.g. custom ROMs or broken OEM Keystore implementations), `IdentityRepository.kt` encrypts private key strings and mnemonics in memory with `AES-256-GCM` (`secureFallbackWrite` / `secureFallbackRead` using hardware-derived secret key) before writing to `noslop_identity_fallback` `SharedPreferences`.
- **Authenticated Backup Encryption**: since round E3 (2026-10-13) backups are written as `"NSG2"`: chunked AES-256-GCM under a per-archive HKDF-SHA256 key, encrypted as written and decrypted as read, so no plaintext copy reaches disk (§17.8). `"NSG1"` (whole-file GCM) and legacy `AES-256-CBC` archives still restore, CBC only after the user confirms.

### 15.4 Mesh Transport & Peer Failure Cooldown
- **Exponential Cooldown Backoff**: `GossipService.kt` puts a peer's onion in cooldown after 3 send failures, each within `PEER_FAILURE_WINDOW_MS` (5 min) of the previous one: 30 s, then 60 s, then 120 s maximum (`cooldownFor`, `PEER_MAX_COOLDOWN_MS`). Failures further apart never accumulate. A successful send, or any authenticated inbound packet from that peer (`processIncoming` → `recordSendSuccess` on the sender's stored onion), clears the cooldown. Only background presence is skipped during cooldown (§4.1). History: commits `679a5a1`/`fd958b9` had stretched the failure memory to 2 h and `4579860` removed the inbound clear, leaving peers cooled down for hours; restored 2026-10-07 (`PeerCooldownRestoreTest`). Tests inject time through `GossipService.clock`.
- **Non-Blocking Background Traffic**: `MeshTransport.kt` queues `ANNOUNCE_DISCOVERABLE` alongside `ANNOUNCE_PEER` as non-blocking background traffic, dropping queued background announcements when Tor circuit permits are full.

### 15.5 Strict Tor Isolation & Zero Clearnet Fallback Policy
- **Tor Guard Interceptor**: When `useTorForClearnet = true`, `HttpClientProvider.torClient` and `InvidiousApiClient.probeClientTor` enforce a `torGuardInterceptor`. If `TorService.torState.value != TorState.READY` (Tor is disconnected/starting/failed), all outbound HTTP/HTTPS requests throw an immediate `IOException`, preventing any packet transmission or unproxied socket initialization when Tor is offline.
- **WebView Embed Prohibition**: When `useTorForClearnet = true`, `VideoPlayer.kt` strictly blocks `VideoSource.Embed` (WebView players for YouTube/Vimeo/Archive.org). Android system `WebView` bypasses OkHttp/SOCKS proxies, so embeds are converted to `VideoSource.Unavailable` to prevent direct IP leaks to content platforms.
- **Coil Image Loader Isolation**: All Coil `ImageLoader` instances (app-wide and custom GIF loaders in `ChatThreadScreen.kt` and `GroupChatThreadScreen.kt`) configure `.okHttpClient { HttpClientProvider.activeClearnetClient }`, ensuring thumbnail and image traffic follows Tor routing and strict Tor guard interceptors.
- **Verified Private LAN Guard**: In `NoSlopRepository.kt`, unproxied `rawClearnetClient` is strictly restricted to verified RFC1918 private IPv4 LAN addresses (`192.168.x.x`, `10.x.x.x`, `172.16-31.x.x`, `127.0.0.1`). Any attempt to connect to non-private WAN IP addresses via `rawClearnetClient` is rejected.

---

## 16. Video Playback Failure Modes

Video playback spans four layers — stream resolution, preloading, ExoPlayer,
and the poster overlay — and a fault in any of them surfaced identically to
the user: the slide sat on its thumbnail and never played. The notes below
record why, so the same symptom is not re-diagnosed from scratch.

### 16.1 Poster overlay occluded the error UI (`NOSLOP_FAILURE_VISIBILITY_V1`)

`VideoPlayer` composes its children into a single `Box`:

| Layer | zIndex | Drawn by |
|---|---|---|
| Player / error card | 0 (3 when failed) | `when (source)` branch |
| Poster thumbnail | 1 | `showThumbnail` block |
| "Finding stream" / "Buffering" spinner | 2 | `VideoLoadingOverlay` |

`showThumbnail` previously included `source is VideoSource.Unavailable`, and
`isVideoReady` is never set when playback fails. So on **every** failure path
the app composed a correct "Video unavailable" card with a working Retry
button at zIndex 0 and then painted the thumbnail over the top of it. The
card was reachable by touch but completely invisible.

Additionally, `ExoVideoPlayer` renders its own "Video unavailable / Retry
Playback" card one level deeper in the tree, where `zIndex` cannot outrank a
sibling of its parent.

Fixed by:
- hoisting hard playback failure into the parent via a new `onFailed` callback
  on `ExoVideoPlayer` (raised from a single `LaunchedEffect(hasError)`),
- lifting the `ExoVideoPlayer` subtree to `zIndex(3f)` once it has failed, and
  putting the `Unavailable` card at `zIndex(3f)` directly,
- keeping the poster as a dimmed backdrop (60% `PrimaryBlack` scrim) rather
  than an opaque cover, and
- suppressing the loading spinner once `hasFailed` is true, so it no longer
  spins for the full 45s `loadingTimedOut` window over a slide that is
  already known to be dead.

**Any future overlay added to this `Box` must declare a zIndex** or it will
land underneath the poster.

### 16.2 Un-decipherable signature ciphers (`NOSLOP_CIPHER_SANITY_V1`)

`YouTubeInternalClient.extractFormatStreamUrl()` parses `signatureCipher`
entries from the InnerTube player response. Those carry either:

- `sig` / `signature` — already plaintext, appendable as-is; or
- `s` — the **encrypted** signature, which must be transformed by the
  algorithm embedded in YouTube's player JavaScript before use.

The parser treated `s` as interchangeable with `sig`. The resulting URL is
syntactically perfect and returns **403 on the first byte-range request**.
Critically, this counted as a *successful* resolve: the slide received a
`VideoSource.Direct`, ExoPlayer failed, both `MAX_AUTO_RESOLVE_RETRIES` were
spent re-resolving the identical dead URL, and the slide gave up — never
reaching the next InnerTube client or the Invidious/Piped failover, both of
which return pre-signed URLs.

Formats that only offer `s` are now skipped with a `YT_INTERNAL_API` warning,
so resolution falls through as designed. NoSlop does not, and should not,
execute YouTube's player JS to decipher these.

### 16.3 YouTube IFrame embed never started (`NOSLOP_EMBED_AUTOPLAY_V1`)

The embed's `onReady` handler was gated on `window.NoSlop_isVisible`, a
variable **nothing in the codebase ever assigns**. It was permanently
`undefined`, so:

1. `playVideo()` never ran (`playerVars.autoplay` is `0`),
2. `onStateChange` never reached `PLAYING`,
3. `NoSlopJS.onPlaying()` never fired,
4. `isVideoReady` stayed `false`, and the poster covered the player forever.

The autoplay decision is now injected as a Kotlin-interpolated JS literal
(`$shouldAutoplayEmbed`, from `currentIsVisible`), and `onPlaying()` fires as
soon as the player is *constructed* rather than only once it is playing — so
if autoplay is refused, the poster still lifts and the user can see and press
the embedded play button.

Note this path is unreachable while **Route Clearnet via Tor** is on: §15.5
converts every `VideoSource.Embed` to `Unavailable` to prevent the WebView
leaking the device IP. With Tor routing enabled, a YouTube video that cannot
be resolved to a direct stream is correctly surfaced as unavailable (and, per
§16.1, now visibly so).

### 16.4 The resolver must not sabotage the player

> **Superseded (2026-09-06).** The app no longer sends `SIGNAL NEWNYM`, and
> `TorService.requestNewCircuit` is gone. Each stream has its own SOCKS
> credentials and circuit (§18), and a resolve moves to another circuit by
> bumping its stream nonce, which disturbs nothing else. The constraint on
> concurrent resolves below still holds. This section stays as the record of why.

`SIGNAL NEWNYM` is process-wide. It discards **every** circuit, including
the one ExoPlayer is currently streaming through. A capture on 2026-08-31
showed eighteen rotations in sixty-three seconds, and every stalled video in
that window sat at a flat buffer for the whole of it.

The cause was unbounded concurrency meeting unbounded rotation:

- `PreloadManager` warms upcoming slides while `VideoPlayer` resolves the
  visible one, so `resolveStreamUrl` ran ~10 times at once,
- each call did up to `maxAttempts` (4) x `configs` (2) = 8 InnerTube player
  requests, and rotated the Tor circuit between attempts,
- ~80 near-simultaneous requests from a single API-proxy egress IP pushed
  YouTube from `OK` into blanket `LOGIN_REQUIRED`, which triggered *more*
  rotations.

Three constraints now hold, and **new callers must respect them**:

| Constraint | Where | Value |
|---|---|---|
| One rotation at a time, process-wide | `TorService.requestNewCircuit` | mutex, non-blocking `tryLock` |
| Minimum gap between rotations | `TorService.NEWNYM_MIN_INTERVAL_MS` | 60s |
| Concurrent InnerTube player resolves | `YouTubeInternalClient.playerResolveGate` | 3, of which preloads may hold 2 (§16.31) |

`requestNewCircuit()` returning `false` is a normal outcome, not an error: it
means "this route is what you have, try something else". Do not loop on it.

### 16.5 Geo-locked and IP-locked stream URLs (`NOSLOP_GEO_LOCK_V1`)

A resolved `googlevideo.com` URL carries the identity of whoever requested
it:

- `ip=<addr>` — the address the URL was signed for,
- `gcr=<cc>` — a country restriction, present when the requesting IP was in
  a region-restricted context.

NoSlop resolves through the API proxy (so YouTube does not see a Tor exit)
but fetches the media bytes directly over Tor. Those are different machines
in different countries, so a signed URL can be refused on fetch. In the
2026-08-31 capture the only hard 403 was also the only URL carrying `gcr`;
no URL without `gcr` was refused.

`resolveStreamUrl` now sets a `gcr`-bearing URL aside, tries the remaining
InnerTube clients and the Invidious/Piped failover first, and only returns
the geo-locked URL if nothing else resolved. `describeStreamUrl` reports
`signedFor=` and `geoLock=` so a geo-lock 403 is distinguishable from an
expired URL in the log.

This is a structural consequence of the privacy design (§15.5) and cannot be
fixed by routing the media through the proxy — that would hand a third party
the user's full viewing history. Occasional geo-locked failures are the
correct trade.

### 16.6 Resume positions must reflect real playback (`NOSLOP_RESUME_POISON_V1`)

`ExoPlayer.currentPosition` returns the **pending seek target** while
buffering, and `duration` is `C.TIME_UNSET` until the media prepares. The
old `PlaybackPositionStore.save()` accepted both, so a slide that never
loaded repeatedly saved its own resume offset — and because the
near-the-end cleanup is guarded on `durationMs > 0`, an offset near the end
of a video could never be cleared either. `205swuI0JlY` was pinned at
891343ms of a 946-second video across every visit.

Two rules now:

- `save()` rejects anything with `durationMs <= 0` — no duration means the
  player never prepared, so there is no real progress to record.
- `ExoVideoPlayer` clears the stored position on hard failure when the media
  never prepared, so a retry starts from zero instead of seeking back into
  the byte range that was already failing.

### 16.7 Telling "no network" apart from "broken feature"

Before investigating any media failure, check whether *anything* is reaching
the network. The signature of a dead path is uniform failure across
destinations that share nothing but Tor:

- `.onion` mesh peers timing out (these use no exit node),
- `check.torproject.org` failing **both** the primary and fallback probes,
- unrelated clearnet hosts — RSS feeds, GitHub, archive.org — all timing out
  at the same interval.

When that pattern is present, no amount of stream-resolution work will help.
A 2026-08-31 capture showed exactly this while Tor reported `ON` and
"Circuits built": the SOCKS port accepted connections, but nothing those
circuits carried arrived.

Two changes make this state cheap and visible rather than a silent four-minute
hang:

| Change | Where | Effect |
|---|---|---|
| Connect timeout 60s → 20s | `HttpClientProvider.torClient` | failures surface in seconds, not minutes |
| Failed routing probe sets the status message | `TorService` | user is told, instead of watching "Preparing your feed…" |

`readTimeout` deliberately stays at 60s: media streaming over a slow circuit
needs it, and read time was never what was hanging. And note that the old
"60s for better mesh reliability" rationale was simply wrong —
`MeshTransport` opens raw SOCKS sockets and never touches `torClient`.

### 16.8 Resolve concurrency must be bounded at BOTH ends (`NOSLOP_RESOLVE_BUDGET_V1`)

`playerResolveGate` exists to stop the LOGIN_REQUIRED storm described in
§16.4, and it is correct while the network works. Unbounded, it is actively
harmful when the network does not: with a 60s connect timeout, one resolve
held a permit for `maxAttempts` x `configs` x 60s ≈ four minutes, and every
later slide queued behind it showing nothing at all. Slides that would
previously have failed in parallel instead sat waiting.

Any future throttle on a user-visible path needs all three of these:

| Bound | Constant | Value |
|---|---|---|
| How long a caller waits for a slot | `RESOLVE_QUEUE_WAIT_MS` | 20s, then returns null |
| How long the work may hold the slot | `RESOLVE_BUDGET_MS` | 45s |
| How long one HTTP call may take | `playerClient` `callTimeout` | 20s |

`callTimeout` matters specifically: it is the only OkHttp timeout that bounds
a whole call, and unlike `withTimeout` it actually interrupts the blocking
socket rather than merely abandoning the coroutine while the thread stays
stuck.

A bounded refusal is a *better* outcome than a queue. Returning null makes
the slide show its error card and Retry button (§16.1); queueing makes it
show nothing.

### 16.9 Tor readiness must be proven, never assumed (`NOSLOP_BOOTSTRAP_TRUTH_V1`)

`org.torproject.jni.TorService` broadcasts `STATUS_ON` when the daemon
**process** is running. It carries no information about circuits.
`torStatusReceiver` used to treat it as proof, set `TorState.READY`, and log
"Tor is ON — Circuits built" — a claim the code had not earned. On
2026-08-31 that happened eleven seconds after launch, `torGuardInterceptor`
opened, feed sync dispatched ~40 concurrent requests into a Tor that was
still bootstrapping, and every one of them blocked on a SOCKS CONNECT until
the connect timeout. Onion peers failed alongside clearnet, which is correct
— they need working circuits too — and that uniformity is what made it look
like a dead device network.

The correct check already existed and had never run. `waitForBootstrap()`
began with:

    if (_torState.value == TorState.READY) return@withContext true

so once the broadcast flipped READY, the next poll short-circuited and
returned true without asking Tor anything. `"Tor bootstrap reached 100%"`
appears in none of the captures from that period for exactly that reason.

The rule now:

| Signal | Means | Promotes to |
|---|---|---|
| SOCKS port accepts TCP | a process is listening on localhost | `PROXY_READY` |
| `STATUS_ON` broadcast | daemon process is alive | `PROXY_READY` |
| `PROGRESS=100` from the control port | circuits are actually built | `READY` |
| `checkTorConnection()` succeeds | routing works end to end | `READY` |

Only the bottom two are proof. Nothing else may set `READY`, because `READY`
is what `torGuardInterceptor` and `isNetworkReady` gate every outbound
request on.

`waitForBootstrap` now logs each change in `PROGRESS=`, so a stalled
bootstrap is one obvious line rather than an absence of lines, and the last
phase seen is reported on timeout.

### 16.10 Two installed variants means two Tor daemons

The 2026-08-31 capture had both `com.noslop.app` (SOCKS 9050) and
`com.noslop.app.debug` (SOCKS 9052) running Tor daemons on the same handset,
competing for the same guards and network. The debug APK was also stale — it
logged `Promoting state to READY` on SOCKS-port-open alone (a string no
longer in the source) and threw
`java.net.Socket cannot be cast to javax.net.ssl.SSLSocket`, the
`PassthroughSSLSocket` fault removed in 38931d9.

When collecting logs, uninstall the variant not under test. Two daemons make
timing measurements meaningless and a stale one will contradict the source
you are reading.

The same lesson came back on 2026-11-17 with the Play flavor, which shared the
GitHub release ports; since 0.8.1-alpha every variant has its own (§16.54).

### 16.11 InnerTube client roster (`NOSLOP_INNERTUBE_CLIENTS_V1`)

`resolveStreamUrl` walks a list of InnerTube client identities until one
returns a playable response. Which identities are on that list is the single
biggest determinant of whether video works at all: a 2026-08-31 capture
resolved **zero** streams because both entries were being refused —
`LOGIN_REQUIRED` from ANDROID 4/4, `ERROR` from
TVHTML5_SIMPLY_EMBEDDED_PLAYER 4/4.

Ordered by attestation exposure, least-gated first:

| Client | PO token | Notes |
|---|---|---|
| `TVHTML5` | not required | Upstream's standard answer to "PO Token required". No `thirdParty` node — it is not the embedded variant. |
| `ANDROID_VR` | **format 18 only** | Fine because we only ask for itag 18/22. Requires a token for everything else. |
| `IOS` | not required | `osName` must be `iPhone`, not `iOS`. |
| `ANDROID` | **required** | Behind the gate now; succeeded repeatedly hours earlier. Demoted, not removed. |
| `TVHTML5_SIMPLY_EMBEDDED_PLAYER` | not required | Previous fallback, kept last. |

Three things that are easy to get wrong here:

- **`LOGIN_REQUIRED` does not mean the Tor exit is blocked**, despite what the
  log line says. It is the attestation gate. A genuinely blocked exit shows up
  as HTTP errors or timeouts, not as a well-formed playability status.
- **`signatureTimestamp` is not a unix time.** It is a small counter near
  20,000 published inside YouTube's player JavaScript. The old code sent
  `(currentTimeMillis() / 1000) - 86400` — about 1.79 billion — which is very
  likely why TVHTML5 never once succeeded. NoSlop cannot compute the real
  value without executing player JS, so the field is omitted.
- **The `ANDROID_VR` exemption is tied to format 18.** Widening
  `extractUrlFromPlayerResponse`'s format preference silently invalidates it.

**These versions go stale, and that is expected.** yt-dlp's youtube extractor
is the ground truth: it has a community hitting it daily and patched an
August 2026 `android_vr` break within a day of it landing. When video fails
wholesale and §16.7 shows the network is fine, compare this roster against
theirs before investigating anything else. The fix is always to add a client
that is not yet gated, never to try harder against one that is.

A durable escape from the roster treadmill would be generating PO tokens
on-device (BotGuard in `androidx.javascriptengine`, which has no network
access of its own, so every HTTP call stays on OkHttp over Tor — unlike a
WebView, which would bypass it and leak the device IP, cf. §15.5). That
carries its own privacy cost: a PO token is bound to a session identifier, so
reusing one across Tor circuits links them together. Not implemented, and not
to be implemented without deciding that trade deliberately.

### 16.12 Only muxed sources are playable (`NOSLOP_MUXED_ONLY_V1`)

A YouTube player response offers streams in three places, and only two of
them are usable:

| Source | Contains | Usable |
|---|---|---|
| `formats` | video **and** audio in one stream (progressive) | yes |
| `hlsManifestUrl` | muxed, adaptive bitrate | yes — `media3-exoplayer-hls` is on the classpath |
| `adaptiveFormats` | video-only **or** audio-only, by definition | **no** |

`extractUrlFromPlayerResponse` used to end with an `adaptiveFormats` branch
returning `valid.first().first`. That is the highest-bitrate video-only track
with no audio at all. The branch was unreachable while ANDROID still returned
progressive formats; the round-5 roster change made it reachable, and it
immediately produced `itag=299` at **1806MB** with no sound. Every affected
slide sat at `bufPos=0` indefinitely.

Muxing two streams requires a demuxer NoSlop does not have. A client that
offers neither progressive formats nor HLS has not given us anything
playable, and the correct response is to report an unresolved stream so the
caller falls through to the next client and then to the Invidious/Piped
failover, which return muxed URLs.

**`itag=18` is the format to expect.** Every working capture in this
project's history used it: 360p, muxed, small. If a `PLAYBACK_DIAG resolved
DIRECT` line shows itag 137, 248, 299, 303 or similar, something has
regressed here — those are DASH video tracks.

### 16.13 Stream size ceiling over Tor (`NOSLOP_TOR_SIZE_CEILING_V1`)

Progressive candidates over 250MB are rejected outright while
`useTorForClearnet` is on. Three relays deep, a 1.8GB file is not a slow
download but an impossible one, and accepting it burns the entire resolve
budget (§16.8) discovering that. The ceiling is checked against
`contentLength` from the player response, before the URL is ever handed to
ExoPlayer.

This is a safety net, not the primary defence — §16.12 is. It exists because
the primary defence had a gap for months without anyone noticing, and a size
sanity check would have caught it on its own.

### 16.14 The API proxy can be the thing being refused (`NOSLOP_PROXY_ATTESTATION_V1`)

The proxy exists so YouTube does not see a Tor exit IP. As of 2026-08-31 that
premise has inverted: one Cloudflare egress address serving every NoSlop user
is a **more** flagged IP than a fresh Tor exit, and YouTube answers it with
`LOGIN_REQUIRED`.

The 19:11 capture is unambiguous:

| | |
|---|---|
| Successful resolves before `Proxy returned 403 — bypassing it for 5m` | **0** |
| Successful resolves after it | **4** |

and every one of those four was `signedFor` a published Tor exit
(109.70.100.9, 176.65.148.3, 185.220.101.180, 45.66.35.27) — meaning the
request had gone direct. The app only found the working path by accident,
because an unrelated HTTP 403 happened to trip the bypass.

`notePlayerProxyBlocked` only fired on HTTP 403/429/400. `LOGIN_REQUIRED`
arrives as a successful **HTTP 200** carrying a `playabilityStatus`, so the
proxy could serve refusals forever without ever being marked bad. A proxied
`LOGIN_REQUIRED` now re-asks the same client directly over Tor within the
same iteration and marks the proxy degraded for subsequent videos.

Two consequences worth carrying forward:

- **This also relieves the worker's request ceiling.** Player calls that go
  direct do not consume the Cloudflare free tier at all.
- **The `gcr` geo-lock problem in §16.5 largely dissolves on the direct
  path**, because the IP that requested the URL and the IP fetching the bytes
  are then the same circuit rather than two different countries.

### 16.15 Rank clients by playable output, not by `OK`

Round 6 ranked the roster by how often each client returned
`playabilityStatus: OK`, and put IOS first on that basis. It was the wrong
metric. IOS answers `OK` and then offers *only* `adaptiveFormats`, which
§16.12 correctly refuses — so an IOS "success" produces nothing playable and
costs a round trip. Measured by playable muxed URLs, the same capture read:

| Client | Playable URLs |
|---|---|
| `ANDROID` | 3 |
| `TVHTML5` | 1 |
| `IOS` | 0 (OK, but adaptiveFormats only) |

**When re-ranking from a fresh capture, count `Resolved direct video stream
using X`.** Never count playability statuses — a client can pass that check
and still be useless.

### 16.16 The Tor exit lottery (`NOSLOP_EXIT_LOTTERY_V1`)

Resolve durations are bimodal, and that shape is the diagnosis. From the
2026-08-31 19:28 capture:

| Outcome | Durations |
|---|---|
| `DIRECT` | 520ms, 950ms, 1326ms, 3546ms, 3924ms, 3953ms, 4757ms, 5153ms, 5622ms, 8026ms |
| `UNAVAILABLE` | 30557ms, 34061ms, 40488ms, 41894ms, 49562ms, 55061ms, 56477ms, 60003ms, 64054ms |

Two clusters and nothing in between. There is no case of a later client
rescuing an earlier refusal: either the **first** client answers within
seconds, or all five are refused and the full budget is spent proving it.

That is a per-circuit condition, not a per-client or per-video one. All five
clients ask from the same Tor exit, so when YouTube has gated that exit they
all get `LOGIN_REQUIRED` together. Every successful resolve in that capture
was signed for one of a small set of exits.

**Practical rule:** if a capture shows a wide spread of resolve durations
with nothing in the middle, stop looking at client identities (§16.15) and
look at the exit. The client roster only explains failures that vary *by
client*.

Since 2026-11-03 one refusal from the first client is enough to move on for
the first six attempts, and `EXIT_BLOCKED_THRESHOLD` (4) applies after that
(§16.32). The capture above is why: a later client has never rescued a circuit.

### 16.17 Rotation is gated on live media, not on the clock (`NOSLOP_ADAPTIVE_ROTATION_V1`)

> **Superseded by §18.** This gate went with `SIGNAL NEWNYM`. Changing a
> resolve's circuit can't touch a stream now. `TorService.noteMediaProgress()`
> remains, but all it does is clear the Tor-blocked message once bytes arrive.

§16.4 rate-limited `requestNewCircuit()` to once per 60s after a rotation
storm destroyed the circuit a visible video was streaming on. That was right
about the danger and wrong to apply it unconditionally: a fresh exit is the
*only* remedy for §16.16, and the flat gate was blocking it.

The discriminator is whether bytes are moving, not how much time has passed:

| Condition | Minimum interval |
|---|---|
| Buffer advanced within the last 10s | 60s — protect the stream |
| Nothing streaming | 15s |

`VideoPlayer`'s sampler calls `TorService.noteMediaProgress()` whenever the
buffer advances. That call is deliberately just a timestamp write, since it
runs on every sample of every visible video.

**Anything else that streams over Tor for a sustained period should call
`noteMediaProgress()` too**, or a resolve elsewhere in the app may rotate the
circuit out from under it.

### 16.18 Rotation is shared, so its result is shared (`NOSLOP_COOPERATIVE_ROTATION_V1`)

> **Superseded by §18.** Circuits are per stream now, so there is nothing to
> share. Kept as a warning about any process-wide control signal.

`SIGNAL NEWNYM` is process-wide: a rotation by any caller moves **every**
subsequent connection onto new circuits. The rate limit in §16.4 and §16.17
therefore has a subtlety that cost a whole round to find.

Three concurrent resolves (the §16.8 gate allows 3) share one exit. When that
exit is gated they are all refused together and all request a rotation at the
same instant. One wins; the others are refused by the interval check. Round 8
had callers read that refusal as "the route did not change" and give up —
but their sibling had just moved them onto a brand new exit a fraction of a
second earlier. They were discarding exactly the retry that would have
worked, which is why round-8 successes took 15-26s where round-7 successes
took under a second.

**`requestNewCircuit()` answers "are you on a fresh circuit?", not "did you
perform the rotation?"** Within `CIRCUIT_CONSIDERED_FRESH_MS` (30s) of any
rotation, and with nothing streaming, it returns `true` without issuing a
second NEWNYM. Callers should keep treating `true` as "conditions changed,
retrying is worthwhile".

This does not weaken §16.17: while media is streaming the answer is still a
flat `false`, because the caller genuinely must not get a new circuit then.

### 16.19 Resolve failures auto-retry once (`NOSLOP_AUTO_RETRY_UNAVAILABLE_V1`)

`retryTrigger` historically advanced only on ExoPlayer *playback* errors, so
a slide that failed to **resolve** parked on the Retry button and waited for
a tap. Field reports were that tapping it usually works — which is the app
asking the user to do by hand what it should do itself, and is explained
entirely by §16.16: the first resolve lost the exit lottery, and by the time
a human reacts the circuit has moved on.

`VideoPlayer` now performs one automatic re-resolve ~2.5s after an
`Unavailable`. The delay is deliberate: long enough for a sibling resolve's
rotation to land, short enough that the slide is usually still on screen.
Exactly one attempt — if it fails again the exit is not the problem and the
button is the honest answer.

### 16.20 Retrying only helps if something changed

> **The rule below still holds, the mechanism has moved.** A resolve now
> changes route by bumping its stream nonce (§18.3, §16.32). The Invidious
> failover runs only with Tor off: public instances are dead or blocked over Tor.

`requestNewCircuit()` is rate limited (§16.4) and returns `false` when it
refuses. Retrying a YouTube resolve after a refused rotation re-asks the
**same exit** and gets the identical answer — roughly 20s of guaranteed
failure per video, spent holding a resolve permit that other slides are
queued behind. `resolveStreamUrl` now checks the return value and goes
straight to the Invidious/Piped failover when the route did not change.

The general rule for this codebase: **before spending a retry, establish that
some input to the operation is different from last time.** Same URL, same
exit, same client identity means the same result.

### 16.21 Long-Stream Playback Stabilization & Continuous Mid-Stream Stall Recovery (`NOSLOP_LONG_STREAM_STALL_V1`)

Longer videos (exceeding 3–5 minutes) experienced stream breakdown over Tor, entering an endless cycle where the video would buffer for 40–50s, play for 2s, and buffer again, eventually failing with `code=2004 (Source error)`:

1. **Rebuffer Threshold Undersizing**: `DefaultLoadControl` configured `bufferForPlaybackAfterRebufferMs = 2000` (2s). Once buffer ran dry, ExoPlayer resumed playback as soon as only 2s of media was buffered. Over high-latency Tor circuits, playing 2s consumed the buffer faster than the incoming connection could supply it, re-triggering `STATE_BUFFERING` immediately. Raised to `8000` (8s) in both `VideoPlayer.kt` and `PreloadManager.kt`.
2. **Diagnostic Monitor Early Exit**: The buffer progress sampler in `VideoPlayer.kt` included `if (p.playbackState == STATE_READY && p.isPlaying) return@LaunchedEffect`. As a result, the monitor terminated as soon as playback commenced at minute 0 and never ran during mid-playback stalls, leaving the player hung until OkHttp's 60s read timeout timed out. Removing the early return keeps the monitor active for the full duration of playback.
3. **Recovery Authorization (`canRetry`)**: `canRetry` was limited strictly to `retryTrigger < 2`. For a long video, any third reconnect was refused, showing "Video unavailable". `canRetry` now permits recovery if the video was already playing (`isVideoReady || resumePosition >= 8000L`), and resets `retryTrigger` to 0 after 15s of stable playback.
4. **Socket Keep-Alive**: `HttpClientProvider.getOrCreateIsolatedMediaClient` reduced `ConnectionPool` keepalive from 300s to 60s and `readTimeout` from 60s to 35s, preventing ExoPlayer from hanging on stale Tor sockets.

### 16.23 Audio Sourcing Repair, Internet Archive Resilience, Tor Buffer Stabilization & Wikimedia Search Parity (v0.6.1-alpha)

1. **Jamendo Search Parameter Fix**: Replaced invalid `namesearch` on `/v3.0/tracks/` with `search=` (or curated tag fallback `tags=pop+rock+electronic`), restoring live music tracks to the feed.
2. **Internet Archive Headless Verification**: Replaced flagged User-Agent with a standard browser User-Agent, capped query results to 10, and dropped redundant HTTP `HEAD` checks that exhausted Tor connection pools.
3. **Wikimedia Category Search Routing**: Swapped `fetchFeaturedPictures()` for `searchImages(query)` in `PublicApiService.kt` so user preferences and keywords determine image results instead of the bird-heavy Commons featured pictures category.
4. **Preload Eviction Unblocking & Rebuffer Cushion Tuning**:
   - `preWarm` explicitly clears `cancelledTasks.remove(rawUrl)`, preventing stale evictions from killing preloads for subsequent slides.
   - `TVHTML5` promoted to second config in `YouTubeInternalClient` and `EXIT_BLOCKED_THRESHOLD` raised to 3, resolving streams in 1–2s without excessive circuit hops.
   - Tuned `DefaultLoadControl` to `bufferForPlaybackMs = 2500` (2.5s) and `bufferForPlaybackAfterRebufferMs = 8000` (8s), completely stopping the 4s stutter rebuffer cycle over Tor.

### 16.24 Player Mount Lifecycle Decoupling & Tor Circuit Stall Escalation (`NOSLOP_PLAYER_MOUNT_KEY_V1`)

During long video streaming, a subtle recomposition bug caused playing videos to be torn down mid-stream:
1. **Player Mount Teardown on Stable Reset**: `onStablePlayback` resets `retryTrigger` to 0 after 16 seconds of continuous stable playback. Previously, `ExoVideoPlayer`'s `DisposableEffect(url, retryKey)` was keyed on `retryKey = retryTrigger`. When `retryTrigger` reset from 1 to 0, `DisposableEffect` invoked `onDispose()`, tearing down the actively playing `ExoPlayer` instance (`attempt 1`) and creating a brand new one. The new player sought to the active offset, attempted an unbuffered range request over Tor, and stalled. Solved by introducing `playerMountKey` which only increments on genuine `onRetry()` invocations, ensuring that resetting `retryTrigger` to 0 does not kill the player.
2. **Tor Circuit Escalation on Stalls**: When the 30s buffering stall detector triggers, calling `onRetry()` without modifying the SOCKS username reconnected to the exact same congested or throttled Tor circuit. `YouTubeInternalClient.advanceStreamNonce(videoId)` is now invoked on mid-stream stalls, guaranteeing the re-resolved URL and subsequent ExoPlayer media connection bind to a fresh Tor circuit and exit node.
3. **Continuous Buffer Window Tuning**: Tuned `DefaultLoadControl` to `minBufferMs = 45000` (45s), `maxBufferMs = 90000` (90s), and `bufferForPlaybackAfterRebufferMs = 4000` (4s) in both `VideoPlayer.kt` and `PreloadManager.kt`. This maintains an active download stream without creating large idle gaps that allow Tor SOCKS sockets to time out.

### 16.25 Preloader Bandwidth De-Contention, Snappy Startup Buffering & Dead Peer Tor De-Congestion (v0.6.1-alpha)

Videos previously struggled to preload and took a long time to buffer over Tor due to socket contention and oversized preload windows:
1. **Preloader Bandwidth Monopolization (`PreloadManager.kt`)**: `PreloadManager` previously used `minBufferMs = 45000` (45s) and `maxBufferMs = 90000` (90s). With `MAX_PRELOAD = 3`, up to three background ExoPlayer instances were downloading 45–90 seconds (20–40 MB each) simultaneously over Tor, choking the connection and starving the active on-screen video down to ~25% bandwidth. Sized down to `minBufferMs = 8000` (8s), `maxBufferMs = 15000` (15s), and `bufferForPlaybackMs = 1000` (1.0s). Background players now buffer only an 8–15s head cushion and immediately go idle, yielding 100% of Tor bandwidth to the active playing video.
2. **Startup Playback Cushion Halving (`VideoPlayer.kt`)**: Reduced active player `bufferForPlaybackMs` from 2500ms (2.5s) to 1200ms (1.2s), halving initial buffering delay, while maintaining `minBufferMs = 35000` and `maxBufferMs = 70000` to prevent memory pressure.
3. **Dead Peer Tor Socket Congestion Relief (`GossipService.kt`)**: Outbound connection attempts to dead hidden services (e.g. 238 consecutive failures to an offline peer) previously capped at a 2-minute backoff. Every 120s, multiple 12-second hanging sockets saturated Tor's SOCKS daemon (`Tor proxy not responding on 9050`). Extended exponential backoff cap to 30 minutes (`exponent.coerceAtMost(6)`, `1800_000L`), while preserving instant auto-unblock the second any packet arrives from that peer.
4. **Fast Circuit Escape on Blocked Exits (`YouTubeInternalClient.kt`)**: Lowered `EXIT_BLOCKED_THRESHOLD` from 3 to 2, escaping flagged exits after 2 client refusals (`ANDROID`, `TVHTML5`) rather than waiting through 3.

### 16.27 Clearnet Media Playback over Tor Stabilization, Transfer Listener Watchdog & Size Ceiling (v0.6.5-alpha)

Clearnet media playback over Tor was enhanced to eliminate stalling, false-alarm circuit resets, and socket congestion:
1. **Network Byte Arrival Watchdog (`VideoPlayer.kt`)**: Previously, the stall detector tracked `bufferedPosition`, which represents the decoded timeline position in milliseconds. During MP4 playback over Tor, ExoPlayer downloads container headers (`moov` atom) and initial chunks while `bufferedPosition` remains at `0L`. At 22s (`stalledSamples >= 11`), the watchdog falsely assumed the connection was dead, aborted the healthy stream, bumped the stream nonce, and restarted. Attached an `OkHttpDataSource` `TransferListener` that tracks actual byte delivery (`lastNetworkByteTimeMs`). While network bytes are transferring over Tor, `isAdvancing` remains true and `stalledSamples = 0`, completely stopping false stall aborts. Raised the continuous buffering threshold to 50s.
2. **250MB Tor Size Ceiling (`YouTubeInternalClient.kt`)**: Enforced `NOSLOP_TOR_SIZE_CEILING_V1` in `extractUrlFromPlayerResponse()`. Progressive formats with `contentLength > 250MB` (e.g. 1.4GB 12-hour video streams) are skipped over Tor, preventing impossible buffer downloads.
3. **Background Feed Sync Throttling (`FeedRepository.kt`)**: Paused Phase 2 and 3 background sync using an active while-loop while video playback or preloading is active (`while (PreloadManager.isVideoActive || PreloadManager.currentlyPlayingUrl != null) delay(2000L)`), stopping dozens of parallel API queries from choking Tor video buffers.
4. **Preloader Eviction Headroom & Main Thread Safety (`PreloadManager.kt`)**: Raised `MAX_PRELOAD` from 3 to 4, preventing the immediate next slide from being evicted when subsequent slides queue. Synchronized player release and map modifications on `Dispatchers.Main`.
5. **Tor Port 9050 Dummy Connect Fast-Path (`TorService.kt`)**: Fast-paths `waitForProxy()` when `TorState.READY` or `PROXY_READY`, eliminating thousands of dummy socket connects.
6. **Handshake Timeout & Outbox Cooldown Exemption (`MeshTransport.kt`, `MeshSocialRepository.kt`)**: Sized handshake connect timeout to 45s with 3 attempts for Tor v3 descriptor and rendezvous circuit establishment, and exempted handshakes from peer cooldown traps in the persistent outbox.
7. **Comment/Reaction Sync & Full UUID Notification Routing (`CommentPacketHandler.kt`, `ReactionPacketHandler.kt`, `UnifiedFeedTab.kt`, `MeshTransport.kt`)**: Added dual-mode verification for comments and reactions. Fixed UUID truncation and own-post exclusion in `UnifiedFeedTab.kt`, ensuring notification taps load the exact broadcast post and open its comments. Elevated sync packets to high priority and auto-synced comments upon opening the comments modal.
8. **Emulator ANR Elimination (`VideoPlayer.kt`, `PreloadManager.kt`)**: Removed `forceEnableMediaCodecAsynchronousQueueing()` to prevent software decoder deadlocks on Android emulators.

### 16.26 Startup Video Instant Handoff, CachedSource Staleness Fix & Tor Sync De-Contention (v0.6.2-alpha)

On app cold start, the first video frequently experienced a visible delay where the splash screen dismissed into an unbuffered video card showing "Finding stream" followed by "Buffering", stalling for 12 seconds, failing, and restarting:
1. **CachedSource Stream Nonce Invalidation Bug (`VideoPlayer.kt`)**: `stalenessReason()` previously invoked `extractYouTubeId(source.url)` on the resolved `googlevideo.com` CDN stream URL. Because CDN stream URLs carry parameters containing `v=` (such as `vprv=1` or `mv=m`), it extracted query noise, causing `YouTubeInternalClient.getStreamNonce()` to return 0. When evaluated against `streamNonce = 1`, it returned `"circuit stream nonce advanced (1 -> 0)"`, invalidating every fresh YouTube cache entry. When `VideoPlayer` mounted, it discarded `sourceCache`, displayed "Finding stream", re-resolved the video under a newly bumped nonce, and called `PreloadManager.claim()`. Because the URL had changed during the redundant re-resolve, `PreloadManager` discarded the preloaded player (`"URL changed since warm-up"`), forcing ExoPlayer to reconstruct from scratch and display "Buffering". Storing the authentic `videoId` on `CachedSource` and testing `streamNonce < currentNonce` resolved this cascade.
2. **Splash Screen Bootstrap & Buffer Synchronization (`MainActivity.kt`)**: `awaitNetworkReady` previously timed out after 4 seconds, whereas Tor requires ~5.5s for cold circuit bootstrap. This caused `awaitPlayerReady(3000L)` to start before Tor was ready, timing out prematurely at 7s (`result: false`) and revealing an unbuffered card. Sized `awaitNetworkReady` to 12s and `awaitPlayerReady` to 16s so initial preloading and first-frame buffer complete seamlessly behind the splash screen curtain.
3. **Cold-Start Feed Synchronization De-Contention (`NoSlopViewModel.kt`, `FeedRepository.kt`)**: On cold launch, `NoSlopViewModel.init` previously called `refreshFeeds()` the millisecond Tor reached `READY`, firing Phase 1 Ramp-Up (4 creator queries, trending requests, and RSS feeds). These parallel requests saturated Tor's local SOCKS daemon while Slide 1's ExoPlayer was attempting its HTTP Range request. Gated Phase 1 Ramp-Up to empty databases only (`!hasExistingItems`), and deferred cold-start feed synchronization in `init` by 12 seconds so 100% of Tor bandwidth is dedicated to Slide 1 playback.
4. **Tor Cold-Start Stall Watchdog Tuning (`VideoPlayer.kt`)**: The stall watchdog previously used `if (bufPos <= 0L) 4` (8 seconds) and `stalledSamples >= 6` (12 seconds) on Tor. Because SOCKS5 circuit allocation, TLS handshakes, and Range requests deep into video files (e.g. 627s resume position) take 12–15s on Tor networks, the watchdog aborted valid connections at 8s or 12.1s right as bytes were arriving. Raised the Tor stall threshold to 22s (11 samples) and continuous buffering threshold to 30s (15 samples), and reset `stalledSamples` whenever `delta > 0L`.

### 16.28 Diagnosing from logs

Capture unfiltered — `adb logcat -c && adb logcat -v time > noslop.log` — and
uninstall whichever build variant is not under test (§16.10). Filtering by
tag hides the Tor daemon's own bootstrap output, which §16.9 needs.

Then work down this list. **The order matters**: each step rules out a class
of cause, and skipping ahead is how three rounds of this session were spent
fixing the wrong layer.

| Step | Question | Where to look |
|---|---|---|
| 0 | Is it the UI and not the stream? | A swipe that stops part way is the main thread: `NoSlop/JANK` (§16.29) |
| 1 | Is anything reaching the network at all? | §16.7 — `.onion` peers *and* clearnet both timing out means no path; stop here |
| 2 | Did Tor actually finish bootstrapping? | `Tor bootstrap NN%` (§16.9). "Tor is ON" is not proof |
| 3 | Are resolves succeeding? | count `Resolved direct video stream using X` — **never** playability status (§16.15) |
| 4 | If not, is it the client or the exit? | wide spread of durations with nothing in the middle = exit lottery (§16.16). Failures that vary *by client* = roster (§16.11) |
| 5 | Is the proxy the thing being refused? | `signedFor=` on a resolved URL: a Cloudflare address that gets `LOGIN_REQUIRED` is §16.14 |
| 6 | Did we resolve something unplayable? | itag on `resolved DIRECT`. **18 is what you want.** 137/248/299/303 are DASH video-only (§16.12) |
| 7 | Resolved but not playing? | `PLAYBACK_DIAG sample` — `delta=0` with a flat `bufPos` means no bytes; rising `bufPos` with no `FIRST FRAME` means container or codec |
| 8 | Playing but out of sync? | `NoSlop/AV_SYNC`: compare `warm#N` with `fresh#N` (§16.34) |
| 9 | Playing, then stuttering? | a low `delta` and `state=BUFFERING` again and again is a slow circuit; check for `Recovering in place` (§16.35) |

Signals worth knowing by sight:

| Line | Means |
|---|---|
| `N clients refused on circuit ...` | exit lottery lost; the resolve moved to a new circuit (§16.16, §16.32) |
| `Exit refused ... — trying another circuit` | a country-style refusal that depends on the exit (§16.31) |
| `is unplayable over Tor`, `Treating it as unplayable` | the video is remembered as dead for 30 minutes (§16.31) |
| `Main thread blocked for Nms at: ...` | `JANK`: the stack shows what held the main thread (§16.29) |
| `Feed batch built off the main thread in Nms` | how long an append took; it no longer touches the swipe (§16.29) |
| `Claimed preloaded video: ... state= bufMs=` | a swipe landed on a warm player (§16.30) |
| `App left:`, `App returned:` | `VIDEO_AWAY`: player state on each trip away (§16.33) |
| `Recovering in place (app=...)`, `Swapped in a fresh stream at pos=` | keeping a player through a stall, away (§16.33) or on screen (§16.35) |
| `No swap needed` | the old stream recovered while a new one resolved (§16.35) |
| `No first frame 1500ms after the claim` | a warm player started without its picture (§16.34) |
| `Feed retention: N rows, removed ...` | the daily pruning run (§7.6) |
| `Auto-retrying unavailable resolve` | §16.19 doing what a user would otherwise have to tap |
| `Gave up waiting 20s for a resolve slot` | the §16.8 gate is too tight for current conditions |
| `offered only adaptiveFormats` | §16.12 correctly refusing a video-only stream |
| `Player response ... geoLock=` | §16.5 |

**Timing figures throughout §16 were captured on a ~0.1 Mbps uplink.** The
diagnoses do not depend on that — a gated exit refuses you identically on
fibre — but treat the durations as an upper bound, and be sceptical of any
conclusion that rests on absolute latency rather than on a ratio or a
pattern.

### 16.29 A swipe must not wait on the main thread (`NOSLOP_FEED_BUILD_OFF_MAIN_V1`, `NOSLOP_SMOOTH_TEARDOWN_V1`)

**Symptom:** the slide stopped part way up for seconds while its video kept
playing. Audio and video decode off the main thread, so the video carried on
while the pager, which is on the main thread, couldn't move.

**Cause 1, feed batches.** `beyondViewportPageCount = 2` composes pages near
the end of the list on the first frames of a swipe, and that fired
`loadMoreFeedItems`. The batch walked every stored row on the main thread:
3.2–3.9 s with 31,521 rows.

| Piece | Thread | Notes |
|---|---|---|
| `loadMoreFeedItems` | Main | Dispatches, and holds a request made during a build in `pendingAppendFilter` |
| `computeFeedBatch` | `Dispatchers.Default` for an append | Returns a `FeedBatchPlan`. **It must not change list state** |
| `applyFeedBatch` | Main | Publishes the plan |

An append is dropped if the mode, the search or `feedListGeneration` changed
while it was built, or if the list went empty. A list built from empty stays
synchronous, or the empty state would flash. History, Saved and Author stay
synchronous too (see Work Remaining in `PROJECT_STATUS.md`). A second build
runs only if the list didn't grow, or for a search.

What a background build reads is safe to read there: `@Volatile` on the caches,
`allFeeds`, `allMeshes`, `activeSearchQuery` and `currentFilterMode`, and
concurrent `sessionLoadedIds` and `allSearchResultItemIds`.

**An LRU smaller than a sequential scan has a 0% hit rate.** `ReactionAnchor`
is walked over every row, so `MAX_CACHED` must stay above the row count. It is
65,536, and `FeedRetention.MAX_UNREAD_ITEMS` keeps the table well under that.

**Cause 2, player teardown.** ExoPlayer blocks the main thread for up to 2 s to
detach a surface (`DEFAULT_DETACH_SURFACE_TIMEOUT_MS`) and up to 500 ms in
`release()`, while `stop()` doesn't block. So a slide leaving the screen goes
through three steps:

| Step | When | Constant |
|---|---|---|
| Pause | At once | |
| `player.stop()` | After 200 ms | `PLAYER_STOP_DELAY_MS` |
| Unmount | After 450 ms | `PLAYER_UNMOUNT_DELAY_MS` (`rememberHeldTrue`) |

`PreloadManager.retire` stops a player now and releases it 1.2 s later.

**`MainThreadStallMonitor`** (`debug/`) pings the main thread every 200 ms
between `onStart` and `onStop`. After 600 ms of silence it logs `JANK` with the
main thread's stack, and logs again when it is free. Treat any `JANK` line as a
bug: it names the code that froze the app.

Tests: `FeedSmoothnessArchitectureTest`, `ReactionAnchorTest`, `PlaybackPolicyTest`.

### 16.30 Preload lookahead over Tor (`NOSLOP_PRELOAD_TARGETS_V1`, `NOSLOP_TOR_PRELOAD_BUDGET_V1`)

**Key the preload on what is wanted, not on a page number.** `selectPreloadTargets`
in `UnifiedFeedTab.kt` gives the current slide, the previous one and up to
`FORWARD_LIMIT` (3) slides ahead, looking `FORWARD_WINDOW` (10) slides on. The
effect is keyed on that value, so a list that changes under a still pager warms
the next slide. Keyed on the page, that slide stayed cold until the next swipe.

**Never wait for a slide to be ready.** Round 1 did, and one dead or slow slide
left everything behind it cold: "only 2 to 3 videos are preloaded". `warmInOrder`
gives each target a head start, then moves on whether it worked or not:

| Constant | Value | Meaning |
|---|---|---|
| `TOR_PRELOAD_HEAD_START_MS` | 6 s | Time a slide has before the next one starts |
| `TOR_PRELOAD_RETRY_DELAY_MS` | 2.5 s | Before a target that hasn't warmed is tried again |
| `MAX_PRELOAD` | 4 | Warm players held at once |

Other rules:

* `retainOnly` evicts what the settled slide no longer wants. It runs only after
  `hasRestoredInitialPosition` and with a non-empty list, because the first
  composition is empty and would evict the player warmed behind the splash screen.
* The current slide is in the keep set. Its preload may be half way through the
  resolve the slide is waiting for.
* Warm-ups wait up to 1.5 s while `isFeedScrolling`.
* `warm().join()` returns before a queued warm-up has run, so `warmInOrder` waits
  on `awaitWarmUpFinished`.

Tests: `PreloadTargetsTest`, `TorLookaheadTest`.

### 16.31 Dead slides (`NOSLOP_DEAD_SLIDES_V1`)

Some videos can't play over Tor at all: live broadcasts, age-gated or private
videos, and videos that no longer exist. Each one used to cost a full resolve,
then again on every pass.

`YouTubePlayability` sorts the answers:

| Function | Means | Action |
|---|---|---|
| `isAgeOrPrivate` | No exit will help | Unplayable |
| `isExitDependent` | "Not available in your country" is about the exit | Try another circuit, up to `MAX_EXIT_ROTATIONS` (2) |
| `isBroadcastingNow` | Live, no progressive stream | Unplayable |

Two more routes lead to unplayable. Clients answering `OK` with nothing playable
on `MAX_PASSES_WITHOUT_STREAM` (2) circuits means it is the video, not the exit.
So does `ERROR` from the first client on `MAX_ERROR_CIRCUITS` (2) circuits, once
the other clients have failed too.

**What happens to an unplayable video:**

* `unplayableUntil` remembers it for 30 minutes, up to 500 ids. It isn't permanent,
  since a premiere starts and a stream ends. Only preloads skip the request, so a
  tap on Retry always asks again.
* `PreloadManager.unplayableUrls` drops it from the Live Feed for the session.
  It never drops the settled slide (the pager must not jump) and never touches
  search, where the user asked for it.
* `invalidateAllOnRouteTransition` forgets all of this. What can't play over Tor
  may play on the new route.

**Preloads can't take every resolve slot.** `speculativeResolveGate` holds them to
two of the three `playerResolveGate` permits, so the slide on screen always has one.

Tests: `YouTubePlayabilityTest`.

### 16.32 Fast exit rotation (`NOSLOP_FAST_EXIT_ROTATION_V1`)

Round 2's capture had 40 circuits: 15 answered `OK` on the first client, 25 were
fully refused, and no later client rescued any of them. The whole app log had
131 circuits, and ANDROID won 54 of 54 resolves. Asking every client on a blocked
exit is wasted time, as §16.16 predicted.

* `winnerFirst` puts the client that last produced a stream first
  (`lastWinningClient`).
* `refusalsBeforeRotating` allows one refusal for the first
  `FAST_ROTATION_ATTEMPTS` (6) attempts, then `EXIT_BLOCKED_THRESHOLD` (4), in
  case the winning client itself broke.
* `maxAttempts` is 8 over Tor, since a circuit that fails on the first client
  costs about 3 s, not a full client walk.

Measured on device: three rotations at about 3.1 s each, resolved in 11.3 s.
Clean resolves took 1.8–2.6 s.

Tests: `YouTubePlayabilityTest`.

### 16.33 Playing while away (`NOSLOP_AWAY_RECOVERY_V1`)

**Compose recomposes after `ON_STOP`.** Since 2023 only `withFrameNanos` pauses,
and layout doesn't run. An early theory that composition froze in the background
was wrong: effects and the stall sampler keep running, which is why they could
do damage there.

Three things turned a healthy background video into "Finding stream" on return:

1. **False stalls.** READY with `playWhenReady` on and `isPlaying` off means
   playback is suppressed, usually by a short audio focus loss. A full buffer
   rightly downloads nothing, so the sampler called it a stall. `canCountAsStall`
   now requires a player that wants to play and has run out of media.
2. **The normal retry clears `source`,** which releases the player. Over Tor a
   re-resolve can take a minute, and a user coming back in that time met
   "Finding stream".
3. **The URL changed under a playing slide.** While an item is on screen it keeps
   the URL it started with (`NOSLOP_HELD_PLAYBACK_URL_V1`). A retry key is handled
   once (`NOSLOP_RETRY_ONCE_V1`).

**Recovery in place.** `recoverInPlace` keeps the player, re-resolves, and calls
`setMediaSource(src, resumeAtMs)` then `prepare()`. It began as the away path,
and since round 5 it runs on screen too (§16.35). `decideRecovery` decides:

| Decision | When |
|---|---|
| `NORMAL_RETRY` | On screen, and the video never played or the attempts are used up |
| `ALREADY_RUNNING` | A recovery is in progress |
| `START` | Away, or on screen after playing, with attempts left |
| `GIVE_UP` | Away, with `MAX_IN_PLACE_RECOVERIES` (3) used; a retry runs on return |

Attempts that find no stream wait `AWAY_RECOVERY_RETRY_DELAY_MS` (4 s).
`mediaClientFor` keeps a running player on the client its URL needs.

Other rules: `isVideoActive` is cleared on dispose only if `currentlyPlayingUrl`
is null, and `ERROR_CODE_TIMEOUT` from `StuckPlayerDetector` counts as recoverable.

**Reading a capture:** `VIDEO_AWAY App left:` and `App returned:` give
`state`, `playing`, `wants`, `suppressed` and `userPaused`, and the position
should move with the clock between them. The log can't show whether a return
used the notification.

Tests: `PlaybackPolicyTest`.

### 16.34 A warm player starts with its picture (`NOSLOP_WARM_START_SYNC_V1`, `NOSLOP_AV_SYNC_DIAG_V1`)

**Symptom:** many warm clearnet videos played with their sound out of sync.
Swiping away and back reloaded the slide, and it was then in sync.

**The cause isn't proven.** The two changes below shipped together, the owner
confirmed the result by watching, and no capture from that build has been read.
Media3 1.11.1 slaves video to the audio clock, and nothing in its renderer, sink
or clock code could leave a warm player's audio permanently off. So a device or
audio-route cause is possible. Don't remove either change without testing.

| | Player built for the slide | Warm player before round 4 |
|---|---|---|
| Surface | Present while it prepares | Attached at the claim |
| Sound starts | After READY, which needs a frame on the surface | As soon as the slide took it |
| Audio content type | `MOVIE` | `MUSIC` |

**The hold.** The first-frame wait from `c7d782c` set `playWhenReady = false` at
the claim, and `LaunchedEffect(isVisible, exoPlayer)` undid that at once.
`warmStartHeld` now covers that effect, and `onRenderedFirstFrame` ends it.
`holdsAudioForFirstFrame` decides at the claim:

| Claimed player | Hold |
|---|---|
| READY with a video track | Yes |
| BUFFERING | Yes, as its tracks may not be known. READY with no video ends it |
| READY with no video track | No |
| Failed, IDLE or ENDED | No |
| App in the background | No, there is no surface to draw on |

`WARM_FIRST_FRAME_WAIT_MS` (1.5 s) ends a hold if no frame comes, so a slide
can't stay silent. It should rarely fire, as a paused player does release its
first frame: for the first period `mayRenderStartOfStream` is true.

**The audio type.** A warm video gets `AUDIO_CONTENT_TYPE_MOVIE`. A URL ending
in an audio extension stays `MUSIC`, as `AudioPlayer` claims warm players too.
This has to be set when the player is built. `DefaultAudioSink` flushes when the
attributes change, so changing them at the claim would lose audio already written
to the `AudioTrack`.

`setAllowedVideoJoiningTimeMs(0)` matters here. A surface that arrives after a
player has started takes it back to BUFFERING, pausing the audio, until a frame
is out.

**If it comes back.** A seek to the current position would act as a soft
re-sync. `DefaultAudioSink.flush()` releases the `AudioTrack`, and the decoder
flushes on the real surface, with no network use. It isn't built.

**Reading a capture.** `AV_SYNC` lines start with `warm#N` or `fresh#N` and the
time since the slide took the player:

| Line | Means |
|---|---|
| `video decoder`, `audio decoder` | The decoder chosen. `c2.android` is software, a fallback when hardware runs out |
| `audio started, after first frame by Nms` | When sound really began. Negative means it led the picture |
| `sample ... clock=` | Position against real time, about 1.000 when healthy |
| `sample ... earlyMs=` | How early frames are against the audio clock. Steadily negative means the picture is behind |
| `playWhenReady=false reason=1` | The user tapped pause |

Samples run every 2 s, for up to 16 s, each time a slide becomes visible.

Tests: `PlaybackPolicyTest`, `FeedSmoothnessArchitectureTest`.

### 16.35 Recovery in place on screen (`NOSLOP_ONSCREEN_RECOVERY_V1`)

**Symptom:** a long video buffered, showed "Finding stream" for about a minute,
then carried on from the same point.

**Why a reconnect can't fix it.** A googlevideo URL is tied to the exit's IP
address (§18). A new circuit means a new exit, which needs a new URL. ExoPlayer's
own retries use the same SOCKS identity, and `readTimeout` is 45 s.

**What a bad stream looks like.** From the capture of 2026-11-03, a 71 MB video
needing about 42 KB/s, after about 14 minutes of normal play:

| Time | What happened |
|---|---|
| 12:38:59 | Speed fell to about 8 KB/s, a fifth of what it needed |
| 12:39:01–12:39:57 | 6–20 s of buffering, then a few seconds of playing, over and over |
| 12:40:07 | No data at all |

Apart from light mesh traffic the app was idle, so the circuit, the exit or YouTube
slowed down. The log can't say which. The old limit was never reached during the
stutter, as each play burst reset `stalledSamples` and
`continuousBufferingSamples`.

**On screen, once a video has played.** `hasPlayed` is set by the stall sampler
after a sample of real playback. A video that never played has nothing to keep,
so it uses the normal retry.

| Step | What happens |
|---|---|
| Trigger | `shouldRecoverEarly`, over Tor: `EARLY_STALL_SAMPLES` (12 s), or `RebufferWindow.isStarved` |
| Resolve | On a fresh circuit, while the old stream plays on |
| Check | `keepsCurrentStream`: playing with `RECOVERED_STREAM_BUFFER_MS` (10 s) buffered keeps the old stream |
| Swap | `setMediaSource` at the position at that moment, then `prepare()` |
| Out of attempts | `onRetry()`, which shows "Finding stream" |

`RebufferWindow` holds the last `REBUFFER_WINDOW_SAMPLES` (20, or 40 s) and is
starved at `REBUFFER_STARVED_SAMPLES` (14, or 28 s). A pause, a suppressed player
or a running recovery clears it.

Details that matter:

* `setKeepContentOnPlayerReset(true)` keeps the last frame through the swap.
  Without it the `PlayerView` shutter closes when the tracks clear.
* A player stopped by an error reports no buffering, so `recoverInPlace` sets
  `isBuffering` itself, or the frame would freeze with no sign of life.
* `streamCanRecover` is false for an error `isRecoverablePlaybackError` rejects.
  On screen that stays on the normal error path. Away is unchanged.
* The slide may have left by the time the resolve ends, so a swap also needs
  `currentIsVisible`.
* The old limits stay as the backstop for the normal retry.

Tests: `PlaybackPolicyTest`.

### 16.36 Putting a list back where it was (`NOSLOP_FEED_POSITION_RESTORE_V2`, `NOSLOP_FRESH_LIST_TOP_V1`)

A list swapped into the pager reaches the screen one frame before the pager
moves, so for that frame the pager "settles" on whatever item sits at its old
page in the new list. Two effects act on a settle: the settle effect (saves
the Live Feed position, marks the item read, starts the 4 s viewed timer) and
the swipe-past effect (`itemsSwipedPast`: everything between the last and the
current page is read, viewed and swiped). Both used to act on that frame.

`ui/FeedPositionRestore.kt` holds one pending target, at most `MAX_WAIT_MS`
(2 s):

* `begin(itemId)`: the Live Feed is being put back at `itemId`. The ViewModel
  takes the target before it swaps the cached list in.
* `beginTop()`: a fresh list is going to page 0. Called for every first batch
  that is not the plain Live Feed (filters, Mesh, an author's posts, any
  search), and by the History, Saved and Liked loaders.
* `isAwayFrom(itemId, page)` is true while a restore is pending and the pager
  is elsewhere; both effects return early then, and `saveFeedPosition` refuses
  to overwrite the target. `reached(itemId, page)` ends the wait, also when the
  pager settles there by itself.

Returning to the Live Feed also clears a leftover `forceScrollToTop`.

`NOSLOP_FRESH_LIST_TOP_V2`: the ViewModel's wrappers pass the first item of the
list it holds (`topId`), and a fresh list's wait ends only on page 0 showing
that item. With the main thread blocked, the old list can still be on screen
at page 0 when the jump runs. The restore handlers (a restore event, the cold
start) set `lastSettledItemId` to the target before `scrollToPage`, so a jump
is never read as a swipe.

Tests: `FeedPositionRestoreTest`, `FeedSmoothnessArchitectureTest`.

### 16.37 Photo streams, Reddit and article text (`NOSLOP_FEED_TYPES_V1`, `NOSLOP_ARTICLE_DESCRIPTION_V1`)

* `feeds/FeedTypeRules.kt`: `isPhotoStreamFeed(sourceId, feedUrl)` (the ids in
  `PHOTO_STREAM_SOURCE_IDS`, or any `flickr.com/services/feeds/` address) and
  `isRedditFeedUrl`.
* `FeedParser.fetchAndParse` hands a reddit.com feed to
  `RedditApiClient.parseRssListing(body, sourceId)`, so a post read through a
  subreddit source and through the Reddit API categories has one id. In a
  photo stream, `parseRssItem` and `parseAtomEntry` keep an image enclosure or
  `media:content` as `mediaUrl` with `mediaType = "image"`; elsewhere it stays
  a thumbnail.
* Reddit excerpts are `""` (both the RSS and JSON paths) instead of
  "r/sub · by u/author".
* `feeds/api/PageDescription.kt`: `extractPageDescription(html)` reads
  `og:description`, then `twitter:description`, then `description`, from the
  `<head>` only, 20–600 characters, entities decoded.
  `isDescribableArticleUrl` skips Reddit, YouTube and X.
  `ArticleMetadataResolver.resolveDescription` reads at most 256 KB over the
  lead-image client and caches the answer per URL (`""` when the page has
  none). `SegmentedArticleReader` asks for it when an article has no text.
* Stored rows keep their type (inserts are IGNORE). `FeedRepository
  .repairFeedTypesOnce()` runs once (setting `feed_types_repair_v1`) at the
  start of `pruneFeedItemsIfDue`: `deleteGenericRedditCopies`,
  `deleteUntypedPhotoStreamItems`, `clearRedditPlaceholderExcerpts`. Saved rows
  and rows in viewing history are kept.

Tests: `FeedTypeRulesTest`, `FeedParserPhotoStreamTest`, `SearchPagingE5sTest`.

### 16.38 Liked (`NOSLOP_LIKED_LIST_V1`)

Liked is built from reactions, not from `isSaved`. `data/LikedItems.kt`:
`POSITIVE_REACTIONS` (like, upvote, laugh, fire, wow, celebrate, insightful,
clap, gem), `likedAtByPost(marks, ownKeys)` (latest like per post by one of
this device's identities) and `nextLikedPage` (30 a page, newest like first,
matching the search, not on screen yet).

* `ReactionDao.getReactionsBy(authors, types)` and `VoteDao.getUpvotesBy(authors)`
  feed `NoSlopRepository.getOwnLikeTimes()`.
* A feed item is liked when its anchor post (`ReactionAnchor.forUrl`) has a
  positive reaction; a mesh post by someone else when it has one, or an upvote
  in `mesh_votes`.
* `UnifiedFeedTab` filters Liked as `Feed || Mesh` (the ViewModel already chose
  the items) and has its own empty state. Saved still filters on `isSaved`.

Tests: `LikedItemsTest`.

### 16.39 Phone notifications (`NOSLOP_PHONE_NOTIFICATIONS_V1`)

Android 13 (API 33) and newer drop notifications unless `POST_NOTIFICATIONS`
was granted at run time.

* `NotificationSettings.phone` (default true, read from the stored JSON with
  the other switches).
* `ui/components/PhoneNotifications.kt`: `PhoneNotificationPermissionPrompt`
  (shown from `MainActivity` after `UpdateReadyPrompt`) asks once per install
  while the setting is on, recorded in the `noslop_phone_notifications`
  preferences; `PhoneNotificationsSetting` is the switch at the top of
  Settings › Notifications, with a "Tap to allow" line that asks again or, when
  Android will not ask any more, opens the app's notification settings.
* `NotificationHelper.showNotification` returns early when the setting is off
  or `NotificationManagerCompat.areNotificationsEnabled()` is false, and logs
  the second case once under `NOTIFY`. In-app alerts are saved either way.

Tests: `NotificationSettingsTest`.

### 16.40 HUB build switch (`NOSLOP_HUB_BUILD_SWITCH_V1`)

`app/build.gradle.kts` sets `BuildConfig.ENABLE_HUB` from the environment
variable `NOSLOP_ENABLE_HUB`, else the Gradle property of that name; anything
but `true` is false. `HubFeature.enabled` starts from it; tests may set it.

* **One gate for every Hub path.** `NoSlopRepository.getAppSetting` answers
  null for `HubFeature.STATUS_KEY` (`hub_deployment_status`) when the HUB is
  off. Every Hub reader goes through it (mesh push, `GossipService`, the
  ViewModel's Hub sync loop, historical pulls, `invokeHubApi`, the onion heal,
  `HubSyncWorker`, `TorService.skipHiddenServiceRegistration`, the Settings HUB
  section), so they all see no Hub. The stored value is kept for a later build
  with the HUB.
* **UI.** `MainScreenContent` leaves out the HUBs item and `HaiNetTab`; tab 2
  from `selectTab` and the `hubs-deploy` route land on the Feed. The bottom
  menu shows Alerts on the Feed page too (Feed, DMs, compose, Alerts,
  Settings), and the Feed page's top-left bell becomes an empty slot of the
  same size, so the All/Mesh switch stays where it was.
* **Elsewhere.** `NoSlopApp` cancels `hub_backup_sync_daily` instead of
  queueing it; `MainActivity` skips "Connect Home Hub?"; the background-mesh
  warning drops "Deploy HUB" and its HUB advice; `QRScanScreen` answers a
  `hainet_auth` code with "HUB support is not part of this build."; and
  `handleQrLogin` returns at once.

Tests: `HubFeatureGateTest`, `HubBuildSwitchArchitectureTest`, `OnionAddressUpdateTest`.

### 16.41 Type filters skip what was seen and fetch more (`NOSLOP_TYPE_FILTER_REFILL_V1`)

Videos, Audio, Images and Articles were "persistent lists": every visit listed
every stored item of the type, seen or not, and the list ended with the stored
items. They now take the Live Feed's exclusions in `computeFeedBatch` (read,
viewed, swiped, saved, reacted-to and voted-down items, swiped mesh posts).
This replaces the §20.9 exemption; what kept those tabs from emptying then is
now the refill below. A typed search is unchanged: it pages itself (§17.25).

`ui/TypeFilterRefill.kt`:

* `keywordPool(filter, ...)`: music genres (Audio) or video genres (Videos),
  then the keywords of each selected interest, the interest names, and
  `FALLBACK_KEYWORD` (documentary, podcast, photography, news). Each once.
* `Session`: whose keyword is next per filter (turns carry over between
  visits), and the limits of one visit: `MAX_ROUNDS_PER_VISIT` (10) searches,
  stopping after `MAX_EMPTY_ROUNDS` (3) in a row with no result an earlier one
  had not returned. A change of `currentFilterMode` starts a new visit.

`computeFeedBatch` asks for a refill (`FeedBatchPlan.fetchTypeRefill`) when
fewer stored items of the type are left than one batch (30), with
`searchListIsWaiting` when it found none. `applyFeedBatch` calls
`fetchTypeRefill` on the main thread: one search at a time through
`searchCustomFeedPage(keyword, filter, new cursor, firstPage = true)`, which
stores the results like a search. A waiting list shows the spinner and is
refilled when the results land. The log line is `<filter> refill: N results,
M new` (no keyword).

Tests: `TypeFilterRefillTest`, `TypeFilterRefillArchitectureTest`.

### 16.42 Honest User-Agents and source credits (`NOSLOP_HONEST_USER_AGENT_V1`, `NOSLOP_SOURCE_CREDIT_V1`)

* `net/NoSlopUserAgent`: `value` is `NoSlop-Android/<version> (+<repository>; noslop.me@proton.me)`.
  `FeedParser.fetchAndParse` and `InternetArchiveClient.fetchAndParsePage` send it and, on HTTP 403
  or 406 only, retry once with `BROWSER`, adding the host to an in-memory set (`needsBrowser`) so the
  next refresh goes straight to the browser User-Agent. Reddit feed URLs keep the browser
  User-Agent, and so do media downloads: images from general CDNs (`MediaComponents`; Wikimedia and Art
  Institute images send `value`), streams (`VideoPlayer`), and any request that names no User-Agent
  (`HttpClientProvider`'s default). Jamendo, Guardian and Vimeo API calls, which named none, now send
  `value`. `HonestUserAgentArchitectureTest` allows a browser literal only in those files and
  `YouTubeInternalClient`, `InvidiousApiClient`, `RedditApiClient` and `NoSlopUserAgent`.
* `FeedCard` media overlay: the source badge opens `item.url` in `ArticleWebViewDialog` (which blocks
  the WebView under Tor and offers the browser). `SourceCredit.licenceLine` shows the Openverse
  excerpt, or the licence at the start of a Wikimedia excerpt (`LicenseShortName`).
* Settings › About NoSlop: the source credits and a link to `docs/SOURCES.md`.

Tests: `NoSlopUserAgentTest`, `SourceCreditTest`, `HonestUserAgentArchitectureTest`.

### 16.43 Source status (`NOSLOP_SOURCE_STATUS_V1`)

`SourceHealth.interceptor` is added after `userAgentInterceptor` in every `HttpClientProvider`
builder, so it sits inside `torGuardInterceptor` and sees only attempts that were made. It records,
per host, success or failure (`IOException`, or HTTP 401, 403, 429, 5xx); onion and loopback hosts are
ignored and at most 500 hosts are kept (`SourceHealthRules.next`). `SourceHealthRules.failing` reports
a host after 3 failures in a row only if another host answered after the run began. API sources map
to hosts through `SERVICE_HOSTS`; feed sources by their URL's host. `SourceStatusBanner` (feed, under
the top bar) names failing API services; `ManageSourcesDialog` marks failing sources.

Tests: `SourceHealthRulesTest`, `SourceStatusArchitectureTest`.

### 16.44 A list built from empty, off the main thread (`NOSLOP_EMPTY_BUILD_OFF_MAIN_V1`)

`loadMoreFeedItems` builds a list from empty on `Dispatchers.Default`, like an append, and applies it on
the main thread. `emptyBuildKey` ("<mode>|<search>") makes a second request for the same list wait for
the one in flight; each new build bumps `feedListGeneration`, so a result for an earlier list, or one
that finds the list already filled, is dropped. `isBuildingFeedList` is true from start to finish of
the build that set it, and `UnifiedFeedTab` shows "Curating your feed..." ahead of every empty state
while it is. Injections stay synchronous. History, Saved and Liked have their own loaders, still on
the main thread.

### 16.45 Flickr from interests, sharing a link (`NOSLOP_FLICKR_INTERESTS_V1`, `NOSLOP_CLEARNET_SHARE_V1`)

* `FeedRepository.fetchRssSource`: when `FlickrTagFeed.appliesTo(source.url)` (the untagged
  `photos_public.gne`), the URL gets `tags=` (up to 6 of the user's interest keywords, or interest
  names, as Flickr tags, shuffled each refresh) and `tagmode=any`. Items from a photo stream are
  dropped when `FlickrTagFeed.isMature(title + excerpt)`. `FeedParser.parseRssItem` keeps a photo
  stream's `media:category` tags as "Tags: ..." at the end of the excerpt, and leaves a photo stream's
  video enclosures out (Flickr videos need a signed-in session).
* `FeedCard`: Share on a clearnet slide offers "Share to mesh" or "Share link";
  `ClearnetShare.send` opens `ACTION_SEND` with `ClearnetShareText.compose(title, url, message)`.

Tests: `FlickrTagFeedTest`, `ClearnetShareTest`, `FeedParserPhotoStreamTest`.

### 16.46 Keeping swiped-away videos, resyncing preloaded audio (`NOSLOP_KEEP_SWIPED_V1`)

* `PreloadManager.keep(rawUrl, resolvedUrl, player)`: called from `ExoVideoPlayer`'s dispose. Keeps up to
  `MAX_KEPT_SWIPED` (2) healthy players (`canKeepSwiped`: READY, no error, not a 127.0.0.1 mesh stream,
  URL not about to expire), paused, newest kept, each let go after `KEPT_SWIPED_MAX_AGE_MS` (15 min).
  Otherwise the caller releases the player. The visibility effect no longer stops a player that will be
  kept. The slide's own listeners are removed before keeping.
* `claim()` tries `claimKept()` first (same URL, error and expiry checks as a warm player); `warmUp()`
  doesn't warm a slide that is kept; `hasWarmPlayer()`, `invalidate()` and `evictAll()` include kept
  players.
* `AdaptiveTorLoadControl(isForeground, isKept)`: kept players use 10-20 s with a 15 s back buffer from
  the keyframe. Fresh players use the same class (foreground numbers unchanged).
* `retainOnly()` drops unwanted warm players after `LEFT_BEHIND_GRACE_MS` (3 s), against the latest keep set.
* `resyncForClaim()`: an exact seek to the current position when `resyncReasonAtClaim()` says so (warm
  player under 1 s, kept player, or the audio output changed since it was warmed or kept;
  `watchAudioRoute` counts `AudioDeviceCallback` changes and, on API 31+, audio mode changes).
* `AvSyncDiagnostics.sampleWhilePlaying`: one exact seek to the current position when a sample's clock
  is off real time by more than `CLOCK_DRIFT_RESYNC_TOLERANCE` (4 %) at normal speed (`clockDriftNeedsResync`).
* `MediaComponents.ARTICLE_ACTIONS_CLEARANCE` (76 dp) is the article reader's right padding.

Tests: `KeepSwipedPolicyTest`, `KeptLoadControlTest`, `KeepSwipedArchitectureTest`.

### 16.47 YouTube streams in pieces (`NOSLOP_CHUNKED_STREAM_V1`)

* `ui/components/ChunkedRangeDataSource`: for `*.googlevideo.com` GET requests, opens consecutive
  ranges of `GOOGLEVIDEO_CHUNK_BYTES` (8 MiB) and opens the next when one ends. `open()` returns the
  length of the whole request (from the request, or the first piece's `Content-Range` total). A piece
  that ends short is the end of the stream. Other hosts pass through.
* Wired into the fresh player and `buildRecoverySource` in `VideoPlayer.kt` and the warm player in
  `PreloadManager.doWarmUp`, between `DefaultDataSource.Factory` and the OkHttp factory.
* Why: googlevideo throttles one request to almost nothing after about 10 MB (2026-11-12 19:20 log:
  rebuffers at 10.6 MB and 10.0 MB into two streams).

Tests: `ChunkedRangeDataSourceTest`.

### 16.48 History and Saved off the main thread (`NOSLOP_LISTS_OFF_MAIN_V1`)

* `ui/ListPages.kt`: `historyPage(records, feeds, meshes, shownKeys, query)` and `savedPage(saved, savedAt,
  shownKeys, query)`, pure, 30 items per page (`LIST_PAGE_SIZE`).
* `NoSlopViewModel.loadHistoryBatch` / `loadSavedBatch` snapshot the list, `allFeeds` and `allMeshes`, run the
  page on `Dispatchers.Default` (Saved reads the database when nothing saved is in memory on a first load),
  and publish on the main thread only if the mode, the search and the list (`===`) are unchanged; otherwise
  they build again. One build at a time per list; a request during a build runs after it.

Tests: `ListPagesTest`, `ListsOffMainArchitectureTest`.

### 16.49 Empty feed with the aggregator off (`NOSLOP_MESH_ONLY_EMPTY_V1`)

* `UnifiedFeedTab`: when the list is empty, after the building, Mesh, History, Liked, Saved, Author, My
  Content and refreshing states, and before the generic "Your feed is empty.", a branch for
  `!isAggregatorEnabled && searchQuery.isBlank()` explains that only mesh posts can fill the feed, with
  "Find people" (`onTabChange(1)`, DMs & Contacts) and "Turn on Clearnet Aggregator" (`toggleAggregator()`).

Test: `MeshOnlyEmptyStateArchitectureTest`.

### 16.50 Feed tutorial (`NOSLOP_FEED_TUTORIAL_V2`)

* `FeedTutorialSlide` reads `HubFeature.enabled`: slide 2 (bottom bar) and slide 4 (top controls) keep the
  HUB build's text there, and say "Feed, DMs, Alerts and Settings" and "search and filter ... at the top
  right" without it. One `rememberInfiniteTransition` moves the arrows; slide 3 has a legend of the
  buttons; slide 5 draws the '+' button; the current step dot is 20 dp wide.

Test: `FeedTutorialArchitectureTest`.

### 16.51 Database encryption: design (`NOSLOP_DB_ENCRYPTION_V1`)

Built in 0.8.0-alpha (patches 28a–28d, 2026-11-14). Tests: `DbEncryptionPolicyTest`, `DbKeyStoreTest`,
`DbOpenPreparerTest`, `BackupDbStageTest`, `DbEncryptionArchitectureTest`, `BackupArchiveFormatE3Test`,
`BackupNsg2E3Test`, and `DbEncryptionConversionTest`.

**What it protects.** `mesh.db` holds contacts, peers, posts, comments, likes, feed history and DM
metadata (who and when) as plain SQLite. Android's file encryption protects the file while the phone is
locked after a restart. It does not protect it from a rooted device, a forensic image of an unlocked
phone, or a copy of the app's data folder. After this change the file is unreadable without a key held by
the Android Keystore on that device. It does not protect a running, unlocked app, and it does not cover
media files (the next 0.8.0 item) or the log file.

**Owner decisions (2026-11-13).**

1. Order for 0.8.0: database, then media, then the tutorial.
2. The conversion runs on the first start after the update, with "Securing your data..." on the splash
   screen. A failure leaves the app on the old database and it tries again at the next start.
3. A device whose Keystore doesn't work stays unencrypted, and Settings says so.
4. A backup archive carries the encrypted database and its key, both inside the Word Cloud encryption.
   No plaintext database is written to disk. 0.7.x can't restore a 0.8.0 backup and says so. 0.8.0
   restores every older backup.

**Library.** `net.zetetic:sqlcipher-android` 4.20.0 with `androidx.sqlite:sqlite` 2.7.0. minSdk 23 (the
app's is 24), 16 KB pages supported. It ships a native library for each of the four ABIs, so the APK
grows; the size is measured in patch 28a and recorded here. Its ProGuard rules (`net.zetetic.database.**`)
go into `proguard-rules.pro`. Defaults are kept: AES-256-CBC with HMAC-SHA512 per 4096-byte page.

**The key.**

* 32 random bytes from `SecureRandom`, made once per device.
* Wrapped with AES-256-GCM under a Keystore key (alias `noslop_db_key_v1`, no user authentication, the
  same settings as `GroupMessageCrypto`). The wrapped key is a small file in `noBackupFilesDir`, written
  to a temp file, synced and renamed.
* Before the key is used for the first time it is unwrapped again and compared. A key that can't be read
  back is never used to encrypt anything.
* Given to SQLCipher as a raw key (`x'<64 hex>'`). This skips the 256,000-round password stretch, which a
  random key doesn't need, so opening stays fast.
* The key never changes on a device. A restore re-keys the incoming database to it (see Backup).

**Where it plugs in.** Room opens the file lazily, on the thread of the first query, not in
`getDatabase()`. So `NoSlopApp.onCreate` stays as it is. `getDatabase()` gives Room one new
`SupportSQLiteOpenHelper.Factory` (`data/DbEncryption.kt`). Its helper does the work on first open:

1. Read the first 16 bytes of `mesh.db`. `SQLite format 3\0` means plaintext; anything else means
   encrypted. The file itself is the state, so no flag can disagree with it.
2. Decide (pure function `DbEncryptionPolicy.decide`, unit tested):

   | File | Key and library | Result |
   |---|---|---|
   | none | working | create encrypted |
   | none | not working | create plaintext |
   | plaintext | working, enough space, under 3 failed tries for this version | convert, then open encrypted |
   | plaintext | anything else | open plaintext, record why |
   | encrypted | working | open encrypted |
   | encrypted | not working | stop: show the error screen, change nothing |

3. Open through SQLCipher's factory or the framework's, and pass Room's WAL setting on.

Every query waits behind this open, so nothing reads a half-converted file. Because the first open is on
a background thread, the conversion is too. The six `runBlocking` call sites are checked in patch 28b for
any that could reach the database from the main thread during the first start.

"Not working" covers a Keystore error, a wrapped key that fails its read-back, and the native library not
loading. Robolectric can't load the native library, so unit tests take the plaintext path and the
existing 30 or so database tests run unchanged.

**The one-time conversion.** Never changes the original until the copy is proven.

1. Free space must be at least twice the size of `mesh.db` plus its WAL, plus 50 MB. If not, skip and
   say so in the log and in Settings. (The owner's phone had 2.1 GB free of 225 GB on 2026-11-13.)
2. Open `mesh.db` with SQLCipher and an empty key (plaintext mode). `PRAGMA wal_checkpoint(TRUNCATE)`.
3. `ATTACH DATABASE 'mesh.db.enc-tmp' AS encrypted KEY "x'...'"`, `SELECT sqlcipher_export('encrypted')`,
   copy `user_version`, `DETACH`, close.
4. Verify `mesh.db.enc-tmp` with the key: `PRAGMA cipher_integrity_check` returns no rows,
   `PRAGMA quick_check` is `ok`, `user_version` matches, and every table has the same row count as the
   original.
5. Swap: rename `mesh.db` to `mesh.db.plain-bak`, rename the temp file to `mesh.db`, delete `-wal` and
   `-shm`.
6. Room opens the encrypted file and runs one query. Only then is `mesh.db.plain-bak` deleted.

Any failure in steps 2 to 4 deletes the temp file and opens the plaintext database as before. The app
loses nothing and tries again at the next start, up to 3 times per app version.

Recovery at start, before step 1 of "Where it plugs in":

| Found | Action |
|---|---|
| `mesh.db.enc-tmp` | delete it (a conversion was cut off before the swap) |
| `mesh.db.plain-bak`, no `mesh.db` | rename the backup to `mesh.db` (cut off mid-swap) |
| both, `mesh.db` opens with the key | continue; the backup goes after the first query |
| both, `mesh.db` doesn't open | put the backup back, count one failed try |

Deleting the plaintext file does not wipe flash storage. Old blocks can remain until the phone reuses
them. The docs will say this plainly.

**Backup.** NSG2 format version goes from 1 to 2, so 0.7.x answers "made by a newer version".

* Export from an encrypted device: checkpoint, then the file goes in as `database.enc.db` with the raw
  key as `database.key`. Export from an unencrypted device: `database.db`, as today.
* Import stages as today, then, still before the commit point:
  * `database.enc.db`: checked with the archive's key (`cipher_integrity_check`, `quick_check`), then
    `PRAGMA rekey` to this device's key. On a device with no working key it is exported to plaintext in
    the stage folder instead.
  * `database.db` (0.7.x and older archives): checked as today, then converted in the stage folder with
    the steps above.
* The commit, the snapshot and the rollback keep copying whole files. The device key doesn't change
  during an import, so a rolled-back file still opens.
* `planLegacyRederivation` and the staged `quick_check` open files through one key-aware helper instead
  of `android.database.sqlite` directly.
* `factoryReset` uses `clearAllTables()` and is unaffected. The key file stays.

**Settings.** One line under the existing security settings: "Database: encrypted on this device", or
"Database: not encrypted" with the reason (Keystore unavailable, not enough free space, conversion failed
and will be retried). New strings go into all 21 language files (`TranslationParityTest`).

**Cost to measure.** Every `feed_items` write reloads the whole table, and batches took 2.4-4.9 s at
about 31,500 rows. Compare `Feed batch built` and `JANK` lines on the same device before and after, and
record the conversion time and database size from the new `DB_ENCRYPTION` log lines. If batches slow by
more than about a quarter, fix the full-table reload before release rather than weaken the cipher.

**Patches.**

* 28a: dependency, ProGuard rules, key store, policy, factory, conversion, log lines. Unit tests for the
  policy, the header check and the recovery table; an instrumented test for a real conversion.
* 28b: splash line, Settings line, strings, `runBlocking` check.
* 28c: backup export and import, format version 2, tests for old and new archives.
* 28d: README, SECURITY, FAQ, privacy policy, SUPPORT, this section marked as built.

### 16.52 Backup prompt after update (`NOSLOP_BACKUP_PROMPT_AFTER_UPDATE_V1`)

* `ui/components/BackupPromptDialog.kt` (`BackupPromptHost`) sits in `MainScreenContent` so it shows on
  any tab. `BackupPromptPolicy` triggers `BackupPromptReason.APP_UPDATED` once per `BuildConfig.VERSION_CODE`
  (`app_settings["backup_prompt_version_code"]`), and waits until `feed_tutorial_step >= 5` for
  onboarding and after-update prompts.

Tests: `BackupPromptPolicyTest`, `BackupPromptArchitectureTest`.

### 16.53 Media encryption (`NOSLOP_MEDIA_ENCRYPTION_V1`)

* `mesh/MediaVault.kt`: manages the 32-byte media master key (`noBackupFilesDir/media_key.bin`), wrapped
  via `DbKeyStore` (`ENABLED = true`, created only when `DbEncryption` is `ENCRYPTED`). Exposes
  `StateFlow<Status>` for Settings (`MediaEncryptionSetting`).
* `mesh/MediaCrypto.kt`: 24-byte header (`"NSM1" | version(1) | 0x00*3 | 16-byte nonce`) + AES-256-CTR
  with per-file key `HMAC-SHA256(masterKey, "noslop-media-file-v1" | nonce)`. Supports random-access
  reads/writes (`readAt`, `writeAt`), streaming (`openInput`, `encryptingOutput`), `copyInto`,
  `copyContentTo`, and `sha256OfContent`.
* `mesh/MediaManager.kt`, `mesh/MediaProxyService.kt`, `data/BackupManager.kt`,
  `data/CreatorIdentityArchive.kt`: all media hashing, chunk writes/reads, thumbnails, Downloads export,
  and archive export/restore go through `MediaCrypto`.
* `ui/EncryptedMediaImages.kt` & `ui/PlayableMediaUrl.kt`: Coil fetcher decrypts encrypted `File`s in
  memory and disables disk caching for `http://127.0.0.1:` proxy URLs; `VideoPlayer` and `AudioPlayer`
  route encrypted local files through `MediaProxyService`.
* `mesh/MediaMigration.kt`: runs in `MediaManager.initialize` after `MediaVault.load` to convert
  existing plain files in `NoSlop/` directories using `.enc-tmp` + `.plain-bak` crash-safe swaps.

Tests: `MediaCryptoTest`, `PlayableMediaUrlTest`, `MediaEncryptionUiArchitectureTest`, `MediaMigrationTest`.

### 16.54 Own loopback ports for every variant (`NOSLOP_VARIANT_PORTS_V1`)

Built in 0.8.1-alpha (2026-11-17). Every installable variant (flavor × build type) binds its own four
loopback ports, so any two NoSlop apps can run on one phone at the same time.

| Variant | `MESH_LISTEN_PORT` | `MEDIA_PROXY_PORT` | `TOR_SOCKS_PORT` | `TOR_CONTROL_PORT` |
|---|---|---|---|---|
| `githubRelease` (`com.noslop.app`) | 29601 | 29602 | 29603 | 29604 |
| `githubDebug` (`com.noslop.app.debug`) | 29611 | 29612 | 29613 | 29614 |
| `playRelease` (`com.noslop.me.app`) | 29621 | 29622 | 29623 | 29624 |
| `playDebug` (`com.noslop.me.app.debug`) | 29631 | 29632 | 29633 | 29634 |

The onion's virtual port stays `MESH_PORT = 9999` (protocol constant); Tor maps it to the variant's
`MESH_LISTEN_PORT`. The control port is only bound when the control channel falls back to TCP
(§17.1, `NOSLOP_CONTROL_SOCKET_V1`/`_V2`); normally it is a Unix socket.

**Why.** Until 0.8.0 the ports were set per build type, so `githubRelease` and `playRelease` both used
9999/8080/9050/9051. With both installed, the app that started second could bind none of them. Its
readiness check found the other app's Tor on 9050 and used it for outgoing traffic, and its onion was
never reachable. Its requests and DMs went out, and the answer to a connection request came back on
its own outgoing probe socket (`HANDSHAKE_REPLY_WINDOW_MS`, §4.1), so the contact showed as connected
while nothing sent to it ever arrived: "DMs only work one way" (report of 2026-11-17, owner's Samsung
SM-G990E with both builds; `/proc/net/tcp` showed the Play app's uid holding no port).

**Where.** `noslopVariantPorts` in `app/build.gradle.kts`, written into `BuildConfig` by
`androidComponents.onVariants { variant.buildConfigFields.put(...) }` (the AGP 9 replacement for
`buildConfigField` in build types, which AGP 10 removes). `Constants.MESH_LISTEN_PORT`,
`TOR_SOCKS_PORT` and `TOR_CONTROL_PORT` and `MediaProxyService` read them from `BuildConfig`.

**Rules**, enforced at configuration time and by `VariantPortsArchitectureTest`:
* no port shared between variants, four ports per variant;
* none of 8080, 8118, 9050, 9051, 9150, 9151 (the old media proxy, Orbot and Tor Browser defaults, so
  NoSlop never meets those apps' Tor either);
* all in 1024–32767, below Android's ephemeral range (32768–60999);
* a new flavor or build type fails the build until it has a row;
* no build type or flavor sets the four fields with `buildConfigField` again.

Nothing stored depends on these ports: onion services are re-registered at every start and local
media URLs are built at run time. Changing them needs no migration.

Since 0.8.2-alpha NoSlop also checks that the Tor answering on its SOCKS port is its own (§16.55).

Tests: `VariantPortsArchitectureTest`.

### 16.55 Refusing a Tor that isn't NoSlop's own (`NOSLOP_TOR_OWN_PORTS_V1`)

Built in 0.8.2-alpha (2026-11-21). A TCP probe that finds something on `TOR_SOCKS_PORT` can't tell whose
Tor it is. On 2026-11-17 (§16.54) the Play build sent everything through the GitHub build's Tor and its
own onion was unreachable. Separate ports made a clash between NoSlop builds impossible, but any other
app on the port was still accepted.

**How a daemon proves it is NoSlop's.** The control channel is a Unix socket in the app's private files
directory (§17.1), so a daemon that answers on it is ours; a stale socket file from a dead daemon refuses
the connection. tor-android 0.4.9.14 broadcasts `STATUS_ON` only after its own control connection is up
and a first circuit is built, and addresses it to our package (`Intent.setPackage`). Either counts as
proof, but only if it is newer than the current start (`daemonStartedAtMs`): evidence from an earlier
daemon does not count (`TorPortOwnership.ownDaemonConfirmed`).

**The checks** (`tor/TorService.kt`, rules in `tor/TorPortOwnership.kt`):
* At 100 % bootstrap, `GETINFO net/listeners/socks` on our control channel. A loopback listener on our
  port: ours (`Tor SOCKS listener 127.0.0.1:<port> is NoSlop's own daemon`). Our daemon answers with no
  listener on our port: **refused**. No readable reply: logged as not confirmed, and the start goes on as
  before, so a format change can't lock users out.
* `waitForBootstrap` returns `COMPLETE`, `INCOMPLETE` or `FOREIGN_SOCKS`. On `INCOMPLETE` both callers
  (`startTor`, `confirmBootstrapThenPromote`) still fall back to the end-to-end routing check, but a
  passing check now counts only with proof of our daemon. This is the 2026-11-17 case: a daemon that
  can't bind its SOCKS port exits before its control socket appears, and the routing check then passed
  through the other app's Tor. A later `ON` from our own daemon still promotes to READY.
* **Refused** means `TorState.FAILED`, which already stops every Tor-routed HTTP request
  (`torGuardInterceptor`) and every mesh send (`MeshTransport` waits for READY), plus a `SECURITY:` error
  line and the translated message "Tor could not connect: another app is using NoSlop's Tor port
  {port}…". Retry restarts and checks again.
* The status receiver is registered `RECEIVER_NOT_EXPORTED` (our daemon runs in our process and uid), and
  ignores a broadcast naming another package (`EXTRA_SERVICE_PACKAGE_NAME`). Exported, any app could send
  a fake `OFF` and mark Tor FAILED.
* `MeshTransport` logs a `BindException` on the mesh listener as another app holding NoSlop's mesh port.
  It is not shown on screen and not retried (see `docs/PROJECT_STATUS.md`).

**The listener replies were read one step late.** `waitForBootstrap` reads only the first line of the
`status/bootstrap-phase` reply, so its closing `250 OK` stayed unread. Every later `GETINFO` in
`logProxyListeners` got the previous reply: the socks query logged `250 OK`, and the line logged as
`httptunnel` was the socks listener. This had been so since `logProxyListeners` was written, so the
"`GETINFO net/listeners/httptunnel` empty at bootstrap" check (§17, P1) was never really read.
`TorPortOwnership.readGetInfoReply` skips leftovers of an earlier reply (a bare `250 OK` or another key's
line) and is bounded. Emulator, 2026-11-21: `socks="127.0.0.1:29613"`, then `httptunnel=` empty.

**The Tor overlay blocks on FAILED.** `TorStatusOverlay` decided whether to block, and whether to offer
Retry, by comparing the message with English prefixes, but messages arrive translated. On any other
language a failed Tor showed only a spinner banner. It now blocks, with Retry, whenever the state is
FAILED (`torFailed`).

Tests: `TorPortOwnershipTest`.

### 16.56 No silent exits on the DM path (`NOSLOP_DM_PATH_NO_SILENT_EXIT_V1`)

Built in 0.8.2-alpha (2026-11-21).

* **`sendConnectionRequest`** chooses the identity to send from (`IdentityRouter.creator()` or `main()`,
  by the contact's `contact_identity_` binding, as before) before it stores anything. Without one it
  stores and sends nothing, logs `CONNECTION_REQUEST to … not sent: …` and returns false. It used to
  store an OUTGOING_PENDING row, send nothing, log nothing and return true. The other cases are
  unchanged (an ACCEPTED contact keeps its row and its in-person verification; BLOCKED sends nothing;
  INCOMING_PENDING is accepted).
* **`sendConnectionRequestResult`** (in `MeshSocialRepository` and `NoSlopRepository`) returns a
  `ConnectionRequestResult`: `SENT`, `ACCEPTED_THEIRS`, `ACCEPT_REFUSED`, `BLOCKED`,
  `NO_CREATOR_IDENTITY` or `NO_PERSONAL_IDENTITY`. `.ok` is the old Boolean.
  `NoSlopViewModel.showConnectionRequestOutcome` turns it into a Toast. "Connection request sent via
  burnable identity" moved there from the three unknown-node dialogs (DMs, feed card, comments), which
  showed it when Connect was tapped, before the outcome was known.
* **`acceptConnectionRequest`** logs when it accepts but can't answer (no identity to answer from).
* **`DmPacketHandler`** logs a DM or DM_ACK addressed to an identity this node doesn't hold, and a
  DM_SYNC_REQUEST from a contact whose identity is gone, before dropping them. Return values and the
  sender's retries are unchanged.

Tests: `ConnectionRequestNoSilentExitTest`.

### 16.57 One Tor start at a time (`NOSLOP_TOR_SINGLE_START_V1`)

Built in 0.8.2-alpha (2026-11-21). `startTor` checked the state and set STARTING separately, so callers
arriving together all saw IDLE. Emulator log of 2026-11-21: three "Starting embedded Tor daemon
(previous state=IDLE)" lines within 2 ms, three torrc writes, three bootstrap jobs and three ownership
checks. The check and the claim are now one `synchronized(startLock)` step. Logging, the torrc, the
network callback and the service start stay outside the lock. A forced restart still bypasses the check
(it stops the daemon first). Emulator, five cold starts after the change: one start each, later callers
"Skipping redundant start".

Tests: `TorSingleStartArchitectureTest`.

### 16.58 The owner-signed Home HUB API (`NOSLOP_HUB_OWNER_API_V1`)

Built 2026-11-22 (Hub build only, `NOSLOP_ENABLE_HUB=true`), together with HAI-Net's new
`hainet-noslop` crate. Reference for the Hub side: HAI-Net `docs/NOSLOP_HUB.md`.

* **Every request is signed** (`data/HubClient.kt`). Headers `X-NoSlop-Hub-Key` (personal public key),
  `X-NoSlop-Hub-Ts`, `X-NoSlop-Hub-Nonce` (24 random bytes, Base64url) and `X-NoSlop-Hub-Sig` =
  Ed25519 over `encodeForSigning("noslop-hub-api-v1", METHOD, PATH, ts, nonce, sha256hex(body))`. The Hub
  refuses unsigned, stale (±5 min), replayed or foreign-key requests (401). Before, `/api/invoke` let every
  `sync_*`, `get_dms` and `get_mesh_peers` command through without login, on the same onion as the mesh
  port, so any contact could read the DM mirror, replace the contact list or drain the inbox.
* **Routes**: the personal onion on port 8080 over Tor, derived from our own key. The LAN address the
  Hub was linked at is tried first only for the public or already-encrypted bulk transfers, and only
  where the network security config allows cleartext to it (§25.11). Bodies are built with Gson, so a
  relayed packet keeps its member order (org.json reorders members; the envelope digest covers Gson's
  rendering).
* **`hub_send`** replaces the destination-less push. `MeshTransport.sendPacket(onion, packet)` hands the
  signed packet and the onion it is for to the Hub; the Hub signs it again at each send attempt when it
  is from one of our identities, and passes anyone else's packet on unchanged. Consequences:
  `GossipService.broadcast` and `forwardPacket` no longer return early with a Hub linked (the per-peer
  rules — friends-only, groups, which identity each peer knows, hop decrement, sender re-stamp — apply as
  without a Hub, and each copy goes through the Hub); `processIncoming` no longer pushes received packets
  back to the Hub; `MeshSocialRepository.dispatchPacket` pushes once (through `sendPacket`). Before, the
  Hub sent every pushed packet, unsigned, to every trusted contact, and NoSlop ≥ 0.7 dropped all of it.
* **Inbox** (`pullHubInbox`): `hub_inbox_pull` / `hub_inbox_ack`. Every item passed the Hub's envelope
  check (signature, ±1 h, replay), which closes the "Hub pulls skip the envelope check" gap (WIRE_PROTOCOL
  §1.1). Items are removed only after they were processed here.
* **Contacts** (`syncPeersWithHub`): `hub_contacts_push`, with which identity each contact knows
  (`IdentityRouter.knowsUsAsCreator`), the relationship, and a declined request nonce.
* **Web UI feed** (`syncPostsWithHub`): `hub_feed_push` stores the 50 most recent posts for the Hub's Web UI
  and sends them to nobody (they used to be re-sent to every trusted contact each minute).
* **Backup** (`HubSyncWorker`): the encrypted archive is the raw body of `POST /api/backup/push`, streamed,
  signed over its SHA-256. The Hub keeps 5 and serves the newest at `GET /api/backup/pull`. The multipart
  route the worker used never existed on the Hub.
* **The Hub's onion is checked** against our key before `updateOnionAddress` (the other gap noted in §1.1's
  status entry).
* Admin AI DMs: the Hub opens the owner's v2 message, returns a `DM_ACK` v3 at once and the reply as v2.
* **Web UI login by QR** (`NOSLOP_HUB_QR_LOGIN_ROUTE_V1`, 2026-11-24): `handleQrLogin` posts the signed session id through `HubClient.postUnsigned`, so it takes the same routes as every other Hub call: the LAN address where the network security config allows cleartext (it does not by default, `NOSLOP_TLS_TRUST_V1`), the address in the QR code when it is an onion or an allowed LAN host, then the Hub's onion over Tor. Before, it only tried plain HTTP to the LAN address, which Android refuses ("Cleartext HTTP traffic to … not permitted"), so QR login never worked against a LAN Hub. The Hub checks the signature against its owner key and keeps the browser's login session in memory, whichever address it was reached on. Second step the same day: the login waits (up to 90 s, showing "Connecting to Tor network...") when this phone's Tor is not READY, gives onion routes 60 s to connect instead of 20 s, and tries once more if the first, cold connection gets no answer. `ensureCreatorHostedOnHub` no longer counts a round in which this phone's own Tor was down as "Hub unreachable": in the 2026-11-24 test Android stopped the phone's Tor in the background and the phone took the creator onion back from a Hub that was fine.

Tests: `HubClientSignatureTest` (the signature is pinned to the Hub's own test vector, HAI-Net
`hainet-noslop/tests/vectors.rs`), `OnionAddressUpdateTest` (hook signature).

### 16.59 The creator identity on the Home HUB (`NOSLOP_HUB_CREATOR_HOSTING_V1`)

Built 2026-11-22 (Hub build only). Owner decisions: the Hub takes over the **same** creator onion; it
auto-accepts followers as the phone does; it serves **only** the creator's own public content.

* **Before:** with a Hub linked, `TorService.skipHiddenServiceRegistration` stopped the phone publishing
  both onions, but the Hub only ever received the personal identity, so the creator onion went off the
  network. Now the creator onion has its own switch, `skipCreatorHiddenServiceRegistration`.
* **Hand-over** (`NoSlopRepository.ensureCreatorHostedOnHub`, each Hub sync round and after the daily
  backup): in creator mode with a creator identity, the Hub gets the creator keys (`creator_identity_set`),
  the resolved creator profile, fund link and the creator / discoverable switches (`creator_profile_set`),
  the creator's public, not-deleted posts with their comments and reactions exactly as `SYNC_RESPONSE`
  carries them (`mesh/SyncPayloads.kt`, shared with `SyncPacketHandler`; batches of 50, the last naming
  every id so the Hub drops deleted posts), and their media (plaintext read through `MediaCrypto`, 512 KB
  chunks, resumable, at most 64 MB per round, checked against the signed SHA-256 on the Hub). Then
  `creator_hosting_set {enabled: true}`.
* **One owner at a time.** The Hub publishes the creator onion with `ADD_ONION` held by its process (no
  `Detach`). The phone withdraws its own (`TorService.setCreatorHostedByHub(true, …)`) only once `hub_status`
  says `onion_published`, and publishes it again when creator mode is off, when the Hub reports it no longer
  has it, after 3 rounds without reaching the Hub, or when the Hub is unlinked. State:
  `app_settings["hub_creator_hosted"]`, read at start-up for the Tor switch.
* **On the Hub, while hosting** (phone on or off): follower `CONNECTION_REQUEST`s are checked and
  auto-accepted like `handleConnectionRequest` (v2, nonce, freshness, blocked, declined nonce, recently
  deleted, 5 per sender per hour), answered with the creator's `USER_HANDSHAKE` on the requester's
  connection; `SYNC_REQUEST` / `INVENTORY_SYNC_REQUEST` from creator contacts get the creator's posts and
  their engagement in batches of 25; `MEDIA_REQUEST` / `MEDIA_RELAY_REQUEST` for the creator's public post
  media are served from the Hub (16 MB per requester per 60 s; strangers only with a valid signed request);
  comments and reactions on creator posts are kept for sync. Everything else waits in the inbox.
* **Here:** a `creator_follower_accepted` inbox item records the follower as `acceptConnectionRequest`
  would (ACCEPTED, temporary, bound to the creator identity), without answering again. While the Hub
  hosts the creator, `announceCreatorPresence` sends neither the creator's `ANNOUNCE_PEER` nor
  `ANNOUNCE_DISCOVERABLE` (the Hub does, every 60 s); the creator's name update still goes from here.
* **Deploy:** the SSH deployer (full deploy, Update Hub Software, Reset identity) gives the Hub's service
  user Tor's group through a systemd drop-in and adds a cookie-authenticated `ControlPort` when missing,
  so `hainet-core` can publish the creator onion.
* **Not covered:** discoverable without creator mode is not handed over; non-creator community mirroring
  and the discovery cache (Enhancement Plan) are not started; no Hub page status line yet (logs: `HUB_SYNC`).

### 16.60 The Tor service is bound, not only started (`NOSLOP_TOR_BOUND_SERVICE_V1`)

Built 2026-11-24, after two crashes in a Hub-mode device test.

* **The crash.** NoSlop started tor-android's `TorService` with `startService` only. With a Hub linked NoSlop
  runs no foreground service (the Hub is the always-on part), so about a minute after the app left the screen
  Android stopped the service for app idleness ("Stopping service due to app idle: …
  org.torproject.jni.TorService", 14:17:27.903) and 13 ms later libtor aborted the whole app ("FORTIFY:
  pthread_mutex_lock called on a destroyed mutex", in `tor_cond_wait`). `TorService.onDestroy` asks Tor to shut
  down; when Tor's thread finishes it frees its configuration (`mainConfigurationFree`) while worker threads may
  still be waiting on its locks. At 13:22 the same stop had left Tor off without crashing: it is a race.
* **First attempt, withdrawn the same day.** Halting Tor cleanly ourselves 30 s after the app went to the
  background (`SIGNAL HALT`, then `stopTor`) crashed the same way at 14:38:49, 3 s after the halt: any shutdown of
  Tor inside the app's process can abort it.
* **Now.** `startTor` also binds to the Tor service with `BIND_AUTO_CREATE` once it is started, as tor-android's
  Javadoc asks. A service with such a binding is not destroyed by Android's idle stop, so Tor is never torn down
  when the app goes to the background: the cached app is frozen (Android 14+: no CPU, so no battery cost) or, when
  memory is needed, killed outright, which shows no crash dialog. When the app is opened it thaws and Tor carries
  on (or, after a kill, starts as on any launch). `stopTor` (explicit Tor restart in Settings, a backup restore)
  unbinds before stopping the service; those deliberate stops still shut Tor down in-process, as before. A start after Tor's thread ended by itself (FAILED) first releases the old binding, because tor-android's `stopSelf()` cannot destroy a bound service and Tor only starts in the service's `onCreate`.
* Owner decision 2026-11-24 for Hub mode: no foreground service and no notification for this; the Hub keeps the
  creator identity and collects packets for the phone meanwhile.

### 16.61 DMs mirrored to the Hub's Web UI decrypt with the creator keys too (`NOSLOP_HUB_DM_MIRROR_KEYS_V1`)

Found 2026-11-24 (device test: DMs between two phones worked both ways, but the Hub's Web UI showed `...` for every
message). `syncDmsWithHub` decrypts the last 30 messages per contact to mirror them to the Hub (`sync_push_dms`), but
tried only the personal keys and sent `"..."` as the text when that failed. DMs with a contact who knows us as a
creator are encrypted to the creator identity, so all of those arrived as `...`. It now decrypts as
`ChatThreadScreen` does (personal keys, then the creator keys; the contact's Ed25519 key when it has no X25519 key)
and never mirrors a message it cannot decrypt (logged as a count). The Hub replaces the stored `...` rows when the
same message ids are pushed again (`INSERT OR REPLACE`).

### 16.62 DMs typed in the Hub's Web UI (`NOSLOP_HUB_WEBUI_SEND_V1`)

Found 2026-11-24 (device test): a DM typed in the Hub's Web UI to a contact who follows us as a creator never
arrived ("Dropping DM from MCowBQYDK2Vw: no X25519 key on record") and showed on this phone with an attachment that
never downloaded ("MEDIA_REQUEST for null").

* The Web UI only stored the text; `syncPullIncrementalDMsFromHub` later sent it from the **personal** identity,
  which a creator follower does not know. The Hub now sends it itself (HAI-Net `hub::dms::send_from_web_ui`), DM v2
  from the identity the contact knows (`hub_contacts_push`'s `identity`), and lists it with `sent_by_hub: true`.
  This phone keeps a copy (sealed with the keys of the identity that wrote it, the creator keys for a creator
  message) and does not send it again; a message from an older Hub (no flag) is sent from here as before, from the
  identity named as its sender.
* The Hub returned `"mediaId": null` for a text message and `optString` turned it into `"null"`: a phantom
  attachment. Both pulls now ignore `"null"` (and the Hub sends `""`).
* Only our own messages are taken from `sync_pull_dms` now. Since the Hub opens DMs for its Web UI
  (`NOSLOP_HUB_DM_VIEW_V1`) that list also holds contacts' DMs, which reach this phone through the Hub inbox,
  signature-checked. The one-time restore (`syncPullHistoricalDataFromHub`) still takes everything.

### 16.63 A Hub deployment keeps the app in the foreground (`NOSLOP_HUB_DEPLOY_KEEPALIVE_V1`)

Found 2026-11-25: "Update Hub Software" failed ("Deployment failed (exit code -1)" while compiling `hainet-core`)
when the user switched to another app during the update, and succeeded with the app kept on screen. The
deployment runs over this app's SSH session and the build on the Hub runs inside it; once the app left the screen
nothing kept the process in the foreground (with a Hub linked the foreground service is off), Android froze it, the
session dropped and the Hub stopped the build. `SshDeployer.deployHaiNetHub` now starts `NoSlopForegroundService`
for the whole deployment (`startKeepAlive`; its notification and partial wake lock) and stops it afterwards
(`stopKeepAlive`). It leaves the service alone when the user already runs it, and a service that only kept a
deployment alive does not broadcast `USER_EXIT` when it stops; a normal `start` (the user's setting) during a
deployment turns it back into the user's service. Not covered: a deployment interrupted by the network itself
(the build still runs inside the SSH session).

### 16.64 Hub deployments run detached and survive a dropped connection (`NOSLOP_HUB_DEPLOY_DETACHED_V1`)

Found 2026-11-25, two "Update Hub Software" attempts in a row: the first failed with "exit code -1" a few seconds
into compiling `hainet-core` (the SSH channel closed without an exit status), although the build carried on on the
Hub; the second waited for the first build ("Blocking waiting for file lock"), built, then failed with "sudo: A
terminal is required to authenticate": when the first run ended, its cleanup deleted the sudo helpers both runs kept
at the same fixed paths (`~/.hainet_askpass`, `~/.hainet_deploy_tmp/sudo`).

* `SshDeployer` uploads the script over the channel's stdin into an owner-only run folder
  (`~/.hainet_deploy_runs/<id>/deploy.sh`, mode 0600 in 0700; no secret on any command line), starts it detached
  (`setsid nohup`, log in the run folder) and follows the log (`tail --pid -f`). The script deletes its own file
  as it starts. If the connection drops, the app reconnects (the pinned host key is checked again; up to 20
  failed attempts in a row, any progress resets the count) and continues from the last byte it received. The
  result is the script's exit code, written by the runner; exit 99 (existing deployment) works as before. If the
  Hub cannot be reached again, the app says the deployment keeps running there.
* One deployment at a time: the runner holds `flock` on `~/.hainet_deploy.lock`. A new deployment that finds an
  earlier one still running follows that one to its end first, then starts.
* Each run keeps its sudo helpers in its own folder (`$NOSLOP_RUN_DIR`), removed by its exit trap; run folders
  older than two days and uploaded scripts that never started within ten minutes are removed.
* §16.63 (the foreground service during a deployment) still applies: it keeps the app's side running.

Tests: `SshDeployerDetachedTest` (the UTF-8 split of a streamed log, and that no command line carries a secret).

### 16.65 DM deletes are applied, and a cleared chat stays cleared (`NOSLOP_DM_DELETE_SIGNATURE_V1`, `NOSLOP_DM_CLEAR_STICKS_V1`)

Found 2026-11-25 (device test): a message Gabby deleted stayed on this phone, and "Clear Chat" on this phone came
back a minute later, everywhere (phone and the Hub's Web UI).

* **No DM delete was ever applied by the receiver.** Senders (`deleteDirectMessage`, `clearChat`) sign
  `encodeForSigning(messageId, authorId, timestamp)`, which `MeshPacketVerifier` checks; `handleDeleteMessage` then
  re-checked the older `messageId|authorId|timestamp` text, which never verified, and returned false. It now accepts
  either form (WIRE_PROTOCOL_REFERENCE lists the pipe form; both are signed by the author's key).
* **A cleared chat refilled itself.** After a clear the conversation is empty, so the next `requestDmSync` asked the
  contact for everything `since=0`, and the contact (who never applied the deletes, above) sent it all back.
  `clearChat` now stores `dm_cleared_before_<peer>`; `requestDmSync` asks from that time at the earliest, and
  `handleDirectMessage` acknowledges but does not store a one-to-one DM written before it (so a sender re-sending an
  unacknowledged DM stops).
* **The Hub's copy.** `clearChat` also calls `hub_dms_clear {peer, before}`: the Hub removes that conversation from
  its Web UI and its notifications, and ignores older copies afterwards (HAI-Net `NOSLOP_HUB_DM_DELETE_V1`, which
  also applies `DELETE_MESSAGE`s to the Web UI's chat).
* Not changed: group chats (`clearGroupChat`) and what the contact keeps of their own messages.

### 16.66 The Hub link after a long background, DM attachments on the Hub, chat refresh and Tor status (`NOSLOP_HUB_LINK_RESILIENCE_V1`, `NOSLOP_HUB_DM_MEDIA_V1`, `NOSLOP_CHAT_REFRESH_V1`, `NOSLOP_CHAT_TOR_STATUS_V1`)

Found 2026-11-25 (device test, logs of both phones and the Hub): after the app had been in the background, nothing
reached the phone from the Hub for half an hour, and attachments showed in the Hub's Web UI chat only as "open this
conversation on your phone".

* **Split creator onion.** The phone's signed Hub calls gave up on the Hub's onion after 20 s, so with slow circuits
  three background rounds failed within minutes and the phone published the creator onion itself, while the Hub,
  which was up, kept publishing it too. When the phone handed it back, its descriptor was still the newest on the
  directories, so contacts kept reaching the (frozen) phone: Gabby's "SOCKS: Host unreachable" to the creator onion
  until the Hub restarted. Now the onion connection gets 45 s; the creator onion comes back to the phone only after
  three failed rounds *and* 10 minutes without any answer from the Hub (counted from the app's start at the
  earliest); and on hand-back the phone asks the Hub to publish again (`creator_onion_republish`, a fresh
  descriptor). An older Hub does not know the command; nothing else changes there.
* **One failure, not one per call.** After a failed connection to the Hub's onion, the other calls of the same
  background round skip it for 15 s instead of each waiting out its own timeout, and Tor is asked for the Hub's
  current descriptor (`HSFETCH`, at most every 2 minutes). A refresh by the user clears the gap.
* **DM attachments on the Hub.** Every mirrored DM with an attachment (not a picker GIF) is noted; at most once a
  minute the phone asks the Hub which it lacks (`hub_dm_media_info`) and uploads the ones it holds (its own, and
  those it downloaded), as resumable 512 KB chunks (`dm_media_put`, owner-signed), 32 MB per round. The Hub fetches
  a contact's attachments itself from the contact (HAI-Net `NOSLOP_HUB_DM_MEDIA_V1`); the Web UI shows images and
  GIFs, plays audio, voice recordings and video, and offers other files for download.
* **Refresh button in the chat** (`NoSlopViewModel.refreshChat`): starts Tor again when it stopped or failed, pulls
  the Hub's inbox and Web UI messages right away, sends this contact's outbox and asks them for missed DMs; a
  spinner shows while it works (two minutes at most).
* **Tor status in the chat:** while Tor is not ready (after 3 s) a line above the messages says "Connecting to Tor
  network..."; when Tor stopped or failed, it says so with Retry. Existing translated strings, plus "Refresh chat"
  in all 21 languages.
* Not changed: packets, Room schema, the Hub's own `MEDIA_REQUEST` handling for the creator's public media.

### 16.67 Build docs: no GitHub keys for issue reports (2026-11-28)

The **File a Report** screen has posted to the relay (`https://noslop.me/api/relay/github-issue`, with GitHub's "New issue" page in the browser as the fallback) since the token was taken out of the APK (`docs/archived/MustFixBeforeRelease.md`), but `docs/BUILD.md` §6.1 and the build table above still asked for `GITHUB_PAT` and `GITHUB_ASSIGNEE` in `local.properties` (with a real user name as the example). Neither is read by the build or the app; both are gone from the docs, and §6.1 now describes the relay and says to remove the old keys from `local.properties`. No code change.

### 16.68 Discovery announcements are not presence (`NOSLOP_DISCOVERY_PRESENCE_V1`)

Built 2026-11-24, discovery plan (`docs/NoSlop-Discovery-Mirroring-Home-HUB-Enhancement-Plan.md`) Phase 1,
first slice. No wire or schema change. Rules in `mesh/DiscoveryPolicy.kt`, tests in `DiscoveryPresenceTest`.

* **Before:** every accepted `ANNOUNCE_DISCOVERABLE` set `isOnline = true` and `lastSeenAt = now`, reset the
  onion's send cooldown and, for a contact coming "back online", resent group invites and refreshed the
  deletion budget. Announcements are relayed with the author's own sender id and envelope, so a relay of an
  offline creator's announcement made them look online and kept their row from expiring.
* **Now:** `handleAnnounceDiscoverable` updates only the creator card (handle, onion, creator flag, fund
  link, avatar, bio). A new row is stored offline. The receipt time goes to the app setting
  `disc_seen_<key>` beside the cached packet `disc_packet_<key>`. Presence comes from `ANNOUNCE_PEER`, which
  now also refreshes the deletion budget when a contact comes back.
* **Retention:** the presence loop expires a discovery entry 15 minutes after its last announcement
  (`disc_seen_`), not after the last direct contact; rows from before V1 fall back to `lastSeenAt` once.
  Only rows with no relationship are deleted (`DiscoveryPolicy.isDisposableDiscoveryRow`, same rule as
  D10b); a contact loses the discoverable flag; pending and followed rows stay. Deleting a row also drops
  its two settings.
* **Archive:** the 30-day inactivity archive no longer deletes a followed creator (`isFollowing`):
  following is a local subscription and survives the creator being away.
* **Sharing cached announcements** (`shareDiscoverableNodesWith`): the copy used to get a new packet id and
  a `target_user_id`. The author's envelope signature covers both (§4.1, C09), so every receiver dropped it
  with `envelope INVALID` and cached-discovery sharing had not worked since E2. Only `hops` changes now, and
  an announcement older than 30 minutes (which the receiver would ignore) is not sent.

### 16.69 Only signed profile fields from a discovery announcement (`NOSLOP_DISCOVERY_SIGNED_FIELDS_V1`)

Built 2026-11-24 with §16.68. `handleAnnounceDiscoverable` accepts four signed-string forms. s1 covers the
fund link, avatar and bio; s2 leaves out the bio; s3 and s4 cover none of them. The receiver used to store
whatever the payload carried once any form verified, so a relay holding an s3/s4-signed announcement could
add its own fund (payment) link, avatar or bio. Now the form that verified decides
(`DiscoveryPolicy.SignedFields`): an uncovered field is not stored on a new row, and an existing row keeps
its previous value. Current senders sign s1 (`announceCreatorPresence`, `broadcastDiscoverable`), so their
announcements are unaffected. Tests: `DiscoveryPresenceTest` E.

### 16.70 Subscriptions, followers and the discovery cache get their own tables (`NOSLOP_DISCOVERY_STATE_V1`)

Built 2026-11-24, schema v20 (`data/DiscoveryEntities.kt`, `data/Migration19To20.kt`). Discovery plan
Phase 1, schema slice.

* **Why:** `peers.isFollowing` was set both by our Follow button ("I follow them") and by a peer's FOLLOW
  packet ("they follow me"), and `handleFollow` took a FOLLOW whatever identity it named. Since §16.68 a
  followed row is protected from clean-up, so any peer could make its own row undeletable.
* **`subscriptions`** (creator key, followed-at) is the record of who we follow; `toggleFollowPeer` writes
  it and keeps `peers.isFollowing` as a mirror for the screens. Clean-up and the archive read
  `subscriptions`, not the flag.
* **`followers`** (follower, our followed identity, since): `handleFollow` now refuses a FOLLOW that does
  not name our personal or creator identity, and records the follower here. It no longer touches `peers`.
* **`creator_prefs`** (creator key, `shareOnward`, `mirrorOptIn`): explicit per-creator choices, all off when
  absent. `shareOnward` is the owner-decided opt-in for passing a **trusted** creator's card to new contacts
  (`DiscoveryPolicy.mayShareOnward`); untrusted discoverable creators are shared as before. Toggle on the
  creator's contact card. `mirrorOptIn` is stored only.
* **`discovery_cache`** (creator key, packet JSON, signed `announcedAt`, local `receivedAt`) replaces the
  `disc_packet_` / `disc_seen_` app settings. The contact card shows reachability from it
  (`DiscoveryPolicy.reachability`: "Reachable now" only for direct contact).
* **Migration:** nothing dropped or deleted. `isFollowing = 1` rows are split by `isCreator` (creators to
  `subscriptions`, others to `followers` with followed identity `""` and their flag reset), a heuristic
  because the old flag cannot say which; the old app settings are copied and left in place.

### 16.71 The inactivity archive keeps contacts and messages (`NOSLOP_ARCHIVE_KEEPS_CONTACTS_V1`)

Owner decision 2026-11-24. The presence loop's 30-day archive used to delete any peer idle for 30 days,
with its messages. Deleting a trusted contact's keys forces a fresh trust-on-first-use the next time it
appears, which is an impersonation risk, and there is no message-retention setting. It now deletes only a
stranger's row with no relationship, no subscription and no stored messages
(`DiscoveryPolicy.isArchivable`). Removing contacts and messages is left to the user.

### 16.72 Signed creator cards (`NOSLOP_CREATOR_CARD_V1`, ADR-013)

Built 2026-11-24, discovery plan Phase 2 (protocol slice), schema v21. Kaleb: "choose the more secure option
at each choice". Record format: WIRE_PROTOCOL_REFERENCE `CREATOR_CARD`; decision and open questions: ADR-013
(`docs/archived/migration/DECISIONS.md`).

* **Format and checks** (`mesh/CreatorCard.kt`): one length-prefixed, domain-separated signing string over
  every field; version 1 only; key-derived onion; 10-minute future skew; at most 7-day lifetime; size caps;
  `https://` fund links only. `MeshPacketVerifier` uses the same `signingString`, so the relay gate and the
  handler cannot drift.
* **Receiving** (`mesh/CreatorCardHandler.kt`): the highest verified revision per creator is kept in
  `creator_cards` (also after expiry); older revisions and same-revision conflicts are refused. The
  creator's row takes handle, onion, creator flag and fund link exactly as signed (empty clears the link);
  avatar and bio when present; an encryption key that differs from a stored one is not applied (that goes
  through the verified key-change flow); presence is untouched.
* **No downgrade:** after a card, `handleAnnounceDiscoverable` ignores that creator. It never sets or changes
  `fundMeLink` (supersedes §16.69 for the link). `MIGRATION_20_21` copies existing links to
  `legacy_fund_link_<key>` and clears them (the official node keeps its constant link); archive restore drops
  restored links.
* **Sending** (`MeshSocialRepository.broadcastCreatorCard`): next to `ANNOUNCE_DISCOVERABLE`, forced on the
  manual broadcast, and from the heartbeat only when the content changed or every 6 hours. The revision is
  persisted before sending (`creator_card_revision_<key>`).
* **Relay and sharing:** the gossip firewall lets cards through like discovery announcements, with their
  own limit (20/min per sender). Relays and `shareDiscoverableNodesWith` re-wrap a card in their own
  envelope, so a cached card stays shareable for its lifetime instead of the envelope's hour.
* **mvp:** no creator discovery there, so no counterpart.


## 17. Audit and Hardening Pass (2026-09-02)

Indexed from [PROJECT_STATUS.md](PROJECT_STATUS.md). This section is the
detail; the status doc is the summary.

### 17.1 Tor control interface — `NOSLOP_CONTROL_SOCKET_V1` / `_V2`

`writeTorrc` used to emit `ControlPort 9051` with `CookieAuthentication 0`, and
every control operation connected to `127.0.0.1:9051` with a bare
`AUTHENTICATE`. On Android, loopback is shared between all installed apps. Any
app holding `INTERNET` could therefore drive our Tor daemon.

Cookie authentication was considered and rejected. It is a global tor setting,
and `org.torproject.jni.TorService` maintains its own control connection that
authenticates with empty credentials; enabling it would very likely break the
library's connection and with it the `STATUS_ON` broadcast, so Tor would never
report READY. Trading a local attack surface for a non-booting app is a bad
trade.

`TorControlChannel` instead centralises every control operation and offers
three modes:

| Mode | torrc | Behaviour |
|---|---|---|
| `UNIX_ONLY` | `ControlSocket` only | Destination. File permissions on the app's private `filesDir` are the access control; no TCP port exists to attack. |
| `AUTO` | both | **Current.** Prefers the socket, falls back to TCP, logs which won plus a directory dump on failure. Leaves 9051 open — diagnostic, not a destination. |
| `TCP_ONLY` | `ControlPort` only | Exact pre-change behaviour, for isolating a startup failure. |

The first cut shipped `UNIX_ONLY` and the socket never appeared. tor-android
writes nothing to logcat, so the failure was invisible: no bootstrap-phase
lines, no hidden service, nine `NEWNYM: control channel unavailable` warnings,
and circuit rotation entirely inert. `AUTO` exists to answer, on the next run,
whether tor refuses the directory, places the socket elsewhere, or ignores our
torrc at all — the last being plausible given `ControlPort 9051` may have been
tor-android's default rather than ours.

Note `start()` returns early on `Tor already in state READY`, so `writeTorrc`
is skipped on a warm start. A torrc change needs a genuine tor restart to take
effect.

### 17.2 TLS trust — `NOSLOP_TLS_TRUST_V1`

`base-config` permitted cleartext for every domain and trusted user
certificates. System anchors only now, cleartext scoped to `.onion` and
loopback. Android's network security config matches hostnames and has no CIDR
syntax, so "any RFC1918 address" is inexpressible — the LAN Hub fast path is
consequently blocked and `invokeHubApi` falls back to the Hub's `.onion`. A
commented block pins one known LAN address if the fast path is wanted back.
Debug TLS interception belongs in a `app/src/debug/res/xml/` overlay, not here.

### 17.3 Release verification — `NOSLOP_RELEASE_CHECKSUM_V1`

The digest is computed while streaming, so the file is never read twice and
there is no window between hashing and installing. Compared in constant time
against the published checksum; the file is deleted on mismatch, on truncation
against `Content-Length`, and on a `text/html` response. With no published
checksum the install is refused unless `allowUnverified = true` is passed from
a UI path that has warned the user.

`UpdateChecker` resolves the expected digest from, in order: `hero.apkSha256`
in `content.json`, a `.sha256` release asset, a bare 64-hex in the release
notes, then a sibling `<apk-url>.sha256`.

This is integrity against whatever the update channel said, not authenticity.
See "Still open" item 2.

### 17.4 Media proxy — `NOSLOP_PROXY_TOKEN_V1`

Per-process token on `/stream`, compared in constant time; an untokenised
request gets 404 rather than 401 so a probing app cannot confirm what the port
is. The `onion=` parameter must match a well-formed v3 address. The token
rotates per process, so in-progress mesh streams do not survive an app restart
in Coil's cache; fully downloaded media is served from `file://` and is
unaffected.

### 17.5 Mesh framing — `NOSLOP_FRAME_CAP_V1`

Manual newline framing with a 4MB ceiling, generous enough for the largest
`MEDIA_CHUNK` and small enough that a peer cannot buffer the heap away.
Connections exceeding it are dropped. The parse-failure branch logs the frame
length rather than the frame.

### 17.6 Proxy credentials — `NOSLOP_PROXY_SECRET_V1`

`PROXY_URL`, `PROXY_SECRET` and `PROXY_SEND_LEGACY_SECRET` are BuildConfig
fields sourced from Gradle properties, with `PROXY_SEND_LEGACY_SECRET` defaulting
to `false`. `PROXY_URL` and `PROXY_SECRET` default to empty, and no official build
has set them (`NOSLOP_OPTIONAL_PROXY_V1`). The raw secret never crosses the wire:
requests carry an HMAC-SHA256 signature, and the Worker in `proxy/` no longer
accepts the raw-secret header at all.

### 17.7 Identity fallback — `NOSLOP_UNLOCK_FALLBACK_V1`

`unlock()` now reads through `secureFallbackRead` and normalises whitespace and
case before comparing. Burnable private keys go through `secureFallbackWrite`.
`clearAll()` removes the Room mirror as its docstring always claimed.

### 17.8 Backup — `NOSLOP_BACKUP_STREAMING_V1`

**NSG2 (review C07/C06, round E3, 2026-10-13).** The container is
`data/BackupArchiveFormat.kt` (integers big-endian):

- `header` = `"NSG2"` | version (1 byte, 1) | salt (16) | nonce prefix (7), 28 bytes.
- `key` = HKDF-SHA256(`MnemonicGenerator.deriveSeed`(canonical Word Cloud), salt,
  info `"noslop-backup-v2"`), 32 bytes. Each archive has its own salt, so no two
  archives share a key, and the key is never the raw seed (NSG1 used
  `seed[0:32]`, the seed the identity keys come from).
- `body` = the chunk records of the creator identity file (§3.7.2): last flag
  (1) | length (4) | AES-256-GCM of at most 1 MiB of the zip; nonce = nonce
  prefix | chunk number (4) | last flag; associated data = the header. The last
  chunk is always written and nothing may follow it.

`BackupManager` writes the zip straight into `BackupArchiveFormat`'s stream
and reads it straight out of the decrypting stream: no plaintext zip, and no
plaintext group-message file, is written on export or restore. Nothing taken
from the stream is used until it has been read to its end (`drain`), which is
where a truncated NSG2 file (and the NSG1 tag, or CBC padding) is checked, so a
truncated, reordered, modified or extended archive, or an export that failed
part way, changes nothing. `openForReading` returns `Opened.Readable`,
`ConfirmLegacy` (CBC, unauthenticated, until the user confirms), `NewerVersion`,
`WrongWordCloud`, `Damaged` or `TooSmall`. Still read: `"NSG1"` (header `"NSG1"` | IV (12), whole-file
GCM, key `seed[0:32]`) and pre-NSG1 CBC (header = IV (16), same key), each
decrypted as it is read with the tag or padding checked at the end. Tests:
`BackupArchiveFormatE3Test` (the container), `BackupNsg2E3Test` (export and
restore end to end); test helpers that open exports: `BackupArchiveTestSupport`.
Before E3, the archive was decrypted to a plaintext temp file, unzipped only
after `doFinal()`, and deleted in a `finally`.

Zip entry names are validated as plain file names and every destination is
confirmed inside its intended parent by canonical path.

`preferences.xml` in the archive is sealed by a non-exportable Keystore key.
`canOpenRestoredIdentity()` probes it after a restore. Since 2026-10-10
(review D09) `importBackup` returns an `ImportResult` (`Success`,
`SuccessIdentityRecoveryRequired`, `Failed(rolledBack, reason)`,
`ConfirmLegacy`); `importData` is the Boolean wrapper for older callers. For a
legacy archive (sealed prefs, no `identity_backup.json`) the Word Cloud rebuild
is planned while staging (`planLegacyRederivation`: handle and
`local_pub_ed25519` read from the staged database, read-only). If this device
can't open the restored prefs and the rebuild doesn't match (or can't be
sealed), `identity_quarantined` is set and the result is
`SuccessIdentityRecoveryRequired`: the app restarts into onboarding with the
"Identity Recovery Required" banner. `loadIdentity` / `getBurnableIdentity`
also re-derive the X25519 public key from its private key and repair a
diverged cache.

Since round R5 (2026-10-10) the archive key is derived from
`MnemonicGenerator.normalize(wordCloud)` (trimmed, lower case, single spaces).
Earlier builds used the phrase exactly as typed, so a restore tries
`MnemonicGenerator.restoreCandidates` (canonical first, then as-typed forms:
untrimmed, capitalised first word, trailing space or newline) and picks the one
whose key turns the first cipher block into `PK\x03\x04` (`firstBlockIsZip`;
GCM block 0 is CTR with counter `IV || 00000002`, CBC block 0 is
`AES⁻¹(C0) XOR IV`). The full authenticated decryption still decides.
`ImportResult.Failed.reason` is shown to the user. Onboarding handles
`ConfirmLegacy`. Before restarting after a restore the app stops Tor cleanly.

**Onion descriptor refresh (R5).** `GossipService.recordSendFailure` asks
`TorService.refreshOnionDescriptor` (control command `HSFETCH <id>`) for a
fresh descriptor on the second failed send to an onion in a row;
`recordSendSuccess` does the same when the peer reaches us after two or more
failed sends. At most once per `DESCRIPTOR_REFRESH_INTERVAL_MS` (60 s) per
onion; only while Tor is READY.

### 17.9 Player IP lock — `NOSLOP_PLAYER_IP_LOCK_V1`

`playerEndpoint()` is unconditionally direct. Confirm with `PLAYBACK_DIAG
resolved DIRECT` lines: `signedFor=` should always be a Tor exit, never
`104.23.x` or `172.71.x`. The Worker's player-response cache is now cold; if
player calls are ever routed back through it, remove that cache first, because
it stores URLs locked to Cloudflare's egress.

### 17.10 Bootstrap bail-out — `NOSLOP_BOOTSTRAP_BAILOUT_V1`

If no control connection has succeeded within 20 polls, `waitForBootstrap`
returns false immediately so the caller's end-to-end routing check runs. Worth
keeping independently of §17.1: an unreachable control interface is knowable in
seconds, and the fallback needs to run while the current bootstrap attempt is
still alive.

### 17.11 Category picker — `NOSLOP_MUSIC_SELECTABLE_V1`

`hiddenFromPicker` (plumbing categories) is now separate from
`alwaysIncludedCategories` (always fetched). `Music` is both always fetched and
a real user choice; filtering the picker by the latter removed it from the UI
and made `Step6Genres`' `interests.contains("Music")` permanently false.

### 17.12 Content Mix layout — `NOSLOP_CONTENT_MIX_SCROLL_V1`

`FeedMixSettingsSection` is a bare composable emitting siblings with no
container, and requires a scrolling column from its caller.
`ContentPreferencesScreen` supplies one; `Step8FeedMix` supplied a `Box`, which
stacked the header over the card and, being height-constrained without a
scroll, collapsed the lower sliders to zero height.

### 17.13 EXIF orientation — `NOSLOP_EXIF_ORIENTATION_V1`

`ui/ExifUtils.kt` decodes with the orientation applied and exposes
`needsRotation()` so small photos that carry a rotation are re-encoded too.
Rotation is baked into pixels rather than preserved as a tag, because the
receive path mixes Coil and raw `BitmapFactory` and peers may run a different
build. Applied at `ChatThreadScreen`, `GroupChatThreadScreen`, `AvatarCropper`
and `GroupSettingsModal`.

CameraX still has no `setTargetRotation()`; the decode-side fix covers both
camera and gallery sources, so it was left alone deliberately.

### 17.14 Comment media — `NOSLOP_COMMENT_MEDIA_RERESOLVE_V1`

`isDownloaded` is now a `remember` key on the resolved URL, so it re-resolves
from proxy URL to `file://` at the moment the file becomes usable. The
`AsyncImage` also gets a GIF-capable `ImageLoader`, matching the one
`ChatThreadScreen` already builds for DM GIFs.

### 17.15 Logging — `NOSLOP_LOG_HYGIENE_V1`

Rotates at 4MB keeping one generation, so worst-case disk use is bounded at
~8MB. Release drops DEBUG. Writes are serialised on a single daemon thread —
the previous implementation launched a coroutine per line onto the
multi-threaded IO dispatcher and called `File.appendText()`, opening and
closing the file per line with no ordering guarantee. Scrubbing covers long
Base64 blobs and 64-hex digests in addition to onion addresses.

Note the log export surfaces only the active file, not the rotated `.log.1`.

**User-chosen values (review C19/D11, rounds E1–E5s2, 2026-10-13).** Search
terms and video ids are logged through `Logger.redact(value)`: in release
builds an 8-hex tag and the length (`#1a2b3c4d(len 9)`), the same for the same
value within one run; builds that show sensitive logs keep the value
(`LoggerRedactTest`). HTTP request labels never carry them, Reddit logs no
URLs (they contain the query), YouTube logs no response bodies, and Jamendo
logs no terms. `CodeHygieneArchitectureTest` fails on a log or
request label that interpolates a search term or video id, on a coroutine
scope without `SupervisorJob` and a logging handler, on a silent `catch` not
on its per-file allow list, and on app code using Gson `TypeToken`.

### 17.16 R8-Safe Zero-Reflection Dynamic Localization (`NOSLOP_I18N_R8_SAFE_V1`)

In release builds (`assembleRelease`), R8 minification strips generic signatures from anonymous subclasses. `LanguageManager.loadLanguage()` constructed an anonymous `TypeToken<Map<String, String>>() {}`, causing a fatal `RuntimeException: Missing type parameter` on every non-English language load. The exception handler silently caught the error and fell back to reloading English, completely disabling language switching in production builds:
1. **Zero-Reflection Parsing**: Replaced `TypeToken` with direct `JsonParser.parseString(jsonString).asJsonObject` iteration into a `HashMap<String, String>`.
2. **State-Triggered Recomposition**: Added a `_languageUpdateTrigger: StateFlow<Long>` in `LanguageManager` observed by `String.tr`. Every language reload increments this counter, guaranteeing that all composables using `.tr` immediately re-evaluate and recompose.
3. **Synchronous Initialization & Discovery Fallback**: In `NoSlopApp.onCreate()`, `LanguageManager.init(this, "en")` is called synchronously on the main thread, ensuring `appContext` is ready before any UI composes. If `AssetManager.list("languages")` returns empty due to Android asset directory packaging quirks, `LanguageManager` automatically falls back to `WELL_KNOWN_LANGUAGES` so all 22 bundled languages are always present in the selector.

### 17.23 Review Round 2 Remediation & Git-History Regression Restoration (2026-10-07/08)

Changelog and test list: PROJECT_STATUS.md (2026-10-07 – 2026-10-08 entry).
Mechanism detail lives in the sections it changed:

- **Trust model (D01/D06)** — §10 "Peer trust invariant".
- **v2-only handshakes (D07) and the handshake reply path (A2)** — §4.1 and
  WIRE_PROTOCOL_REFERENCE.md §3 / §3.1.
- **Send policy, pools and cooldown (R1)** — §4.1, §15.4, §19.
- **Tor hidden-service re-registration, background start, offline
  `PROXY_READY` (R1)** — §9.2.
- **Chunk window cap and outbound limit** — §6.1.
- **Media ACL, `media_owner`, digests and sync of v2-signed media (R2)** —
  §6.1.1 and WIRE_PROTOCOL_REFERENCE.md §4.3.

Two UI fixes have no other home:

- **QR scanning (`QRScanScreen.kt`)**: CameraX hands over the Y plane with row
  padding (`rowStride > width`) and sometimes `pixelStride > 1`;
  `packLuminancePlane` repacks it into a tight `width × height` buffer before
  ZXing, and the camera use cases are bound once instead of on every
  recomposition. `QrFrameDecodeTest`.
- **Chat / comment input (`ui/components/AndroidGifTextField.kt`)**: the field
  is `internal class GifEditText : EditText` (platform class on purpose —
  annotated `@SuppressLint("AppCompatCustomView")`). Commit `6f6dffe` had made
  it an `AppCompatEditText`, which under the app's platform theme
  (`android:Theme.DeviceDefault.NoActionBar`) loses the EditText style and is
  not focusable in touch mode, so the keyboard never opened in DMs or
  comments. The view sets `focusable` / `focusableInTouchMode` / `clickable`
  explicitly, advertises `image/gif`, `image/png`, `image/jpeg`, `video/mp4`
  for keyboard content, refreshes its callbacks in the `AndroidView` `update`
  block (no stale lambdas after recomposition), and `applySendOnEnter`
  switches between IME *Send* and multi-line input. `GifEditTextTest`.
  **Do not change the base class back to `AppCompatEditText`** without also
  moving the theme to an AppCompat parent.

### 17.24 Round R3 — Groups & DM Outbox (2026-10-08)

Changelog: PROJECT_STATUS.md (2026-10-08 R3 entry). Mechanism:

- **Leaving a group** is signed with `NoSlopRepository.groupLeavePayload`, the
  same 13-field `canonicalGroupUpdatePayload` that
  `HandshakePacketHandler.resolveUpdateSigner` verifies. The previous 11-field
  form was rejected by every receiver (register R7a).
- **Member identity**: `NoSlopRepository.groupMemberIdentity(members,
  allowMemberInvites, main, burnable)` picks the key that is listed in the
  group. It is used by `leaveGroupChat`, non-admin `updateGroupChat` (signing,
  `senderId`, the invites it sends), `sendGroupMessage` ("friends only" still
  uses the main key when it is a member) and `reactToGroupChat`.
  `requestGroupCatchup` parses the member list instead of a substring match,
  and no longer sends a query to our own burnable identity.
- **Group catch-up** (register R7b): the admin's `GROUP_SYNC` answer is stamped
  with its signing time (`groupSyncTimestamp`). Receivers record the last
  applied admin sync in `group_admin_sync_ts_<groupId>` and set the stored
  revision to the state's revision. Detail: WIRE_PROTOCOL_REFERENCE.md §3
  GROUP_SYNC.
- **Group members vs the stranger-DM limit** (register R7c):
  `GossipService.isFromMemberOfStoredGroup` exempts a directed group `MESSAGE`
  whose sender is a member or the admin of that stored group.
- **DM outbox limits, forced flushes, group legs, queued group sender**: §19.2.
- Not changed, by decision: the `GROUP_UPDATE` freshness gate stays before the
  signer check (R7f). Accepting member updates older than the stored revision
  would let a replayed old leave remove a member who was re-added.

### 17.25 Review Round 2 Follow-up — Rounds E1–E5, E5s, E5s2 (2026-10-13)

Changelog, decisions and known gaps: PROJECT_STATUS.md (2026-10-13 entries).
Mechanism detail lives in the sections it changed:

- **Envelope signature (C09, E2)** — §4.1 and WIRE_PROTOCOL_REFERENCE.md §1.1.
- **`ANNOUNCE_PEER` v2 (S2) and `GROUP_QUERY` rules (G1), E2/E4** —
  WIRE_PROTOCOL_REFERENCE.md §3 and §5.1; the `GROUP_QUERY` sender rule in §4.2.
- **Reactions, votes and "Share Permanent Identity" (D04 leftovers, E4)** — §3.7.1.
- **NSG2 backups (C07/C06, E3)** — §17.8.
- **Release-build JSON reads (E2b).** In R8 full mode an anonymous
  `TypeToken` subclass loses its type argument. `PreferencesRepository` (saved
  categories, genres, keywords, banned nodes) and `GroupChat`
  (`parseGroupMemberHandles`, `parseGroupBannedMembers`) parse through array
  classes or `JsonObject`; unreadable values fall back to the defaults.
  `PreferencesRepositoryE2bTest`, `GroupChatParsingE2bTest`.
- **Logging, scopes, silent catches (C19/C25/D11, E1)** — §17.15.
- **Tor Browser detection (D11, E1).** `AndroidManifest.xml` `<queries>` lists
  `org.torproject.torbrowser` and `org.torproject.torbrowser_alpha`
  (package visibility, API 30+); the article dialog's button (`ui/MediaComponents.kt`) opens whichever is
  installed and never falls back to an unrestricted intent.
- **DM without an X25519 key (D11, E1).** `MeshSocialRepository.sendDirectMessage`
  returns false and stores nothing when the contact's `encPublicKeyB64` is
  blank; it used to seal to the Ed25519 key. `MeshSocialRepositoryTest`.
- **Media3 1.11.1 and the Bouncy Castle keep rule (C24, E5)** — §12. Release
  check: [BUILD.md §8](BUILD.md#8-releasing-an-update).
- **Search paging (E5s, E5s2).** A search from the search modal goes through
  `FeedRepository.searchCustomFeedPage(query, filterMode, cursor, firstPage)`,
  which calls `PublicApiService.fetchItemsForCategory` with the search's
  `SearchCursor` (`nextPagesOnly` after the first page). What it finds depends
  on the query and the modal's filter only, never on the user's categories,
  genres or keywords. `NoSlopViewModel.fetchNextSearchPage` asks for the next
  page of the same terms while the user is still swiping (a prefetch), or
  when the list has run out, instead of searching again with a random extra
  word. One page at a time per search.
  - `PublicApiService.SearchCursor` holds one search's place in each source
    (YouTube continuation token, Reddit `after`, and per-source
    pages from `feeds/api/SourcePage.kt`). A source is done when it reports the
    end, has no key, or failed 3 times in a row; a failed request keeps its
    place. A source page that has not arrived when the fetch's time is up is
    cancelled, and the same page is asked for next time.
  - Newest first where the source can sort by date (`SEARCH_NEWEST_FIRST`):
    YouTube (upload date), Reddit (`sort=new`), Hacker News, the Guardian, the
    Internet Archive. By relevance: Openverse, Wikimedia, Pexels, NASA, Wikipedia.
    Podcast Index and Pexels Videos fill the first page only.
  - Searches made outside the search window (background interest feeds) send
    the same requests as before; "All" searches have their own category
    (`userSearchCategory`).
  - `ui/SearchPaging.kt`: display order (page, then newest first, undated last
    in a page); paging stops after 3 pages in a row with nothing new
    (`MAX_EMPTY_PAGES`), after 50 pages (`MAX_PAGES`), or when every source is
    done; local-only filters (History, Liked, Saved, My Content, Mesh) don't page.
  - Hidden from search and the content tabs: blocked creators, banned channels,
    banned nodes' posts, and anything voted down since E5s (keys in the app
    setting `downvoted_items`, newest 3,000). Voted-down items still show in
    History, Liked, Saved and My Content. Already-seen items may appear in
    search. Downvotes made before E5s were stored only as swipes.
  - Tested (unit: `SearchPagingE5sTest`, `SearchPagingE5s2Test`).

### 17.22 Protocol Canonicalization, Atomic Post Persistence & Safe Staging (2026-10-04)

A comprehensive hardening pass addressed the fifth round of external audit findings (R01–R18):
1. **Post & Edit Wire Signature Canonicalization (`MeshSocialRepository.kt`, `Packets.kt`, `PostPacketHandler.kt`, `SyncPacketHandler.kt`, `MeshPacketVerifier.kt`)**:
   Unified post and edit signing to 8 canonical fields (`id, authorId, content, timestamp, authorAvatarB64, privacy, mediaId, clearnetUrl`), resolving R01 signature verification failures across historical inventory sync. Stored `authorAvatarB64` in `PostDao.updatePostDetails` and bound legacy signature fallbacks strictly to public posts without attachments (`mediaId == null && mediaMetadata == null && clearnetUrl == null`), closing R05 downgrade and unauthenticated attachment injection loopholes.
2. **Atomic Room Post Mutations (`Daos.kt`, `PostPacketHandler.kt`, `SyncPacketHandler.kt`)**:
   Introduced `@Transaction` methods in `PostDao` (`insertPostSafely`, `editPostSafely`, `deletePostSafely`), eliminating non-atomic check-then-insert race conditions between concurrent sync responses, deletions, and live broadcasts (R07).
3. **Canonical Group Updates, Invitations & Authority Enforcement (`NoSlopRepository.kt`, `HandshakePacketHandler.kt`, `MeshPacketVerifier.kt`)**:
   Aligned wire payload fields with canonical signing representations for group updates and leaves, eliminating R02 rejection caused by omitted permission strings. Signed new-member invitations independently with `canonicalGroupInvitePayload`, resolving R03 where group update signatures were reused for group invites. Restricted legacy 4-field group signatures strictly to non-mutating updates, preventing unauthorized member or permission changes with captured admin signatures (R04). Enforced that only verified admin signatures can alter metadata and permissions, and disallow member addition when invites are disabled, while requiring invite consent for unknown groups (R06).
4. **Synchronized Feed Task Lifecycle & WorkManager Outcomes (`FeedRepository.kt`, `FeedSyncWorker.kt`, `NoSlopRepository.kt`)**:
   Coalesced setup, ramp-up, and background passes into a unified `activeSyncDeferred: Deferred<FeedSyncResult>` guarded by `syncMutex`, preventing workers from returning early before sync completes and propagating typed `FeedSyncResult` to `FeedSyncWorker` for proper retry outcomes (R08).
5. **Safe Backup Validation, Staging Commit, Destination Secret Cleansing & Identity Recovery (`BackupManager.kt`, `IdentityRepository.kt`)**:
   Fixed group message restore SQL column omission (`isRead`) and wrapped portable message restore in transactional DB replacements with rollback (S01, S06). Validated complete identity schema, keypair consistency, and empty API key manifests (S10), while preserving quarantine recovery state (S11).
6. **Active Player Teardown on Route Change, MediaProxy Range Support & Deployer Path Hygiene (`VideoPlayer.kt`, `MediaProxyService.kt`, `GossipService.kt`, `SshDeployer.kt`)**:
   Tore down active players on Tor route transitions rather than early-returning, eliminating direct clearnet streaming leaks when enabling Tor (R14). Stripped `Range:` prefixes before evaluating `bytes=`, added support for prefix, suffix, and standard byte ranges with HTTP 416 responses for unsatisfiable ranges (R15). Enforced atomic connection admission (`incrementAndGet() > MAX_ACTIVE_CONNECTIONS`) and 5-second total header deadlines with strict CRLF-CRLF termination in `MediaProxyService` (R16). Removed unauthenticated liveness resets in `GossipService.processIncoming` (R17). Used absolute directory paths in SSH deployment cleanup traps and set `chmod 600` on secret files before writing (R18).
7. **Android Lint Gate Compliance & Opt-in API Safety (`TorService.kt`, `ChatThreadScreen.kt`, `AndroidGifTextField.kt`, `PreloadManager.kt`, `QRScanScreen.kt`, `VideoCompressor.kt`, `lint.xml`)**:
   Enforced Android 14+ broadcast safety in `TorService.kt` via `ContextCompat.registerReceiver(..., RECEIVER_EXPORTED)`. Corrected `SuspiciousIndentation` in `ChatThreadScreen.kt`, migrated custom text view to `AppCompatEditText` in `AndroidGifTextField.kt`, and provided Media3 `UnstableApi` and CameraX `ExperimentalGetImage` opt-in annotations along with `app/lint.xml`, clearing all lint errors for `:app:lintGithubDebug`.
8. **Audit Hardening Test Suite & Keystore Fallback (`MediaProxyServiceTest.kt`, `WireProtocolTest.kt`, `GroupMessageSecurityTest.kt`, `BackupManagerTest.kt`, `MediaManager.kt`, `GossipService.kt`)**:
   Implemented `MediaProxyServiceTest.kt` covering S13 range edge cases, expanded `WireProtocolTest.kt` with canonical group payload round-trips (S02/S07), added tamper tests in `GroupMessageSecurityTest.kt`, and verified `isRead` column and API key manifest restore in `BackupManagerTest.kt` (S01/S06/S10) with hardware Keystore fallback in `BackupManager.importData()`.
9. **Injective Group Codecs, Author-Scoped Tombstones, DH Keypair Probes & Strict Ingress (V01–V09)**:
   Addressed the eighth round of external audit findings (V01–V09):
   - **X25519 DH Consistency Probes (V01)**: Replaced self-shared secret derivation probes with independent ephemeral key agreements in `CryptoService.verifyX25519Keypair` (`X25519(ephPriv, pub) == X25519(priv, ephPub)`). Validated tripcodes and onion addresses against derived Ed25519 public keys.
   - **Whole-State Rollback & Snapshot Quiescence (V02)**: Closed Room DB before snapshotting DB/WAL/SHM; tracked pre-existing target DB state to delete created databases on rollback; snapshotted existing media files to backup directories and tracked created files; ensured preferences and API keys use verified synchronous `commit()`; and preserved recovery snapshots if rollback fails. Staged identity JSON is fully validated before any live store is mutated.
   - **Injective Directory Encodings (V03)**: Encoded directory maps with length-prefixed `encodeForSigning` to eliminate delimiter collisions with `:` and `;`. Bound member directory maps to `canonicalGroupUpdatePayload` and `canonicalGroupSyncPayload`, and added `memberHandles.isNullOrEmpty()` to the 7-field legacy invite restriction.
   - **Strict Canonical Ingress for EDIT_POST (V04)**: Eliminated legacy pipe signature fallback from `PostPacketHandler.handleEditPost` and `MeshPacketVerifier`, enforcing canonical 8-field signatures on all edits.
   - **Authoritative Admin Group Revision & Unbanning (V05)**: Restricted state `revision` advancement strictly to admin-signed packets; prevented ordinary member snapshots from unioning bans or overriding admin state; and stamped authoritative state revisions on `GROUP_QUERY` responses.
   - **Author-Scoped Tombstone Isolation (V06)**: Stored out-of-order delete-before-create tombstones in `app_settings` scoped by `(authorId, postId)`. Enforced that foreign authors can never overwrite a known post, active or orphaned, preventing post ID acquisition.
   - **Feed Failure Counting & Synchronous Cancellation (V07)**: Fetch helpers rethrow `CancellationException` and return `Boolean`, failure counters accurately reflect results, and `cancelSync()` is a suspending, synchronized function that cancels and joins `activeSyncDeferred`.
   - **Atomic Post Signature Re-issuance (V08)**: Updated `reissueLocalPostsWithCanonicalSignatures()` to perform transactional compare-and-update (`updateSignatureIfUnchanged`) on exact read snapshots, skipping orphaned posts, and allowed signature-only upgrades in `insertPostSafely` on matching timestamps and content.
   - **Quarantine Recovery Flow & Verified Marker Archival (V09)**: Exposed an explicit **Identity Recovery Required** banner on Step 1 of `OnboardingScreen`, providing "Restore from Word Cloud", "Restore from Backup Archive", and "Start Fresh" options. Gated quarantine marker archival on verified preference commits and reload probes.
10. **Authoritative Identity Restore, Whole-State Multi-Store Rollback & Protocol Hardening (U01–U12)**:
   Restored sovereign credentials authoritatively via `IdentityRepository.restoreAuthoritativeIdentity(...)` with Ed25519 signing and X25519 encryption keypair consistency probes (U01). Added multi-store snapshotting (`mesh.db`, `-wal`, `-shm`, `noslop_identity_secure.xml`, `noslop_identity_fallback.xml`, and API keys prefs) with atomic rollback across all stores on any commit failure (U02). Bound member directory and handles in `canonicalGroupInvitePayload` and restricted 7-field legacy invites to admin signers with blank unsigned fields (U03). Enforced canonical 8-field post and edit ingress signatures eliminating friends-to-public downgrade attacks (U04). Fixed unreachable admin group removal, added dedicated state `revision: Long` to `GroupChat` (Room schema v16, `MIGRATION_15_16`), and applied authoritative admin ban and clear operations (U05). Emitted complete attachment metadata on text edits and retained existing descriptors on receipt (U06). Scoped tombstones to matching authors so foreign signers cannot reserve post IDs (U07). Replaced racy deferred captures with immutable generation tokens and structured `NonCancellable` cleanup in `FeedRepository` (U08). Gated onboarding on `needsIdentityRecovery()` and archived `.corrupt_` markers to `.resolved_` (U09). Shut down prior Coil loaders and cancelled running clearnet requests on Tor route change (U10). Enforced remaining-budget socket timeouts and strict range syntax validation in `MediaProxyService` (U11). Aligned `FakePostDao` with Room SQL and implemented automated regression suites in `BackupManagerTest`, `GroupMessageSecurityTest`, `PostPacketHandlerTest`, and `MediaProxyServiceTest` (U12).

### 17.21 Contact Identity Authenticity, Tor Cooldown Balancing & Audit Hardening (2026-10-03)

A security, performance, and correctness pass addressed the second and third rounds of external audit findings:
1. **Dedicated Untrusted DM Rate Limiting (`GossipService.kt`)**: Decoupled unauthenticated directed DMs into `dmRateLimits` (10 per 60s per sender) and introduced a global rate limit (30 unauthenticated DMs per 60s window across all senders), protecting the node from rotating spoofed sender IDs and separating DM traffic from lifecycle announcements.
2. **Shared Privacy Predicate & Post Caching (`SyncPacketHandler.kt`, `MeshSocialRepository.kt`)**: Reused `SyncPacketHandler.canSharePost()` across `handleSyncRequest`, `handleInventorySyncRequest`, and `MeshSocialRepository.requestInventorySync()`. Fixed `postCache` to use `containsKey` so missing posts cached as null do not trigger repeated SQLite queries.
3. **PostContext Pass-Through & Dead Code Pruning (`GossipService.kt`)**: Passed `PostContext` directly through `processIncoming` into `forwardPacket`, eliminating redundant context re-resolutions per packet. Pruned uncalled `getTargetPostAuthor()`.
4. **Pre-Picker Backup Mnemonic Validation (`SettingsTab.kt`)**: Gated the system SAF `CreateDocument` file picker on validating typed recovery words against active mnemonic in both primary and advisory export dialogs, alerting immediately on typos.
5. **Media Cooldown Bypass & Client Uniformity (`MeshTransport.kt`, `YouTubeInternalClient.kt`, `scripts/test_yt.sh`)**: Allowed `isMediaPacket` to bypass cooldown in `MeshTransport.sendPacket()`, preventing single-seeder chunk downloads from stalling for 3 minutes on temporary network dips. Standardized `YouTubeInternalClient` to use `ProxyAuth.isConfigured` and scrubbed legacy proxy secret from `scripts/test_yt.sh`.
6. **Tor Video Streaming Stabilization & 800MB Ceiling (`YouTubeInternalClient.kt`, `VideoPlayer.kt`, `ClearnetTorMediaTest.kt`)**: Raised progressive format 18 (360p) size ceiling from 250MB to 800MB, allowing normal full-length videos (e.g. 314MB) to stream via byte-range requests without rejection. Raised `EXIT_BLOCKED_THRESHOLD` to 4 configs so token-free fallback clients (`ANDROID_VR`, embedded player) run on the active circuit before hopping nonces. Halved continuous buffering stall timeout from 50s to 24s on Tor with trickling-circuit protection.
1. **Authenticated Contact Identity Association (`DmPacketHandler.kt`, `GossipService.kt`)**: Previously, `DmPacketHandler.handleDirectMessage()` associated incoming senders with the burnable identity before decrypting payloads. An unauthenticated attacker could spoof a friend's public key as `senderId` to re-label legitimate contacts as "burnable". The database write is now strictly gated on successful ChaCha20-Poly1305 AEAD decryption. Incoming directed DMs from untrusted senders are rate-limited to 10 per 60s in `GossipService.processIncoming()`, and missing-key auto connection requests are throttled to 1 per 60s per sender.
2. **Balanced Peer Failure Tracking & Cooldown (`MeshTransport.kt`, `GossipService.kt`)**: Re-enabled failure tracking on all send attempts (excluding interactive typing/read receipts). DMs and handshakes bypass cooldown so direct user communications are never blocked, while broadcasts, forwards, sync requests, and background presence respect cooldown (30s to 3m backoff) to prevent Tor socket storms to offline hidden services.
3. **Unified Post Context Resolution (`GossipService.kt`)**: Replaced duplicate DB lookups across `isFriendsOnlyPacket` and `getTargetPostAuthor` with a single unified `resolvePostContext(packet): PostContext`. Removed the unsafe `hops == 1` heuristic that misclassified transit engagement packets.
4. **Sync N+1 Query Elimination (`SyncPacketHandler.kt`)**: Replaced repeated `postDao.getPostById()` calls inside comment and reaction `filter {}` loops with a cached `postCache` map and `canSharePost()` helper.
5. **Media ID & Traversal Hardening (`MediaManager.kt`, `GossipService.kt`)**: Pre-compiled `MEDIA_ID_REGEX = Regex("^[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}$")` rejecting leading dots and lone `.` / `..`. Sanitized public download filenames. Switched `handleRelayRequest()` to locate media via `MediaManager.getLocalFile(mediaId)`.
6. **Proxy Fallback Gating (`ProxyAuth.kt`, `RedditApiClient.kt`, `JamendoApiClient.kt`)**: Added `ProxyAuth.isConfigured` check so Reddit and Jamendo skip proxy round-trips when `PROXY_SECRET` is blank.
7. **Tor Service Lifecycle Safety (`TorService.kt`)**: Captured `applicationContext` instead of activity context for `ConnectivityManager.NetworkCallback`, unregistered the callback on `stopTor()`, and guarded `onAvailable()` against racing startup jobs.
8. **Mnemonic Validation on Backup (`SettingsTab.kt`)**: Validated typed recovery words against active mnemonic before triggering SAF export.

### 17.20 Friends-Only Broadcast Isolation & Severable Temporary Peer Exclusion (2026-10-01)

A security and privacy hardening pass restricted Friends Only broadcasts and sync to authentic direct personal contacts:
1. **Friends-Only Broadcast Isolation (`GossipService.kt`, `MeshSocialRepository.kt`)**: Previously, `GossipService.broadcast()` sent packets to all peers in `peerDao.getAllPeersList()` matching `isTrusted == true`. Because temporary contacts (follower pairing) and creator nodes could hold `isTrusted == true`, they were receiving Friends Only broadcasts. `GossipService.broadcast()` now evaluates `isFriendsOnlyPacket(packet)`. If true, `targetPeers` is strictly restricted to trusted direct personal connections (`peer.isTrusted && !peer.isTemporary && !peer.isCreator && contactSetting != "burnable"`).
2. **Primary Identity Authorship for Friends Content (`MeshSocialRepository.kt`)**: `composeAndBroadcastPost()` previously selected the burnable identity when `is_creator_enabled == true`. For Friends Only posts (`privacy == "friends"`), it now strictly authors and signs with the primary personal identity (`getLocalIdentity()`), ensuring friends verify the personal key and burnable follower identities are never stamped on private content.
3. **Historical & Inventory Sync Privacy Isolation (`SyncPacketHandler.kt`, `MeshSocialRepository.kt`)**: In `handleSyncRequest` and `handleInventorySyncRequest`, posts with `privacy == "friends"` and their comments/reactions are withheld from temporary contacts, creator nodes, and burnable connections. In `requestInventorySync`, outgoing inventory hashes omit friends-only posts when querying non-direct peers. In `handleSyncResponse`, incoming friends-only posts from non-direct peers are dropped.
4. **Firewall Inbound & Forwarding Isolation (`GossipService.kt`)**: Inbound Friends Only packets from non-direct peers are blocked at the gossip firewall. `forwardPacket` unconditionally drops friends-only packets.

### 17.20 Friends-Only Broadcast Isolation & Severable Temporary Peer Exclusion (2026-10-01)

A security and privacy hardening pass restricted Friends Only broadcasts and sync to authentic direct personal contacts:
1. **Friends-Only Broadcast Isolation (`GossipService.kt`, `MeshSocialRepository.kt`)**: Previously, `GossipService.broadcast()` sent packets to all peers in `peerDao.getAllPeersList()` matching `isTrusted == true`. Because temporary contacts (follower pairing) could hold `isTrusted == true`, they were receiving Friends Only broadcasts. `GossipService.broadcast()` now evaluates `isFriendsOnlyPacket(packet)`. If true, `targetPeers` is strictly restricted to trusted direct personal connections (`peer.isTrusted && !peer.isTemporary && contactSetting != "burnable"`), while guaranteeing that the post author (`targetPostAuthor`) always receives engagement on their post.
2. **Primary Identity Authorship for Friends Content (`MeshSocialRepository.kt`)**: `composeAndBroadcastPost()` previously selected the burnable identity when `is_creator_enabled == true`. For Friends Only posts (`privacy == "friends"`), it now strictly authors and signs with the primary personal identity (`getLocalIdentity()`), ensuring friends verify the personal key and burnable follower identities are never stamped on private content.
3. **Historical & Inventory Sync Privacy Isolation (`SyncPacketHandler.kt`, `MeshSocialRepository.kt`)**: In `handleSyncRequest` and `handleInventorySyncRequest`, posts with `privacy == "friends"` and their comments/reactions are withheld from temporary contacts and severable burnable connections. For trusted direct peers, comments and reactions on friends-only posts synchronize bi-directionally between the author and peer (`post.authorPublicKeyB64 == myPub || post.authorPublicKeyB64 == packet.senderId`). In `requestInventorySync`, outgoing inventory hashes omit friends-only posts when querying non-direct peers. In `handleSyncResponse`, incoming friends-only posts from non-direct peers are dropped unless authored by the sender.
4. **Firewall Inbound & Forwarding Isolation (`GossipService.kt`)**: Inbound Friends Only packets from non-direct peers are blocked at the gossip firewall unless originating from the post author. `forwardPacket` unconditionally drops friends-only packets.

### 17.19 Tor Bootstrap SOCKS Gating, Mesh Firewall DM Whitelisting & Network Auto-Recovery (2026-09-30)

A targeted remediation resolved mesh sync lockouts, Tor bootstrap freezes, and network reconnection failures:
1. **Tor Circuit Ready SOCKS Gating (`MeshTransport.kt`)**: Previously, `MeshTransport.sendPacket()` called `TorService.waitForProxy()`, which returned `true` as soon as the SOCKS5 port opened (`TorState.PROXY_READY`, bootstrap 0%). Outbound `.onion` connections attempted during bootstrap overwhelmed Tor's internal socket queue, causing directory authority certificate downloads to time out and freezing bootstrap at 40% (`Loading authority key certs`). `MeshTransport` now evaluates `TorService.torState == READY`. High-priority user packets (`isHandshake`, `isDmHighPriority`) wait up to 60s for circuits to complete bootstrap (`awaitReady(60_000L)`), while non-essential background packets (`ANNOUNCE_PEER`, sync) are safely dropped/deferred instead of bombarding Tor's SOCKS daemon during bootstrap.
2. **Network Connectivity Auto-Recovery (`TorService.kt`)**: Registered a `ConnectivityManager.NetworkCallback` on `startTor()` detecting `onAvailable()`. When the device reconnects to Wi-Fi or cellular data after a drop, it automatically restarts Tor if in `FAILED` or `IDLE` state, eliminating permanent Tor disconnections after transient network blips.
3. **Duplicate Bootstrap Polling Elimination (`TorService.kt`)**: Removed concurrent control port polling between `startTor()` and `confirmBootstrapThenPromote()`, preventing simultaneous `waitForBootstrap(120)` loops from contending for the unix control socket.
4. **Mesh Firewall Directed Message & Presence Whitelisting (`GossipService.kt`, `DmPacketHandler.kt`)**:
   - Directed `MESSAGE` packets addressed to our node (`targetUserId == localPublicKeyB64 || targetUserId == burnablePublicKeyB64`) now bypass the untrusted sender firewall check in `GossipService.processIncoming()`. This allows `DmPacketHandler.handleDirectMessage()` to decrypt the packet using ChaCha20-Poly1305 AEAD and automatically initiate mutual connection requests for un-cached senders.
   - Added `ANNOUNCE_PEER` to `isConnectionPacket` so Ed25519-signed presence heartbeats reach `HandshakePacketHandler` and update peer online/lastSeen states without being dropped as untrusted.
   - Added `DM_SYNC_REQUEST` to `isSyncPacket` so incoming DM sync requests bypass the untrusted sender gate.
5. **Cooldown De-Escalation & Scope Narrowing (`GossipService.kt`, `MeshTransport.kt`)**:
   - Lowered the maximum exponential cooldown backoff cap from 30 minutes (`1800_000L`) to 3 minutes (`180_000L`).
   - Cooldown throttling in `MeshTransport.kt` is restricted strictly to unsolicited background presence announcements (`ANNOUNCE_PEER`, `ANNOUNCE_DISCOVERABLE`). DMs, sync requests, posts, comments, and media transfers are never blocked by cooldown.
   - In `GossipService.broadcast()`, only presence announcements skip peers in cooldown; active user content (posts, comments, votes, reactions) always broadcast.
   - Removed duplicate `recordSendFailure()` calls in `GossipService.forwardPacket`, `GossipService.broadcast`, and `MeshSocialRepository.flushOutboxForPeer()`.
6. **Typing Signal Debouncing & Semaphore Isolation (`ChatThreadScreen.kt`, `MeshTransport.kt`)**: Debounced `onTyping(true)` in `ChatThreadScreen.kt` to transmit at most once every 6 seconds while typing, and `onTyping(false)` upon send or idle, reducing socket overhead by over 95%. Routed `isInteractive` packets in `MeshTransport.kt` to `bulkSemaphore`, keeping `dmSemaphore(4)` 100% open for real DMs.
7. **Thread-Safe DM Sync Deduplication (`MeshSocialRepository.kt`)**: Replaced non-atomic map checks with `lastDmSyncRequests.compute(peerPub)` for atomic 10-second deduplication in `requestDmSync`.

### 17.18 Codebase Audit, Dead Code Elimination, Firewall Whitelist & Concurrency Hardening (2026-09-29)

A comprehensive audit of the legacy Android application codebase (`app/`) addressed dead routines, wire protocol discrepancies, and race conditions:
1. **Wire Protocol Dual-Mode Verification (`MeshPacketVerifier.kt`, `CommentPacketHandler.kt`, `HandshakePacketHandler.kt`)**: Fixed critical signature verification traps where `DELETE_COMMENT`, `FOLLOW`/`UNFOLLOW`, `CONNECTION_REJECTED`, and `EDIT_COMMENT` packets were rejected due to mismatching length-prefixed `encodeForSigning` and legacy pipe string formats. Both `MeshPacketVerifier` and `CommentPacketHandler` now support dual-mode verification.
2. **Mesh Firewall Whitelisting (`GossipService.kt`)**: Added `CONNECTION_REJECTED`, `FOLLOW`/`UNFOLLOW`, and `ANNOUNCE_INVIDIOUS_INSTANCE` to the untrusted-sender firewall whitelist (with dedicated 5/60s rate-limiting), ensuring connection declines, creator follows, and public Invidious instances are not dropped as untrusted. Fixed `cleanupFailureTracking` to retain failed peer records for 2 hours rather than prematurely evicting them after 5.5 minutes.
3. **Structured Concurrency in Feed Sync (`FeedRepository.kt`)**: Detached Phase 2 and 3 background feed sync onto an independent supervisor scope rather than launching as child `async` coroutines of `withContext(Dispatchers.IO)`. This prevents `refreshFeeds()` from blocking indefinitely when video playback is active.
4. **Consolidated Hub Polling & Ghost Peer Cleanup (`NoSlopRepository.kt`, `NoSlopViewModel.kt`, `HandshakePacketHandler.kt`)**: Pruned the redundant 3-second repository `hubSyncJob` to eliminate dual-polling race conditions with `NoSlopViewModel`'s 5-second Smart Hub loop. Extracted `cleanupOrphanedGroupPeers` in `NoSlopRepository` to unify 4 duplicated ghost peer cleanup blocks.
5. **Creator Auto-Accept & Channel Cut-Off Fixes (`HandshakePacketHandler.kt`, `ChannelMetadataResolver.kt`)**: Keyed creator auto-accept rate limits per sender ID rather than using a single global bucket. Fixed `ChannelMetadataResolver` so video publication timestamps are only used as an upper bound when older than the cutoff date, preventing pre-2022 channels with recent uploads from being falsely marked as post-2022 AI channels.
6. **Dead Code & Magic Number Pruning (`MediaCaptureManager.kt`, `MediaManager.kt`, `YouTubeInternalClient.kt`, `NoSlopViewModel.kt`)**: Pruned dead `mediaRecorder` and `audioFile` fields, aligned chunk backoff to `MIN_CHUNK_SIZE`, pruned dead `usingProxy` player branches in `YouTubeInternalClient.kt`, and removed uncalled `takeDiverse` function.

### 17.17 R8-Safe Outbox Deserialization & Media Image Policy Routing (v0.6.1-alpha)

1. **R8-Safe Outbox Deserialization (`MeshSocialRepository.kt`)**: In release builds, `loadPersistedOutbox()` threw `RuntimeException: TypeToken must be created with a type argument: new TypeToken<...>() {}` due to R8 minification stripping anonymous generic type tokens. Replaced `TypeToken` with direct `JsonParser.parseString(json).asJsonObject` iteration into `NetworkPacket` instances, eliminating outbox restore crashes on startup.
2. **Image URL Clean Formatting (`MediaComponents.kt`)**: `sanitizeImageUrl()` previously called `Html.fromHtml(cleanUrl, ...).toString()`, which automatically appends `\n\n`. The trailing newlines were never stripped, causing OkHttp and Coil to reject all sanitized image URLs with `IllegalArgumentException`. Added `.trim()` and safe entity decoding.
3. **Wikimedia & Art Institute Image Headers (`MediaComponents.kt`, `NoSlopApp.kt`)**: Wikimedia Commons blocks generic browser User-Agents from Tor exit nodes with HTTP 403 Forbidden under its robot policy. Injected `NoSlop-Android/1.0 (https://github.com/DeveLooped-INC/NoSlop)` for `wikimedia.org` / `wikipedia.org`, and `AIC-User-Agent` for `artic.edu` across `BlurredImageBackground`, `ZoomableImageDialog`, and the app-wide Coil interceptor.
4. **Undated Feed Interleaving (`NoSlopViewModel.kt`)**: Filter modes for `Audio` and `Images` previously sorted feeds strictly by `publishedAt DESC`. Because Openverse, Wikimedia, and Art Institute use the undated sentinel `publishedAt = 0L`, they were pushed to the bottom beneath thousands of dated items. Sorted using `effectiveDate` (`now - 20 days` assumed age) so undated media items interleave with dated items.
5. **Jamendo Client ID Candidate Pool (`JamendoApiClient.kt`)**: Replaced suspended client ID `709fa152` with a rotating pool of candidate client IDs. On error code 11 or 4, the client advances `candidateIndex` and retries with the next candidate.

## 18. SOCKS5 Stream Isolation & Egress IP Affinity (2026-09-06)

### 18.1 The Exit Invalidation & Rotation Conundrum
YouTube's `googlevideo.com` CDN issues direct stream URLs bound strictly to the IP address that resolved the player response (`&ip=<address>`). When routing clearnet traffic through Tor on Android:
- Earlier attempts to pass `X-Tor-Stream-Id` HTTP headers failed because Google's CDN returns HTTP 403 Forbidden on unrecognized request headers, and Tor SOCKS5 does not inspect TLS-encrypted HTTP payloads.
- Process-wide `SIGNAL NEWNYM` rotations rotated all circuits simultaneously, terminating active ExoPlayer playback streams and invalidating all pre-warmed URLs.
- Disabling circuit rotation entirely caused the app to become trapped on exit nodes flagged by YouTube with `LOGIN_REQUIRED`.

### 18.2 SOCKS5 Stream Isolation (`TorSocksSocket` & `TorSocksSocketFactory`)
Implemented standard SOCKS5 Username/Password authentication (RFC 1928 / RFC 1929) via custom `Socket` and `SocketFactory` classes in `HttpClientProvider.kt`:
1. `TorSocksSocket` opens a loopback connection to `127.0.0.1:TOR_SOCKS_PORT` and presents auth method `0x02` (Username/Password).
2. It sends subnegotiation version 1 with `username = streamId` (e.g. `yt_${videoId}_${streamNonce}`) and empty password.
3. Tor's native `IsolateSOCKSAuth` flag on `SocksPort` automatically isolates connections by SOCKS credentials, assigning each unique `streamId` its own dedicated 3-hop circuit and exit node.
4. `TorDns` prevents local DNS resolution by handing dummy `InetAddress` records to OkHttp, ensuring all hostname lookups occur remotely at the Tor exit node via SOCKS5 `ATYP 0x03` (DOMAINNAME).

### 18.3 Nonce-Bumping Circuit Hopping
When YouTube returns `LOGIN_REQUIRED` (from one client for the first six attempts, §16.32), `YouTubeInternalClient` increments `streamNonce` in `videoStreamNonces[videoId]`. The subsequent attempt automatically opens a SOCKS connection under `yt_${videoId}_1`, causing Tor to assign a brand new exit node without invoking `SIGNAL NEWNYM`. Active streams and other preloaded players are completely unaffected.

### 18.4 Egress Region Parameter Retention
Removed obsolete code that discarded stream URLs carrying `gcr=` country tags over Tor. With SOCKS5 stream isolation, both the resolution request and the media chunk requests originate from the same exit node IP, making regional parameters (`gcr=ir`, `gcr=ro`, `gcr=us`) valid and preventing false `Unavailable` failures.

### 18.5 Micro-Seek Elimination
ExoPlayer range requests over Tor incur 10-15s latency round trips when seeking away from byte 0. `PlaybackPositionStore` now ignores offsets under 8,000ms, preserving preloaded initial frame buffers and allowing claimed preloaded players to render in 200-300ms on swipe.

## 19. Direct Message Fast-Lane & Missed Message Catch-up (2026-09-07)

### 19.1 Concurrency Pool Isolation (`dmSemaphore` vs `bulkSemaphore`)
Previously, `MeshTransport` funneled all outbound Tor sockets through a single `torSemaphore(4)`. When background inventory sync ran or peers exchanged broadcasts, bursts of `SYNC_RESPONSE` and media chunks exhausted all permits. Real-time DMs and typing signals were forced into an unconstrained FIFO queue behind 15-second Tor handshakes.
- `dmSemaphore` (4 permits): Strictly reserved for `MESSAGE`, `DELETE_MESSAGE`, `CONNECTION_REQUEST`, `USER_HANDSHAKE`, `DM_SYNC_REQUEST`, `DM_ACK`, `CHAT_REACTION` and `GROUP_*` packets. (Commit `439c83b` had moved the handshakes to the bulk pool, where they were dropped after 4 s; restored 2026-10-07.)
- `bulkSemaphore` (4 permits): Confines bulk inventory sync, media chunk transfers, and general gossip.
- Guarantees that feed and media activity can never monopolize circuits or delay direct messaging.

### 19.2 Persistent DM Outbox (`MeshSocialRepository`)
In-memory coroutine retry loops failed to survive app kills or system reboots. Undelivered DMs are now serialized to `app_settings["pending_dm_outbox"]`.
- When a direct send fails, the packet is placed into the persistent queue.
- Reconnect triggers (Tor reaching `READY`, peer `ANNOUNCE_PEER` receipts, or opening a chat thread) flush pending outbox DMs immediately to the target onion address.
- The outbox worker no longer pauses while a video player is mounted (the `PreloadManager.isVideoActive` / `currentlyPlayingUrl` gate from `679a5a1` was removed 2026-10-07; those flags were often never cleared, stalling DMs indefinitely). `VideoPlayer` now also clears `isVideoActive` for non-direct sources and off-screen slides.
- Receivers send `DM_ACK` fire-and-forget on `AppScopes.io`, never inline on the inbound handler.
- **Limits (2026-10-08, register R8 / review D05).** Each entry's queue time and its number of deliveries without a `DM_ACK` are kept in `outboxMeta`, persisted as `app_settings["pending_dm_outbox_meta"]` (`{packetId: [enqueuedAt, unackedDeliveries]}`, plain JSON so R8 cannot break it). `expireOutbox()` runs on every worker pass (every 10 s, even while Tor is down). It gives up on an entry older than `OUTBOX_MAX_AGE_MS` (7 days), or on a 1:1 DM delivered `OUTBOX_MAX_UNACKED_DELIVERIES` (50) times with no ACK. A DM it gives up on is marked `deliveryStatus = "FAILED"` unless an ACK already marked it `DELIVERED`. The chat shows a red error icon that calls `retryFailedDirectMessage`, which re-queues the identical packet (same id, nonce, ciphertext) with a fresh age. Failed connection attempts don't count toward the 50; an offline peer is covered by the age limit.
- **Only 1:1 DMs wait for an ACK** (`awaitsDmAck`): a group fan-out leg (`MESSAGE` with `group_id`) is removed after a successful send. Since `3c766cb` every `MESSAGE` had stayed queued until an ACK that never comes for groups, and was re-sent forever.
- **Event-triggered flushes** (`flushOutboxForPeer(..., force = true)`: an `ANNOUNCE_PEER` from the peer, opening the chat, Tor becoming ready) skip the exponential backoff but keep a 15 s spacing (`OUTBOX_EVENT_MIN_INTERVAL_MS`). The 10 s worker keeps the backoff (10 s doubling to 5 min).
- Saves take the snapshot under a mutex (`persistOutboxNow`), so two quick saves can't land out of order.
- **Queued group messages** (`pending_group_messages`) are flushed under the identity of the local echo's `senderPub` and as `v = 2` (`pendingGroupPacket`). Before, they always went out as the main identity, so the AAD check failed at the recipient for every burnable-identity sender.

### 19.3 Bi-directional Message Synchronization (`DM_SYNC_REQUEST`)
Upon establishing peer presence or application start, nodes query `MessageDao.getLatestReceivedTimestamp(peerPub)` and dispatch a `DM_SYNC_REQUEST(since: Long)`.
The recipient queries `MessageDao.getMessagesSentAfter(...)` and replays any missing `MESSAGE` packets directly over the fast-lane. The existing idempotency of `messageDao.insertMessage` (`OnConflictStrategy.REPLACE`) ensures zero duplicate message creation.

### 19.4 Peer Cooldown Dynamic Reset & Verification Alignment
- Peer failure cooldown is capped at 120s max (preventing 1-hour lockout traps). (Lost in later commits and restored 2026-10-07 — see §15.4.)
- Incoming authenticated packets from a peer immediately clear any failure cooldown on the peer's onion address. (Removed in `4579860`, restored 2026-10-07.)
- `ANNOUNCE_PEER` signature verification accepts both `CryptoService.encodeForSigning` and legacy pipe payloads, ensuring peers are accurately marked `isOnline = true`.
- Typing indicators feature a 6-second auto-expiration guard, immediate dismissal upon message delivery, and a 4-second client-side idle debounce.

## 20. Feed Engagement Tracking, Slide Position Persistence & Playback Hardening (2026-09-09)

### 20.1 Immediate Swipe-Away History & Multi-Key Exclusion
Previously, swiping away a slide only invoked `markItemViewed` if a 4-second dwell timer elapsed. If a user swiped away while the card was loading or within 3 seconds, the item remained unread (`isRead = false`), was never registered in `swipe_tracker`, and was omitted from `cachedExcludedIds`.
- `UnifiedFeedTab.kt` tracks page transitions: whenever the pager settles on a different item, the slides moved past are immediately marked read (`markItemReadState`), added to viewed history (`markItemViewed`), and recorded in the swipe tracker (`recordItemSwiped`).
- **By item, not by page (2026-10-09).** The settled item is tracked by id (`lastSettledItemId`), together with the ids of the list at that moment (`lastSettledListIds`). `itemsSwipedPast` works out what was passed:
  - over an unchanged list, every item between the previous and the current one (a fling passes several);
  - if the list changed in between, only a previous item directly next to the current one;
  - nothing after a jump to the top, a mode switch, or when the previous item has left the list.
- The old page-index range broke whenever the list changed under the pager. A mesh post arriving at the top moved the current post down a page, and the new post was marked viewed and swiped without being seen. A replaced list followed by a jump to the top marked every item between the top and the old page (seen in device logs as five posts "swiped away" within 10 ms). Text posts were lost from the Mesh view for good that way.
- The 4 s dwell effect is keyed on the settled item id as well. It no longer marks an item that was replaced at the same page, and a list shift that keeps the same item on screen isn't a new slide for `onSlideViewed`.
- Tested (unit: `FeedSwipeMarkingTest`).
- `EngagementRepository.recordSwipe()` writes the raw `itemId`, normalized ID (`normId`), and canonical key (`canonicalKey`) into `swipe_tracker`.
- `NoSlopViewModel.loadMoreFeedItems()` filters candidates against `cachedExcludedIds` across raw, normalized, and canonical keys, ensuring swiped items are permanently excluded from the Live Feed. Since 2026-11-03 that walk is in `computeFeedBatch`, off the main thread for appends (§16.29).

### 20.2 Cold-Start Slide Position Persistence & Race Condition Elimination
`UnifiedFeedTab.kt` previously initialized `hasRestoredInitialPosition = true` on the first frame if `savedTargetId` was null. Because `NoSlopViewModel` loads `saved_feed_active_id` asynchronously from Room on `Dispatchers.IO`, `savedTargetId` was momentarily null during early composition. Additionally, Room's initial empty emission on cold start caused `NoSlopViewModel` to fall into `else { loadMoreFeedItems() }`, discarding `saved_feed_list`.
- `isSavedPositionLoaded` StateFlow in `NoSlopViewModel` indicates when Room DB retrieval is complete.
- `NoSlopViewModel` ignores Room's initial empty emission (`feeds.isEmpty() && meshes.isEmpty()`), waiting for disk contents to emit before building `restoredFeed`.
- `UnifiedFeedTab.kt` gates position restoration on `isSavedPositionLoaded == true`, scrolling to the saved target via `pagerState.scrollToPage(index)` before permitting any position saves.
- `saveFeedPosition` centers `itemsToSave` around the active `itemId` rather than naive `takeLast(100)`, ensuring early slides are never dropped from `saved_feed_list`.
- The settled item (`lastSettledItemId`) is set to the restored item on cold start to avoid false swipe triggers on the initial scroll.

### 20.3 Fair Round-Robin Creator Variety for 40+ Channels
In `takeRoundRobin()`, sorting priority creator queues strictly by `effectiveDate` descending caused ~10 frequent daily uploaders to permanently occupy the top positions of `rawVideos`. Because each batch requested only 5 videos, the other 30+ creators were never reached until all 15 videos from the first 10 creators were consumed (~150 slides).
- `NoSlopViewModel.takeRoundRobin()` partitions and shuffles priority creator queues so every batch draws from 5 different creators across the user's entire list of 40+.
- `FeedRepository.kt` randomizes `rampUpCreators` and expands the background creator sample to 8 channels per sync.

### 20.4 Tor Stream Resolution, Age-Gate Fast-Fail & Circuit Hopping
- **Age-Gate Fast-Fail**: `YouTubeInternalClient.kt` inspects `playabilityStatus.reason` for *"age"*, *"inappropriate"*, or *"private"*, bailing out in 0.1s instead of wasting 40s hopping 6 circuits for videos that require Google account authentication.
- **Fast-fail Dead Circuits**: On `SocketTimeoutException` (`Read timed out`), `YouTubeInternalClient` immediately increments `streamNonce` to jump to a fresh Tor circuit.
- **Circuit Construction Timeouts**: Set 20s connect/read timeouts and 25s call timeout in `playerClient()`, providing Tor sufficient time (14–18s) to build fresh 3-hop circuits on mobile networks.
- **Dead Invidious Fallback Elimination**: Bypassed dead public Invidious and Piped instances over Tor, eliminating 50s socket exhaustion.
- **Bandwidth Contention Prevention**: When `VideoPlayer` mounts a fresh player, it immediately cancels any duplicate background `doWarmUp` download in `PreloadManager` for that URL.
- **Dedicated Visible Player Resolution**: Restricted `VideoPlayer` network resolution to `isVisible == true` so off-screen next slides do not steal bandwidth or lock resolve mutexes.
- **False-Alarm Banner Elimination**: Removed false-alarm `setTorStatusMessage` triggers from background offline-peer checks in `TorService.kt`, and auto-cleared `torBlockedMessage` on media progress (`noteMediaProgress()`) and playback readiness.

### 20.5 Background Feed Sync Throttling & Banner Auto-Dismissal
- `PreloadManager.kt` maintains `isVideoActive` while videos are resolving, buffering, or playing.
- `FeedRepository.kt` pauses Phase 2 and 3 background RSS, category, and creator sync while `isVideoActive || currentlyPlayingUrl != null`, giving foreground playback 100% of Tor's bandwidth.
- Phase 2 & 3 background sync executes asynchronously so `refreshFeeds()` returns immediately after Phase 1 Ramp-Up.
- Added a 5-second auto-dismiss timeout to `isResettingFeed` in `UnifiedFeedTab.kt` so the "Fetching fresh content..." banner never gets stuck on screen.

### 20.6 Search Relevance & Concurrency Unblocking
- `NoSlopViewModel.searchAndCreateCustomFeed()` runs even when background feed sync is active (`isRefreshingFeeds`).
- `syncFilterMode()` preserves `activeSearchQuery` during active searches.
- ~~Search feed sorting prioritizes videos at the top and preserves exact relevance order from the search API (`lastSearchResultIds`).~~ **Replaced in the search round (2026-10-13):** results are ordered page by page, newest first within a page, and paged as the user swipes (§17.25).
- Search results replace the active feed instead of appending to the live feed.

### 20.8 History Filter Chronological Ordering, 30-Slide Batches & Instant Return
Previously, using the History filter presented several severe defects:
1. `specificNeeded` evaluated to 3 on `isInitialLoad` when switching to History. Because `UnifiedFeedTab.kt` requires `unifiedItems.size >= 5` to trigger infinite scroll, History was permanently trapped at 3 slides.
2. `viewedHistoryDao.insertViewedItem` used `OnConflictStrategy.IGNORE`. Re-viewed content never had its `viewedAt` timestamp refreshed.
3. `sortedHistory` sorted items by `viewedIdsList.indexOf(it.id)`. When an item's ID did not exactly match the stored key representation, `indexOf` returned `-1`, sorting unviewed items to the front ahead of real history.
4. Dismissing the History filter called `syncFilterMode("Live Feed", forceRefresh = true)`. Passing `forceRefresh = true` bypassed `cachedDefaultFeed`, clobbered `savedFeedItemId`, and fired `refreshFeeds()` over Tor, causing a 20-second delay and returning a brand new feed.

**Implementations Applied:**
- `ViewedHistoryDao.insertViewedItem` uses `OnConflictStrategy.REPLACE` so every dwell or swipe updates `viewedAt = System.currentTimeMillis()`.
- `NoSlopViewModel.loadMoreFeedItems()` handles `"History"` with an instant in-memory O(1) map resolution against `viewedHistoryRecords.value` (sorted by `viewedAt DESC`), bypassing all heavy feed filtering, regexes, and network sync.
- History, Liked, and Saved batches default to 30 items, allowing smooth infinite scrolling past slide 27.
- Dismissing filter chips and clearing modal filters calls `syncFilterMode("Live Feed", forceRefresh = false)`, immediately restoring `cachedDefaultFeed` and scrolling to `savedFeedItemId` with zero delay.
- `LaunchedEffect(filterMode) { lastSettledItemId = null }` in `UnifiedFeedTab.kt` prevents filter switches from registering false swipe-away events against vacated slides.
- The "See Old Posts" button on the Mesh "Nothing New Here" card is conditionally rendered only when `viewModel.hasMeshPosts` is true.

### 20.7 Mesh Tab Instant Empty State & Position Restoration on Return
Previously, toggling to the Mesh tab checked `if (isRefreshing)` before checking for Mesh empty state. Because background clearnet feed sync was running over Tor, `isRefreshing` remained true for up to a minute, displaying "Curating your feed..." over the Mesh tab despite no clearnet feeds belonging to Mesh mode. Additionally, `loadMoreFeedItems()` in `NoSlopViewModel` triggered `refreshFeeds()` whenever `unseenFeeds.isEmpty()`, which was always true on the Mesh tab.
- `computeFeedBatch` starts a refresh only in feed modes (`isFeedMode`: Live Feed or Random) and only when nothing unseen is left, preventing Mesh switches from firing clearnet sync.
- `UnifiedFeedTab.kt` prioritizes `filterMode == "Mesh"` in the empty state container, instantly rendering the "Nothing New Here" card by default with zero delay.
- The "See Old Posts" button on the "Nothing New Here" card is conditionally rendered only when `viewModel.hasMeshPosts == true`.
- The tab-switching restore mechanism uses a dedicated `LaunchedEffect(restoreItemId, unifiedItems.size)` independent of the one-time cold-start flag, restoring the exact slide position when returning to "All".
- On tab clicks ("All" / "Mesh"), `lastSettledItemId` is cleared so tab switches do not trigger false swipe-away events against the vacated slide.
- **Mode switch from a pager load (2026-10-09).** `loadMoreFeedItems(mode)` for a mode other than the current one now switches the mode the way `syncFilterMode` does: it caches the Live Feed, empties the list, clears `sessionLoadedIds`, resets "See Old Posts" for Mesh and updates `currentFilterModeFlow`. The feed screen's `syncFilterMode(mode)` is a no-op once the mode matches, so when the pager's load ran first the All feed's session ids stayed behind. Mesh posts that had been loaded into the All feed but never reached were then hidden from Mesh.
- **Infinite scroll appends (2026-10-09).** In the specific-filter path (Mesh, My Content, Videos, Images, Audio, Articles, search) only the first batch of a mode fills the list and scrolls to the top. Later batches are appended. They used to replace the list and jump to the top, so with more than one batch of mesh posts the user lost the first batch, and the jump marked posts in between as seen.

### 20.8 History Filter Chronological Ordering, In-Memory Fast Path & Search Integration
Previously, using the History filter presented several severe defects:
1. `specificNeeded` evaluated to 3 on `isInitialLoad` when switching to History. Because `UnifiedFeedTab.kt` requires `unifiedItems.size >= 5` to trigger infinite scroll, History was permanently trapped at 3 slides.
2. `viewedHistoryDao.insertViewedItem` used `OnConflictStrategy.IGNORE`. Re-viewed content never had its `viewedAt` timestamp refreshed.
3. `sortedHistory` sorted items by `viewedIdsList.indexOf(it.id)`. When an item's ID did not exactly match the stored key representation, `indexOf` returned `-1`, sorting unviewed items to the front ahead of real history.
4. Dismissing the History filter called `syncFilterMode("Live Feed", forceRefresh = true)`. Passing `forceRefresh = true` bypassed `cachedDefaultFeed`, clobbered `savedFeedItemId`, and fired `refreshFeeds()` over Tor, causing a 20-second delay and returning a brand new feed.
5. In `UnifiedFeedTab.kt`, swiping past an item in History triggered `recordItemSwiped` and `markItemViewed`, re-inserting the slide at the current timestamp and displacing the active list.

**Implementations Applied:**
- `ViewedHistoryDao.insertViewedItem` uses `OnConflictStrategy.REPLACE` so every dwell or swipe updates `viewedAt = System.currentTimeMillis()`.
- `NoSlopViewModel.loadMoreFeedItems()` handles `"History"` with an instant in-memory O(1) map resolution against `viewedHistoryRecords.value` (sorted by `viewedAt DESC`), bypassing all heavy feed filtering, regexes, and network sync.
- `viewedHistoryRecords` uses `SharingStarted.Eagerly` in `NoSlopViewModel.kt`, guaranteeing that history records are immediately active and fresh in memory even without UI subscribers.
- Real-time search query filtering is integrated into `loadHistoryBatch`, allowing users to search their viewed history by keyword across titles, authors, excerpts, and content.
- `unconsumed` checks `com.noslop.app.data.getCanonicalItemKey(it) !in currentKeys` and performs a clean return when empty, preventing duplicate re-appending or loopback to slide 0 when scrolling past slide 30.
- Viewed items (`isRead = 1`) in `feed_items` are protected from deletion in `deleteYouTubeItems` and `clearUnsavedItems`. Retention has its own rules (§7.6): it keeps saved items and anything in `viewed_history`.
- `loadHistoryBatch` automatically reconstructs historical YouTube items on the fly from their `yt_VIDEO_ID` stored in `viewed_history` if their rows were purged in earlier versions, enabling continuous infinite scrolling through all historical content.
- In `UnifiedFeedTab.kt`, `recordItemSwiped` and dwell-time `markItemViewed` are guarded with `if (filterMode != "History" && filterMode != "Saved" && filterMode != "Liked")`. Merely browsing historical items does not mutate timestamps or displace active pager items.
- Dismissing filter chips and clearing modal filters calls `syncFilterMode("Live Feed", forceRefresh = false)`, immediately restoring `cachedDefaultFeed` and scrolling to `savedFeedItemId` with zero delay.

### 20.9 Content Mix Variety, Media Classification & Non-Blocking Background Sync
Previously, users experienced Live Feeds that quickly degraded into 100% video, with audio showing zero items and images/articles repeating stale content:
1. `FeedRepository.kt` wrapped background RSS and category sync in `while (currentlyPlayingUrl != null || isVideoActive) { delay(4000L) }`. Because the user is browsing the feed playing videos, this loop spun indefinitely, completely blocking background fetching of RSS articles, NASA images, and Music audio.
2. In `NoSlopViewModel.kt`, `specificFeeds` for Audio strictly checked `it.mediaType?.contains("audio") == true`. Audio items from the Internet Archive, Openverse, and podcast RSS feeds without explicit `mediaType` fields were rejected and misclassified as articles.
3. Swiping past audio, image, and article items in the Live Feed placed their IDs into `cachedExcludedIds`. In `NoSlopViewModel.kt`, content-type filter tabs (`Videos`, `Audio`, `Images`, `Articles`) were subjected to the aggressive `cachedViewedIds + cachedExcludedIds` purge, clearing out all available items and leaving tabs at 0 items or frozen at 3 items.

**Implementations Applied:**
- Replaced blocking while-loops in `FeedRepository.kt` with non-blocking Tor staggers (`delay(1000ms)`), allowing RSS articles, NASA images, and Music audio to fetch continuously in the background while videos play.
- Unified media detection helpers (`isAudioFeedItem`, `isVideoFeedItem`, `isImageFeedItem`, `isArticleFeedItem`) in `NoSlopViewModel.kt`, ensuring audio tracks (MP3/FLAC/AAC) and images are recognized consistently across the entire pipeline.
- Raised batch size for all specific filters (`Videos`, `Audio`, `Images`, `Articles`, `Mesh`, `History`, `Liked`, `Saved`) from 3 to 30, unblocking infinite scrolling past slide 27.
- *(Replaced 2026-11-11: these tabs skip what was seen again, and fetch more of their type when they run out, §16.41.)* Exempted specific content-type filter tabs (`Videos`, `Audio`, `Images`, `Articles`) from the aggressive `cachedViewedIds` purge, restoring full browsing capability in those tabs.
- *(Replaced: the Live Feed now never brings back items the user saw, swiped or reacted to.)* Added fallback bucket selection in `NoSlopViewModel.loadMoreFeedItems()` so that if all fresh audio, images, or articles in the database have been viewed, the Live Feed interleaver falls back to un-swiped items from the library instead of starving the bucket and backfilling with 100% video.

### 20.10 Tor Resolve Priority & Bandwidth De-Contention
- **Resolve Permit Priority**: In `YouTubeInternalClient.kt`, background preloads (`isPreload = true`) now use a 2-second timeout on `playerResolveGate` and yield immediately if permits are busy, preventing speculative preloads from locking out the active on-screen video.
- **Bandwidth Concentration**: Reduced `MAX_PRELOAD` from 4 to 2 in `PreloadManager.kt`, focusing Tor connection bandwidth on the active and immediate next slide for instant startup on swipe. *(It is back at 4, with lookahead paced as §16.30 describes.)*

## 21. Non-Admin Group Chat Parity, Tri-Channel Transport & Video Buffer Resilience (2026-09-09)

(See previous section for group chat, tri-channel transport isolation, and video buffering details.)

## 22. Peer Mesh Content Lists, Severable Creator Architecture & Tor Daemon Teardown (2026-09-10)

(See previous section for content modal lists, author feed fast-path, and creator mode architecture.)

## 23. Security & Cryptographic Audit Remediation (2026-09-11)


### 23.14 Follow System Rollback & DMs Node Info Modal Swipe-Down Parity (v0.6.0-alpha)
* **Sovereign Burnable ID Alignment & Follow Rollback**: The secondary burnable ID system (temporary contact pairing over Tor) already provides sovereign, privacy-preserving connections to discoverable creator nodes without exposing the user's primary identity. Removed redundant "Follow Creator" / "Unfollow Creator" UI toggles across `PeerItem.kt`, `FeedCard.kt`, and `ChannelPreferenceModal.kt`, removed the `Following` badge from `FeedCard.kt`, and reverted feed interleaver prioritization back to pure chronological sorting.
* **DMs Node Info Modal Bottom Sheet Architecture (`ContactCardDialog`, `DMsTab.kt`)**: Converted `ContactCardDialog` from a rigid centered `Dialog` to a Material 3 `ModalBottomSheet` with `skipPartiallyExpanded = true` and `BottomSheetDefaults.DragHandle`. Unified `selectedDiscoverableNode` in `DMsTab.kt` to share `ContactCardDialog`. Wrapped contents in `verticalScroll(rememberScrollState())` with `32.dp` bottom padding, ensuring all action buttons ("Connect", "Remove", "Ban Node 🚫", "Close") remain fully accessible and visible regardless of screen height, and enabling standard swipe-down-to-close gesture handling.

### 23.13 Decentralized Group Directory Sync, Node Blacklisting & ProGuard Hardening (v0.5.8-alpha)
* **Decentralized Group Member Directory Synchronization**: `GroupInvitePayload`, `GroupUpdatePayload`, and `GroupSyncPayload` carry `memberDetails: Map<String, GroupMemberInfo>` containing members' handles, onion addresses, and X25519 public keys (`encPublicKey`). Nodes store these as un-trusted group peers (`isTrusted = false`), enabling pairwise X25519 DM encryption for group messages without exposing peers as 1:1 DM contacts.
* **Group Catchup & Multi-Candidate Verification**: Nodes issue `GROUP_QUERY` packets to resolve missing keys. Responding nodes generate `GROUP_SYNC` packets signed by the admin or sender. `HandshakePacketHandler` verifies signatures against all current group members and admin candidates. Since 2026-11-06 the answer goes straight to the member who asked (WIRE_PROTOCOL_REFERENCE.md §3 GROUP_SYNC).
* **Mesh Node Firewall Blacklisting**: `PreferencesRepository.BannedNode` stores blacklisted node keys. `GossipService.processIncoming` evaluates `repo.isNodeBanned(senderId)` and discards all incoming packets before deduplication or routing.
* **ProGuard Reflection Safety**: Added `@Keep` across all `Packets.kt` payload models and configured `proguard-rules.pro` with `-keepattributes Signature,InnerClasses,EnclosingMethod` to safeguard Gson `TypeToken` generic types under R8 full minification.

### 23.12 Tiered Sovereign Backups, Media Exclusion & Identity Lifecycle Advisory Prompts (v0.5.7-alpha)
* **Tiered Backup Architecture**: `BackupManager.exportData` accepts `BackupMediaOption`:
  * `BackupMediaOption.NONE`: Restricts archive contents to `database.db`, `identity_backup.json`, `api_keys_backup.json`, and preference XMLs, generating a ~100 KB payload that transfers instantly.
  * `BackupMediaOption.OWNED_ONLY`: Queries `mesh_posts` and `chat_messages` for media IDs authored by local public keys (`myPubKeys`) and bundles only those files (plus `.mine` attachments) from `Pictures/NoSlop`, `Movies/NoSlop`, `Music/NoSlop`, and `Downloads/NoSlop`.
* **Identity Lifecycle Advisory Prompts**: `NoSlopViewModel.backupPromptReason` triggers a Material 3 advisory modal explaining serverless recovery and prompting for an immediate export when identity or creator keypairs change (`ONBOARDING_COMPLETED`, `DISCOVERABILITY_CHANGED`, `CREATOR_MODE_CHANGED`, `CREATOR_IDENTITY_BURNED`).

### 23.11 Mesh Video Transfer Stabilization & Loopback Proxy Isolation (v0.5.6-alpha)
* **Local Proxy Loopback Isolation**: `HttpClientProvider.loopbackClient` enforces `Proxy.NO_PROXY` for requests targeting `127.0.0.1` and `localhost`. Eliminates `Connection reset` and `Broken pipe` exceptions previously caused by `torClient` routing local ExoPlayer proxy connections through the Tor SOCKS daemon when "Route Clearnet via Tor" was enabled.
* **Unthrottled Background Chunk Pipeline**: Removed blocking `isVideoActive` checks in `MediaManager.requestNextChunks`. Downloads continue without interruption across background navigation and tab changes. Switched `MeshTransport` to suspending `mediaSemaphore.acquire()` (3 permits), preventing packet loss on high-latency Tor hidden service circuits.
* **Seen State Playback Gating**: `NoSlopViewModel.markItemViewed` and `recordItemSwiped` strictly verify that attached mesh media exists on disk and has commenced playback (`playedMeshPostIds`) before applying seen timestamps or swipe exclusions.
  * **2026-10-09:** the check is `isMeshMediaUnseen(post)`. It applies only to posts with a mesh media id in `mediaUrl`, and not to file attachments (the card is the whole post; downloading is optional). Posts without mesh media (text, clearnet shares) are never held back. A post with a media type but no media id used to be held back for good.
  * `markMeshMediaPlaybackStarted` is now called for every kind of mesh media: by `VideoPlayer` on playback, by `AudioPlayer` (new `onPlaybackStarted` parameter) when audio starts playing, and by `FullScreenMeshCardV2` when a downloaded image or GIF is on screen. Only video used to report, so image, GIF and audio posts were never marked seen and kept returning in Mesh as new.
  * Mesh posts without a clearnet or media URL are keyed by their id in `getCanonicalItemKey`. They used to be keyed by their first 80 characters (`mesh_title_…`), so two text posts that began alike hid each other in the feed, and viewing one marked the other as seen. Clearnet shares are still keyed by their URL, so one link shared by several peers shows once. Tested (unit: `MeshCanonicalKeyTest`).

### 23.10 Broadcast Slide Stability, Mesh Post Editing & Swipe-Down Bottom Sheets (v0.5.6-alpha)
* **Broadcast Recomposition Stability**: `NoSlopViewModel.kt` promotes `localKeys` and `burnableKeys` to `SharingStarted.Eagerly`. Eliminates transient `null` evaluation cycles in `UnifiedFeedTab.kt` that caused index-0 pager key oscillation and slide flickering. `allMeshes` filter accommodates both primary and burnable identities.
* **Mesh Post Editing Wire Protocol**: `EditPostPayload` transmits updated content, `media_id`, `media_metadata`, and `privacy`. `MeshSocialRepository.editMeshPost` signs with the corresponding identity and broadcasts with `hops = 6` (or 1 for friends-only). `PostPacketHandler.handleEditPost` validates Ed25519 signatures and applies SQLite updates via `postDao.updatePostDetails`.
* **Broadcast Editing UI**: `OverlayInteractions` renders an `Edit` action button for post authors. `UnifiedFeedTab` opens the broadcast modal in edit mode pre-filled with post content and media.
* **Bottom Sheet Gesture Navigation**: `ChannelPreferenceModal` and the feed User Profile modal migrate from `AlertDialog` to Material 3 `ModalBottomSheet` with nested scroll coordination for content lists.

### 23.9 Media Startup Masking, 60-Day Creator Depletion & Mindful Break Reminders (v0.5.6-alpha)
* **Splash Screen Media Readiness**: `MainActivity.kt` gates dismissal on `viewModel.isSavedPositionLoaded` and calls `PreloadManager.awaitPlayerReady()`, masking video buffering behind the splash curtain until ExoPlayer is in `STATE_READY`.
* **Wikipedia Thumbnail Extraction**: `WikipediaApiClient` queries `piprop=thumbnail|original&pilicense=any&pithumbsize=800` with Wikipedia REST summary API fallback; `ArticleMetadataResolver` handles inverted `og:image` meta tags.
* **Seen & Reacted Content Exclusion**: Room `mesh_reactions` and `mesh_votes` anchor IDs are cached (`cachedReactedAnchorIds`) and excluded alongside `cachedExcludedIds` and `cachedViewedIds` in `NoSlopViewModel`. Stale item resurrection in `unseenFeeds` and `saved_feed_list` is eliminated.
* **60-Day Freshness & All Creator Sourcing**: `FRESHNESS_MAX_AGE_MS` set to 60 days; `FeedRepository.kt` syncs all configured creators without sampling truncation.
* **Creator Depletion Milestone Card**: Injects `UnifiedItem.CreatorDepletion` when creator content is depleted, prompting discovery search before delivering fresh random content.
* **Mindful Break Reminders**: Enabled by default (time-based, 30-minute interval, with slide-counter mode). Scheduled directly into the Live Feed and rendered with 1-tap exit and continue options.
* **Instagram & TikTok Definitions**: Registered in `SourceLibrary` and `ApiKeyRepository.SERVICES` for key-configured social clearnet ingestion. (Removed on 2026-11-06: neither platform's rules allow an app like NoSlop to read its content.)

### 23.8 Fast Peer Pairing, Broadcast Alerts, Rubbish Dumping & Video Timeline (v0.5.5-alpha)
* **Tor v3 Handshake Pairing Latency**: Handshake connect timeout tuned to 28s with 2 attempts; removed spurious duplicate USER_HANDSHAKE broadcasts on directed delivery failure and decoupled inventory sync from initial handshake dispatch.
* **Direct Notification Deletion**: Connection request notifications are purged directly from `notifications` table by sender public key and notification ID upon popup resolution.
* **Broadcast Alerts & Rubbish Dump Cycle**: `PostPacketHandler` dispatches system notifications for verified non-self broadcasts; `purgeOrphanedPeerContent()` sweeps orphaned posts, comments, and media files from removed peers every 30m without affecting burnable identities.
* **Interactive Playhead & Back-Buffer**: ExoPlayer retains 60s back-buffer in RAM to prevent network rebuffering on backward seek; playhead scrubber features `MM:SS` duration timestamps, keyframe sync, and 3.5s auto-hide fade animations.
* **Clearnet Creator Modal Content List**: `ChannelPreferenceModal` renders a scrollable list of cached creator items with 52dp thumbnails, excerpts, and date metadata.

### 23.7 Bi-Directional Peer Disconnect, Media Purging & Sync Hardening (v0.5.4-alpha)
* **Bi-Directional Disconnect (`PEER_REMOVED`)**: When a contact is deleted, the node dispatches a signed `PEER_REMOVED` packet directly to the remote peer's onion address using the matching identity keypair (`getIdentityForPeer`). Receipt of `PEER_REMOVED` or a targeted `USER_EXIT` triggers local deletion of the peer without remote re-notification, guaranteeing symmetric removal across both accounts.
* **On-Disk Media Purging**: Peer deletion queries all posts, DMs, and comments by that author, collects all media identifiers, and calls `MediaManager.deleteMediaFiles()`, removing `.mp4`, `.jpg`, `.part`, and `.mine` files across external and internal media folders. Database deletions wipe by author public key and handle (`authorHandle = ?`), and `NoSlopViewModel` evicts deleted mesh items immediately from the active feed.
* **Total Factory Reset**: `NoSlopRepository.factoryReset()` purges all media files, drops all SQLite tables, deletes encrypted and fallback SharedPreferences, unregisters Tor hidden services, and cleanly restarts the application process via `android.os.Process.killProcess`.
* **Sync Response Firewall Bypass & Legacy Signatures**: `GossipService.processIncoming` permits `isSyncPacket` (`SYNC_RESPONSE`, `INVENTORY_SYNC_REQUEST`, `SYNC_REQUEST`) and `DELETE_POST` through the trust firewall. `MeshPacketVerifier`, `PostPacketHandler`, and `SyncPacketHandler` support both length-prefixed `encodeForSigning` and legacy pipe-delimited signatures. Connecting peers receive cached `ANNOUNCE_DISCOVERABLE` packets for all known discoverable creator nodes.
* **Export IO Streaming & Latency Tuning**: Backup export and import execute on `Dispatchers.IO`, write temp archives to `externalCacheDir`, and present a confirmation popup dialog upon completion. Handshake packets fail fast at 15s to the persistent outbox during Tor v3 directory publication, eliminating multi-minute pairing stalls.

### 23.6 Migration 13 → 14, Group Message Gate & Word Cloud Recovery (v0.5.3-alpha)
* **Migration 13 → 14**: Scans `chat_messages` for legacy `ENC:GCM:` group rows, decrypts via legacy unauthenticated GCM, re-encrypts under `ENC:GCM2:` with Additional Authenticated Data (`"$groupId|$msgId"`), and updates both ciphertext and IV.
* **GroupMessageGate Architecture**: `DmPacketHandler.handleGroupMessage` delegates acceptance decisions to a pure, stateless evaluation gate (`GroupMessageGate`), enabling comprehensive JVM test coverage over group membership, author verification, and signature validity without Robolectric or instrumentation overhead.
* **Word Cloud Restore**: Allows fresh devices to deterministically derive Ed25519 signing keys and X25519 encryption keys directly from the 12-word mnemonic phrase via HKDF-SHA512. Detects legacy pre-v0.5.1 identities (`identity_version < 2`) and protects them against loss.

### 23.5 Dual-Identity Deletion & Download UX Resilience (v0.5.2-alpha)
* **Dual-Identity Post Deletion**: Mesh post deletion resolves the active signing key from either the user's primary identity or burnable creator identity (`burnableKeys`). The `DELETE_POST` packet is stamped and signed with the matching author key, ensuring peer firewalls and tombstone checks validate the request.
* **Responsive Media Download Feedback**: The media download state machine distinguishes between un-started downloads and in-flight chunk requests. While awaiting the initial Tor circuit handshake (0 bytes received), the UI renders an animated indeterminate progress bar rather than a static zero-percent indicator.

### 23.1 Group Messaging E2EE Fan-out & At-Rest Encryption
* **Pairwise Fan-out**: Group message bodies are encrypted per-member using that member's X25519 key agreement and ChaCha20-Poly1305 AEAD. Cleartext gossip relaying has been completely eliminated.
* **Store-and-Forward Outbox**: Undelivered group messages for offline members are stored in `pending_group_messages` table and flushed on peer connect with automatic 7-day expiration.
* **At-Rest Encryption with AAD**: Group chat message bodies stored in Room are encrypted under Android Keystore AES-256-GCM via `GroupMessageCrypto.encrypt`/`decrypt` (Room version 13, `MIGRATION_12_13`). Encryption fails closed (never falls back to plaintext or ephemeral keys on Keystore failure in production), caches `SecretKey` in memory, uses prefix `ENC:GCM2:`, and cryptographically binds message ID and group ID via Additional Authenticated Data (AAD).

### 23.2 Hardened Tor Control & Address Derivation
* **UNIX_ONLY Sockets**: `TorControlChannel` uses `Mode.UNIX_ONLY` bound to app-private `filesDir/tor/ControlSocket`. The loopback TCP control port 9051 is closed, with post-bootstrap verification.
* **Collision Derivation**: On hidden service collision, `TorService` derives the `.onion` address using `CryptoService.getPublicKeyFromPrivateKey()`.

### 23.3 Deterministic HKDF Identity Derivation & Severable Teardown
* **HKDF Seed Derivation**: `CryptoService.deriveIdentityFromSeed()` derives Ed25519 and X25519 keypairs via domain-separated HKDF-SHA512 (`noslop-identity-ed25519-v1` and `noslop-identity-x25519-v1`).
* **Severable ID Burn**: `setCreatorEnabled(false)` unregisters secondary hidden services, broadcasts `USER_EXIT`, and removes keys from disk.

### 23.4 Schema Export & Consolidation
* **Room Schema Safety**: Schema export enabled (`exportSchema = true`), schema exported to `app/schemas/com.noslop.app.data.NoSlopDatabase/13.json`, and `room-testing` added.
* **Code Consolidation**: Extracted `ProxyAuth.kt` for proxy signing, `compressImageFile` in `MediaUtils.kt`, `JsonUtils.kt` for JSON/HTML processing, and unified deployment runners in `HubSetupScreen.kt`.

### 22.1 Peer Mesh Content List & Direct Filtered Feed Navigation
Previously, User Info modals in `FullScreenMeshCardV2` only displayed a minimal text list for temporary contacts, while `ContactCardDialog` in `PeerItem.kt` and the Discoverable Node modal in `DMsTab.kt` lacked mesh post listings entirely.
* **`PeerMeshContentList` Composable**: Renders a scrollable list of an author's mesh broadcasts with 52dp rounded media thumbnails (Base64 bitmaps, Coil web/clearnet URLs, or media icons), timestamps, and two-line body excerpts parsed with `MarkdownUtils.parseMarkdown(...)`.
* **Author Feed Fast-Path Loader**: In `NoSlopViewModel.kt`, added a dedicated `Author:$authorPub` fast-path at the top of `loadMoreFeedItems()` (matching `History` and `Saved`), populating all broadcasts by that author from `allMeshes` chronologically without being pruned by discovery deduplication or `cachedViewedIds`.
* **Scroll Positioning & Guarding**: Tapping any post in `PeerMeshContentList` switches `selectedTab = 0`, sets `filterMode = "Author:$authorPub"`, and immediately scrolls to the tapped post index via `_restoreScrollPositionEvent`. In `UnifiedFeedTab.kt`, `forceScrollToTop` is guarded against `filterMode.startsWith("Author:")` to prevent scroll collisions.

### 22.2 Creator Mode Severable Identity Architecture
To maintain sovereign identity separation between personal direct messages and public mesh broadcasts:
* **Creator ID Sharing in Studio (`CreatorStudioTab.kt`)**: Added a **Creator ID 🪪** action to Creator Studio. Tapping it opens `QRShareSheet` with the node's `burnableIdentity` (the severable secondary Tor `.onion` address) and `isCreator = true` in the QR JSON payload, ensuring followers connect to the secondary identity.
* **Decoupled Creator Controls & Disconnect Warning (`SettingsTab.kt`)**: Un-nested the Creator Node switch from Discoverability so it remains accessible at all times. Toggling Creator Mode OFF triggers an `AlertDialog` warning that all connections established via the Creator ID will be lost.
* **Discoverability Deactivation Guard**: `setDiscoverableEnabled(false)` in `NoSlopViewModel.kt` only sends `USER_EXIT` if Creator Mode is also disabled, keeping the Creator Identity active on Tor.
* **Dual-Identity Targeted Broadcast Routing (`MeshSocialRepository.kt`, `GossipService.kt`)**: When `is_creator_enabled == true`, `composeAndBroadcastPost` authors posts using `getBurnableIdentity()`. During `GossipService.broadcast()`, packets are dynamically stamped with `senderId = burnable.publicKeyB64` for followers (`contact_identity_$peerPub == "burnable"`) and `main.publicKeyB64` for personal friends, allowing both peer types to pass firewall validation. *(Superseded 2026-10-09: §4.2 `outboundFor` and §3.7.1.)*

### 22.3 Official NoSlop Creator Node Seeding & In-App Browser Reader
* In `NoSlopRepository.ensureDefaultDiscoverableNode()`, seeded the official NoSlop creator node into `PeerDao` using `OFFICIAL_CREATOR_PUBKEY` and `OFFICIAL_CREATOR_ONION`, with dynamic tripcode derivation. The node's identity changed on 2026-11-06 (`6bgaul...`). A former node's key goes in `NoSlopRepository.RETIRED_OFFICIAL_KEYS`: it is refused like a banned node, and its row and posts are removed on start.
* Excluded the creator's own device from rendering itself in "DISCOVERABLE NODES".
* Cleared hardcoded Stripe links (`fundMeLink = null`) so donation links are populated dynamically from live `ANNOUNCE_DISCOVERABLE` broadcasts.
* Added a clickable `$` coin badge and donation link across User Info modals opening `ArticleWebViewDialog`.

### 22.4 Tor Daemon Teardown & 40% (`loading_keys`) Hang Fix (`TorService.kt`)
* **Process Teardown (`stopTor`)**: Sends `SIGNAL HALT` to the Tor control channel, issues `ACTION_STOP` intent (`"org.torproject.android.intent.action.STOP"`) to the Android service, and polls `TOR_SOCKS_PORT` until closed before executing restarts.
* **Cache Purge on Force Restart**: Once the Tor process is terminated, safely purges `app_TorService/data/` (clearing corrupted `cached-consensus` and authority certs) so Tor performs a clean bootstrap.
* **IPv4 Directory Authority Preference**: Added `ClientPreferIPv6ORPort 0` to `torrc` to prevent authority certificate drops over IPv6.

### 22.5 Handshake Signature Verification Alignment & Creator Auto-Accept
* Updated `handleConnectionRequest` and `handleUserHandshake` in `HandshakePacketHandler.kt` with dual-mode signature verification, accepting length-prefixed `CryptoService.encodeForSigning` alongside legacy pipe payloads.
* Aligned creator setting lookup to `"is_creator_enabled"` so incoming connection requests are automatically accepted on creator nodes.
* Fixed `handleAnnounceDiscoverable` to preserve `isTemporary = peer.isTemporary`, preventing temporary contacts from flipping to permanent upon presence heartbeats.

## 24. P1 Security Fixes (2026-10-30)

Merged from `security/p1-fixes`. Nothing signed or sent on the wire changes. The
receiver rules are also in `WIRE_PROTOCOL_REFERENCE.md` §7.1.

### 24.1 Tor HTTP tunnel port
`tor-android`'s `setDefaultProxyPorts()` writes `HTTPTunnelPort 8118|auto` into
torrc-defaults. NoSlop overrode only `SocksPort`, which left an unauthenticated
HTTP CONNECT proxy into Tor on loopback for any local app. The torrc now sets
`HTTPTunnelPort 0`. Its content moved into the pure
`TorControlChannel.buildTorrc`, and bootstrap at 100% logs
`GETINFO net/listeners/{socks,httptunnel}`, so a device run can confirm the
listener is gone. Tests: `TorrcTest`.

### 24.2 SSH first-connect host keys
JSch under `StrictHostKeyChecking=yes` throws "reject HostKey", never
"UnknownHostKey", so the old probe never reached the confirmation dialog, and a
new host failed after three tries. Both passes now use `ask`: the probe captures
the fingerprint and answers no, and after the user confirms, the pinning pass
answers yes only for exactly that fingerprint, once. A changed key is refused, as
is a key swapped between the passes. A rejection without a fingerprint, or a
deploy with no confirmation callback, fails closed. Logic: `SshHostKeyPolicy`.
Tests: `SshHostKeyPolicyTest`.

### 24.3 Replay and origin
* **Comments.** `CommentDao.insertCommentSafely` (same author, not deleted, strictly
  newer wins), `editCommentSafely` and `deleteCommentWithTombstone` (an author-scoped
  tombstone in `app_settings`, which also covers a delete arriving before its create).
* **Reactions and votes.** `EngagementOrdering` applies an add or remove only if
  the signed timestamp is newer than the newest known one, a row or a removal
  tombstone. No schema change.
* **Discoverable.** `ANNOUNCE_DISCOVERABLE` is refused unless the onion derives from
  `authorId` (`CryptoService.isOnionOf`).
* **Origin.** An unsigned `origin_node` is used only if it is the author's own onion.

Tests: `ReplayAndOriginP1Test`.

### 24.4 Gossip
* `flushFirewallBuffer` replayed buffered `MESSAGE` packets through `processIncoming`,
  which never dispatches, so they were marked processed and lost. Replay now goes
  through `handleIncomingPacket`, with a single-use release token.
* Per-sender lists change only inside `ConcurrentHashMap` compute calls. Caps: 256
  buffered senders, 4,096 entries per rate-limit table (prune, then fail closed for
  new senders).
* The dedup key is `type|id|EnvelopeAuth.payloadDigest(payload)`, so a packet reusing
  a victim's id can't burn it. Relayed copies of one packet still dedup.

Tests: `GossipServiceTest`.

### 24.5 Media
* A public, friends or private `POST` or `COMMENT` `media_owner` row authorizes only if
  its author matches every restricted row (`DM`, `GROUP`, private) for that media id.
* `handleMediaChunk` drops a chunk unless it comes from the addressed sender, at a
  requested offset (`inflightLengths`), and is no longer than requested.
* `finishDownload` checks SHA-256 on the part file before renaming it. A mismatch
  deletes it and restarts from zero.

Tests: `MediaOwnershipAndChunkSecurityTest`.

---

## 25. Security sweep 2026-11-23 (ported onto 0.8.2)

The sweep was run against an older snapshot (0.4.8-alpha). Each finding was checked again
against 0.8.2-alpha; this section records what was already closed and what was changed.

### 25.1 F-01, unsolicited `USER_HANDSHAKE` makes a peer trusted: `app/` already closed
Closed by C01/D06/D07 (§23). `HandshakePacketHandler.handleUserHandshake` promotes a peer
only from `OUTGOING_PENDING` (created only by `sendConnectionRequest`, a user action) and
only when the v2-signed `in_reply_to_nonce` equals the stored `pendingNonce`. Rows made by
an incoming request (`INCOMING_PENDING`), a discoverable announce or a group stub (`NONE`)
are refused. No change. Tests: `HandshakeSecurityTest`, `PeerTrustInvariantTest`.

### 25.2 F-02, unsigned and replayable handshake key: `app/` already closed
Closed by C02/D07 and the E2 envelope. The only accepted handshake signature
(`CryptoService.canonicalHandshakePayloadV2`) covers the X25519 key, the recipient and the
nonce; the envelope (`EnvelopeAuth`) covers the packet type, `sender_id` and the payload
digest, so a DM's `sender_id` is no longer an unsigned field. A changed key signed by the
contact's identity key is applied, clears the in-person verification and shows the chat
notice (D10b, `recordKeyChange`). No change.

### 25.3 F-05, post or comment overwritten by another author: already closed
Closed by V06 and §24.1. Every inbound path (`PostPacketHandler`, `CommentPacketHandler`,
both loops in `SyncPacketHandler`) writes through `PostDao.insertPostSafely` /
`CommentDao.insertCommentSafely`, which refuse a row whose stored author differs. In `mvp/`
posts are stored with `INSERT OR IGNORE` and comments are not persisted. No change. Tests:
`PostPacketHandlerTest.foreignAuthor_cannotOverwriteExistingAuthorPost_evenAfterDeletion`,
`ReplayAndOriginP1Test.a_foreignAuthorCannotOverwriteAComment`.

### 25.4 F-01 / F-02 in `mvp/`: leaf handshake policy (`NOSLOP_SEC_F01_V1`, `NOSLOP_SEC_F02_V1`)
The KMP leaf verified the v2 signature but then acted on every handshake it saw. The bridge
fans inbound packets out to all its leaves, so any validly signed handshake, addressed to
anyone, saved its sender as a contact; a `USER_HANDSHAKE` for a contact with no outstanding
request marked it accepted; and every `CONNECTION_REQUEST` was accepted and answered.

`mvp/.../HandshakePolicy.kt` (`decideHandshake`, pure) now decides, and `App.kt` only applies
the decision:
* The handshake must be addressed to this node. `MeshClient` passes on the target the
  signature was checked against (payload `target_user_id`, else the envelope target).
* The signed timestamp must be within one hour of the local clock (`HANDSHAKE_MAX_SKEW_MS`).
* A `USER_HANDSHAKE` counts only from a saved contact, and only if it echoes the
  `pendingNonce` of the request we sent or the contact is accepted already.
* A `CONNECTION_REQUEST` from a saved contact is answered (both sides asked). One from a
  stranger is listed at the top of the DMs tab with Accept and dismiss; nothing is saved or
  sent until the user accepts. The list survives a restart (`PendingRequests`, appMeta key
  `pending_connection_requests_v1`). It holds one row per sender, at most 20; a row expires after
  7 days. On load, rows from blocked senders, from existing contacts, and malformed or future-dated
  rows are dropped. Blocking a sender removes their row. A stored row only shows in the list;
  nothing is sent until Accept.
* A handshake fills an empty key slot but never replaces a stored DM key. A different key
  is reported in the status line; the user scans the contact's code again to take it.
* A blocked sender is ignored.

`verifyPacket` now checks the handshake signature over the nonce that belongs to the packet
type (`request_nonce` for a request, `in_reply_to_nonce` for a handshake), as `app/` does.
It used whichever was present, so a relay could relabel a signed request as a handshake and
attach an unsigned `in_reply_to_nonce`. No wire change: senders set only one of the two.

Tests: `HandshakePolicyTest`, `PendingRequestsTest` (commonTest), `PacketVerifierTest` (jvmTest).

### 25.10 F-03: what the identity key signs for a Hub web login (`NOSLOP_SEC_F03_V1`)

Hub build only (`NOSLOP_ENABLE_HUB=true`). Still present in 0.8.2: `handleQrLogin` signed the `session`
of a scanned `{"type":"hainet_auth","session":S,"ip":H}` code as it stood and posted the signature to
`http://H:8080/api/auth/qr/verify` with no question asked; `verifyAndLinkHub` did the same with the
`session_id` a host returned from `/api/auth/qr/init`. `S` could be any mesh signed string, the
envelope string of §1 of the wire reference included, so one scan of a hostile code gave a valid
signature in the user's name to a host the code chose.

The Hub verifies the signature over the session id exactly as sent, so the signed message can't get a
label without a Hub change (the owner API of §16.58 has one, `noslop-hub-api-v1`; this older login does
not). Fixed on the phone alone, in `data/HubLogin.kt`:

* **Only a plain token is signed** (`isSafeSessionId`): 16–128 characters of `A-Z a-z 0-9 _ - + / =`.
  Every string the mesh signs contains `:` (the length-prefixed `encodeForSigning` forms and the
  colon-joined ones) or `|` (the pipe-joined ones), so no accepted id is one of them. UUID, hex and
  Base64 ids all pass, whatever the Hub issues. **A new signed-string format must keep a `:` or `|`
  in it** (anything built with `encodeForSigning` does).
* **A scanned code is answered only at the linked Hub** (`resolveQrLoginHost`): its LAN address from
  `hub_deployment_status`, or the onion our own key gives. `localhost` / `127.0.0.1` / `0.0.0.0` stand
  for the linked LAN address; the `10.0.2.2` emulator fallback is gone. No Hub linked: refused.
* **The user confirms** (`QRScanScreen`): a dialog names the host; nothing is signed or sent on scan.
  `handleQrLogin` repeats both checks itself.
* `verifyAndLinkHub`: the same token rule for the host's `session_id`, the body built with org.json
  (it was spliced into a string), and **only HTTP 200 links** (404 counted, so any web server
  "linked", after which the phone withdrew its own onion). It also returns at once without the HUB
  built in.

Not closed here (it needs a change on the Hub: a labelled signed string that names the host): the signature is not bound to
the host, so a host the user links by address can pass a real Hub's session id through and use the
answer there; and a code shown to the user by someone else is still a login for that someone if the
user confirms it (true of every QR login).

Tests: `HubLoginTest`.

### 25.11 F-06: the Hub API after `NOSLOP_HUB_OWNER_API_V1` (`NOSLOP_SEC_F06_V1`)

* **No authentication: fixed upstream** by the owner signature of §16.58 (labelled, length-prefixed,
  with timestamp, nonce and body hash; not usable as a mesh signature, and no mesh signature is
  usable as it).
* **Answers trusted, and secrets in cleartext on the LAN route: changed here.** The owner signature
  proves the phone to the Hub. Nothing proved the Hub to the phone, and `http://<lan-ip>:8080` is
  plain HTTP: whoever answers at that address on the network the phone is on could read the request
  (`creator_identity_set` carries the creator's private keys, `sync_push_dms` DM text,
  `hub_contacts_push` the contact list), replay the still-fresh signed request to the real Hub's onion
  and read the answer, or answer itself (`get_mesh_peers` restores contacts as accepted,
  `sync_pull_dms` has the phone send DMs in the user's name, `get_node_info`, `hub_status`). Now
  (`HubClient.lanRouteAllowed`) the LAN route carries only `creator_content_sync`, `creator_media_put`
  (the creator's public posts and media) and `POST /api/backup/push` (an encrypted archive). Everything
  else goes by onion only, where Tor encrypts the stream and only a holder of our identity key can
  answer; the onion is `CryptoService.onionOf(our key)`, not the stored address. A stock build never
  used the LAN route (the network security config refuses cleartext to LAN addresses), so this
  changes only builds that opted in.
* **Kept as the owner decided** (D01, D05, §16.58): over the onion route the Hub is the user's own
  node holding the same identity key, so its contact list, its Web UI feed and DMs written in its Web
  UI are taken as before, and DM text is still mirrored to it (`sync_push_dms`) for the Web UI.
* **Not changed:** the deploy script still publishes port 8080 on the personal onion, next to the mesh
  port. The API there now refuses unsigned requests, but the Web UI and its login endpoints are
  reachable by anyone who knows the onion address.

Tests: `HubLoginTest.onlyPublicOrEncryptedBulkTransfersMayUseTheCleartextLanRoute`.

0.8.3 adds `HubClient.postUnsigned` for the QR login (`NOSLOP_HUB_QR_LOGIN_ROUTE_V1`). It may use the LAN
route: the host it answers is already limited to the linked Hub (§25.10), and the body is only the
signature over the browser's session id.

### 25.12 F-07: Ed25519 key parsing fails closed (`NOSLOP_SEC_F07_V1`)

* **The collision path: fixed upstream.** On Tor's `550 Onion address collision` reply
  `registerHiddenService` derives the address through `getPublicKeyFromPrivateKey`, and the parsers
  refuse a 48-byte private key as a public key (and a 44-byte public key as a private one).
* **The "last 32 bytes" fallbacks: removed here** from `getEd25519PrivateKeyParams` and
  `getEd25519PublicKeyParams`. Any other 33+ byte blob was still read as a key, so one key had many
  accepted spellings (each a different `sender_id` to block lists and rate limits) and a caller bug
  like the old collision path would again go unnoticed. Now such bytes throw: `verify`, `isOnionOf`,
  `onionOf`, `tripcodeOfKey` answer false / null, `sign` throws, `getRawEd25519Seed` answers null.
  `onionAddressForPrivateKey` is the one way from a private key to an address; `TorService` uses it on
  a collision and when working out which service should be registered (an unreadable key now logs and
  registers nothing, instead of throwing inside the coroutine).
* **One hidden-service change at a time**: `TorService.hiddenServiceMutex` is held around every
  check-then-`ADD_ONION` / `DEL_ONION` sequence, so two registrations started together no longer race
  into the collision reply.
* A `NEW` key is requested with `Flags=Detach,DiscardPK`, and `PrivateKey=` is removed from logged
  control replies (`redactControlReply`).
* `QRScanScreen` refuses a scanned contact whose key is not an Ed25519 public key.
* **Not changed:** the X25519 parsers keep their fallback. The Hub DM pull passes a contact's Ed25519
  key to `sealHubDm` when the contact has no encryption key yet and relies on it; removing it needs
  such callers changed first. `mvp` iOS `raw32()` (`Platform.ios.kt`) has the same "last 32 bytes" rule for both key kinds.

Tests: `CryptoKeyParsingTest`.

### 25.20 F-08: mvp hub and bridge links (`NOSLOP_SEC_F08_V1`)

Applies to `mvp/` only (hub, bridge, leaves). The Android app's `MeshTransport` and
the Android wire protocol are unchanged.

**What was wrong.** A `SocketTransport` link was "identified" by a line of text: each
end sent its node id and the other end believed it, then stored the connection under
that id, replacing any connection already there. The packet envelope (§1.1 of the wire
reference) does not cover this. It proves who signed a packet, not who is at the other
end of the socket, and the hub re-signs what it relays.

**Link handshake (ADR-012).** `LinkHandshake.kt`. After the unchanged id line each end
sends `NOSLOP_LINK_V1 CHALLENGE <nonce>` and answers the other's challenge with
`NOSLOP_LINK_V1 PROOF <sig>`, an Ed25519 signature by its identity key over
`encodeForSigning("noslop-link-v1", peerNonce, ownNodeId, peerNodeId)`. The claimed id
is the verification key. The lines are specified in WIRE_PROTOCOL_REFERENCE.md §9.

* `SocketTransport(requireLinkAuth = true)` is the default and what `HubMain` and
  `BridgeMain` use: a connection that has not proven its id is never registered, so it
  receives nothing and nothing it sends is processed. It is closed at the handshake
  deadline (30 s) and is held to a 512-byte frame cap until then.
* `MeshClient` (the leaf) uses `requireLinkAuth = false`, so it can still join a hub
  built before the handshake. Against a current hub it always completes the handshake;
  `MeshClient.hubAuthenticated` reports the result.
* **Compatibility.** The first line is still the bare node id, and the control lines
  are not JSON, which an older node skips. A current leaf therefore links to an older
  hub. An older leaf cannot link to a current hub or bridge unless the operator sets
  `NOSLOP_ALLOW_LEGACY_LINKS=1`, which restores the old acceptance rule (and with it the
  old exposure) for unproven leaves.
* A handshake link id must be 64 lowercase hex characters. On the bridge any other
  link id means "Android side", so a dialing leaf can no longer claim one.
* **Taking over an id.** Only a newcomer that proved the id replaces an existing link
  with that id (the same key holder reconnecting). An unproven newcomer is refused.

**Directed delivery.** `MeshNode.forward` and `broadcast` send a `MESSAGE` or `DM_ACK`
that has a `target_user_id` to the link of that node only (`directedTarget`,
`sameNode`), and drop it when the target is not linked. Everything else still floods.
The bridge does the same towards leaves (`leafRecipients`); towards Android it sends a
DM to the target alone when the target is a peer it knows, and otherwise fans out to its
Android links as before, because the recipient may be reachable through the Android
gossip mesh.

**Bind address and Tor.** With an onion (`runHub --args="<port> tor"`, or a control
port argument) the hub binds `127.0.0.1`, and the bridge always does. Both exit with an
error if Tor or the onion registration fails. Before, they listened on `0.0.0.0` and
the hub carried on as a plain-TCP hub with a LAN invite.

**`DIAL_PEER` and the backlog** (`BridgeRouting.kt`). `DialRegistry` adds a peer only
when the request comes over a proven leaf link, the address matches
`^[a-z2-7]{56}\.onion$`, the port is 1 to 65535 and the id is an Android Ed25519 id. An
existing entry is never overwritten and the registry holds at most 64 peers. The
consequence: a peer whose onion changes needs a bridge restart. `BridgeBacklog` holds
at most 200 packets for each of at most 256 leaf ids and is flushed only to a proven
link.

Not covered: the exchange authenticates the peer at link-up and does not encrypt or
bind the rest of the stream. Against an attacker on the path that protection comes
from Tor. Any key holder can still link to a hub (there is no allow-list of leaves),
so gossip a hub floods is visible to anyone who connects with a key of their own.

Tests: `LinkHandshakeTest`, `MalformedInputTest`, `SocketTransportSecurityTest`,
`BridgeRoutingTest`.

### 25.21 F-09: mvp transport limits and malformed input (`NOSLOP_SEC_F09_V1`)

* **One bad packet.** The read loop in `SocketTransport` catches what the packet
  handler throws and drops that packet. The transport runs in its own supervised scope
  with an exception handler, so a failure in one link cannot cancel the scope it was
  given (on phones, the UI's). `verify()`, `decryptDM()` and `encryptDM()` return false
  or null for input that is not base64. Upstream had already wrapped the per-type
  checks in `PacketVerifier` and `Envelope.verify`; the read loop and the two functions
  were still open.
* **Frames.** `FrameReader` replaces `readUTF8Line()`: 4 MB per line (the app's
  `MAX_PACKET_CHARS`), 512 bytes before a strict transport has authenticated the peer,
  60 s to finish a frame once it has started.
* **Deadlines and caps** (`LinkLimits`): 30 s for link-up, 20 s for a write, 128 inbound
  connections per listener including ones still handshaking. Handshake links send a
  blank line every 20 s, and a proven link that is silent for 75 s is closed. Blank
  lines were already skipped by every reader, so older nodes are unaffected.
* **Bridge Android listener** (port 9999): 32 concurrent connections, a 45 s read
  timeout and a 4 MB bounded line reader (`readBoundedLine`). A packet that throws is
  dropped without closing the connection.
* `SocketTransport.links` is now a snapshot replaced under the lock. Reading the map
  from one read loop while another added a link could throw.

Tests: `MalformedInputTest`, `SocketTransportSecurityTest`.

### 25.30 Group authorisation (F-04, `NOSLOP_SEC_F04_V1`)
The 2026-11-23 findings were written against 0.4.8. By 0.8.2 most of F-04 was already closed:
`GROUP_UPDATE`, `GROUP_INVITE` and `GROUP_SYNC` are signed over a canonical encoding of every field
(`canonicalGroupUpdatePayload` / `canonicalGroupInvitePayload` / `canonicalGroupSyncPayload`, which differ in
field count, so an invite signature is not an update signature), a `GROUP_SYNC` for a stored group is checked
against the stored admin and members and never replaces the admin key, an unknown group is refused unless the
user accepted an invite, and admin changes are ordered by `revision` and `group_admin_sync_ts_<groupId>`.
Two gaps were left and are closed in `HandshakePacketHandler` with no wire change:

* **`GROUP_SYNC` before the invite is accepted.** With only a pending invite stored, the sync was checked
  against the admin key named inside the same packet. Anyone who knew the group id could name themselves
  admin, sign with their own key and have their member directory (X25519 keys and onion addresses for keys we
  had no peer row for) written to the peer table. The authority is now the stored invite: the sync's admin
  key must equal the invite's, and the signer must be that admin or a member listed in the invite.
* **Member display names.** A non-admin signer of a `GROUP_UPDATE` or `GROUP_SYNC` could overwrite any entry
  of `memberHandlesJson`, which is what the group thread shows for a sender who is not a contact.
  `mergeGroupMemberHandles` lets a member set its own name and names for keys that have none; only the admin
  renames others.

Not changed (would need a wire change, or is by design): a first-contact `GROUP_INVITE` is verified against
the admin or any member **listed in the invite itself**, so the named admin is not proven to have created the
group (the notification names the verified signer, not the admin); member-signed updates (a leave, a member
invite) do not advance `revision` and can be replayed until the admin next changes the group; and
`syncMemberPeers` takes the X25519 key and onion address for a key with no peer row from whichever member's
directory arrives first.

Tests: `GroupAuthSecF04Test`.

### 25.31 Group `DELETE_MESSAGE` scope (F-24b, `NOSLOP_SEC_F24_V1`)
`DmPacketHandler.handleDeleteMessage` in group mode checked that the signer is the message author or the
admin of the group named in `group_id`, but not that the message is in that group. The admin of any group the
device is in could delete a message by id from another group or from a 1:1 thread. The handler now rejects the
delete unless the message's thread key (`chatWithPeerPub`) is that group id. F-24e (invite member list and
description outside the signature) was already fixed upstream by the canonical invite signature.

Tests: `GroupAuthSecF04Test.groupAdmin_cannotDeleteAMessageOutsideItsGroup`.

### 25.32 mvp: DM sender authentication (F-10, `NOSLOP_SEC_F10_V1`)
`MeshClient.onMessage` decrypted with the X25519 key carried in the packet (`sender_enc_pub`) in preference
to the stored contact's key and took the sender from `sender_node_id`, so anyone could seal a DM with their
own key, name a saved contact and land the message in that contact's thread; the UI also saved unknown
senders as contacts. DM v2 (00c5b804) binds the ids into the key and the AAD but did not help, because the
key itself came from the attacker. `DmSenderPolicy.kt` (`resolveDmSender`, `openIncomingDm`) now:

* decrypts a saved contact's DM with the **stored** key only and refuses a different key in the payload;
* drops a sender with no saved contact (a caller may opt in through `MeshClient.onUnknownDm`, which only the
  `runLeaf` test node does; the app does not, and `App.kt` no longer creates a contact from a DM);
* uses the claimed sender, not the relaying hop, in the v2 key derivation and AAD and as the `DM_ACK`
  target, which is the id the sender sealed with (a hub re-stamps `sender_id`).

No wire change. The v1 fallback for 1:1 messages is kept as upstream has it; it also needs the stored key.

Tests: `DmSenderPolicyTest` (commonTest).

### 25.40 Owner decisions (2026-11-25)

* **Old mvp leaves:** hub and bridge refuse unauthenticated links by default (§25.20).
  `NOSLOP_ALLOW_LEGACY_LINKS=1` stays as the opt-out.
* **Strangers' connection requests on mvp:** kept across restarts, within the limits in §25.4.
* **A changed DM key on mvp:** the stored key is kept and the user scans the contact's code
  again. mvp does not take a signed key change the way `app/` does (D10b). Re-scanning is
  the stricter choice: it does not trust a key change that a stolen identity key could sign.
* **DM plaintext mirror to the Hub:** unchanged; it is not made opt-in for now.
* **Admin-signed group-creation proof:** a wire change, so it is left for the protocol owner
  (`docs/SECURITY_HANDOFF_2026-11.md`).

---

**Related docs**: [WIRE_PROTOCOL_REFERENCE.md](WIRE_PROTOCOL_REFERENCE.md) for
the complete, authoritative wire-protocol detail (packet catalog, payload
JSON shapes, signed-string formats) that supersedes §4/§5 here ·
[GAP_ANALYSIS.md](archived/GAP_ANALYSIS.md) for the feature backlog vs. gChat/HAI-Net ·
[PROJECT_STATUS.md](PROJECT_STATUS.md) for current status, remaining work and
recent changes, [archived/PROJECT_STATUS_HISTORY.md](archived/PROJECT_STATUS_HISTORY.md)
for the older milestone log · [HUB_INTEGRATION_PLAN.md](archived/HUB_INTEGRATION_PLAN.md) for §13's planned
HUB-client transition in full detail.
