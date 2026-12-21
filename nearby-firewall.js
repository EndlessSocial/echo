// Nearby firewall for the Gun relay — only well-formed, signed, work-stamped location records reach Gun.
//
// Layout (NS = active namespace, e.g. v5):
//   NS/nearby                              link node  → l<L>, c
//   NS/nearby/l<L>/<cell>/<key>            leaf { r }  public record, one per owner/item
//        key = p_<pub>            presence   (type person | gone)
//              m_<pub>_<id>       meetup     (type meetup | gone)
//              s_<pub>_<id>       space      (type space  | gone)
//   NS/nearby/c/<tag>                      leaf { r }  sealed record for ONE contact (opaque to everyone else)
//
// What a public leaf must satisfy (anything else is dropped with a Gun error ack):
//   • r is a JSON string ≤ 4 KB holding a Schnorr-signed record; the signer owns the key (pub is in the key)
//   • the record's cell, recomputed here from its coordinates, matches the soul it is written to
//   • it carries a fresh proof-of-work stamp (same primitive as posts), so mass fake presences cost real work
//   • it is recent (±5 min of the relay clock) and never older than what the relay already accepted for that soul
//   • per-IP / per-owner write limits and a cap on distinct identities per IP
// No null puts are accepted anywhere under nearby (nobody can erase anyone else's entry); owners retract by
// writing a signed `gone` record, and the sweeper overwrites expired leaves with an empty `r`.

import { schnorr } from '@noble/curves/secp256k1.js';
import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex, hexToBytes } from '@noble/hashes/utils.js';
import { verifyContentPow } from './shared-validation/contentPow.js';
import { cellFor, isLevel, isPrecision, LEVELS } from './shared-validation/geocells.js';
import { NAMESPACE } from './shared-validation/namespace.js';

const MAX_R = 4096;
const FUTURE_SKEW_MS = 5 * 60_000;
const MAX_LAG_MS = 10 * 60_000;
const MAX_STAMP_SPAN_MS = 12 * 60 * 60_000;
const PERSON_TTL_MAX = 60 * 60_000;
const SPACE_TTL_MAX = 31 * 24 * 60 * 60_000;
const MEETUP_AHEAD_MAX = 90 * 24 * 60 * 60_000;
const INDEX_CAP = 200_000;

const DEFAULT_LIMITS = { ipPerMinute: 90, ipPerHour: 900, ownerPerHour: 150, identitiesPerIpPerHour: 25 };

const HEX64 = /^[0-9a-f]{64}$/;
const CELL = /^(\d+)_(\d+)_(\d+)$/;
const KEY_P = /^p_([0-9a-f]{64})$/;
const KEY_M = /^m_([0-9a-f]{64})_([a-z0-9]{6,24})$/;
const KEY_S = /^s_([0-9a-f]{64})_([a-z0-9]{6,32})$/;
const TAG = /^[0-9a-f]{32}$/;
const B64 = /^[A-Za-z0-9+/=]+$/;

function stableStringify(obj) {
  return `{${Object.keys(obj).sort().map(k => `${JSON.stringify(k)}:${JSON.stringify(obj[k])}`).join(',')}}`;
}

const isObj = (v) => v && typeof v === 'object' && !Array.isArray(v);
const isStr = (v, max) => typeof v === 'string' && v.length <= max;
const isInt = (v) => Number.isSafeInteger(v);

/** Verify the Schnorr signature + hash the client attaches (see src/services/nearbyService.ts). */
export function verifySignedRecord(raw) {
  if (!isObj(raw)) return null;
  const { _sig, _pub, _hash, ...rec } = raw;
  if (!HEX64.test(String(_pub)) || !/^[0-9a-f]{128}$/.test(String(_sig)) || !HEX64.test(String(_hash))) return null;
  try {
    const canonical = stableStringify(rec);
    const hash = bytesToHex(sha256(new TextEncoder().encode(canonical)));
    if (hash !== _hash) return null;
    if (!schnorr.verify(hexToBytes(_sig), hexToBytes(hash), hexToBytes(_pub))) return null;
  } catch { return null; }
  return { rec, pub: _pub };
}

