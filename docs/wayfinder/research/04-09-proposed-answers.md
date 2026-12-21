# Proposed answers for tickets 04–09 (DRAFT — not decisions)

Status: **proposals for the grilling sessions.** None of tickets 04–09 is closed by this file;
each still needs the owner to accept, amend or reject. Grounded in research 01 (LAN
reachability), 02 (zero-relay signalling) and 03 (current wiring). Written 2026-12-18.

---

## 09 — What counts as relay-free (do first: everything else leans on the word)

- **Two named levels, never one word.**
  - *Operator-independent*: works with no relay **we** run; may use public third-party
    infrastructure (public STUN, public Gun/Nostr relays). This is what "decentralised" claims.
  - *Infrastructure-free*: only the two paths research 02 proved serverless — manual
    paste/QR, and same-LAN host-only ICE — plus peer-assisted introduction over an existing
    datachannel.
- **Metadata defaults**: public STUN = on by default **except** in Anonymity Mode (already
  enforced: `getIceServers()` returns `[]`). Third-party Gun/Nostr relays = off by default,
  opt-in per relay (they see who looks for whom). DHT crawling exposure = never by default.
- **Hard floor**: Anonymity Mode is the threat-model preset that forces infrastructure-free;
  manual paste/QR is always reachable as the last resort in every mode.
- **UI wording**: Settings may say "works without our servers" only for operator-independent
  and "works with no servers at all" only when the floor is active. No component invents
  other phrasing.

## 04 — Transport tier ordering

- **Order** (cheapest/most-private first that is likely to work):
  1. persisted direct peers (warm start), 2. configured relays, 3. Gun rendezvous souls,
  4. peer-assisted introduction (needs ≥1 live channel), 5. LAN rendezvous peer,
  6. native LAN helper (only if installed), 7. subnet sweep, 8. manual paste/QR.
- **Parallel vs sequential**: race tiers 1–3 in parallel at cold start (cheap, network-only);
  walk 4–7 sequentially with timeouts 5 s / 8 s / 3 s / 20 s; 8 is user-initiated.
- **Promotion/demotion**: prefer a direct channel over a relay once it has carried ≥3
  round-trips in 30 s with lower RTT; fall back to relay after 2 missed heartbeats (≈20 s).
  Never drop the last working path before the new one is proven.
- **Sufficiency ("recomposed")**: one authenticated peer that can serve the user's active
  community (or, with no community, any one authenticated peer). Quorum is not required.
- **User-visible**: a single network badge with three states — *connected via relay*,
  *connected directly (no relay)*, *offline / manual needed*; details on the Network page.
- **Cost ceiling**: subnet sweep at most once per network change and never on battery-saver
  or cellular; native helper only when the user installed it. Heuristics decide, user can
  disable sweep.

## 05 — Invite link envelope v2

- **Fields**: `v:2`, issuer pubkey, `iat`, `exp` (default 7 d), `use: 'transport' | 'capability'`,
  hints `{relays?: url[], soul?: string, lan?: 'host:port'}` (max 3 relays), and for
  `capability` the AES key (base64url). Signature = Schnorr over canonicalJSON of all fields
  except the key (so a leaked signed bundle without key cannot be replayed as capability).
- **Encoding**: everything in the URL **fragment**, base64url of canonical JSON, deflate when
  > 300 bytes; hard ceiling 1,200 chars so it fits QR version ≤ 25 and chat apps.
- **Offline verifiable**: signature + expiry. Not verifiable offline: issuer identity (unknown
  key = "signed by an unknown key", shown as such), single-use.
- **Single-use / revocation**: only enforceable while Gun is reachable (existing atomic
  consume). Without Gun, links degrade to "expiring" only — say so in the UI.
- **Staleness**: try hints; if all fail and `iat` > 24 h, tell the user "this link's
  addresses may be out of date — ask for a fresh one" rather than "network down".
- **Back-compat**: v1 `/join/<type>/<id>#<key>` keeps working (parsed as `use: capability`,
  no hints). Note: v1 private-community key import was broken until 2026-12-18 (fixed in
  `JoinPrivatePage.vue`).

