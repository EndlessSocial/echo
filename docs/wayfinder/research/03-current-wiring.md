---
id: 03
title: Current wiring inventory
ticket: ../tickets/03-current-wiring-inventory.md
map: ../MAP-p2p-recomposition.md
status: complete
---

# Current wiring inventory

Question: what is the actual call graph of discovery and transport today, before anything is
recomposed? Facts and `file:line` refs only. Snapshot: repo HEAD `cec5751` plus the dirty
working tree (none of the files below are in the modified/untracked list at session start).
All paths are relative to the repo root; `S/` = `src/services/`.

"Callers" = every reference found by `rg "<Class>\.<method>" src` outside the class's own file.
`unit_tests/` references are noted separately and do **not** count as live callers.

---

## 1. Per-service inventory

### 1.1 `discoveryService` — `S/discoveryService.ts` (582 lines)

**Owns:** signed, PoW-stamped presence announcements (`{nodeId, peerId, websocket, gun, api,
capabilities, ttl}` + `signerPubkey/signature/pow`, `:24-41`), published under Gun
`server-config/discovery/<signerPubkey>:<nodeId>` (`:7-8`, `:576-578`, `:356-376`) and mirrored
under rotating souls `server-config/rdv/<soul>/<key>` (`:12`, `:378-403`). Validation gate
`normalizeAndValidate` (`:405-456`): shape, `isSecureEndpoints`, TTL, Schnorr verify, 16-bit
hashcash (`:22`, `:481`).

**State (all in-memory, static):** `entries: Map` capped at `maxEntries`=100 (`:61`, `:341-354`);
`rendezvousSubs: Map<soul,{off}>` (`:66`); `pruneTimer` 30 s (`:325-330`); `initialized/subscribed`.
Nothing persisted.

**Callers (live):**
- `WebSocketService.bootstrapDiscovery` → `initialize({subscribeLive:false})` (`S/websocketService.ts:321`),
  `refreshFromGun` (`:345`), `publishLocalAnnouncement` (`:330`, on every WS open `:138`).
- `MeshService.initialize` → `initialize({subscribeLive:true})` (`S/meshService.ts:48`);
  `announce` → `publishLocalAnnouncement` (`:70`); `reconcile` → `getEntries` (`:111`).
- `ResilienceService` → `subscribeRendezvous` (`S/resilienceService.ts:149,169`), `publishRendezvous`
  (`:170`), `getEntries` (`:210`), `refreshFromGun` (`:275`).
- `RelayManager.recoverFromBlackout` → `getEntries` (`S/relayManager.ts:429`, dynamic import).
- `components/NetworkSettingsPanel.vue:340,373,379` (component has **no importer**, see §3).

**Assumes reachable:** a Gun peer to ack puts / replicate (`GunService.getGun()`); optionally the Gun
relay's HTTP `/db/search` snapshot (`refreshFromRelaySnapshot`, `:280-297`, 5 s timeout `:17`).

### 1.2 `webrtcService` — `S/webrtcService.ts` (411 lines)

**Owns:** `RTCPeerConnection` + one `interpoll-data` DataChannel per remote id (`:30-31`, `:19`);
offer/answer/ICE handling and glare tie-break (`:219-297`); typed message bus over channels
(`onMessage`/`broadcastToAll`/`sendToPeer`, `:98-124`); the **manual signalling** path
(`createManualOffer/acceptManualOffer/acceptManualAnswer`, `:172-215`, fixed id `'manual'` `:21`,
non-trickle ICE with 4 s cap `:364-378`, bundle = `btoa(JSON{v:1,kind,sdp})` `:380-395`); the
`enabled` flag persisted at `localStorage['interpoll_mesh_enabled']` (`:18`, `:46`, `:69`).
Anonymity-mode hard override in `setEnabled` (`:67`) and `connectToPeer` (`:78`), `ensureEnabled` (`:398`).

**State:** `connections`, `channels`, `pendingCandidates`, `replyTargets` (all per `remoteId`),
`messageHandlers`, `peerListeners` (`:30-38`). ICE servers from `config.getIceServers()` (`:312`)
(default diverse STUN set, `config.ts:479-485`).

**Callers (live):**
- `chainStore.initialize` → `initialize`, `setEnabled(false)` in anonymity mode (`stores/chainStore.ts:137-139`);
  `onMessage('new-block'|'request-sync'|'sync-response'|'new-event')` (`:234-237`);
  `broadcastToAll` (`:215,327,433,436,470`).
- `MeshService`: `isEnabled/setEnabled/getConnectedPeers/onPeersChange/connectToPeer/onMessage('gun-wire')/broadcastToAll`
  (`S/meshService.ts:43-45,61,66,85-88,92,126,132,139`).
- `SignalingService`: `getConnectedPeers` (`S/signalingService.ts:184,220`), `broadcastToAll` (`:223,443`).
- `components/P2PManualSignal.vue:51,68,91,103,117` (mounted only in `views/ResiliencePage.vue:396`).
- `components/OrbitTab.vue` (`onPeersChange`, `getConnectedPeers`), `views/SettingsPage.vue:2259,2271` (`setEnabled`),
  `components/NetworkSettingsPanel.vue` (dead).

**Assumes reachable:** a signalling channel (delegated to `SignalingService`) for automatic connects;
STUN for server-reflexive candidates; nothing for the manual path.

### 1.3 `signalingService` — `S/signalingService.ts` (463 lines)

