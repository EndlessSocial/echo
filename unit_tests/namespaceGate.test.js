import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { createNamespaceGate } from '../gun-relay/namespace-gate.js';

const ID = 'poll-1798478186412-abc';
const record = { id: ID, dataVersion: 'v5', question: 'q' };
const optionsLink = { options: { '#': `v5/polls/${ID}/options` } };

describe('relay namespace gate', () => {
  beforeEach(() => { vi.spyOn(console, 'warn').mockImplementation(() => {}); });
  afterEach(() => { vi.restoreAllMocks(); });

  it.each([`v5/polls/${ID}`, `v5/communities/c-x/polls/${ID}`])(
    'admits the options link sent right behind a new poll, before its row exists (%s)', async (soul) => {
      const gate = createNamespaceGate(async () => null);
      expect(await Promise.all([gate(soul, record), gate(soul, optionsLink)])).toEqual([true, true]);
    });

  it('still rejects untagged writes to unknown records, and pre-cutover records', async () => {
    const gate = createNamespaceGate(async () => null);
    expect(await gate(`v5/polls/${ID}`, optionsLink)).toBe(false);
    const old = 'v5/polls/poll-1700000000000-abc';
    expect(await gate(old, { id: 'poll-1700000000000-abc', dataVersion: 'v5' })).toBe(false);
    expect(await gate(old, optionsLink)).toBe(false);
  });

  it('admits untagged updates to a stored record', async () => {
    const gate = createNamespaceGate(async () => record);
    expect(await gate(`v5/polls/${ID}`, { totalVotes: 1 })).toBe(true);
  });

  it('forgets the oldest admission past the cap', async () => {
    const gate = createNamespaceGate(async () => null, { cap: 1 });
    await gate('v5/polls/poll-a', { dataVersion: 'v5' });
    await gate('v5/polls/poll-b', { dataVersion: 'v5' });
    expect(await gate('v5/polls/poll-a', optionsLink)).toBe(false);
    expect(await gate('v5/polls/poll-b', optionsLink)).toBe(true);
  });
});