export function createNearbyFirewall(opts = {}) {
  const {
    namespace = NAMESPACE,
    limits = DEFAULT_LIMITS,
    now = () => Date.now(),
    log = (m) => console.warn(m),
    mode = 'enforce',
  } = opts;
  const L = { ...DEFAULT_LIMITS, ...limits };
  const prefix = `${namespace}/nearby`;
  const lastAt = new Map();      // soul → last accepted record.at
  const expiry = new Map();      // soul → ms when the record stops being valid
  const ipHits = new Map();      // ip → [t]
  const ipOwners = new Map();    // ip → Map(owner → t)
  const ownerHits = new Map();   // owner → [t]

  function remember(soul, at, exp) {
    if (lastAt.size >= INDEX_CAP) {
      const first = lastAt.keys().next().value; lastAt.delete(first); expiry.delete(first);
    }
    lastAt.set(soul, at); expiry.set(soul, exp);
  }

  function underLimit(ip, owner) {
    const t = now();
    const hits = (ipHits.get(ip) || []).filter(x => t - x < 3_600_000);
    if (hits.filter(x => t - x < 60_000).length >= L.ipPerMinute || hits.length >= L.ipPerHour) { ipHits.set(ip, hits); return 'rate-limited'; }
    if (owner) {
      const oh = (ownerHits.get(owner) || []).filter(x => t - x < 3_600_000);
      if (oh.length >= L.ownerPerHour) { ownerHits.set(owner, oh); return 'rate-limited'; }
      const owners = ipOwners.get(ip) || new Map();
      for (const [o, ts] of owners) if (t - ts >= 3_600_000) owners.delete(o);
      if (!owners.has(owner) && owners.size >= L.identitiesPerIpPerHour) { ipOwners.set(ip, owners); return 'too-many-identities'; }
      owners.set(owner, t); ipOwners.set(ip, owners);
      oh.push(t); ownerHits.set(owner, oh);
    }
    hits.push(t); ipHits.set(ip, hits);
    return null;
  }

  const sweepTimer = setInterval(() => {
    const t = now();
    for (const [ip, h] of ipHits) { const k = h.filter(x => t - x < 3_600_000); k.length ? ipHits.set(ip, k) : ipHits.delete(ip); }
    for (const [o, h] of ownerHits) { const k = h.filter(x => t - x < 3_600_000); k.length ? ownerHits.set(o, k) : ownerHits.delete(o); }
    for (const [ip, m] of ipOwners) { for (const [o, ts] of m) if (t - ts >= 3_600_000) m.delete(o); if (!m.size) ipOwners.delete(ip); }
  }, 300_000);
  if (sweepTimer.unref) sweepTimer.unref();

  // ── structure of link nodes (every field must be a link to its own child soul) ──
  function checkLinkNode(soul, node, fieldOk) {
    for (const [field, val] of Object.entries(node)) {
      if (field === '_') continue;
      if (!isObj(val) || Object.keys(val).length !== 1 || val['#'] !== `${soul}/${field}`) return 'nearby-bad-link';
      if (!fieldOk(field)) return 'nearby-bad-field';
    }
    return null;
  }

  function cellOk(level, cell) {
    const m = CELL.exec(cell);
    return !!m && Number(m[1]) === level && Number(m[2]) < 200000 && Number(m[3]) < 200000;
  }

  // ── leaf checks ──
  function checkRecordCommon(rec, pub, ts, key) {
    if (rec.v !== 1 || rec.dataVersion !== namespace) return 'nearby-bad-record';
    if (!isInt(rec.at) || rec.at > ts + FUTURE_SKEW_MS || rec.at < ts - MAX_LAG_MS) return 'nearby-stale';
    if (rec.type === 'gone') return null;
    if (!isInt(rec.ttl) || rec.ttl <= 0) return 'nearby-bad-record';
    if (!isInt(rec.created) || rec.created > rec.at || rec.at - rec.created > MAX_STAMP_SPAN_MS) return 'nearby-bad-stamp';
    const stamped = verifyContentPow({ kind: 'nearby', id: key, createdAt: rec.created, authorId: pub, powNonce: rec.pn }, { fresh: true, now: ts });
    return stamped ? null : 'content-pow-required';
  }

  function checkPlace(rec, level, cell) {
    if (!isPrecision(rec.prec) || rec.prec > level) return 'nearby-bad-record';
    if (typeof rec.lat !== 'number' || typeof rec.lon !== 'number' || !Number.isFinite(rec.lat) || !Number.isFinite(rec.lon)) return 'nearby-bad-record';
    if (rec.lat < -90 || rec.lat > 90 || rec.lon < -180 || rec.lon > 180) return 'nearby-bad-record';
    if (cellFor(rec.lat, rec.lon, rec.prec).key !== rec.cell) return 'nearby-bad-cell';
    if (cellFor(rec.lat, rec.lon, level).key !== cell) return 'nearby-bad-cell';
    return null;
  }

  function checkPublicLeaf(soul, level, cell, key, node, ts) {
    const keys = Object.keys(node).filter(k => k !== '_');
    if (keys.length !== 1 || keys[0] !== 'r' || !isStr(node.r, MAX_R) || node.r.length < 2) return 'nearby-bad-leaf';
    let parsed; try { parsed = JSON.parse(node.r); } catch { return 'nearby-bad-leaf'; }
    const signed = verifySignedRecord(parsed);
    if (!signed) return 'nearby-bad-signature';
    const { rec, pub } = signed;

    let kind, owner;
    let m;
    if ((m = KEY_P.exec(key))) { kind = 'person'; owner = m[1]; }
    else if ((m = KEY_M.exec(key))) { kind = 'meetup'; owner = m[1]; }
    else if ((m = KEY_S.exec(key))) { kind = 'space'; owner = m[1]; }
    else return 'nearby-bad-key';
    if (owner !== pub) return 'nearby-not-owner';
    if (rec.type !== kind && rec.type !== 'gone') return 'nearby-bad-record';

    let err = checkRecordCommon(rec, pub, ts, key);
    if (err) return err;

    if (rec.type !== 'gone') {
      err = checkPlace(rec, level, cell);
      if (err) return err;
      if (!isStr(rec.src, 8) || !['gps', 'ip', 'manual'].includes(rec.src)) return 'nearby-bad-record';
      if (kind === 'person') {
        if (rec.id !== owner || !isStr(rec.name, 40) || rec.ttl > PERSON_TTL_MAX) return 'nearby-bad-record';
      } else if (kind === 'meetup') {
        if (rec.hostId !== owner || !isStr(rec.title, 80) || !isStr(rec.desc, 300) || !isStr(rec.place, 80) || !isStr(rec.hostName, 40)) return 'nearby-bad-record';
        if (!isInt(rec.when) || rec.when < ts - 3_600_000 || rec.when > ts + MEETUP_AHEAD_MAX) return 'nearby-bad-record';
        if (rec.ttl > MEETUP_AHEAD_MAX + 4 * 3_600_000) return 'nearby-bad-record';
      } else {
        if (rec.hostId !== owner || !isStr(rec.id, 80) || !isStr(rec.name, 60) || !isStr(rec.desc, 200) || rec.ttl > SPACE_TTL_MAX) return 'nearby-bad-record';
      }
    }
    const prev = lastAt.get(soul);
    if (prev !== undefined && rec.at < prev) return 'nearby-stale-replay';
    return { owner, at: rec.at, exp: rec.type === 'gone' ? rec.at + 60_000 : rec.at + rec.ttl };
  }

  function checkSealedLeaf(soul, node, ts) {
    const keys = Object.keys(node).filter(k => k !== '_');
    if (keys.length !== 1 || keys[0] !== 'r' || !isStr(node.r, MAX_R) || node.r.length < 2) return 'nearby-bad-leaf';
    let rec; try { rec = JSON.parse(node.r); } catch { return 'nearby-bad-leaf'; }
    if (!isObj(rec) || rec.v !== 1 || rec.type !== 'sealed' || rec.dataVersion !== namespace) return 'nearby-bad-record';
    if (!isStr(rec.iv, 24) || !B64.test(rec.iv) || !isStr(rec.ct, 3600) || !B64.test(rec.ct) || rec.ct.length < 24) return 'nearby-bad-record';
    if (!isInt(rec.at) || rec.at > ts + FUTURE_SKEW_MS || rec.at < ts - MAX_LAG_MS) return 'nearby-stale';
    if (Object.keys(rec).some(k => !['v', 'type', 'iv', 'ct', 'at', 'dataVersion'].includes(k))) return 'nearby-bad-record';
    const prev = lastAt.get(soul);
    if (prev !== undefined && rec.at < prev) return 'nearby-stale-replay';
    return { owner: null, at: rec.at, exp: rec.at + 2 * 3_600_000 };
  }

  /**
   * Check one soul/node pair from a put. Resolves to null (allowed or not ours) or an error code.
   * `node` is a Gun node: { _: {...}, field: value, ... }.
   */
  async function checkNode(soul, node, ip) {
    if (typeof soul !== 'string') return null;
    if (/^nearby(\/|$)/.test(soul)) return 'nearby-wrong-namespace';
    if (soul !== prefix && !soul.startsWith(`${prefix}/`)) return null;
    if (!isObj(node)) return 'nearby-no-null';        // null put = tombstone: never allowed
    const parts = soul === prefix ? [] : soul.slice(prefix.length + 1).split('/');
    const ts = now();
    let err = null; let accepted = null;

    if (parts.length === 0) {
      err = checkLinkNode(soul, node, f => f === 'c' || (/^l\d+$/.test(f) && isLevel(Number(f.slice(1)))));
    } else if (parts.length === 1 && parts[0] === 'c') {
      err = checkLinkNode(soul, node, f => TAG.test(f));
    } else if (parts.length === 1 && /^l\d+$/.test(parts[0]) && isLevel(Number(parts[0].slice(1)))) {
      const level = Number(parts[0].slice(1));
      err = checkLinkNode(soul, node, f => cellOk(level, f));
    } else if (parts.length === 2 && parts[0] === 'c' && TAG.test(parts[1])) {
      const r = checkSealedLeaf(soul, node, ts);
      if (typeof r === 'string') err = r; else accepted = r;
      if (!err) err = underLimit(ip, null);
    } else if (parts.length === 2 && /^l\d+$/.test(parts[0]) && isLevel(Number(parts[0].slice(1))) && cellOk(Number(parts[0].slice(1)), parts[1])) {
      const level = Number(parts[0].slice(1));
      err = checkLinkNode(soul, node, f => KEY_P.test(f) || KEY_M.test(f) || KEY_S.test(f));
      void level;
    } else if (parts.length === 3 && /^l\d+$/.test(parts[0]) && isLevel(Number(parts[0].slice(1))) && cellOk(Number(parts[0].slice(1)), parts[1])) {
      const r = checkPublicLeaf(soul, Number(parts[0].slice(1)), parts[1], parts[2], node, ts);
      if (typeof r === 'string') err = r; else accepted = r;
      if (!err) err = underLimit(ip, accepted.owner);
    } else {
      err = 'nearby-bad-soul';
    }

    if (err) {
      log(`[nearby-firewall] ${mode === 'enforce' ? 'rejected' : 'would reject'} ${soul} from ${ip}: ${err}`);
      return mode === 'enforce' ? err : null;
    }
    if (accepted) remember(soul, accepted.at, accepted.exp);
    return null;
  }

  /** Souls whose record has expired — the relay overwrites each with an empty leaf so stale locations don't linger on disk. */
  function expiredSouls(graceMs = 60_000) {
    const t = now(); const out = [];
    for (const [soul, exp] of expiry) if (exp + graceMs < t) out.push(soul);
    return out;
  }
  function forget(soul) { expiry.delete(soul); lastAt.delete(soul); }

  return { checkNode, expiredSouls, forget, LEVELS };
}