**Owns:** the signed signalling envelope (`SignedSignal`, `:79-92`; build `:234-259`; verify
`:266-320`; TTL 60 s `:110`) and three delivery tiers selected in `sendSignal` (`:194-230`):
1. **wss** — `WebSocketService.broadcast('rtc-<kind>', env)` addressed by `peerId` (`:200-204`);
   inbound `WebSocketService.subscribe('rtc-offer|answer|ice|<call kinds>')` (`:140-145`, `onWssSignal` `:339-355`).
2. **gun** — put at `server-config/rtc-signal/<targetPubkey>/<msgId>` (`:108-109`, `:395-411`); inbox
   `.map().on` + tombstone-on-consume (`:359-393`).
3. **mesh** — flood over open DataChannels as `'signal-relay'` with `hop=4` (`:113-115`, `:215-227`,
   `handleRelayEnvelope` `:420-445`). Call kinds never use tier 3 (`:213`).
Also owns call-signal fan-out to `CallService` (`onCallSignal`, `:170`, `emit` `:455-460`) and `currentTier()` (`:176-187`).

**State:** `myPubkey/myPrivkey` copied from `KeyService` at init (`:132-134`); `listeners`, `callListeners`;
replay guard `seen: BoundedSet` (5000/10 min `:125`) **plus** a second manual cap `SEEN_MAX=500` (`:111`, `markSeen` `:447-453`); `gunSubscribed`.

**Callers (live):**
- `WebRTCService`: `initialize`, `onSignal`, `sendSignal`, `handleRelayEnvelope`, `getMyPubkey`
  (`S/webrtcService.ts:49-54,91,254,319,293-296`).
- `MeshService`: `currentTier`, `getMyPubkey` (`S/meshService.ts:98-99`).
- `CallService`/`callStore` (`S/callService.ts` `sendSignal`, `onCallSignal`, `initialize`; `stores/callStore.ts` `initialize`, `getMyPubkey`).

**Assumes reachable:** tier 1 a registered WS relay peer; tier 2 any connected Gun peer
(`GunService.getPeerStats().isConnected`, `:207`); tier 3 an already-open DataChannel. Tier 3 only fires if `target.pubkey` is known (`:217`).

### 1.4 `meshService` — `S/meshService.ts` (159 lines)

**Owns:** the *dial policy* for WebRTC: every 5 s `reconcile()` (`:55`, `:91-128`) builds a candidate map
(WSS peer ids when `currentTier()==='wss'` `:103-108`; plus `DiscoveryService.getEntries()` with capability
`webrtc`, keyed by `signerPubkey` `:111-116`), caps at `MAX_CONNECTIONS=10` (`:22`), redial cooldown 30 s
(`:24,123`), then `WebRTCService.connectToPeer`. Also: every 120 s `announce()` (`:25,50,65-78`), the Gun-over-DataChannel
**wire bridge** (`GunService.attachWireBridge` ↔ `'gun-wire'` message, `:81-89`), default-on policy
(`:42-44`: if the storage key is absent → `setEnabled(true)`).

**State:** `dialed: BoundedMap<remoteId, ts>` (500/30 min `:33`), two interval handles, `wireBridgeAttached`. The enabled flag is
*not* held here — it re-uses WebRTCService's key (`STORAGE_KEY` is duplicated: `:21` and `webrtcService.ts:18`).

**Callers (live):** `chainStore.initialize` (`stores/chainStore.ts:141`, skipped in anonymity mode); `views/SettingsPage.vue:2272`
(re-init on leaving anonymity mode); `ResilienceService` (`setEnabled` `:144`, `getStatus` `:190`); `components/P2PManualSignal.vue:78`.
`MeshService.cleanup` has **no caller**.

**Assumes reachable:** for auto-dial, either the WS relay (peer list) or Gun (announcements). Comment `:76` names manual signalling as the fallback.

### 1.5 `browserRelayService` — `S/browserRelayService.ts` (251 lines)

**Owns:** turning the open tab into a Gun relay *through a tunnel bridge*: opens a WebSocket to
`<api>/tunnel` (also `config.auth.api`, `:42-45`), registers `{type:'register',app:'interpoll'}` (`:143`), receives a
public URL `wss://<api host>/tunnel/<id>/gun`, then multiplexes remote Gun peers over that one socket as virtual Gun
peers (`openPeer/deliver/closePeer`, `:199-244`) via `GunService.getRawGun()._.opt.mesh`.

**State:** `state` (`active, publicUrl, startedAt, peersServed, error`), `bridgeSocket`, `peers: Map<c, VirtualPeer>`,
ping/reconnect timers; `localStorage['browser_relay_state']` (`:22`, `:246-250`), restore window 24 h (`:127`).

**Callers (live):** `views/SettingsPage.vue:2183-2194`. `components/RunRelayPanel.vue` also calls it but has **no importer**.
**Not** used by any discovery/mesh/resilience code; it publishes nothing to DiscoveryService.

**Assumes reachable:** the tunnel bridge on the relay API origin (`community-relay/relay-bridge-server.js`, per header `:7`). It is a relay
*client*, not relay-free: a browser cannot accept inbound connections.

### 1.6 `relayManager` — `S/relayManager.ts` (853 lines)

