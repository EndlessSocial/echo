/**
 * video-ai.js — background video review + categorisation with Gemini.
 *
 * One Gemini call per video returns BOTH:
 *   • feed metadata  (category, tags, sentiment, nsfw label, controversial, evergreen, locale)
 *   • a moderation verdict  (approve | reject) — rejection is deliberately rare.
 * The post's title and text are sent in the same request, so the model judges the video in context.
 *
 * Never blocks an upload or a request: everything runs from a serial background queue.
 * If Gemini is unavailable (no keys, quota, network) the video simply stays "pending" for a human.
 *
 * Env (set in ecosystem.config.cjs):
 *   GEMINI_API_KEYS      comma-separated keys, rotated on 429/quota (or GEMINI_API_KEY for one)
 *   GEMINI_VIDEO_MODEL   default "gemini-3.5-flash-lite"
 *   VIDEO_AI_AUTOAPPROVE 'false' → only label, never change mod_status (default 'true')
 *   VIDEO_AI_FPS         frames sampled per second, default 0.5 (cheaper than the 1 fps default)
 *
 * Cost control: low media resolution (~66 tokens/frame) + 0.5 fps ⇒ roughly 35 tokens per second of video.
 * Files up to ~14 MB go inline (base64); larger ones use the Files API.
 */

import fs from 'fs';
import os from 'os';
import path from 'path';
import { db } from './db.js';
import { CATEGORIES, SENTIMENTS, NSFW_TYPES } from './auto-categorise.js';

const API_ROOT   = 'https://generativelanguage.googleapis.com';
export const VIDEO_AI_MODEL = process.env.GEMINI_VIDEO_MODEL || 'gemini-3.5-flash-lite';
const AUTO_APPROVE = process.env.VIDEO_AI_AUTOAPPROVE !== 'false';
const FPS          = Number(process.env.VIDEO_AI_FPS) > 0 ? Number(process.env.VIDEO_AI_FPS) : 0.5;
const INLINE_MAX   = 14 * 1024 * 1024;
const MAX_ATTEMPTS = 4;
const RETRY_MS     = [30_000, 120_000, 600_000];
const MAX_QUEUE    = 300;
const MAX_TAGS     = 6;
const GATEWAYS     = ['https://ipfs.filebase.io/ipfs', 'https://cloudflare-ipfs.com/ipfs', 'https://dweb.link/ipfs'];
const REVIEWER     = `ai:${VIDEO_AI_MODEL}`;

// ── Keys (round-robin, with cooldown after quota errors) ────────────────────────
const KEYS = (process.env.GEMINI_API_KEYS || process.env.GEMINI_API_KEY || '')
  .split(/[,\s]+/).map(k => k.trim()).filter(Boolean);
const _cool = new Map(); // key → timestamp it is usable again
let _rr = 0;

export const videoAiEnabled = () => KEYS.length > 0;

function pickKey() {
  const now = Date.now();
  for (let i = 0; i < KEYS.length; i++) {
    const k = KEYS[(_rr + i) % KEYS.length];
    if ((_cool.get(k) || 0) <= now) { _rr = (_rr + i + 1) % KEYS.length; return k; }
  }
  return null;
}
const coolDown = (key, ms) => _cool.set(key, Date.now() + ms);

// ── Local stash of fresh uploads (so we don't re-download what we just received) ─
const STASH_DIR = path.join(os.tmpdir(), 'interpoll-video-ai');
const STASH_TTL = 45 * 60_000;
const _stash = new Map(); // cid → { file, mime, at }

