# Discovery baseline (discovery plan, Phase 0)

Date: 2026-11-24. Code read: `security/sweep-2026-11-24` (upstream `main` 6365ef3f plus the 2026-11-24
security fixes). This is a source reading plus unit tests, not a four-device run. The plan's Phase 0 also
asks to "reproduce current four-device behaviour"; that still has to be done on hardware.

Plan: `docs/NoSlop-Discovery-Mirroring-Home-HUB-Enhancement-Plan.md`. Section numbers below point into it.

## How discovery works today

| Step | Code | Behaviour |
| --- | --- | --- |
| Opt-in | `NoSlopViewModel.setDiscoverableEnabled`, app setting `is_discoverable_enabled` | Off by default |
| Announce (manual) | `NoSlopViewModel.broadcastDiscoverable` | `ANNOUNCE_DISCOVERABLE`, 6 hops, no avatar (signed form s1) |
| Announce (heartbeat) | `MeshSocialRepository.announceCreatorPresence` (presence loop, every ~60 s, 5–50 s after the personal `ANNOUNCE_PEER`) | Creator identity, 4 hops, no avatar (s1); skipped when the Home HUB hosts the creator |
| Relay | `GossipService` (`preservesOriginalSender`) | Forwarded with the author's own sender id and envelope signature; hops decremented |
| Receive | `HandshakePacketHandler.handleAnnounceDiscoverable` | Verifies one of four signed-string forms (s1–s4), checks onion is key-derived, ignores timestamps > 30 min from local time, upserts a `peers` row with `isDiscoverable = true`, caches the packet as app setting `disc_packet_<key>` |
| Share to new contact | `MeshSocialRepository.shareDiscoverableNodesWith`, called after a handshake completes | Re-sends cached announcements of untrusted creator rows (`getDiscoverablePeersList`) with 2 hops |
| Expire | presence loop in `MeshSocialRepository` | Offline after 3 min without `lastSeenAt`; discovery rows dropped after 15 min; any peer archived (deleted with its messages) after 30 days |
| Official node | `NoSlopRepository.ensureDefaultDiscoverableNode` | Seeds the official creator row unless banned or this device is that node |
| UI | `DMsTab` (discoverable list), `FeedCard` / `CommentsBottomSheet` (creator lookups) | Reads `peerDao.getDiscoverablePeers()` (discoverable and not trusted) |

## Gap list against the plan

Status: **fixed in sprint 1** (this branch), **sprint 2/3** (proposed in `docs/SPRINTS.md`), or **open**.

1. **Relayed announcements set presence** (plan §3 "Presence coupling", §6). Every receipt set
   `isOnline = true`, `lastSeenAt = now`, reset the onion's send cooldown and could resend group invites.
   An offline creator looked online for as long as anyone relayed its announcement. *Fixed in sprint 1*
   (`NOSLOP_DISCOVERY_PRESENCE_V1`).
2. **Discovery expiry tied to presence** (§3 "Cleanup", §7). The 15-minute discovery timeout and the
   30-day archive both read `lastSeenAt`. *Fixed in sprint 1*: discovery expiry reads the receipt time
   (`disc_seen_<key>`); the archive skips followed creators.
3. **Cached-discovery sharing has been dead since E2.** `shareDiscoverableNodesWith` gave the copy a new
   packet id and a `target_user_id`; the envelope signature (C09) covers both, so receivers drop it as
   `envelope INVALID`. Not mentioned in the plan, found while mapping. *Fixed in sprint 1* (only `hops`
   changes; stale announcements are not sent).
4. **Unsigned profile fields on legacy signature forms** (§5.1, acceptance "Mirror substitutes payment
   URL"). The receiver accepts four signed-string forms. s3 and s4 cover neither the fund link, avatar
   nor bio, and s2 does not cover the bio, yet the receiver stored whatever the payload carried. A relay
   holding an s3/s4-signed announcement could insert its own payment link. *Fixed in sprint 1*: only
   fields covered by the form that verified are applied.
5. **Trusted creators are never shared onward** (§3 "Discovery selection"). `getDiscoverablePeersList` and
   `getDiscoverablePeers` both filter `isTrusted = 0`, so once you accept a creator you stop passing its
   card to new contacts. *Decided 2026-11-24 (Kaleb), done in sprint 2*: not shared by default, only with
   an explicit per-creator opt-in (`creator_prefs.shareOnward`).
6. **Announcements are only usable for 30 minutes** (§3 "Discovery reception", §7). The receiver ignores
   timestamps more than 30 minutes off, and the envelope check refuses `env_ts` more than an hour off, so a
   cached announcement cannot help after a longer outage. Needs a signed card with its own expiry and
   revision. *Done in sprint 3*: `CREATOR_CARD` has its own lifetime (up to 7 days) and
   relays re-wrap it, so it outlives the envelope window (ADR-013).
7. **Signature format** (§5). Ambiguous colon-joined strings, four accepted forms, no domain separation or
   record type. *Done in sprint 3* for cards (canonical, domain-separated `CREATOR_CARD`); the
   legacy format is still accepted from creators without a card.
8. **No rollback protection** (§5.1, acceptance "Mirror replays an older creator card"). A replayed
   announcement within the 30-minute window overwrites newer profile fields; there is no revision.
   *Done in sprint 3* for cards (monotonic revision, rollback and conflict refused; legacy announcements
   ignored once a card exists).
9. **One `peers` row carries five concepts** (§4): identity, subscription (`isFollowing`), trusted contact,
   endpoint and discovery cache share a row, and the cache lives in untyped app settings. *Done in sprint 2* (schema v20,
   `NOSLOP_DISCOVERY_STATE_V1`). `isFollowing` also meant "they follow me" when set by a FOLLOW packet;
   followers now have their own table.
10. **30-day archive deletes trusted contacts and their DMs** (§7 "Audit the existing 30-day peer deletion
    logic"). *Decided 2026-11-24 (Kaleb), done in sprint 2*: never auto-delete trusted contacts (fresh TOFU is an
    impersonation risk), pending requests, followed creators, or anyone with stored messages
    (`NOSLOP_ARCHIVE_KEEPS_CONTACTS_V1`).
11. **No creator/mirror role enforcement** (§2 rules 1–2, Phase 2). Nothing yet stops a creator node from
    replicating another creator's content because mirroring does not exist yet. *Sprint 3 onward*.
12. **No persisted alternative bootstrap endpoints** (§2 rule 8, §7). Only the official node is seeded.
    *Sprint 3*.
13. **Disc-packet settings were never removed.** `disc_packet_<key>` outlived its peer row. *Fixed in
    sprint 1* for rows the presence loop deletes or archives; since sprint 2 the cache is the
    `discovery_cache` table and the old settings are only kept from the migration.

## Compatibility notes

- Sprint 1 changes only receiver behaviour and local retention. Older builds still send and accept the
  same packets. A sprint-1 node simply stops showing relayed creators as online.
- Older builds keep re-issuing cached announcements with a new id; sprint-1 receivers still drop those
  (envelope invalid), as every E2 receiver already does.