**Owns:** the configured relay list (`RelayEndpoint{ws,gun,api,priority,status,…}`, `:5-19`), the active relay, health probing
(WS open + Gun GET + `/health`, `:262-399`), failover ordering (`getCandidateOrder` `:695-716`), relay switching
(`switchToRelay` `:188-260`: sets `config.setRelayOverrides`, then `WebSocketService.reconnect(relay.ws)` and
`GunService.reconnect(gunPoolWith(relay.gun))`), cooldown/failure counters (`:826-851`), transport-strategy flags
(`TransportStrategySettings`, `:21-30`, defaults `:46-55`: `preferDecentralized:true`, `allowDiscoveredAutoSwitch:false`,
`allowWssFallback:true`), blackout last-resort `recoverFromBlackout` (`:423-468`), endpoint safety check `isEndpointSetSafe` (`:512-541`).

**State:** `config.relays[]` persisted at `localStorage['interpoll_relay_list']` (`:39`, `persist`/`load` `:543-598`); `switchFailures`;
health-check timer 60 s (`:41`, `:615-638`); `runtimeSwitchTimer` 1.5 s debounce on WS disconnect (`:640-668`).
Seeds a single hard-coded `'default'` relay labelled `"Echo (Render)"` from `config.relay.*` when the list is empty (`:82-99`).

**Callers (live):** `chainStore.initialize` (`:130`); `ResilienceService` (`autoFailover` `:270`, `recoverFromBlackout` `:304`);
`BootstrapInviteService` (`isEndpointSetSafe`, `S/bootstrapInviteService.ts:343`); views/components for UI
(`NetworkPage`, `SettingsPage`, `ResiliencePage`, `OnboardingPage`, `BitSetupPage`, `HomePage`, `RelayIndicator`, `RelaySheet`,
`OrbitTab`, `AddRelayModal`, `RoomIntelligence`, `composables/useRelayPulse.ts`).

**Reads from other services:** `WebSocketService.onStatusChange` (`:644`), `WebSocketService.getKnownServers` (`:747`),
`DiscoveryService.getEntries` (`:429`), `PeerReputationService.scoreFor/recordSuccess/recordFailure` (`:385-387,739`).

**Assumes reachable:** at least one of its configured relays; with every relay down it loops health checks forever (§4).

### 1.7 `websocketService` — `S/websocketService.ts` (773 lines)

**Owns:** the single WS connection to the active relay (`connect` `:77-278`), `register`/`join-room 'default'` (`:117-118`),
peer registry as reported by the relay (`peers: Set`, `peerAddresses: Map` cap 200, `:41-43,180-195,212-229`), typed pub/sub
(`subscribe`/`broadcast`, `:569-633`) with integrity sealing and PoW, offline queue (`messageQueue`, cap 200 drop-oldest, `:31-39`),
chat-room fan-out (`:635-669`), **and a second discovery system**: the gossiped `server-list` (`broadcastServerList` `:298-317`,
`handleIncomingServerList` `:378-389`, `mergeServerList` `:364-376`) plus a `knownServers` address book persisted at
`localStorage['interpoll_known_servers']` (`:50-52,500-537`), max 50, evicted by reputation (`:476-487`).
It also publishes a Gun announcement on every connect (`:328-341`) and merges `DiscoveryService.refreshFromGun()` into `knownServers` with `source:'gun'` (`:343-362`).

**State:** `ws`, `peerId` (random per page load: `peer-<time36>-<rand>`, `:24,60-62`; regenerated on `PEER_ID_TAKEN` `:159-161`),
`isConnected`, `reconnectAttempts` (max `Infinity`, 1 s → 30 s backoff, no jitter, `:28-30,265-272`), `registrationRejected` (`:48,171-177`),
`knownServers`, `statusListeners`, `callbacks`, `chatRoomListeners`.

**Callers (live):** `chainStore` (`initialize`, `broadcast`, `subscribe`, `onStatusChange`, `onConnectSyncRequest`), `snapshotSyncService`,
`pollStore`, `postStore`, `powService`, `useProofOfWork`, `App.vue:198` (reconnect on tab visible), `RelayManager` (`reconnect`, `onStatusChange`,
`getKnownServers`), `SignalingService` (tier 1), `MeshService` (`getPeerIds`, `getPeerId`, `onStatusChange`), `ResilienceService`
(`getConnectionStatus`, `getPeerCount`, `getPeerId`, `onStatusChange`), `WebRTCService.selfIdFor` (`getPeerId`, `:293-294`),
`OrbitTab`, `SettingsPage`, `ResiliencePage`, `ReceiptViewer`, `NetworkSettingsPanel` (dead).

**Assumes reachable:** `config.relay.websocket` (or the URL passed to `reconnect`). Registration/peer visibility additionally needs an authenticated session
(`AUTH_REQUIRED`, `:171-177`) — without it the socket is "connected" but the peer list is empty.

### 1.8 `resilienceService` — `S/resilienceService.ts` (315 lines)

**Owns:** blackout detection and an escalation ladder; claims to own *no* transport (`:11`). `detectBlackout` = `!ws && !gun && wsPeerCount===0`
(`:223-232`). `evaluate()` every 15 s and on WS status change (`:75-80`, `:234-312`): `widenSignalingSubstrate` (add discovered Gun URLs to the live Gun
instance, cap `MAX_LIVE_GUN_PEERS=8`, `:204-221`) → rung 1 `RelayManager.autoFailover()` (`:270`) → rung 2 `DiscoveryService.refreshFromGun()` (`:275`) →
(after 30 s grace `:34,290`) rung 3 `activateRendezvous()` (`:293-296`: `MeshService.setEnabled(true)`, `subscribeRendezvous`, `widen`, publish every 2 min `:30,153-157`) →
rung 4 `RelayManager.recoverFromBlackout()` (`:302-307`). Reports a `tier` label `'relay'|'gossip'|'rendezvous'|'mesh'` (`:39,188-194`).