export function stashUpload(cid, buffer, mime) {
  if (!videoAiEnabled() || !cid || !buffer?.length || !String(mime).startsWith('video/')) return;
  try {
    fs.mkdirSync(STASH_DIR, { recursive: true });
    const file = path.join(STASH_DIR, String(cid).replace(/[^a-zA-Z0-9]/g, '').slice(0, 80));
    fs.writeFile(file, buffer, err => { if (!err) _stash.set(cid, { file, mime, at: Date.now() }); });
  } catch { /* optional optimisation */ }
}
setInterval(() => {
  const now = Date.now();
  for (const [cid, s] of _stash) if (now - s.at > STASH_TTL) { fs.unlink(s.file, () => {}); _stash.delete(cid); }
}, 5 * 60_000).unref();

async function loadVideo(cid, mime) {
  const s = _stash.get(cid);
  if (s) { try { return { bytes: fs.readFileSync(s.file), mime: s.mime }; } catch { _stash.delete(cid); } }
  let lastErr;
  for (const gw of GATEWAYS) {
    try {
      const r = await fetch(`${gw}/${cid}`, { signal: AbortSignal.timeout(60_000) });
      if (!r.ok) { lastErr = new Error(`gateway ${r.status}`); continue; }
      const bytes = Buffer.from(await r.arrayBuffer());
      if (bytes.length) return { bytes, mime: mime || r.headers.get('content-type') || 'video/mp4' };
    } catch (e) { lastErr = e; }
  }
  throw lastErr || new Error('video not reachable');
}

// ── Gemini calls ────────────────────────────────────────────────────────────────
const SCHEMA = {
  type: 'OBJECT',
  properties: {
    category:      { type: 'STRING', enum: CATEGORIES },
    tags:          { type: 'ARRAY', items: { type: 'STRING' } },
    sentiment:     { type: 'STRING', enum: SENTIMENTS },
    nsfw:          { type: 'STRING', enum: NSFW_TYPES },
    controversial: { type: 'BOOLEAN' },
    evergreen:     { type: 'BOOLEAN' },
    locale:        { type: 'STRING', enum: ['global', 'regional'] },
    decision:      { type: 'STRING', enum: ['approve', 'reject'] },
    reason:        { type: 'STRING' },
  },
  required: ['category', 'tags', 'sentiment', 'nsfw', 'controversial', 'evergreen', 'locale', 'decision', 'reason'],
};

const SYSTEM = `You review short user videos for a social feed and label them. Judge the video together with its title and text.
Return JSON only.
- category: the single best fit. tags: 3-6 specific lowercase hyphenated keywords (names, topics, places), not generic words.
- nsfw: label adult content (sexual / violence / language / other-adult) or "none". Labelling is NOT a reason to reject.
- decision: "approve" in almost every case — including adult, crude, political, shocking or low-quality content.
  Use "reject" ONLY for: terrorism or violent-extremist propaganda/recruitment/glorification, sexual content involving minors,
  or instructions for building weapons capable of mass casualties. When unsure, approve.
- reason: one short sentence (for a reject, say exactly what rule it broke).`;

async function geminiCall(key, body, signal) {
  const res = await fetch(`${API_ROOT}/v1beta/models/${VIDEO_AI_MODEL}:generateContent`, {
    method: 'POST', signal,
    headers: { 'Content-Type': 'application/json', 'x-goog-api-key': key },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    const text = await res.text().catch(() => '');
    const err = new Error(`gemini ${res.status}: ${text.slice(0, 200)}`);
    err.status = res.status;
    throw err;
  }
  return res.json();
}

/** Upload via the Files API (resumable) and wait until the file is ACTIVE. */
async function uploadFile(key, bytes, mime) {
  const start = await fetch(`${API_ROOT}/upload/v1beta/files`, {
    method: 'POST',
    headers: {
      'x-goog-api-key': key, 'X-Goog-Upload-Protocol': 'resumable', 'X-Goog-Upload-Command': 'start',
      'X-Goog-Upload-Header-Content-Length': String(bytes.length), 'X-Goog-Upload-Header-Content-Type': mime,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify({ file: { display_name: 'interpoll-video' } }),
  });
  if (!start.ok) { const e = new Error(`files start ${start.status}`); e.status = start.status; throw e; }
  const url = start.headers.get('x-goog-upload-url');
  if (!url) throw new Error('files: no upload url');
  const up = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Length': String(bytes.length), 'X-Goog-Upload-Offset': '0', 'X-Goog-Upload-Command': 'upload, finalize' },
    body: bytes,
  });
  if (!up.ok) { const e = new Error(`files upload ${up.status}`); e.status = up.status; throw e; }
  let file = (await up.json()).file;
  for (let i = 0; i < 24 && file?.state && file.state !== 'ACTIVE'; i++) {
    if (file.state === 'FAILED') throw new Error('files: processing failed');
    await new Promise(r => setTimeout(r, 2500));
    const r = await fetch(`${API_ROOT}/v1beta/${file.name}`, { headers: { 'x-goog-api-key': key } });
    if (r.ok) file = await r.json();
  }
  if (file?.state && file.state !== 'ACTIVE') throw new Error('files: not ready');
  return file;
}