## 06 — LAN rendezvous trust

- **Who volunteers**: explicit opt-in only ("Host for this network"), defaulting to the peer
  that issued the invite. Tab close = rendezvous gone; joiners fall to the next tier.
- **What the volunteer learns**: IPs + public keys of joiners, not which communities they
  request (community ids are requested over the established, end-to-end channel, not via
  the rendezvous). Acceptable because it is opt-in and LAN-scoped.
- **Hostile LAN peer**: can eclipse (answer first) and harvest IPs/pubkeys; cannot forge
  content or peer announcements (signed) or MITM signalling (signed envelopes, HIGH-2 fixed).
  Mitigation for eclipse: never trust only LAN results when another tier also answers.
- **Can a browser serve?** Per research 01, mostly no from an https page on Firefox/Safari;
  so the browser volunteer works only for same-origin/loopback cases, and the general LAN tier
  requires the native helper. "Who volunteers" therefore becomes "who runs the helper".
- **Consent**: volunteer sees "Others on this Wi-Fi can find you and will see your IP";
  joiner sees "Found <name/pubkey-short> on this network — connect?".

## 07 — Recomposition state machine

States: `cold` → `seeking` → `connected(relay|direct)` → `degraded` → `offline` → `manual`.
- *Cold, no link*: race tiers 1–3; show "Looking for the network…"; after 30 s → `offline`
  with a "Connect by QR/link" action.
- *Cold with link*: seed `seeking` with link hints first, then normal order.
- *Warm*: try persisted peers for 5 s before the general race.
- *Network change* (`online`/`offline` events, `navigator.connection` change): invalidate LAN
  results and direct channels' ICE, keep relays; re-enter `seeking`.
- *Partition/merge*: nothing beyond Gun sync + chain continuity check (IPP-06); surface
  "Catching up" while sync runs.
- *Relay returns*: from `connected(direct)` add the relay in the background; do not demote
  the direct path.
- **Lives in** a service (`networkStateService`, static, like the others) with a thin Pinia
  store exposing state to components, per repo convention.

## 08 — Transport seam

```ts
interface TransportTier {
  readonly id: string; readonly cost: 'free' | 'cheap' | 'expensive' | 'manual';
  discover(signal: AbortSignal): AsyncIterable<PeerCandidate>;
  connect(c: PeerCandidate, signal: AbortSignal): Promise<Channel>;
  health(): TierHealth;            // up/down/rtt, no peer lists
  dispose(): void;
}
```
- Deliberately not exposed: peer lists, reputation, Gun handles.
- **Coordinator owns selection** (`networkStateService` from 07); tiers are dumb.
- **Collapse** (from ticket 03 inventory):
  - `websocketService` → tier (relay) ; `relayManager` → coordinator (address book merge with
    `WebSocketService.knownServers` and `DiscoveryService.entries` into one).
  - `discoveryService` → tier (Gun rendezvous); `utils/rendezvous` → part of that tier.
  - `webrtcService` → channel implementation shared by direct tiers; `signalingService` → tier
    plumbing (signals over whichever tier is up).
  - `meshService` → tier (peer-assisted introduction); its duplicate announcement write to the
    `signerPubkey:nodeId` key is removed.
  - `browserRelayService` → tier (LAN rendezvous, browser-hosted).
  - `resilienceService` → absorbed into coordinator (its blackout ladder *is* the tier walk).
  - `peerReputationService` → coordinator input, keyed **only** by signing pubkey (fixes the
    three-key-namespace bug in 03).
  - `inviteLinkService` → stays, gains v2 envelope (05).
  - Dead code listed in 03 is deleted in the same change.
- **Gun's place**: Gun stays a **consumer above the seam** for data, but its peer list is fed
  by the coordinator (`addPeerDynamic`) — Gun no longer discovers on its own. One peer list.
- **Blast radius**: `OrbitTab`, Network/Settings pages, `chainStore` init, `copilot-services.md`
  and IPP-06.