**State:** `rendezvousActive, autoActivated, blackout, blackoutSince, lastReconvergeAt, lastRendezvousAt`, two timers, `evaluating` re-entrancy flag (`:69,235`);
`localStorage['interpoll_rendezvous_enabled']` (`:28`).

**Callers (live):** `chainStore.initialize` → `initialize` (`:146`); `views/ResiliencePage.vue` → `getStatus`, `setAutoEnabled`, `activateRendezvous`, `deactivateRendezvous`.
`ResilienceService.cleanup` has **no caller**.

**Assumes reachable:** a Gun peer for the rendezvous publish to be acked (§4).

### 1.9 `inviteLinkService` — `S/inviteLinkService.ts` (108 lines)

**Owns:** URL shape `{origin}/join/{community|chatroom|server}/{encodeURIComponent(id)}#{base64url-key}` (`:17-25`); parse (`:34-70`);
clipboard (`:87-107`); `getKeyFromCurrentUrl` (`:76-81`). Origin is `config.web.origin` on native, else `window.location.origin` (`:21-23`).
**Holds no state.** It carries **no transport information** (no relay URL, peer id, pubkey, signature, SDP).

**Callers (live):** generate — `communityService.ts:210` (`'community'`, real AES key), `chatRoomService.ts:62` and `views/ChatRoomPage.vue:419`
(`'chatroom'`, fragment is the literal string `'epoch-v1'`, not a key), `views/CommunityPage.vue:970` (+`copyToClipboard`);
parse — `composables/useQrScan.ts:34`, `native/capacitorApp.ts:70`. `getKeyFromCurrentUrl` has **no caller**. The `'server'` type has a regex slot (`:57`) and a
`KeyVaultService` allowlist entry (`S/keyVaultService.ts:72`) but no generator, router branch or joiner (§6).

### 1.10 `peerReputationService` — `S/peerReputationService.ts` (165 lines)

**Owns:** EWMA score in [0,1] per string id (α=0.3, init 0.5, `:25-27,96-111`), cap 200 (`:32,113-120`), prune predicate (`:74-79`).
**State:** `records` Map, persisted at `localStorage['interpoll_peer_reputation']` (`:24,154-162`).

**Callers (live):** writes only from `RelayManager.probeRelay` (`recordSuccess/recordFailure`, `S/relayManager.ts:384-388`, keyed by `relay.id`).
Reads: `RelayManager.byReputation` (`:739`, `relay.id`), `WebSocketService.lowestReputationKnownServerKey` (`:480`, keyed by **ws URL**),
`ResilienceService.getStatus` (`snapshot`, `:129`), `OrbitTab.vue:152` (`scoreFor(p.id)` with WS/RTC **peer ids**).
`rank`, `shouldPrune`, `getRecord`, `reset` have **no non-test callers** (`unit_tests/peerReputationService.test.ts` only).

### 1.11 `utils/rendezvous.ts` (67 lines)

**Owns:** pure derivation of the DGA-style soul: `sha256("interpoll-rdv-v1:<epoch>")[:32 hex]`, epoch = 6 h (`:30-56`); `activeSouls()` = epoch−1, epoch, epoch+1 (`:64-67`).
No state.

**Callers (live):** `DiscoveryService` (`activeSouls`, `S/discoveryService.ts:5,168,182`); `views/JoinPrivatePage.vue:217` and
`components/RendezvousSpacePanel.vue:118` import only `currentEpoch`/`EPOCH_MS` — **not** `rendezvousSoul` (they derive their own, §3.4).
`rendezvousSoul` is otherwise referenced only by tests (`unit_tests/rendezvous.test.ts`).

---

## 2. Call graph

Arrows are "calls". Solid = live caller found; dotted = declared but no live caller.

```mermaid
flowchart LR
  subgraph Boot
    CS[chainStore.initialize]
    SP[SettingsPage]
    RP[ResiliencePage]
  end
  CS --> RM[RelayManager]
  CS --> WS[WebSocketService]
  CS --> WR[WebRTCService]
  CS --> MS[MeshService]
  CS --> RS[ResilienceService]
  SP --> MS
  SP --> BR[BrowserRelayService]
  RP --> RS
  RP --> MAN[P2PManualSignal.vue]
  MAN --> WR
  MAN --> MS

  RS --> RM
  RS --> DS[DiscoveryService]
  RS --> MS
  RS --> WS
  RS --> PR[PeerReputationService]
  RS --> GUN[(GunService)]

  RM --> WS
  RM --> GUN
  RM --> PR
  RM -. dynamic import .-> DS

  WS --> DS
  WS --> PR
  DS --> GUN
  DS --> RDV[utils/rendezvous]

  MS --> WR
  MS --> SIG[SignalingService]
  MS --> DS
  MS --> WS
  MS --> GUN

  WR --> SIG
  SIG --> WS
  SIG --> GUN
  SIG --> WR
  CALL[callService/callStore] --> SIG

  BR --> GUN
  INV[InviteLinkService]:::isolated
  classDef isolated stroke-dasharray: 4 4
  JP[JoinPrivatePage] --> RDV
  JP --> GUN
```

Cycles (static): `WebRTCService ↔ SignalingService` (WebRTC calls init/send/`onSignal`; Signaling reaches back via dynamic `import()` at
`signalingService.ts:183,219,442`); `RelayManager ↔ WebSocketService` (RelayManager dynamic-imports WS at `relayManager.ts:229,643,746`; WS has no import of
RelayManager, but `WebSocketService.onStatusChange` drives `RelayManager.orchestrateConnectionSwitch`, `:644-663`); `RelayManager → DiscoveryService`
(dynamic import `relayManager.ts:428`) while `WebSocketService → DiscoveryService` is static (`websocketService.ts:3`).