function normalise(parsed) {
  if (!parsed || typeof parsed !== 'object') return null;
  const tags = (Array.isArray(parsed.tags) ? parsed.tags : [])
    .slice(0, MAX_TAGS)
    .map(t => String(t).toLowerCase().replace(/\s+/g, '-').replace(/[^a-z0-9-]/g, ''))
    .filter(t => t.length > 1);
  return {
    category:      CATEGORIES.includes(parsed.category) ? parsed.category : 'discussion',
    tags,
    sentiment:     SENTIMENTS.includes(parsed.sentiment) ? parsed.sentiment : 'neutral',
    nsfw:          NSFW_TYPES.includes(parsed.nsfw) ? parsed.nsfw : 'none',
    controversial: Boolean(parsed.controversial),
    evergreen:     parsed.evergreen !== false,
    locale:        parsed.locale === 'regional' ? 'regional' : 'global',
    decision:      parsed.decision === 'reject' ? 'reject' : 'approve',   // anything unclear ⇒ approve
    reason:        String(parsed.reason || '').slice(0, 240),
  };
}

/** @returns normalised result; throws (with .status) on API failure. */
export async function analyseVideo({ cid, mime, title, content }) {
  const key = pickKey();
  if (!key) { const e = new Error('no Gemini key available'); e.status = 429; e.noKey = true; throw e; }
  const { bytes, mime: realMime } = await loadVideo(cid, mime);
  const text = `Title: ${(title || '').slice(0, 300)}\nText: ${(content || '').slice(0, 1500)}`;
  const videoPart = { videoMetadata: { fps: FPS } };
  try {
    if (bytes.length <= INLINE_MAX) videoPart.inlineData = { mimeType: realMime, data: bytes.toString('base64') };
    else { const f = await uploadFile(key, bytes, realMime); videoPart.fileData = { mimeType: realMime, fileUri: f.uri }; }

    const data = await geminiCall(key, {
      systemInstruction: { parts: [{ text: SYSTEM }] },
      contents: [{ role: 'user', parts: [videoPart, { text }] }],
      generationConfig: {
        temperature: 0, maxOutputTokens: 400,
        responseMimeType: 'application/json', responseSchema: SCHEMA,
        mediaResolution: 'MEDIA_RESOLUTION_LOW',
      },
    }, AbortSignal.timeout(120_000));

    const out = data?.candidates?.[0]?.content?.parts?.map(p => p.text || '').join('') || '';
    if (!out) {
      // Blocked by the model's own safety filter — that is a signal, but not ours to act on automatically.
      const e = new Error(`empty response (${data?.promptFeedback?.blockReason || data?.candidates?.[0]?.finishReason || 'unknown'})`);
      e.status = 422; throw e;
    }
    const result = normalise(JSON.parse(out.replace(/^```(?:json)?|```$/g, '').trim()));
    if (!result) throw new Error('unparseable response');
    return result;
  } catch (err) {
    if (err.status === 429) coolDown(key, 5 * 60_000);
    else if (err.status === 401 || err.status === 403) coolDown(key, 60 * 60_000);
    throw err;
  }
}

