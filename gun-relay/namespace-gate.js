// Write-side namespace gate, used for both the client ack and the MySQL flush.
import { NAMESPACE, NAMESPACE_EPOCH_MS, idTimestamp } from '../shared-validation/namespace.js';

/**
 * Souls holding a full content record in the active namespace. Index nodes,
 * option nodes and vote nodes are deliberately excluded — they carry no
 * dataVersion of their own and are meaningless without a parent record that
 * already passed this gate.
 */
export const CONTENT_SOUL_RE = new RegExp(
  `^${NAMESPACE}/(?:posts/post-[^/]+|polls/poll-[^/]+|comments/comment_[^/]+|communities/c-[^/]+|communities/[^/]+/(?:posts/post-[^/]+|polls/poll-[^/]+))$`
);

const ADMITTED_CAP = 50_000;

/**
 * This is the only guard in the system a stale browser cannot route around:
 * client-side checks only bind clients that actually updated, and the v3→v4
 * leak happened precisely because un-updated clients kept laundering legacy
 * records into the new namespace.
 *
 * Partial updates (vote tallies, edits, the `options` link Gun adds when a
 * child node is written) carry no dataVersion, so they pass only when the
 * record itself was admitted. A record reaches MySQL some time after it is
 * admitted, so admissions are also remembered here; the row alone would reject
 * a partial write sent right behind the record it belongs to.
 *
 * @param {(soul: string) => Promise<object|null>} loadRecord  durable record for a soul, or null
 */
export function createNamespaceGate(loadRecord, { cap = ADMITTED_CAP } = {}) {
  const admitted = new Set();

  return async function admittedToNamespace(soul, data) {
    if (!CONTENT_SOUL_RE.test(soul)) return true;
    if (data && data.dataVersion === NAMESPACE) {
      const ts = idTimestamp(data.id);
      if (ts !== null && ts < NAMESPACE_EPOCH_MS) {
        console.warn(`[namespace] rejected pre-cutover record: ${soul}`);
        return false;
      }
      // No await before this point: a write handled next already sees the admission.
      if (!admitted.has(soul) && admitted.size >= cap) admitted.delete(admitted.values().next().value);
      admitted.add(soul);
      return true;
    }
    if (admitted.has(soul)) return true;
    try {
      const existing = await loadRecord(soul);
      if (existing?.dataVersion === NAMESPACE) return true;
    } catch { /* fall through to reject */ }
    console.warn(`[namespace] rejected untagged write to ${soul}`);
    return false;
  };
}