### Who decides "which peer/relay do we talk to" (table)

| Decision | Decider | Input list | Key namespace | Ref |
|---|---|---|---|---|
| Which relay for WS+Gun+API | `RelayManager.switchToRelay`/`orchestrateConnectionSwitch` | `config.relays[]` (+ `WebSocketService.knownServers` filtered `source==='peer'`) | `relay.id` (random or `'default'`) | `relayManager.ts:188,670,695,744` |
| Which WS URL to (re)connect to | `WebSocketService.connect` | `lastConnectUrl` \|\| `config.relay.websocket` | ws URL | `websocketService.ts:78` |
| Which Gun peers are live | `GunService` (`config.getGunPeers()`, `addPeer`, `addPeerDynamic`) fed by RelayManager `gunPoolWith` (`:725`), `DiscoveryService.subscribeToAnnouncements` (`:272`, persists via `config.addGunPeer`), `ResilienceService.widenSignalingSubstrate` (`:215`, cap 8, not persisted) | Gun URLs | URL | `gunService.ts:348,362,379` |
| Which peers to open WebRTC to | `MeshService.reconcile` | WS `getPeerIds()` + `DiscoveryService.getEntries()` | WS peerId **or** signing pubkey | `meshService.ts:91-128` |
| Which signalling tier to use per message | `SignalingService.sendSignal` | WS up? Gun up? mesh peers? | — | `signalingService.ts:194-230` |
| Which remote ids are "good" | `PeerReputationService` | observations from `probeRelay` only | relay.id / ws URL / peerId (inconsistent) | see §3.5 |
| When to give up on relay and widen | `ResilienceService.evaluate` | `detectBlackout()` | — | `resilienceService.ts:223,234` |

### Peer / endpoint lists held (each is a separate store)

| Holder | Contents | Persisted | Ref |
|---|---|---|---|
| `RelayManager.config.relays` | configured + discovered relays | localStorage `interpoll_relay_list` | `relayManager.ts:63,543` |
| `WebSocketService.knownServers` | relay endpoints (local/peer/gun), ≤50 | localStorage `interpoll_known_servers` | `websocketService.ts:50,500` |
| `WebSocketService.peers` / `peerAddresses` | relay-registered peer ids; their relay/gun URLs | no | `:41-43` |
| `DiscoveryService.entries` | verified signed announcements, ≤100 | no | `discoveryService.ts:61` |
| Gun `opt.peers` + `config.gunPeers` | Gun relay URLs | `config` (user-added) | `gunService.ts:341-377` |
| `WebRTCService.connections/channels` | live RTC peers (`remoteId` = peerId, pubkey, or `'manual'`) | no | `webrtcService.ts:30-31` |
| `MeshService.dialed` | last-dial timestamps | no | `meshService.ts:33` |
| `PeerReputationService.records` | scores | localStorage | `peerReputationService.ts:35` |
| `BrowserRelayService.peers` | virtual tunnel Gun peers | no | `browserRelayService.ts:58` |

---

## 3. Overlaps and contradictions

### 3.1 Two relay/endpoint discovery systems, three endpoint address books
`WebSocketService` gossips `server-list` over the WS relay and keeps `knownServers` (`websocketService.ts:298-389,435-469`); `DiscoveryService`
publishes/subscribes signed announcements over Gun (`discoveryService.ts:96-129,253-278`). `WebSocketService` merges the Gun list into its own book
(`mergeDiscoveryServers`, `:343-362`, `source:'gun'`) and `RelayManager` keeps a third list that it fills from `knownServers` (`upsertDiscoveredRelay`
`relayManager.ts:774-824`) **or** directly from `DiscoveryService.getEntries()` (`recoverFromBlackout`, `:429-449`). Same `{websocket,gun,api}` tuple, three copies, three TTL rules
(`DISCOVERY_TTL_MS` 5 min `websocketService.ts:52`; `transport.discoveryTtlMs` 5 min `relayManager.ts:51`; `DEFAULT_TTL_MS` 5 min `discoveryService.ts:13`).

### 3.2 Gun-sourced relays are filtered out of normal failover
`RelayManager.isDiscoveredServerEligible` requires `server.source === 'peer'` (`relayManager.ts:761`). Gun entries enter `knownServers` as `source:'gun'`
(`websocketService.ts:352`), so they never qualify in `getCandidateOrder`. Additionally the whole discovered branch is behind
`allowDiscoveredAutoSwitch`, default `false` (`:51,704`). The only path that consumes Gun-discovered endpoints is `recoverFromBlackout`, which bypasses both gates
(`:413-422`) and is reachable only from `ResilienceService` rung 4 (`resilienceService.ts:302-304`).

### 3.3 Two "who do we dial" namespaces for one remote
`MeshService.reconcile` can enqueue the same remote twice: once as WS `peerId` (`meshService.ts:105-107`) and once as `signerPubkey` from a Gun
announcement (`:111-116`); dedup is by `remoteId` string only (`:114,121,125`), so the two differ. `SignalingService` itself documents the namespace split
(`remoteId` = peerId on WSS, pubkey on Gun/mesh, `signalingService.ts:62-66,347,381,429`) and `WebRTCService.selfIdFor` has to guess which namespace
to compare in glare resolution (`webrtcService.ts:291-297`). `peerId` is regenerated each page load (`websocketService.ts:60-62`); pubkey is stable.