// ── Applying a result ───────────────────────────────────────────────────────────
async function setAiState(id, status, reason) {
  if (!db) return;
  await db.execute(`UPDATE search_index SET ai_status=?, ai_reason=?, ai_model=?, ai_at=? WHERE id=?`,
    [status, (reason || '').slice(0, 240), VIDEO_AI_MODEL, Date.now(), id]).catch(() => {});
}

async function applyResult(id, r) {
  const { writeCategrisationResult } = await import('./search.js'); // lazy: search.js imports this file
  await writeCategrisationResult(id, r);
  const reject = r.decision === 'reject';
  await setAiState(id, reject ? 'rejected' : 'approved', r.reason);
  if (!AUTO_APPROVE || !db) return;
  const modStatus = reject ? 'removed' : 'approved';
  // Only touch videos that are still waiting — a human decision made meanwhile always wins.
  const [res] = await db.execute(`UPDATE search_index SET mod_status=? WHERE id=? AND mod_status='pending'`, [modStatus, id]);
  if (res?.affectedRows) {
    await db.execute(
      `UPDATE mod_queue SET status=?, reason=?, reviewed_by=?, reviewed_at=? WHERE id=?`,
      [modStatus, reject ? `AI: ${r.reason}` : `AI approved: ${r.reason}`.slice(0, 250), REVIEWER, Date.now(), id]
    ).catch(() => {});
  }
}

// ── Queue ───────────────────────────────────────────────────────────────────────
/** @type {Array<{id:string, item:object, attempts:number, at:number}>} */
const _queue = [];
const _seen = new Map();            // id → expiry; stops republish loops from re-queuing
let _running = false;
const stats = { done: 0, approved: 0, rejected: 0, failed: 0, lastError: '', lastAt: 0 };

const seen = id => { const u = _seen.get(id); if (!u) return false; if (u < Date.now()) { _seen.delete(id); return false; } return true; };
const mark = (id, ms) => { if (_seen.size > 20_000) _seen.clear(); _seen.set(id, Date.now() + ms); };

/** Queue a video for review. Safe to call on every republish. item = { videoCID, videoMimeType, title, content } */
export function queueVideoAnalysis(id, item) {
  if (!videoAiEnabled() || !db || !id || !item?.videoCID) return;
  if (seen(id) || _queue.some(e => e.id === id)) return;
  if (_queue.length >= MAX_QUEUE) { console.warn('[video-ai] queue full, will retry via sweeper:', id); return; }
  mark(id, 10 * 60_000);
  _queue.push({ id, item, attempts: 0, at: 0 });
  void drain();
}

async function claim(id) {
  // Atomic claim so two processes (relay-server + gun-relay) never review the same video.
  const [r] = await db.execute(
    `UPDATE search_index SET ai_status='processing', ai_at=?
      WHERE id=? AND video_cid IS NOT NULL AND mod_status='pending'
        AND (ai_status IS NULL OR ai_status='error' OR (ai_status='processing' AND ai_at < ?))`,
    [Date.now(), id, Date.now() - 15 * 60_000]);
  return !!r?.affectedRows;
}

