/** Stable per-option accent colours, by option index. */
export const OPTION_ACCENTS = ['#3b9eff', '#f5b13d', '#9aa4b2', '#2fd27a', '#b07cff', '#ff6b8a', '#2fd5d0', '#ff8f4a'];
export function optionAccent(index: number): string {
  return OPTION_ACCENTS[index % OPTION_ACCENTS.length];
}
