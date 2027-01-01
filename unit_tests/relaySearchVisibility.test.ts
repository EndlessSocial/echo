import { beforeEach, expect, it, vi } from 'vitest';

const queryMySQL = vi.hoisted(() => vi.fn());
vi.mock('../relay-server/db.js', () => ({ db: {}, queryMySQL }));
vi.mock('../relay-server/auto-categorise.js', () => ({ queueForCategorisation: vi.fn() }));
vi.mock('../relay-server/video-ai.js', () => ({ queueVideoAnalysis: vi.fn() }));
// @ts-expect-error plain JS module
import { recordForIndexing, searchContent } from '../relay-server/search.js';

beforeEach(() => queryMySQL.mockReset());

it.each(['echo', 'ab'])('leaves moderator-removed items out of results and the total for "%s"', async (query) => {
  queryMySQL.mockResolvedValue([]);
  await searchContent(query, { type: 'post' });
  expect(queryMySQL).toHaveBeenCalledTimes(2);
  for (const [sql, params] of queryMySQL.mock.calls) {
    expect(sql).toContain("mod_status != 'removed'");
    expect((sql.match(/\?/g) ?? []).length).toBe(params.length);
  }
});

it('indexes public records but not private or encrypted ones', async () => {
  const stored = (extra: object) => queryMySQL.mockResolvedValueOnce([{ data: JSON.stringify({ title: 'T', communityId: 'c', ...extra }) }]);
  const read = () => recordForIndexing('post', { id: 'post-1' }, { retryMs: [0] });
  stored({});
  expect(await read()).toMatchObject({ id: 'post-1', title: 'T', communitySlug: 'c' });
  for (const flag of [true, 'true', 1]) {
    stored({ isPrivate: flag });
    expect(await read()).toBeNull();
    stored({ isEncrypted: flag });
    expect(await read()).toBeNull();
  }
  stored({ isPrivate: false, isEncrypted: 'false' });
  expect(await read()).not.toBeNull();
});