async function drain() {
  if (_running) return;
  _running = true;
  try {
    while (_queue.length) {
      const now = Date.now();
      const idx = _queue.findIndex(e => e.at <= now);
      if (idx === -1) { await sleep(Math.max(200, Math.min(..._queue.map(e => e.at)) - now)); continue; }
      const entry = _queue[idx];
      let claimed = false;
      try {
        if (entry.attempts === 0 && !(await claim(entry.id))) { _queue.splice(idx, 1); continue; }
        claimed = true;
        const r = await analyseVideo({
          cid: entry.item.videoCID, mime: entry.item.videoMimeType,
          title: entry.item.title, content: entry.item.content,
        });
        _queue.splice(idx, 1);
        await applyResult(entry.id, r);
        stats.done++; r.decision === 'reject' ? stats.rejected++ : stats.approved++;
        stats.lastAt = Date.now();
        console.info(`[video-ai] ${entry.id} → ${r.decision} · ${r.category} [${r.tags.join(', ')}]`);
        await sleep(400);
      } catch (err) {
        stats.lastError = String(err.message || err).slice(0, 200);
        entry.attempts++;
        const final = entry.attempts >= MAX_ATTEMPTS || (err.status === 400 && !err.noKey);
        if (final) {
          _queue.splice(idx, 1);
          stats.failed++;
          console.warn(`[video-ai] giving up on ${entry.id}: ${stats.lastError}`);
          if (claimed) await setAiState(entry.id, 'error', stats.lastError);   // stays "pending" for a human
          mark(entry.id, 30 * 60_000);
        } else {
          entry.at = Date.now() + (err.noKey ? 60_000 : RETRY_MS[Math.min(entry.attempts - 1, RETRY_MS.length - 1)]);
        }
      }
    }
  } finally { _running = false; }
}
const sleep = ms => new Promise(r => setTimeout(r, ms));

// ── Sweeper: picks up anything pending after a restart / outage ─────────────────
export async function sweepPendingVideos(limit = 20) {
  if (!videoAiEnabled() || !db) return 0;
  const [rows] = await db.execute(
    `SELECT id, title, content, video_cid, mime_type FROM search_index
      WHERE video_cid IS NOT NULL AND mod_status='pending'
        AND (ai_status IS NULL OR (ai_status='error' AND ai_at < ?))
      ORDER BY created_at DESC LIMIT ${Math.max(1, Math.min(100, limit | 0))}`,
    [Date.now() - 30 * 60_000]);
  for (const r of rows) queueVideoAnalysis(r.id, { videoCID: r.video_cid, videoMimeType: r.mime_type, title: r.title, content: r.content });
  return rows.length;
}

export function startVideoAiSweeper() {
  if (!videoAiEnabled()) { console.info('[video-ai] disabled — set GEMINI_API_KEYS to review videos automatically'); return; }
  console.info(`[video-ai] enabled · model ${VIDEO_AI_MODEL} · ${KEYS.length} key(s) · auto-approve ${AUTO_APPROVE}`);
  setTimeout(() => sweepPendingVideos().catch(() => {}), 15_000).unref();
  setInterval(() => sweepPendingVideos().catch(() => {}), 10 * 60_000).unref();
}

/** Force a fresh review (mod panel "Re-check with AI"). id omitted → every pending video. */
export async function requeueVideos(id) {
  if (!db) return 0;
  if (id) await db.execute(`UPDATE search_index SET ai_status=NULL WHERE id=?`, [id]);
  else await db.execute(`UPDATE search_index SET ai_status=NULL WHERE video_cid IS NOT NULL AND mod_status='pending'`);
  _seen.clear();
  return id ? ((await sweepOne(id)) ? 1 : 0) : sweepPendingVideos(100);
}
async function sweepOne(id) {
  const [rows] = await db.execute(`SELECT id, title, content, video_cid, mime_type FROM search_index WHERE id=? AND video_cid IS NOT NULL`, [id]);
  if (!rows[0]) return false;
  const r = rows[0];
  queueVideoAnalysis(r.id, { videoCID: r.video_cid, videoMimeType: r.mime_type, title: r.title, content: r.content });
  return true;
}

export function videoAiStats() {
  return {
    enabled: videoAiEnabled(), model: VIDEO_AI_MODEL, keys: KEYS.length,
    keysCooling: KEYS.filter(k => (_cool.get(k) || 0) > Date.now()).length,
    autoApprove: AUTO_APPROVE, fps: FPS, queued: _queue.length, ...stats,
  };
}
