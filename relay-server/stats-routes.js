// stats-routes.js — public, read-only relay statistics for the home page.
//
//   GET /api/stats/overview          → { spaces, posts, polls, topics }
//   GET /api/stats/daily?days=7      → { days: [{ day, posts, polls }] }   (UTC days)
//   GET /api/poll-trend?id=&window=  → { options: [{ id, text }], points: [{ t, counts }] }
//
// Poll trends come from poll_snapshots, filled by startPollSnapshotter(): the
// relay samples each poll's option vote counts every 15 minutes and stores a
// row only when they changed. Vote choices are never recorded per voter, so
// history starts from the first snapshot; there is no back-fill.
//
// Every response is cached in-process for CACHE_MS so these endpoints can't be
// used to hammer MySQL.
import { db, queryMySQL } from './db.js';
import { NAMESPACE } from '../shared-validation/namespace.js';

const CACHE_MS = 60_000;
const SNAPSHOT_EVERY_MS = 15 * 60_000;
const DAY_MS = 86_400_000;
const POLL_ID_RE = /^[A-Za-z0-9_\-]{1,128}$/;
const cache = new Map();

async function cached(key, fn) {
  const hit = cache.get(key);
  if (hit && hit.exp > Date.now()) return hit.val;
  const val = await fn();
  cache.set(key, { val, exp: Date.now() + CACHE_MS });
  if (cache.size > 500) cache.delete(cache.keys().next().value);
  return val;
}

function json(res, status, body, maxAge = 60) {
  res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': `public, max-age=${maxAge}, stale-while-revalidate=${maxAge * 2}` });
  res.end(JSON.stringify(body));
}

const NOT_REMOVED = `(mod_status IS NULL OR mod_status != 'removed')`;
const esc = (s) => s.replace(/[%_\\]/g, '\\$&');

async function overview() {
  const [types, topics, spaces] = await Promise.all([
    queryMySQL(`SELECT type, COUNT(*) n FROM search_index WHERE ${NOT_REMOVED} GROUP BY type`, []),
    queryMySQL(`SELECT COUNT(DISTINCT category) n FROM search_index WHERE category IS NOT NULL AND category != '' AND ${NOT_REMOVED}`, []),
    queryMySQL(`SELECT COUNT(*) n FROM gun_nodes WHERE soul REGEXP ?`, [`^${NAMESPACE}/communities/c-[^/]+$`]),
  ]);
  const byType = Object.fromEntries((types || []).map(r => [r.type, Number(r.n) || 0]));
  return {
    spaces: Number(spaces?.[0]?.n) || 0,
    posts: byType.post || 0,
    polls: byType.poll || 0,
    topics: Number(topics?.[0]?.n) || 0,
  };
}

async function daily(days) {
  const now = Date.now();
  const startDay = Math.floor(now / DAY_MS) - (days - 1);
  const rows = await queryMySQL(
    `SELECT FLOOR(created_at / ${DAY_MS}) d, type, COUNT(*) n FROM search_index
     WHERE created_at >= ? AND created_at <= ? AND ${NOT_REMOVED} GROUP BY d, type`,
    [startDay * DAY_MS, now + 60_000],
  );
  const out = [];
  for (let i = 0; i < days; i++) {
    out.push({ day: new Date((startDay + i) * DAY_MS).toISOString().slice(0, 10), posts: 0, polls: 0 });
  }
  for (const r of rows || []) {
    const slot = out[Number(r.d) - startDay];
    if (!slot) continue;
    if (r.type === 'post') slot.posts = Number(r.n) || 0;
    else if (r.type === 'poll') slot.polls = Number(r.n) || 0;
  }
  return { days: out };
}

/** Current option counts for every poll the relay holds, merged across root and community copies. */
async function readAllPollOptions(pollId) {
  const idPart = pollId ? esc(pollId) : '%';
  const rows = await queryMySQL(
    `SELECT soul, data FROM gun_nodes WHERE (soul LIKE ? OR soul LIKE ?) AND soul NOT LIKE '%/voters'`,
    [`${NAMESPACE}/polls/${idPart}/options/%`, `${NAMESPACE}/communities/%/polls/${idPart}/options/%`],
  );
  const polls = new Map(); // pollId → Map(optKey → { id, text, votes })
  for (const row of rows || []) {
    const m = /\/polls\/([^/]+)\/options\/([^/]+)$/.exec(row.soul);
    if (!m) continue;
    let d; try { d = JSON.parse(row.data); } catch { continue; }
    if (!d || typeof d !== 'object') continue;
    const [, pid, key] = m;
    if (!polls.has(pid)) polls.set(pid, new Map());
    const opts = polls.get(pid);
    const votes = Math.max(0, Math.floor(Number(d.votes) || 0));
    const prev = opts.get(key);
    if (!prev || votes > prev.votes) {
      opts.set(key, { id: String(d.id || key).slice(0, 160), text: String(d.text || prev?.text || '').slice(0, 200), votes });
    }
  }
  // Fail closed: drop polls with no readable public poll node, any private copy, or removed by mods.
  if (polls.size === 0) return polls;
  const ids = [...polls.keys()];
  const metaRows = await queryMySQL(
    `SELECT soul, data FROM gun_nodes WHERE soul REGEXP ?`,
    [`^${NAMESPACE}/(communities/[^/]+/)?polls/[^/]+$`],
  );
  if (metaRows === null) return new Map();
  const isPublic = new Map();
  for (const row of metaRows || []) {
    const pid = row.soul.slice(row.soul.lastIndexOf('/') + 1);
    if (!polls.has(pid)) continue;
    let d; try { d = JSON.parse(row.data); } catch { isPublic.set(pid, false); continue; }
    const priv = !d || d.isPrivate === true || d.isPrivate === 'true' || d.isPrivate === 1 || d.isEncrypted === true;
    isPublic.set(pid, (isPublic.get(pid) ?? true) && !priv);
  }
  const removed = await queryMySQL(
    `SELECT id FROM search_index WHERE type = 'poll' AND mod_status = 'removed' AND id IN (${ids.map(() => '?').join(',')})`, ids);
  if (removed === null) return new Map();
  for (const r of removed) isPublic.set(r.id, false);
  for (const pid of ids) if (isPublic.get(pid) !== true) polls.delete(pid);
  return polls;
}

