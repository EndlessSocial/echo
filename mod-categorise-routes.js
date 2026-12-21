/**
 * mod-categorise-routes.js
 *
 * Three new admin endpoints used by the Categories page in mod.html.
 * Add these inside the registerRoutes() function in moderation-middleware.js
 * on the VPS, alongside the existing /admin/mod/* routes.
 *
 * HOW TO APPLY — run on VPS:
 *   bash apply-mod-categorise.sh
 *
 * Endpoints added:
 *   GET  /admin/categorisation-stats      — bar chart data + queue depth
 *   GET  /admin/mod/categorise-list       — paginated list for the category tabs
 *   POST /admin/mod/categorise            — admin override for a single item
 *   POST /admin/mod/requeue-uncategorised — push uncategorised posts back into queue
 */

// ─── Paste these inside registerRoutes(app, requireSecret) ───────────────────
// Find the closing brace of registerRoutes and add before it.
//
// The pattern to search for in moderation-middleware.js:
//   // end of registerRoutes
// or the last app.get/app.post block before the closing }
//
// These routes use the same `db` and `gun` variables already in scope
// and the same `requireSecret` helper already passed in.

export function registerCategoriseRoutes(app, requireSecret, db, gun) {

  // ── GET /admin/categorisation-stats ────────────────────────────────────────
  // Returns:
  //   { queue: { queued, maxQueue, apiReady },
  //     categories: [{ category, count }],
  //     counts: { uncategorised, nsfw } }
  app.get('/admin/categorisation-stats', async (req, res) => {
    if (!requireSecret(req, res, 'ADMIN_SECRET')) return;

    try {
      // Import the queue stats from auto-categorise.js
      // (dynamic import so this file can be required before auto-categorise loads)
      let queueStats = { queued: 0, maxQueue: 500, apiReady: false };
      try {
        const { getCategorisationQueueStats } = await import('./auto-categorise.js');
        queueStats = getCategorisationQueueStats();
      } catch { /* auto-categorise.js not yet loaded */ }

      if (!db) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ queue: queueStats, categories: [], counts: { uncategorised: 0, nsfw: 0 } }));
        return;
      }

      // Category breakdown
      const [catRows] = await db.execute(`
        SELECT category, COUNT(*) as count
        FROM search_index
        WHERE category IS NOT NULL
        GROUP BY category
        ORDER BY count DESC
      `);

      // Uncategorised count
      const [[{ uncategorised }]] = await db.execute(`
        SELECT COUNT(*) as uncategorised
        FROM search_index
        WHERE category IS NULL OR category = ''
      `);

      // NSFW count
      const [[{ nsfw }]] = await db.execute(`
        SELECT COUNT(*) as nsfw
        FROM search_index
        WHERE nsfw = 1
      `);

      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({
        queue:      queueStats,
        categories: catRows,
        counts:     { uncategorised, nsfw },
      }));
    } catch (err) {
      console.error('[mod-categorise] stats error:', err.message);
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: err.message }));
    }
  });


  // ── GET /admin/mod/categorise-list ─────────────────────────────────────────
  // Query params:
  //   tab:      'uncategorised' | 'nsfw' | 'all'
  //   category: optional filter
  //   type:     'post' | 'poll' | '' (all)
  //   limit:    default 50
  //   offset:   default 0
  // Returns: { items: [...], total: number }
  app.get('/admin/mod/categorise-list', async (req, res) => {
    if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
    if (!db) { res.writeHead(503); res.end(JSON.stringify({ error: 'DB unavailable' })); return; }

    try {
      const tab      = req.query.tab      || 'uncategorised';
      const category = req.query.category || '';
      const type     = req.query.type     || '';
      const limit    = Math.min(parseInt(req.query.limit  || '50', 10), 200);
      const offset   = parseInt(req.query.offset || '0', 10);

      // Build WHERE clause
      const conditions = [];
      const params     = [];

      if (tab === 'uncategorised') {
        conditions.push('(category IS NULL OR category = \'\')');
      } else if (tab === 'nsfw') {
        conditions.push('nsfw = 1');
      }
      // tab === 'all' → no category condition (but still respect filters below)

      if (category) {
        conditions.push('category = ?');
        params.push(category);
      }
      if (type) {
        conditions.push('type = ?');
        params.push(type);
      }

      const where = conditions.length ? `WHERE ${conditions.join(' AND ')}` : '';

      // Count query
      const [[{ total }]] = await db.execute(
        `SELECT COUNT(*) as total FROM search_index ${where}`,
        params
      );

      // Data query
      const [rows] = await db.execute(
        `SELECT id, type, title, content, category, tags, sentiment, nsfw, created_at
         FROM search_index
         ${where}
         ORDER BY created_at DESC
         LIMIT ? OFFSET ?`,
        [...params, limit, offset]
      );

      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ items: rows, total }));
    } catch (err) {
      console.error('[mod-categorise] list error:', err.message);
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: err.message }));
    }
  });


  // ── POST /admin/mod/categorise ─────────────────────────────────────────────
  // Body: { itemId, category, tags: string[], nsfw: boolean, reviewedBy }
  // Writes override to MySQL + Gun
  app.post('/admin/mod/categorise', async (req, res) => {
    if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
    if (!db) { res.writeHead(503); res.end(JSON.stringify({ error: 'DB unavailable' })); return; }

    try {
      const { itemId, category, tags = [], nsfw = false, reviewedBy = 'admin' } = req.body || {};

      if (!itemId || !category) {
        res.writeHead(400, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: 'itemId and category are required' }));
        return;
      }

      const VALID_CATEGORIES = [
        'politics', 'technology', 'science', 'finance', 'health', 'sports',
        'entertainment', 'environment', 'education', 'world-news', 'local',
        'opinion', 'humour', 'crypto', 'gaming', 'other',
      ];

      if (!VALID_CATEGORIES.includes(category)) {
        res.writeHead(400, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: `Invalid category: ${category}` }));
        return;
      }

      const tagStr = Array.isArray(tags) ? tags.slice(0, 5).join(',') : '';

      // Update MySQL
      await db.execute(
        `UPDATE search_index
         SET category = ?, tags = ?, nsfw = ?, updated_at = NOW()
         WHERE id = ?`,
        [category, tagStr, nsfw ? 1 : 0, itemId]
      );

      // Write back to Gun so all clients update reactively
      try {
        gun.get('v3').get('posts').get(itemId).put({
          category,
          tags:      tagStr,
          nsfw,
        });
      } catch (gunErr) {
        // Non-fatal — MySQL is the source of truth for mod overrides
        console.warn('[mod-categorise] Gun write failed:', gunErr.message);
      }

      console.info(`[mod-categorise] Override: ${itemId} → ${category} by ${reviewedBy}`);

      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, itemId, category, tags: tagStr, nsfw }));
    } catch (err) {
      console.error('[mod-categorise] override error:', err.message);
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: err.message }));
    }
  });


  // ── POST /admin/mod/requeue-uncategorised ──────────────────────────────────
  // Fetches posts with NULL category from search_index and pushes them into
  // the auto-categorise queue. Useful after adding ANTHROPIC_API_KEY for
  // the first time, or after the API was temporarily unavailable.
  // Body: { limit: 500 } (optional, default 500)
  app.post('/admin/mod/requeue-uncategorised', async (req, res) => {
    if (!requireSecret(req, res, 'ADMIN_SECRET')) return;
    if (!db) { res.writeHead(503); res.end(JSON.stringify({ error: 'DB unavailable' })); return; }

    try {
      const limit = Math.min(parseInt(req.body?.limit || '500', 10), 2000);

      const [rows] = await db.execute(
        `SELECT id, type, title, content FROM search_index
         WHERE (category IS NULL OR category = '')
         ORDER BY created_at DESC
         LIMIT ?`,
        [limit]
      );

      if (rows.length === 0) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ ok: true, queued: 0, message: 'Nothing to queue' }));
        return;
      }

      // Dynamic import to avoid circular deps
      const { queueForCategorisation } = await import('./auto-categorise.js');
      const { writeCategrisationResult } = await import('./relay-server-enhanced.js')
        .catch(() => ({ writeCategrisationResult: null }));

      let queued = 0;
      for (const row of rows) {
        queueForCategorisation(
          row.id,
          row.type || 'post',
          { title: row.title, content: row.content },
          (result) => {
            if (writeCategrisationResult) {
              writeCategrisationResult(row.id, result);
            } else {
              // Fallback: write directly if relay-server export not available
              db.execute(
                `UPDATE search_index SET category = ?, tags = ?, sentiment = ?, nsfw = ? WHERE id = ?`,
                [result.category, result.tags.join(','), result.sentiment, result.nsfw ? 1 : 0, row.id]
              ).catch(() => {});
            }
          }
        );
        queued++;
      }

      console.info(`[mod-categorise] Requeue: ${queued} uncategorised posts queued`);

      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: true, queued, message: `${queued} posts queued for categorisation` }));
    } catch (err) {
      console.error('[mod-categorise] requeue error:', err.message);
      res.writeHead(500, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ error: err.message }));
    }
  });

}