### 3.4 Two incompatible "rendezvous" schemes
- Global DGA: `sha256("interpoll-rdv-v1:<epoch>")` at Gun `server-config/rdv/<soul>`, carries signed `DiscoveryAnnouncement`s (`utils/rendezvous.ts:30-56`, `discoveryService.ts:137-225`).
- Seed-phrase spaces: `sha256("interpoll-space:<8 words>:<epoch>")` at un-namespaced Gun root `interpoll-rendezvous:<soul>` → `community` (`views/JoinPrivatePage.vue:331-334,387-396`;
  also `components/RendezvousSpacePanel.vue:170`; server writer `gun-relay/gun-relay-enhanced.js:1010,1053`).
They share only the name and the `currentEpoch()`/`EPOCH_MS` helper. `JoinPrivatePage` tries epochs `current, −1, −2` (`:375-379`); `DiscoveryService` uses `−1, 0, +1`
(`rendezvous.ts:64-67`). The seed scheme resolves to a community id, not a peer/transport endpoint. Its client-side writer (`RendezvousSpacePanel.vue`) has no importer (§5).

### 3.5 Reputation keys do not agree
Writes happen only in `probeRelay`, keyed by `relay.id` (`relayManager.ts:385-387`). `WebSocketService.lowestReputationKnownServerKey` looks up by **ws URL**
(`websocketService.ts:480`), which no code ever writes → every known server scores 0.5 (eviction falls to insertion order). `OrbitTab` looks up by WS/RTC peer id
(`OrbitTab.vue:152`), also never written. Peer-level success/failure from WebRTC/mesh is not recorded anywhere (`recordSuccess/Failure` callers: `relayManager.ts:385,387` only).

### 3.6 Same announcement key, two publishers
`discoveryKey = signerPubkey:nodeId` (`discoveryService.ts:576-578`). `WebSocketService` publishes with `nodeId=peerId` and capabilities
`['ws-sync','gun-relay','relay-api','webrtc']` on every WS open (`websocketService.ts:328-337`); `MeshService.announce` publishes with the same `nodeId=peerId`
and capabilities `['webrtc']` every 120 s (`meshService.ts:70-74`), also stamping `config.relay.*` as endpoints (defaults, `discoveryService.ts:106-108`). They overwrite each other at the same Gun key.

### 3.7 Three copies of the endpoint-safety predicate
`RelayManager.isEndpointSetSafe` (`relayManager.ts:512`), `WebSocketService.isEndpointSetSafe` (`websocketService.ts:406`), `DiscoveryService.isSecureEndpoints` (`discoveryService.ts:556`).
`BootstrapInviteService.validateEndpoint` calls the RelayManager one (`bootstrapInviteService.ts:343`).

### 3.8 Different caps/trust on "add a Gun peer from a discovery record"
`DiscoveryService.subscribeToAnnouncements` adds **every** validated announcement's Gun URL via `GunService.addPeer` — persisted, uncapped (`discoveryService.ts:271-273`;
only enabled when `initialize({subscribeLive:true})`, i.e. when `MeshService.initialize` runs, `meshService.ts:48`; `WebSocketService` passes `subscribeLive:false`, `:321`). `ResilienceService.widenSignalingSubstrate`
adds the same URLs via `addPeerDynamic`, non-persisted, capped at 8 (`resilienceService.ts:37,207-217`). `RelayManager.gunPoolWith` resets Gun to `[active relay, ...config.getGunPeers()]` on every switch (`relayManager.ts:236,725-735`).

### 3.9 Two signalling-replay bounds
`BoundedSet({maxSize:5000, ttl 10 min})` plus a hand-rolled `SEEN_MAX=500` eviction loop (`signalingService.ts:125,111,447-453`).

### 3.10 Duplicated persistence key
Both `WebRTCService` and `MeshService` define `STORAGE_KEY = 'interpoll_mesh_enabled'` (`webrtcService.ts:18`, `meshService.ts:21`); `MeshService` reads it directly for the "never set" default (`:42`).

### 3.11 `ResilienceService` "owns no transport" but sets transport state
Header says it only observes (`resilienceService.ts:11`); it enables the mesh (`:144`), adds Gun peers (`:215`), and indirectly switches relays via `RelayManager`.
Its `tier` is a label derived from its own flags (`:188-194`), whereas `SignalingService.currentTier()` (`'wss'|'gun'|'mesh'|'none'`) is a different "tier" concept with no link between them.

### 3.12 `BrowserRelayService` is outside the discovery graph
It makes the tab a Gun relay but nothing announces its `publicUrl` through `DiscoveryService`/`knownServers`/`RelayManager` (no references; `publicUrl` is shown only in `SettingsPage`/`RunRelayPanel`).
Its virtual peers report `readyState: 3` on purpose so peer-stat scans skip them (`browserRelayService.ts:207-217`).

---

## 4. Relay-absent failure modes

