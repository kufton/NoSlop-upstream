# Security sweep 2026-11: items for the protocol and Hub owner

From the 2026-11-23 security sweep, ported onto 0.8.2-alpha. The client-side work is on
branch `security/sweep-2026-11-24`; `docs/TECHNICAL_REFERENCE.md` §25 holds the details.
These items need a decision or a change outside this repository.

## Hub server (separate repo)

1. **QR web login:** have the phone sign the Hub host as well as the session id, e.g.
   `encodeForSigning("noslop-hub-login-v1", host, sessionId)`. Today the client limits what it
   signs (§25.10). A signature that names the host can't be replayed at a different Hub.
2. **Owner API (`NOSLOP_HUB_OWNER_API_V1`):** put the Hub host in the signed string. A request
   signed for one Hub can't then be sent to another.
3. **Sign Hub responses**, so a client can tell a real Hub reply from a forged one. Clients
   currently trust whatever answers on the onion (F-06 remainder).
4. **Port 8080** is published on the user's personal onion. Moving it to its own onion keeps
   the Hub web UI from being tied to the personal onion address.
5. **Session-id format:** the client now signs only ids of 16–128 characters from
   `[A-Za-z0-9_+/=-]`. If the Hub issues anything else, QR login and Hub linking are refused.
   Please confirm the format.

## Protocol question

6. **Proof of who created a group.** A first-contact group invite can't prove the admin
   actually created the group. A new member learns the admin only from the invite itself. To
   close this, the creator would sign the group id together with the creation time and their key,
   and that proof would travel with every invite and `GROUP_SYNC`. That changes the wire format,
   so it needs both `Packets.kt` files, both wire test sets, `WIRE_PROTOCOL_REFERENCE.md` and an
   ADR. Is it worth doing, and does it fit the group design you have in mind?

## Already decided (2026-11-25)

- Hub and bridge refuse unauthenticated mvp links by default; `NOSLOP_ALLOW_LEGACY_LINKS=1`
  is the opt-out. Older iOS/mvp leaves must update.
- The DM plaintext mirror to the Hub stays as it is.
- mvp keeps a contact's stored DM key on a key change and asks for a re-scan.
