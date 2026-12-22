import { describe, it, expect } from 'vitest';
import { ModerationMiddleware } from '../gun-relay/moderation-middleware.js';

const PK = 'ab'.repeat(32);

describe('moderation blocklist', () => {
  const mod = new ModerationMiddleware(null);
  mod._blockedSouls.add('v5/posts/post-removed');
  mod._blockedPubkeys.add(PK);

  it('covers a banned key in every author field and profile namespace', async () => {
    for (const soul of [`users/${PK}`, `v5/users/${PK}`, `v5/users/${PK}/links`, PK]) {
      expect(mod.isBlockedNode(soul, {})).toBe(true);
      expect(await mod.checkWrite(soul, 'bio', 'x')).toBe(true);
    }
    for (const field of ['_pub', 'authorId', 'authorPubkey']) {
      expect(mod.isBlockedNode('v5/posts/post-1', { [field]: PK })).toBe(true);
      expect(await mod.checkWrite('v5/posts/post-1', field, PK)).toBe(true);
    }
    expect(mod.isBlockedNode('v5/posts/post-removed', { title: 'back' })).toBe(true);
  });

  it('leaves everyone else alone', async () => {
    const other = 'cd'.repeat(32);
    expect(mod.isBlockedNode(`v5/users/${other}`, { _pub: other, bio: PK })).toBe(false);
    expect(mod.isBlockedNode('v5/posts/post-1', null)).toBe(false);
    expect(await mod.checkWrite('v5/posts/post-1', 'title', 'hello')).toBe(false);
  });
});
