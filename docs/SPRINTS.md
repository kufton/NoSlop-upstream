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

Branch `sprint-2` (stacked on `sprint-1`). Approved by Kaleb 2026-11-24, with these decisions
("when unsure, choose the more secure option"):
- never auto-delete trusted contacts or their keys (fresh trust-on-first-use is an impersonation risk);
  messages follow a user retention setting, and with none they are kept until the user deletes them;
- trusted creators are never shared onward unless the user opts in per creator; default off.

Shipped:
1. Room v20 (`MIGRATION_19_20`, `Migration19To20Test`): `subscriptions`, `followers`, `creator_prefs`,
   `discovery_cache`. Nothing dropped or deleted; the old flag and app settings stay.
2. `peers.isFollowing` meant both "I follow them" and "they follow me" (a FOLLOW packet set it on the
   sender's row, for any named identity). FOLLOW now has to name one of our identities and goes to
   `followers`; our Follow button writes `subscriptions`.
3. 30-day archive keeps contacts, pending requests, followed creators and anyone with messages.
4. Trusted creators shared onward only with `creator_prefs.shareOnward`; switch on the contact card.
5. Reachability label on creator cards ("Reachable now" only from direct contact); en + hu strings.

Not done: a full plan-§6 subscription state machine (mirror routes, connection pending) waits for
mirroring; the mirroring opt-in is stored but unused.

## Sprint 3: signed creator card (Phase 2, protocol slice)

Branch `sprint-3` (stacked on `sprint-2`). Approved by Kaleb 2026-11-24: draft the ADR and implement,
choosing the more secure option at each choice; mark open questions, don't block on them.

Shipped (ADR-013, `NOSLOP_CREATOR_CARD_V1`, schema v21):
1. `CREATOR_CARD`: canonical, domain-separated signature over every displayed/stored field; version 1 only;
   7-day maximum lifetime; size and fund-link rules; monotonic revision with rollback and conflict refusal.
2. No downgrade: a creator with a card is ignored on `ANNOUNCE_DISCOVERABLE`; payment links come only from
   cards. Legacy links backed up and cleared by the migration (official node exempt).
3. Senders emit cards next to the legacy announcement; relays and onward sharing re-wrap them, so a cached
   card outlives the hour-long envelope window.
4. Docs: ADR-013 with open questions (a)-(f), WIRE_PROTOCOL_REFERENCE entry, TECHNICAL_REFERENCE §16.64.

Not done (later sprints): bounded creator-to-creator sample exchange and persisted alternative bootstrap
endpoints (plan Phase 2, items 3); mirror policies beyond `none`; retiring `ANNOUNCE_DISCOVERABLE`.
