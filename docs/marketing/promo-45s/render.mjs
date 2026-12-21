// Renders promo.html frame by frame and pipes JPEG frames into ffmpeg.
// usage: node render.mjs [out.mp4] [--captions=0] [--fps=30] [--from=0] [--to=45] [--stills=1,6.8,...]
import { createRequire } from 'node:module';
const { chromium } = createRequire(import.meta.url)('playwright');
import { spawn } from 'node:child_process';
import path from 'node:path';
import fs from 'node:fs';
const args = Object.fromEntries(process.argv.slice(2).filter(a => a.startsWith('--')).map(a => a.slice(2).split('=')));
const out = process.argv.slice(2).find(a => !a.startsWith('--')) || 'out/echo-45s-silent.mp4';
const fps = +(args.fps || 30), from = +(args.from || 0), to = +(args.to || 45);
const here = path.dirname(new URL(import.meta.url).pathname);
const url = 'file://' + path.join(here, 'promo.html') + (args.captions === '0' ? '?captions=0' : '');
const browser = await chromium.launch();
const page = await browser.newPage({ viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1 });
page.on('pageerror', e => console.error('PAGE ERROR', e.message));
await page.goto(url); await page.waitForFunction(() => window.__ready);
fs.mkdirSync(path.dirname(path.resolve(out)), { recursive: true });
if (args.stills) {
  for (const s of args.stills.split(',')) { await page.evaluate(t => render(t), +s); await page.screenshot({ path: path.join(path.dirname(out), `still-${s}.jpg`), type: 'jpeg', quality: 85 }); }
  await browser.close(); process.exit(0);
}
const ff = spawn('ffmpeg', ['-y', '-loglevel', 'error', '-f', 'image2pipe', '-framerate', String(fps), '-c:v', 'mjpeg', '-i', '-',
  '-c:v', 'libx264', '-preset', 'medium', '-crf', '18', '-pix_fmt', 'yuv420p', '-movflags', '+faststart', out], { stdio: ['pipe', 'inherit', 'inherit'] });
const n = Math.round((to - from) * fps); const t0 = Date.now();
for (let i = 0; i < n; i++) {
  const t = from + i / fps;
  await page.evaluate(t => render(t), t);
  const buf = await page.screenshot({ type: 'jpeg', quality: 92 });
  if (!ff.stdin.write(buf)) await new Promise(r => ff.stdin.once('drain', r));
  if (i % 150 === 0) console.log(`frame ${i}/${n}  ${((Date.now() - t0) / 1000).toFixed(0)}s`);
}
ff.stdin.end(); await new Promise(r => ff.on('close', r)); await browser.close();
console.log('wrote', out);
