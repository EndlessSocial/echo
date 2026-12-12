/**
 * Display-side cleanup for user-written titles, questions and poll options.
 *
 * Some content on the network was written with HTML markup in it (e.g. `<b>Co</b>`).
 * Vue's `{{ }}` escapes it, so it showed up as literal tags. `plainText` turns it into
 * clean text for display. It never produces HTML: the result is still rendered with
 * `{{ }}` (never v-html), so this is about readability, not XSS protection.
 *
 * Only things that look like real tags are removed (`<` followed by a letter, `/` or `!`),
 * so text such as "a < b" or "x<3" is kept as written.
 */
const TAG_RE = /<\/?[a-zA-Z][^<>]*>|<!--[\s\S]*?-->/g;
const BLOCK_RE = /<(script|style)\b[^>]*>[\s\S]*?<\/\1\s*>/gi;

const NAMED_ENTITIES: Record<string, string> = {
  amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ', '#39': "'",
};

function decodeEntities(s: string): string {
  return s.replace(/&(#x[0-9a-f]+|#\d+|[a-z]+|#39);/gi, (m, code: string) => {
    const lower = code.toLowerCase();
    if (lower in NAMED_ENTITIES) return NAMED_ENTITIES[lower];
    if (lower.startsWith('#x')) {
      const n = parseInt(lower.slice(2), 16);
      return Number.isFinite(n) && n > 0 && n <= 0x10ffff ? String.fromCodePoint(n) : m;
    }
    if (lower.startsWith('#')) {
      const n = parseInt(lower.slice(1), 10);
      return Number.isFinite(n) && n > 0 && n <= 0x10ffff ? String.fromCodePoint(n) : m;
    }
    return m;
  });
}

function strip(s: string): string {
  return s.replace(BLOCK_RE, ' ').replace(TAG_RE, '');
}

export function plainText(value: unknown): string {
  if (value === null || value === undefined) return '';
  const raw = String(value);
  if (!raw.includes('<') && !raw.includes('&')) return raw;
  // Strip, decode (so `&lt;b&gt;` becomes `<b>`), then strip again.
  const cleaned = strip(decodeEntities(strip(raw)));
  return cleaned.replace(/[ \t ]+/g, ' ').trim();
}
