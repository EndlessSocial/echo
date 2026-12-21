/**
 * auto-categorise.js
 * Place at: /var/www/interpoll/relay-server/auto-categorise.js
 *
 * Fire-and-forget post/poll categorisation via Groq.
 * Never blocks the client — always called via setImmediate() after res.end().
 *
 * Model:   openai/gpt-oss-20b  (replaces deprecated llama-3.1-8b-instant)
 * Cost:    ~$0.00015 per post (~300 tokens in+out at $0.10/$0.50 per 1M)
 * Latency: 1–3s background, user never waits
 *
 * Requires: npm install groq-sdk
 * Env var:  GROQ_API_KEY
 */

import Groq from 'groq-sdk';

// ── Vocabulary ────────────────────────────────────────────────────────────────
// These feed directly into client-side filtering, ranking, and feed tabs.
// Keep in sync with the frontend's category list.

export const CATEGORIES = [
  // ── Hard news / current events ───────────────────────────────────────────────
  'politics',      // government, elections, policy, law, geopolitics
  'news',          // general current events — pair with locale:'regional' for local news
  // ── Knowledge domains ────────────────────────────────────────────────────────
  'technology',    // tech industry, software, AI, gadgets, startups
  'science',       // research, space, biology, physics, discoveries
  'finance',       // economy, stocks, investing, personal finance, markets
  'health',        // medicine, mental health, fitness, nutrition, wellness
  'sports',        // any sport, teams, athletes, match results, esports
  'environment',   // climate, nature, sustainability, conservation
  'education',     // schools, universities, learning, parenting, skills
  'crypto',        // cryptocurrency, blockchain, web3, DeFi, NFTs
  'gaming',        // video games, game reviews, gaming culture, board games
  // ── Culture & media (intentionally split — distinct audiences) ───────────────
  'movies-tv',     // films, series, streaming, trailers, reviews — any genre
  //               → use tags for genre: "horror", "sci-fi", "documentary", etc.
  'music',         // artists, albums, concerts, lyrics, music industry, genres
  'celebrity',     // celebrity news, drama, relationships, influencers, public figures
  'story',         // creative writing, fiction, personal narratives, anecdotes
  // ── Format / intent signals ──────────────────────────────────────────────────
  'opinion',       // editorial or hot-take with a strong personal stance
  'humour',        // memes, jokes, satire, lighthearted content
  'ask',           // direct question seeking opinions or advice from the community
  'discussion',    // open-ended debate — no single strong opinion pushed
];

// Deliberately excluded:
//   'entertainment' → too vague; movies-tv + music + celebrity replace it cleanly
//   'horror'        → genre tag on movies-tv/story, not a top-level category
//   'other'         → removed — forces the model to commit to a real category
//   'local'/'world-news' → replaced by news + locale:'regional'/'global'
//   'breaking'      → replaced by evergreen:false

export const SENTIMENTS = ['positive', 'negative', 'neutral', 'mixed'];

// NSFW is now a precise enum, not a boolean, so moderation can act on it:
//   'none'     = clean
//   'sexual'   = explicit sexual content
//   'violence' = graphic violence / gore
//   'language' = extreme profanity / hate speech
//   'other'    = other adult content that doesn't fit above
export const NSFW_TYPES = ['none', 'sexual', 'violence', 'language', 'other-adult'];

// Feed-building fields:
//   controversial: boolean           → ranking weight / warning badge
//   evergreen:     boolean           → false = breaking/time-sensitive
//   locale:        'global'|'regional' → geo-feed routing

const MAX_INPUT_CHARS   = 800;
const MAX_TAGS          = 5;
const INTER_REQUEST_MS  = 500;   // min gap between Groq calls — prevents burst 429s
const MAX_TOKENS        = 450;   // generous headroom; worst-case output ~250 tokens

// ── Groq client (lazy init) ───────────────────────────────────────────────────
let _client = null;
function getClient() {
  if (!_client) {
    if (!process.env.GROQ_API_KEY) return null;
    _client = new Groq({ apiKey: process.env.GROQ_API_KEY });
  }
  return _client;
}

// Extracts the first valid JSON object from a string.
// Handles cases where the model wraps output in ```json fences or adds preamble.
function extractJSON(str) {
  // Fast path — already clean JSON
  const trimmed = str.trim();
  if (trimmed.startsWith('{')) return trimmed;
  // Strip markdown fences
  const fenced = trimmed.match(/```(?:json)?\s*([\s\S]*?)```/);
  if (fenced) return fenced[1].trim();
  // Grab first { ... } block
  const start = str.indexOf('{');
  const end   = str.lastIndexOf('}');
  if (start !== -1 && end > start) return str.slice(start, end + 1);
  return null;
}