| Component | Behaviour with no relay reachable | Ref |
|---|---|---|
| `WebSocketService.connect` | Retries **forever** (`maxReconnectAttempts = Infinity`), exponential 1 s→30 s, no jitter, reset to 0 on success; each failure `onclose` only | `:28-30,265-272` |
| `WebSocketService.broadcast` | Not throwing: queues up to 200 messages, drops oldest with `console.warn`; queued messages flushed on next `onopen` | `:31-39,572-575,121-134` |
| `WebSocketService` (relay up, no auth) | Connected but registered with 0 peers; `registrationRejected` flag, warns once | `:171-177` |
| `RelayManager` health loop | Probes every 60 s forever (`tick` reschedules in `finally`), `orchestrateConnectionSwitch` iterates candidates, logs `"No candidate passed strategy checks"` and returns; no escalation of its own | `:615-638,692` |
| `RelayManager.switchToRelay` | Throws on unsafe endpoints / failed probe; rolls back overrides on error | `:206-217,242-256` |
| `DiscoveryService.putAnnouncement/putRendezvous` | Promise resolves only on Gun `put` ack; **no timeout**. `CommunityService` documents that with `localStorage:false, radisk:false` an ack "can only ever come from a peer" and "never arrives" when no peer is reachable (`communityService.ts:424-429`; Gun init `gunService.ts:127-128`). Inference (not run-tested): with zero Gun peers these awaits do not settle | `discoveryService.ts:356-403`, `communityService.ts:424-429` |
| `DiscoveryService.refreshFromGun` | `/db/search` fetch times out at 5 s and returns null → returns whatever is cached | `:17,280-323` |
| `DiscoveryService.subscribe*` | Gun throws are swallowed; cache kept | `:221-223,275-277` |
| `ResilienceService.evaluate` | Rung 3 does `await this.activateRendezvous()` (`:295`) → `await publishRendezvousNow()` (`:151,170`) → `await DiscoveryService.publishRendezvous` → `await Promise.all(putRendezvous…)` (`discoveryService.ts:167-169`). `evaluating` stays `true` for the duration (`resilienceService.ts:69,235-236,310`), so later ticks return early. If the put awaits never settle (row above), rung 4 `recoverFromBlackout` (`:302`) is not reached | `resilienceService.ts:234-312` |
| `SignalingService.sendSignal` | Returns `false` when none of wss/gun/mesh qualifies; never throws, no retry/queue | `:194-230` |
| `WebRTCService.connectToPeer` | `sendSignal` false → `disconnectPeer` silently (`:91-92`); errors swallowed (`:93-95`) | |
| `MeshService.reconcile` | Every 5 s tick, each candidate re-dialled after 30 s cooldown; candidates only exist while WS peer list or Gun announcements exist; no backoff growth, no failure counter | `meshService.ts:23-24,91-128` |
| `MeshService.announce` | Failure swallowed with comment "manual signaling is the fallback" | `:75-77` |
| `WebRTCService` data path | Once a DataChannel is open nothing depends on a relay; STUN reachability needed for srflx candidates, TURN only via call path (`config.getTurnServers`, calls only) | `webrtcService.ts:312`, `config.ts:495-500` |
| `WebRTCService` manual path | Needs nothing; `waitForIceGathering` ships after 4 s; throws on bad bundle | `:172-215,364-378` |
| `BrowserRelayService.start` | Tries both bridge URLs, 8 s each; on failure sets `error`, throws; on later drop: `start()` retry 5 s, then `restoreIfNeeded` every 30 s indefinitely | `:85-110,171-183,24` |
| `PeerReputationService` | Pure local; storage errors swallowed | `:154-162` |
| `InviteLinkService` | Pure string; no network. Generation depends on a browser `window.location.origin` (or `config.web.origin` natively), i.e. a web host the recipient can load | `:21-24` |

Boot order that matters when offline (`stores/chainStore.ts:128-146`): `BroadcastService → RelayManager.initialize → WebSocketService.initialize` (connect + `bootstrapDiscovery`)
`→ await WebRTCService.initialize()` (`SignalingService.initialize()`, which does `await import(websocketService)` and `KeyService.getKeyPair()`, `signalingService.ts:132-137`)
`→ MeshService.initialize → ResilienceService.initialize`.

---

## 5. Dead / vestigial code (exported or declared, no live caller in `src/`)

| Item | Evidence |
|---|---|
| `MeshService.cleanup` | no caller (`rg "MeshService\.cleanup"` → none) |
| `ResilienceService.cleanup` | no caller; `RelayManager.cleanup`, `WebRTCService.cleanup` (only internal `setEnabled(false)` → `this.cleanup()`, `webrtcService.ts:70`) likewise |
| `WebRTCService.sendToPeer` | no caller (only internal definition `:98`) |
| `WebRTCService.disconnectPeer` | internal only |
| `InviteLinkService.getKeyFromCurrentUrl` | no caller (`inviteLinkService.ts:76`) |
| `DiscoveryService.getDiscoveredGunPeers` | only `unit_tests/discoveryService.test.ts:141-151`; its doc comment says "Used by gunService / relayManager" (`:241-244`) but neither calls it |
| `RelayManager.getGunPeerUrls` | no caller (`:489`) |
| `RelayManager.setRelayPriority` | no caller outside the class |
| `WebSocketService.removeKnownServer` | no caller (`:489`) |
| `PeerReputationService.rank / shouldPrune / getRecord / reset` | tests only (`unit_tests/peerReputationService.test.ts`) |
| `rendezvousSoul` (utils) | tests + internal use by `activeSouls` |
| `BootstrapInviteService.parseInvite`, `discoverFromGun` consumers | `parseInvite` has no caller in `src/` (`bootstrapInviteService.ts:171`); `createInvite` is called only from `SettingsPage.vue:2436`. A generated `interpoll-bootstrap://` artifact has no importer path in `src` |
| `components/NetworkSettingsPanel.vue`, `components/RunRelayPanel.vue`, `components/RendezvousSpacePanel.vue` | no importers anywhere in `src/` or `unit_tests/` (`rg` on each name outside its own file → none). `RunRelayPanel` duplicates the BrowserRelayService UI that `SettingsPage.vue:2183-2194` drives directly; `RendezvousSpacePanel` is the only writer for the seed-phrase soul (§3.4), and `JoinPrivatePage`'s reader has no in-`src` writer |
| `CommunityService.joinPrivateCommunity` | no caller in `src/` or tests (`rg` → definition only, `communityService.ts:274`). It is the only function that consumes an invite key (`importKeyFromBase64Url`, `:281`) — see §6 |
| `SignalTier 'none'`/`'mesh'` consumption | `currentTier()` is consumed only by `MeshService.reconcile` which only tests `=== 'wss'` (`meshService.ts:98,103`); `'gun'`/`'mesh'`/`'none'` are never branched on |
| `WebSocketService.getPeerAddresses` | one reader, `SettingsPage.vue:2574` (display) — `peerAddresses` feeds no connection logic |

