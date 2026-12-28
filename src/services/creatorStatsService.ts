// src/services/creatorStatsService.ts
// An author's posts and polls with relay-counted views.
import { fetchPostsPage, fetchPollsPage, fetchViewCounts, type PostsOptions } from './relayFeedService';
import { GUN_NAMESPACE } from './gunService';

export interface CreatorItem {
  id: string;
  type: 'post' | 'poll';
  title: string;
  createdAt: number;
  views: number;
}

export interface CreatorContent {
  items: CreatorItem[];
  /** True when older content exists beyond what was scanned. */
  partial: boolean;
}

const MAX_PAGES = 10;
const dataVersion = GUN_NAMESPACE as PostsOptions['dataVersion'];

export class CreatorStatsService {
  /**
   * The relay feeds have no author filter, so page through them and keep this
   * author's entries. `known` adds content only this device holds so far.
   */
  static async loadContent(authorId: string, known: CreatorItem[]): Promise<CreatorContent> {
    const found = new Map(known.map((i) => [i.id, i]));
    let partial = false;

    const scan = async (
      page: (before?: number) => Promise<{ rows: Array<Omit<CreatorItem, 'views'> & { authorId: string }>; hasMore: boolean }>,
    ) => {
      let before: number | undefined;
      for (let n = 0; n < MAX_PAGES; n++) {
        const { rows, hasMore } = await page(before);
        for (const { authorId: owner, ...row } of rows) {
          if (owner === authorId) found.set(row.id, { ...row, views: found.get(row.id)?.views ?? 0 });
        }
        if (!hasMore || rows.length === 0) return;
        before = rows[rows.length - 1].createdAt;
      }
      partial = true;
    };

    await Promise.all([
      scan(async (before) => {
        const { posts, hasMore } = await fetchPostsPage({ before, limit: 50, dataVersion });
        return { rows: posts.map((p) => ({ id: p.id, type: 'post' as const, title: p.title, createdAt: p.createdAt, authorId: p.authorId })), hasMore };
      }),
      scan(async (before) => {
        const { polls, hasMore } = await fetchPollsPage({ before, limit: 50, dataVersion });
        return { rows: polls.map((p) => ({ id: p.id, type: 'poll' as const, title: p.question, createdAt: p.createdAt, authorId: p.authorId })), hasMore };
      }),
    ]);

    const counts = await fetchViewCounts([...found.keys()]);
    const items = [...found.values()]
      .map((i) => ({ ...i, views: counts[i.id]?.viewCount ?? i.views }))
      .sort((a, b) => b.views - a.views || b.createdAt - a.createdAt);
    return { items, partial };
  }
}
