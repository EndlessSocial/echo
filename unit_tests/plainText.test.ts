import { describe, it, expect } from 'vitest';
import { plainText } from '@/utils/plainText';

describe('plainText', () => {
  it('strips simple formatting tags', () => {
    expect(plainText('<b>Co</b>')).toBe('Co');
    expect(plainText('Is <i>this</i> <strong>ok</strong>?')).toBe('Is this ok?');
  });

  it('strips tags with attributes and self-closing tags', () => {
    expect(plainText('<a href="https://x.test" onclick="evil()">link</a>')).toBe('link');
    expect(plainText('one<br/>two')).toBe('onetwo');
    expect(plainText('<img src=x onerror=alert(1)>pic')).toBe('pic');
  });

  it('removes script and style blocks with their content', () => {
    expect(plainText('Hi<script>alert(1)</script> there')).toBe('Hi there');
    expect(plainText('<style>p{}</style>Text')).toBe('Text');
  });

  it('removes HTML comments', () => {
    expect(plainText('a<!-- hidden -->b')).toBe('ab');
  });

  it('decodes entities and strips encoded tags', () => {
    expect(plainText('Tom &amp; Jerry')).toBe('Tom & Jerry');
    expect(plainText('&lt;b&gt;Co&lt;/b&gt;')).toBe('Co');
    expect(plainText('caf&#233; &#x2713;')).toBe('café ✓');
  });

  it('keeps text that only looks like comparison operators', () => {
    expect(plainText('a < b')).toBe('a < b');
    expect(plainText('I <3 polls')).toBe('I <3 polls');
    expect(plainText('5 > 3')).toBe('5 > 3');
  });

  it('leaves plain text untouched and handles empty values', () => {
    expect(plainText('Plain question?')).toBe('Plain question?');
    expect(plainText('')).toBe('');
    expect(plainText(null)).toBe('');
    expect(plainText(undefined)).toBe('');
    expect(plainText(42)).toBe('42');
  });

  it('never returns markup', () => {
    const out = plainText('<div><p class="x">Nested <em>deep</em></p></div>');
    expect(out).toBe('Nested deep');
    expect(out).not.toMatch(/<[a-z/]/i);
  });
});