// ── Core categorisation ───────────────────────────────────────────────────────
/**
 * @param {{ title?: string, content?: string, question?: string, description?: string }} item
 * @returns {Promise<{
 *   category:      string,
 *   tags:          string[],
 *   sentiment:     'positive'|'negative'|'neutral'|'mixed',
 *   nsfw:          'none'|'sexual'|'violence'|'language'|'other-adult',
 *   controversial: boolean,
 *   evergreen:     boolean,
 *   locale:        'global'|'regional',
 * } | null>}
 */
export async function autoCategrise(item) {
  const client = getClient();
  if (!client) return null;

  const title   = (item.title   || item.question    || '').trim();
  const content = (item.content || item.description || '').trim();
  if (!title && !content) return null;

  const text = [title, content].filter(Boolean).join('\n').slice(0, MAX_INPUT_CHARS);

  try {
    const response = await client.chat.completions.create({
      model:       'openai/gpt-oss-20b',
      max_tokens:  MAX_TOKENS,
      temperature: 0,
      // No response_format: json_object — it fails validation when the prompt
      // has many enum constraints. Free-form generation + extractor is more reliable.
      messages: [
        {
          role:    'system',
          content: 'You are a content classifier. Reply with a single JSON object and nothing else — no markdown, no explanation.',
        },
        {
          role: 'user',
          content: `Classify this post for a social feed. Output one JSON object with these exact keys:

category   (string)  — pick ONE: politics, news, technology, science, finance, health, sports, environment, education, crypto, gaming, movies-tv, music, celebrity, story, opinion, humour, ask, discussion
tags       (array)   — 2-5 lowercase hyphenated keywords, specific not generic (e.g. "taylor-swift" not "music")
sentiment  (string)  — positive | negative | neutral | mixed
nsfw       (string)  — none | sexual | violence | language | other-adult
controversial (bool) — true if topic sparks strong political/social disagreement
evergreen  (bool)    — false if breaking/time-sensitive, true if relevant for weeks
locale     (string)  — global | regional

Post: """
${text}
"""`,
        },
      ],
    });

    const raw = response.choices[0]?.message?.content?.trim();
    if (!raw) return null;

    // Robustly extract JSON — handles rare cases where the model wraps in markdown
    const jsonStr = extractJSON(raw);
    if (!jsonStr) return null;
    const parsed = JSON.parse(jsonStr);

    // Validate every field — never trust LLM output blindly
    const category      = CATEGORIES.includes(parsed.category)  ? parsed.category  : 'discussion';
    const sentiment     = SENTIMENTS.includes(parsed.sentiment)  ? parsed.sentiment : 'neutral';
    const nsfw          = NSFW_TYPES.includes(parsed.nsfw)       ? parsed.nsfw      : 'none';
    const locale        = ['global', 'regional'].includes(parsed.locale)                ? parsed.locale   : 'global';
    const controversial = Boolean(parsed.controversial);
    const evergreen     = parsed.evergreen !== false;
    const tags = Array.isArray(parsed.tags)
      ? parsed.tags
          .slice(0, MAX_TAGS)
          .map(t => String(t).toLowerCase().replace(/\s+/g, '-').replace(/[^a-z0-9-]/g, ''))
          .filter(t => t.length > 1)
      : [];

    return { category, tags, sentiment, nsfw, controversial, evergreen, locale };

  } catch (err) {
    console.warn('[auto-categorise] Failed:', err.message);
    return null;
  }
}

// ── Retry queue ───────────────────────────────────────────────────────────────
// Strictly serial — one Groq call at a time. An inter-request delay prevents
// burst 429s when a backfill pushes hundreds of items in at once.
// Items in backoff sleep locally; the drainer never stalls on them.

const RETRY_DELAYS_MS  = [15_000, 45_000, 120_000]; // 15s, 45s, 2 min
const MAX_QUEUE_SIZE   = 500;
const MAX_ATTEMPTS     = 3;

/** @type {Array<{ id: string, type: string, item: object, attempts: number, nextRetryAt: number, onResult: Function }>} */
const _queue    = [];
let   _draining = false;
let   _lastCall = 0; // timestamp of last Groq call — enforces INTER_REQUEST_MS gap

