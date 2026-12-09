// Renders promo.html to an MP4 (no audio) by stepping render(t) frame by frame.
//   node render.cjs                 -> echo-promo.mp4
//   node render.cjs --stills 1,8,15 -> PNG stills at those seconds (for checking)
const { chromium } = require('playwright');
const { spawn } = require('child_process');
const path = require('path');

const FPS = 30;
const args = process.argv.slice(2);
const stillsArg = args.includes('--stills') ? args[args.indexOf('--stills') + 1] : null;
const out = args.includes('--out') ? args[args.indexOf('--out') + 1] : path.join(__dirname, 'echo-promo.mp4');

(async () => {
  const browser = await chromium.launch();
  const page = await browser.newPage({ viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1 });
  await page.goto('file://' + path.join(__dirname, 'promo.html') + '?render=1');
  await page.evaluate(() => document.fonts.ready);
  await page.evaluate(async () => {
    for (const f of ['800 20px "Inter Display"', '900 20px "Inter Display"', '500 20px "Inter Display"', '700 20px "JetBrains Mono"', '500 20px "JetBrains Mono"']) await document.fonts.load(f);
  });
  const canvas = await page.$('#c');

  if (stillsArg) {
    for (const s of stillsArg.split(',').map(Number)) {
      await page.evaluate(t => window.render(t), s);
      const file = path.join(process.env.STILL_DIR || __dirname, `still-${String(s).replace('.', '_')}.png`);
      await canvas.screenshot({ path: file });
      console.log(file);
    }
    await browser.close();
    return;
  }

  const duration = await page.evaluate(() => window.DURATION);
  const ff = spawn('ffmpeg', ['-y', '-f', 'image2pipe', '-framerate', String(FPS), '-c:v', 'png', '-i', '-',
    '-c:v', 'libx264', '-preset', 'slow', '-crf', '18', '-pix_fmt', 'yuv420p', '-movflags', '+faststart', out],
    { stdio: ['pipe', 'inherit', 'inherit'] });
  const total = Math.round(duration * FPS);
  for (let i = 0; i < total; i++) {
    try { await page.evaluate(t => window.render(t), i / FPS); }
    catch (e) { ff.kill(); await browser.close(); console.error(`render failed at frame ${i}:`, e.message); process.exit(1); }
    const buf = await canvas.screenshot({ type: 'png' });
    if (!ff.stdin.write(buf)) await new Promise(r => ff.stdin.once('drain', r));
    if (i % 60 === 0) process.stderr.write(`frame ${i}/${total}\n`);
  }
  ff.stdin.end();
  await new Promise(r => ff.on('close', r));
  await browser.close();
  console.log('wrote', out);
})();
