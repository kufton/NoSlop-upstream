# Sprints

Proposed 2026-11-24 by the Linux-laptop sprint agent. Nothing here is agreed until Kaleb (and, for
upstream work, Gabor) says so. Each sprint is about a day of agent work and lands as one draft PR.

## Where the plan comes from

- Upstream (`gaborkukucska/NoSlop` `main`) has dropped the KMP parity, hub-integration and gap-analysis
  docs. Its current roadmap is `docs/NoSlop-Discovery-Mirroring-Home-HUB-Enhancement-Plan.md` (the
  "discovery plan"). Its header says Phase 0H and the creator part of Phase 5 are done, and Phases 1 to 4
  are not started. It targets the native Android app (`app/`) and says to ignore the MVP/iOS migration.
- The fork's `main` is 429 commits behind upstream. `security/sweep-2026-11-24` is upstream `main` plus
  the 2026-11-24 security fixes and is waiting on owner review. These sprints build on that branch, so
  each PR shows only its own work.
- Owner decisions still open from the security sweep, and the discovery plan's §12 list, gate anything
  that changes the wire format. Sprints 1 and 2 avoid wire changes on purpose.

## Sprint 1: discovery baseline and presence decoupling (Phase 0 + Phase 1, first slice)

Branch `sprint-1`. No wire change, no Room schema change.

1. Phase 0 baseline: map the discovery code paths against the plan and write the gap list
   (`docs/DISCOVERY_BASELINE.md`).
2. A relayed `ANNOUNCE_DISCOVERABLE` no longer marks its author online, refreshes `lastSeenAt`, resets the
   send cooldown or resends group invites. The receipt time is kept separately.
3. A discovery entry expires by its last announcement, not its last direct contact. A followed creator is
   never removed by the 30-day inactivity archive.
4. Fix cached-discovery sharing, which re-issued announcements under a new id and target and so broke
   the author's envelope signature (dropped by every receiver since E2).
5. Fields a legacy signature form does not cover (fund link, avatar, bio) are not taken from such an
   announcement, so a relay cannot substitute a payment link.
6. Unit tests for every rule above; `TECHNICAL_REFERENCE.md` §16 entry with a `NOSLOP_*_V1` marker.

Gate (plan Phase 1): "cached discovery survives a short creator outage without falsely showing online
or deleting user data" — covered by unit tests here; still needs a two-device check on real hardware.

## Sprint 2: separate subscription and discovery state (Phase 1, schema slice)

Needs: Kaleb's OK for a Room schema bump (the user's database, migrated on upgrade).

1. Room migration (next version) adding a `discovery_cache` table (creator key, last verified card JSON,
   signed timestamp, receipt time, source) to replace the `disc_packet_` / `disc_seen_` app settings, and
   a `subscriptions` table (creator key, followed-at, mirror opt-in flag defaulting off) so following no
   longer depends on a `peers` row surviving.
2. Migration copies today's `isFollowing` rows into `subscriptions` and the cached packets into
   `discovery_cache`; migration test with a v-current fixture.
3. Subscription UI states from plan §6 (subscribed; original reachability unknown; original reachable;
   cached content only) on the creator row and profile, through `LanguageManager` (en + hu keys).
4. Audit and document the 30-day archive for trusted contacts (it wipes their DMs); propose, don't
   change, a policy.

Gate: upgrade test keeps follows, contacts and DMs; UI never shows "online" from discovery alone.

## Sprint 3: versioned creator card (Phase 2, protocol slice)

Needs: decisions on plan §12 items 1–3 (mirror permission model, retention numbers, canonical encoding
and revision ordering), an ADR in `docs/migration/DECISIONS.md`, and agreement that `mvp/` follows
(wire changes must land in both `Packets.kt` files).

1. `CREATOR_CARD` v1: canonical, domain-separated signed record (schema version, creator key, profile,
   endpoint, donation URL, mirror policy, monotonic revision, issued-at, expiry) per plan §5.1.
2. Receiver: verify, reject rollback (keep last revision), surface same-revision conflicts, bounded
   batch/record sizes; old `ANNOUNCE_DISCOVERABLE` still accepted alongside for a compatibility window.
3. Creator-to-creator exchange carries cards only, never posts or media (plan Phase 2 gate), with
   bounded samples instead of full directory pushes; persist several alternative bootstrap endpoints.
4. Wire tests in both apps, `WIRE_PROTOCOL_REFERENCE.md` update.

Gate: discovery works through another reachable peer with the official node off; a replayed older card
is rejected; no foreign post/media payloads cross a creator-to-creator link.
