/**
 * Turn what another app shared into Echo (manifest share_target: title, text,
 * url) into a starting poll. Share sheets are inconsistent: the page title may
 * be the only useful line, and the link often arrives inside `text`.
 */
const MAX_QUESTION = 200;
const MAX_DESCRIPTION = 500;
const URL_RE = /https?:\/\/\S+/g;

const clip = (s: string, n: number) => (s.length > n ? `${s.slice(0, n - 1).trimEnd()}…` : s);
const str = (v: unknown) => (typeof v === 'string' ? v : Array.isArray(v) && typeof v[0] === 'string' ? v[0] : '').trim();

export function sharedPollDraft(query: Record<string, unknown>): { question: string; description: string } | null {
  const title = str(query.title);
  const text = str(query.text);
  let url = str(query.url);
  if (!title && !text && !url) return null;

  const urlsInText = text.match(URL_RE) ?? [];
  if (!url) url = urlsInText[0] ?? '';
  const plainText = text.replace(URL_RE, '').replace(/\s+/g, ' ').trim();

  const question = clip(title || plainText || url, MAX_QUESTION);
  const context = [title && plainText && plainText !== title ? plainText : '', url && !question.includes(url) ? url : '']
    .filter(Boolean).join('\n\n');
  return { question, description: clip(context, MAX_DESCRIPTION) };
}

export interface AppDraft { kind: 'poll' | 'post'; title: string; body: string; options: string[] }

const APP_DRAFT = /^#echo-draft=([A-Za-z0-9_-]{1,80000})$/;

/**
 * Draft handed over by the Android app (DraftEditor.kt) as base64url JSON. It travels in the
 * URL fragment because browsers never send that part to a server.
 */
export function appDraft(hash: string): AppDraft | null {
  const encoded = APP_DRAFT.exec(hash)?.[1];
  if (!encoded) return null;
  try {
    const binary = atob(encoded.replace(/-/g, '+').replace(/_/g, '/'));
    const raw = JSON.parse(new TextDecoder().decode(Uint8Array.from(binary, (c) => c.charCodeAt(0))));
    if (raw?.kind !== 'poll' && raw?.kind !== 'post') return null;
    const poll = raw.kind === 'poll';
    const title = str(raw.title).slice(0, poll ? MAX_QUESTION : 300);
    const body = str(raw.body).slice(0, poll ? MAX_DESCRIPTION : 10_000);
    const options = poll && Array.isArray(raw.options)
      ? raw.options.map(str).filter(Boolean).slice(0, 10).map((o: string) => o.slice(0, 100))
      : [];
    return title || body || options.length ? { kind: raw.kind, title, body, options } : null;
  } catch {
    return null;
  }
}