function sortedOptions(opts) {
  return [...opts.entries()].sort((a, b) => (Number(a[0]) - Number(b[0])) || a[0].localeCompare(b[0])).map(([, v]) => v);
}

async function pollTrend(pollId, windowMs) {
  const current = (await readAllPollOptions(pollId)).get(pollId);
  if (!current) return null;
  const options = sortedOptions(current);
  const rows = await queryMySQL(
    `SELECT ts, counts FROM poll_snapshots WHERE poll_id = ? AND ts >= ? ORDER BY ts ASC LIMIT 2000`,
    [pollId, Date.now() - windowMs],
  ) || [];
  // The last snapshot before the window anchors the left edge of the chart.
  const before = await queryMySQL(
    `SELECT ts, counts FROM poll_snapshots WHERE poll_id = ? AND ts < ? ORDER BY ts DESC LIMIT 1`,
    [pollId, Date.now() - windowMs],
  ) || [];
  const points = [];
  for (const r of [...before, ...rows]) {
    let counts; try { counts = JSON.parse(r.counts); } catch { continue; }
    if (!Array.isArray(counts)) continue;
    points.push({ t: Math.max(Number(r.ts), Date.now() - windowMs), counts: options.map((_, i) => Number(counts[i]) || 0) });
  }
  points.push({ t: Date.now(), counts: options.map(o => o.votes) });
  return { options: options.map(o => ({ id: o.id, text: o.text })), points };
}

let snapshotTimer = null;
export async function startPollSnapshotter() {
  if (snapshotTimer || !db) return;
  try {
    await db.execute(`
      CREATE TABLE IF NOT EXISTS poll_snapshots (
        id      BIGINT AUTO_INCREMENT PRIMARY KEY,
        poll_id VARCHAR(128) NOT NULL,
        ts      BIGINT       NOT NULL,
        counts  TEXT         NOT NULL,
        INDEX idx_poll_ts (poll_id, ts)
      ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4`);
  } catch (err) {
    console.warn('[poll-snapshots] table init failed:', err.message);
    return;
  }
  const last = new Map();
  const tick = async () => {
    try {
      const polls = await readAllPollOptions(null);
      const now = Date.now();
      for (const [pid, opts] of polls) {
        if (!POLL_ID_RE.test(pid)) continue;
        const counts = JSON.stringify(sortedOptions(opts).map(o => o.votes));
        if (!last.has(pid)) {
          const prev = await queryMySQL(`SELECT counts FROM poll_snapshots WHERE poll_id = ? ORDER BY ts DESC LIMIT 1`, [pid]);
          last.set(pid, prev?.[0]?.counts ?? null);
        }
        if (last.get(pid) === counts) continue;
        await queryMySQL(`INSERT INTO poll_snapshots (poll_id, ts, counts) VALUES (?, ?, ?)`, [pid, now, counts]);
        last.set(pid, counts);
      }
    } catch (err) {
      console.warn('[poll-snapshots] tick failed:', err.message);
    }
  };
  setTimeout(tick, 30_000).unref?.();
  snapshotTimer = setInterval(tick, SNAPSHOT_EVERY_MS);
  snapshotTimer.unref?.();
}

/** Returns true when the request was one of ours and has been answered. */
export async function handleStatsRoutes(req, res, url) {
  if (req.method !== 'GET') return false;
  const p = url.pathname;
  if (p !== '/api/stats/overview' && p !== '/api/stats/daily' && p !== '/api/poll-trend') return false;
  if (!db) { json(res, 503, { error: 'DB unavailable' }, 5); return true; }
  try {
    if (p === '/api/stats/overview') {
      json(res, 200, await cached('overview', overview));
    } else if (p === '/api/stats/daily') {
      const days = Math.min(30, Math.max(1, parseInt(url.searchParams.get('days') || '7', 10) || 7));
      json(res, 200, await cached(`daily:${days}`, () => daily(days)));
    } else {
      const id = String(url.searchParams.get('id') || '');
      if (!POLL_ID_RE.test(id)) { json(res, 400, { error: 'invalid id' }, 5); return true; }
      const win = url.searchParams.get('window') === '7d' ? 7 * DAY_MS : DAY_MS;
      const body = await cached(`trend:${id}:${win}`, () => pollTrend(id, win));
      if (!body) json(res, 404, { error: 'poll not found' }, 30);
      else json(res, 200, body, 60);
    }
  } catch (err) {
    console.warn('[stats]', p, err?.message);
    json(res, 500, { error: 'stats unavailable' }, 5);
  }
  return true;
}
