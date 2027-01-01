import { describe, expect, it } from 'vitest';
import { appDraft, sharedPollDraft } from '../src/utils/sharedDraft';

describe('sharedPollDraft', () => {
  it('uses the shared title as the question and keeps text and link as context', () => {
    expect(sharedPollDraft({ title: 'Council votes on bike lanes', text: 'Local paper coverage', url: 'https://news.example/lanes' }))
      .toEqual({ question: 'Council votes on bike lanes', description: 'Local paper coverage\n\nhttps://news.example/lanes' });
  });
  it('pulls a link out of the text when the app sends no url', () => {
    expect(sharedPollDraft({ text: 'Is this the best ramen? https://ramen.example/top10' }))
      .toEqual({ question: 'Is this the best ramen?', description: 'https://ramen.example/top10' });
  });
  it('falls back to the link itself and clips long text', () => {
    expect(sharedPollDraft({ url: 'https://a.example/x' })?.question).toBe('https://a.example/x');
    expect(sharedPollDraft({ text: 'x'.repeat(400) })!.question.length).toBe(200);
  });
  it('ignores empty shares and handles repeated query params', () => {
    expect(sharedPollDraft({})).toBeNull();
    expect(sharedPollDraft({ title: ['  Hello  '] })?.question).toBe('Hello');
  });
});

describe('appDraft', () => {
  const link = (draft: unknown) => `#echo-draft=${Buffer.from(JSON.stringify(draft)).toString('base64url')}`;

  it('reads poll and post drafts, including non-ASCII text', () => {
    expect(appDraft(link({ kind: 'poll', title: 'Café ☕?', body: 'Why', options: ['Oui', '', ' Non '] })))
      .toEqual({ kind: 'poll', title: 'Café ☕?', body: 'Why', options: ['Oui', 'Non'] });
    expect(appDraft(link({ kind: 'post', title: 'Hi', body: 'a\n\nb', options: ['x'] })))
      .toEqual({ kind: 'post', title: 'Hi', body: 'a\n\nb', options: [] });
  });
  it('applies the editor limits', () => {
    const draft = appDraft(link({ kind: 'poll', title: 'x'.repeat(999), body: '', options: Array(20).fill('y'.repeat(200)) }))!;
    expect([draft.title.length, draft.options.length, draft.options[0].length]).toEqual([200, 10, 100]);
  });
  it('ignores anything else', () => {
    for (const hash of ['', '#comments', '#echo-draft=', '#echo-draft=%%%', '#echo-draft=bm90anNvbg', link(null), link({ kind: 'room' }), link({ kind: 'poll', title: 5 })]) {
      expect(appDraft(hash)).toBeNull();
    }
  });
});
