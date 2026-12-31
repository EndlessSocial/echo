// What the unauthenticated /db/* endpoints may return.
//
//  - DM room indexes, invite-code lists and rendezvous records are never returned.
//  - Dark communities (and everything stored under or for them) resolve only for a caller who
//    already names the community; they never show up in a listing.
//  - Private polls keep their shell (so clients can confirm a poll reached the relay) but not
//    their question or options.
import { isPrivateSoul, isUnlistableSoul } from '../content-firewall.js';

const COMMUNITY = /^((?:v\d+\/)?communities\/[^/]+)(?:\/|$)/;
const POLL = /^((?:v\d+\/)?(?:communities\/[^/]+\/)?polls\/[^/]+)(\/.*)?$/;
// Their names alone give away who talks to whom, or an invite code.
const UNLISTABLE_CHILD = /^v\d+\/(?:chats|(?:communities\/[^/]+\/)?polls\/[^/]+\/inviteCodesByCode)\//;
const NAMESPACE_PREFIX = /^(v\d+\/)?/;

const isTrue = (v) => v === true || v === 'true' || v === 1;

function redactPoll(data) {
  return { id: data.id, communityId: data.communityId, createdAt: data.createdAt, dataVersion: data.dataVersion, isPrivate: true };
}

/**
 * @param {Array<{ soul: string, data: object }>} rows
 * @param {string} asked  the soul or prefix the caller named
 * @param {(souls: string[]) => Promise<Map<string, object>>} loadMany  stored nodes by soul
 */
export async function publicRows(rows, asked, loadMany) {
  const visible = rows.filter((r) => !isPrivateSoul(r.soul) && !isUnlistableSoul(r.soul) && !r.soul.startsWith('interpoll-rendezvous')
    && !(UNLISTABLE_CHILD.test(r.soul) && r.soul !== asked));

  const known = new Map(visible.map((r) => [r.soul, r.data]));
  const wanted = new Set();
  const communitiesOf = (r) => {
    const out = [];
    const path = COMMUNITY.exec(r.soul);
    if (path) out.push(path[1]);
    const id = r.data?.communityId;
    if (typeof id === 'string' && id) out.push(`${NAMESPACE_PREFIX.exec(r.soul)[0]}communities/${id}`);
    return out;
  };
  for (const r of visible) {
    for (const c of communitiesOf(r)) wanted.add(c);
    const poll = POLL.exec(r.soul);
    if (poll?.[2]?.startsWith('/options')) wanted.add(poll[1]);
  }
  const missing = [...wanted].filter((s) => !known.has(s));
  if (missing.length) for (const [soul, data] of await loadMany(missing)) known.set(soul, data);

  return visible.flatMap((r) => {
    const hidden = communitiesOf(r).some((c) => isTrue(known.get(c)?.darkMode)
      && !(asked === c || asked.startsWith(`${c}/`) || asked === r.soul));
    if (hidden) return [];
    const poll = POLL.exec(r.soul);
    if (poll && isTrue(known.get(poll[1])?.isPrivate)) {
      if (!poll[2]) return [{ soul: r.soul, data: redactPoll(r.data) }];
      if (poll[2].startsWith('/options')) return [];
    }
    return [r];
  });
}