// ── Re-entry guard ────────────────────────────────────────────────────────────
// Callers (POST /api/index, the new-poll/new-post WS handlers, Gun's maybeIndexNode)
// fire on EVERY republish of an item, not just the first. The client's republish
// loop therefore re-queued the same ids indefinitely, which burned the whole Groq
// daily token budget on work already done and kept re-broadcasting identical
// category writes into the Gun graph. Remember what has been handled and refuse
// duplicates: ids currently queued, and ids finished within COOLDOWN_MS.
const DONE_TTL_MS   = 24 * 60 * 60_000; // a successfully categorised id is settled
const FAILED_TTL_MS = 60 * 60_000;      // a give-up is retried in an hour, not instantly
const MAX_DONE_KEYS = 20_000;

/** id → expiry timestamp after which the id may be queued again. */
const _done = new Map();

function _isSuppressed(id) {
  const until = _done.get(id);
  if (until === undefined) return false;
  if (Date.now() > until) { _done.delete(id); return false; }
  return true;
}

function _markDone(id, ttlMs = DONE_TTL_MS) {
  if (_done.size >= MAX_DONE_KEYS) {
    // Map preserves insertion order — drop the oldest tenth in one pass.
    let drop = Math.ceil(MAX_DONE_KEYS / 10);
    for (const k of _done.keys()) { _done.delete(k); if (--drop <= 0) break; }
  }
  _done.set(id, Date.now() + ttlMs);
}

/**
 * Add a post/poll to the categorisation queue. Non-blocking.
 * Safe to call in a tight loop — the drainer processes one at a time, and
 * repeat calls for an id already queued or recently done are ignored.
 */
export function queueForCategorisation(id, type, item, onResult) {
  if (!process.env.GROQ_API_KEY) return;
  if (!id) return;
  if (item && (item.videoCID || item.videoThumbnailCID)) return; // videos are labelled by video-ai.js (Gemini)
  if (_isSuppressed(id)) return;
  if (_queue.some(e => e.id === id)) return;
  if (_queue.length >= MAX_QUEUE_SIZE) {
    console.warn('[auto-categorise] Queue full — dropping:', id);
    return;
  }
  _queue.push({ id, type, item, attempts: 0, nextRetryAt: 0, onResult });
  // Kick the drainer — if already running, this is a no-op
  _drainQueue();
}

/**
 * Suppress an id without queueing it — used by callers that already know the
 * item carries a category, so a later republish can't schedule a pointless call.
 */
export function markAlreadyCategorised(id) {
  if (id) _markDone(id);
}

async function _drainQueue() {
  if (_draining) return; // already running — new item will be picked up in current loop
  _draining = true;

  while (_queue.length > 0) {
    const now = Date.now();

    // Find oldest item that is ready (not in backoff)
    const idx = _queue.findIndex(e => e.nextRetryAt <= now);

    if (idx === -1) {
      // All items are in backoff — sleep until the nearest one wakes up
      const soonest = Math.min(..._queue.map(e => e.nextRetryAt));
      await new Promise(r => setTimeout(r, Math.max(soonest - Date.now(), 100)));
      continue;
    }

    // Enforce minimum gap between Groq calls
    const sinceLastCall = Date.now() - _lastCall;
    if (sinceLastCall < INTER_REQUEST_MS) {
      await new Promise(r => setTimeout(r, INTER_REQUEST_MS - sinceLastCall));
    }

    const entry = _queue[idx];
    _lastCall   = Date.now();
    const result = await autoCategrise(entry.item);

    if (result) {
      _queue.splice(idx, 1);
      _markDone(entry.id, DONE_TTL_MS);
      try { entry.onResult(result); } catch { /* ignore callback errors */ }
    } else {
      entry.attempts++;
      if (entry.attempts >= MAX_ATTEMPTS) {
        console.warn(`[auto-categorise] Giving up on ${entry.id} after ${MAX_ATTEMPTS} attempts`);
        _queue.splice(idx, 1);
        _markDone(entry.id, FAILED_TTL_MS);
      } else {
        entry.nextRetryAt = Date.now() + RETRY_DELAYS_MS[entry.attempts - 1];
        console.info(`[auto-categorise] Will retry ${entry.id} in ${RETRY_DELAYS_MS[entry.attempts - 1] / 1000}s (attempt ${entry.attempts}/${MAX_ATTEMPTS})`);
      }
    }
  }

  _draining = false;
}

// ── Queue stats ───────────────────────────────────────────────────────────────
export function getCategorisationQueueStats() {
  return {
    queued:     _queue.length,
    maxQueue:   MAX_QUEUE_SIZE,
    suppressed: _done.size,
    apiReady:   Boolean(process.env.GROQ_API_KEY),
  };
}