---

## 6. Invite link, end to end (as of today)

**Generation**
- Community: `CommunityService.createCommunity` with `method==='invite'` exports the AES key (`EncryptionService.exportKeyAsBase64Url`) and calls `InviteLinkService.generateInviteLink(id,'community',key)` (`communityService.ts:208-211`).
  `CommunityPage.vue:963-971` regenerates it from the stored key and copies it.
- Chat room: `generateInviteLink(roomId,'chatroom','epoch-v1')` (`chatRoomService.ts:62`, `ChatRoomPage.vue:419`) — fragment is a fixed literal; the code treats group invites as secret-less
  (`JoinPrivatePage.vue:232-233`; `chatRoomService.ts:66` rejects anything but `'epoch-v1'`).
- Format: `{origin}/join/{type}/{id}#{key}` (`inviteLinkService.ts:24`). No transport hints, no signature, no issuer identity, no expiry. Fragment is never sent to the web host.

**Delivery / entry points**
- Browser URL → router `'/join/:type/:id?'` → `JoinPrivatePage` (`router/index.ts:91`).
- QR scan: `useQrScan.routeScanned` → `InviteLinkService.parseInviteLink` → `router.push('/join/<type>/<id>#<key>')` (`useQrScan.ts:34-37`).
- Native deep link / App Link: `capacitorApp.ts:70-73` same re-push.

**Joining side (`JoinPrivatePage.vue`)**
- `onMounted` (`:228-262`): chatroom → `router.replace('/chatroom/<id>')` (fragment ignored); `type==='rendezvous'` → seed words from fragment/`?seed=`; `type==='community'` →
  `preloadCommunity(id)` = `CommunityService.getCommunity(id)` (`:251-254,274-278`). Then, if a fragment/seed was present, **`replaceAddressBar` strips it** (`:256-261`).
- The community fragment key is **not read**: `onMounted` only reads `window.location.hash` into `fragment` for the rendezvous branch (`:241-244`); `joinViaLink` (`:280-312`) takes a pasted URL,
  extracts only the id from the pathname (`:288-291`) and calls `CommunityService.joinCommunity(communityId)` (`:304`), which only reads the community node and bumps `memberCount` (`communityService.ts:384-395`) — no key import, no `KeyVaultService.storeKey`.
  The function that does import/validate/store the key, `joinPrivateCommunity` (`communityService.ts:274-311`, `KeyVaultService.storeKey` at `:306`), has no caller. `getKeyFromCurrentUrl` has no caller.
- What *does* run for private communities on join today is therefore id-only; the key path exists in the service layer but nothing in `src/` reaches it from the link.
- Rendezvous tab: seed → soul → `GunService.getGun().get('interpoll-rendezvous:<soul>').get('community').once` (6 s timeout per epoch) → `joinCommunity(space.id)` (`:360-420`).

**Interaction with the transport/discovery stack:** none. The invite carries no relay URL, peer id, pubkey or SDP; `InviteLinkService`, `JoinPrivatePage` and `useQrScan` import no discovery/transport service
(`JoinPrivatePage` imports `GunService`, `CommunityService`, `utils/rendezvous` only). Joining depends on whatever Gun/relay connectivity the browser already has. The only artifact that carries relay endpoints
is the separate `interpoll-bootstrap://` string (`bootstrapInviteService.ts:55,138-168`; generated in Settings, no in-`src` consumer, §5), and the only artifact that carries SDP is the manual base64 bundle
(`webrtcService.ts:380-395`, UI `P2PManualSignal.vue`, reachable from `/resilience` only, `ResiliencePage.vue:396`). Three unrelated "invite-like" formats exist: `/join/...#key`, `interpoll-bootstrap://<b64url>`, and `btoa(JSON{v:1,kind,sdp})`.

---

## 7. Notes for downstream tickets (facts, not proposals)

- Ticket 02's QR-size concern applies to the current manual bundle: it is plain base64 of JSON containing the full `RTCSessionDescriptionInit` (`webrtcService.ts:380-382`); no compaction.
- `config.anonymityMode` gating is spread across `WebRTCService` (`:67,78,398`), `chainStore` (`:138-142`), `SettingsPage` (`:2259-2272`) and `config.getIceServers` (`config.ts:483`); discovery/signalling services have no own check.
- Gun namespacing: `server-config` is in `NAMESPACED_ROOTS` (`gunService.ts:36`, so both discovery paths and `rtc-signal` live under `v3/`), `interpoll-rendezvous:*` is not.
- Per-load random `peerId` (WS) vs stable signing pubkey is the only id stability difference; `RelayEndpoint.id` is a generated id or `'default'`, and `KnownServer` is keyed by ws URL.
