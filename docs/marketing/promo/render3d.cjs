// Renders promo3d.html (Three.js) to an MP4 with no audio.
//   npm install                       (once, pulls three.js)
//   node render3d.cjs                 -> echo-promo-3d.mp4
//   node render3d.cjs --stills 2,11   -> PNG stills at those seconds
//   node render3d.cjs --workers 4     -> split frames across parallel browsers (WebGL here is software-rendered)
const { chromium } = require('playwright');
const { spawn } = require('child_process');
const http = require('http');
const fs = require('fs');
const path = require('path');

const FPS = 30;
const args = process.argv.slice(2);
const arg = (k, d) => (args.includes(k) ? args[args.indexOf(k) + 1] : d);
const stills = arg('--stills', null);
const workers = Number(arg('--workers', 1));
const out = arg('--out', path.join(__dirname, 'echo-promo-3d.mp4'));
const TYPES = { '.html': 'text/html', '.js': 'text/javascript', '.json': 'application/json' };

function serve() {
  const srv = http.createServer((req, res) => {
    const p = path.join(__dirname, decodeURIComponent(req.url.split('?')[0]));
    if (!p.startsWith(__dirname) || !fs.existsSync(p) || fs.statSync(p).isDirectory()) { res.writeHead(404); return res.end(); }
    res.writeHead(200, { 'Content-Type': TYPES[path.extname(p)] || 'application/octet-stream' });
    fs.createReadStream(p).pipe(res);
  });
  return new Promise(r => srv.listen(0, '127.0.0.1', () => r(srv)));
}

async function openPage(port) {
  const browser = await chromium.launch({ args: ['--use-angle=swiftshader', '--enable-unsafe-swiftshader', '--ignore-gpu-blocklist'] });
  const page = await browser.newPage({ viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1 });
  page.on('pageerror', e => console.error('page error:', e.message));
  await page.goto(`http://127.0.0.1:${port}/promo3d.html?render=1`);
  await page.waitForFunction(() => window.ready);
  await page.evaluate(() => window.ready);
  return { browser, page };
}

async function renderRange(port, from, to, dir) {
  const { browser, page } = await openPage(port);
  for (let i = from; i < to; i++) {
    await page.evaluate(t => window.render(t), i / FPS);
    await page.screenshot({ path: path.join(dir, `f${String(i).padStart(5, '0')}.jpg`), type: 'jpeg', quality: 95 });
    if (i % 30 === 0) process.stderr.write(`frame ${i}\n`);
  }
  await browser.close();
}

(async () => {
  const srv = await serve();
  const port = srv.address().port;
  if (stills) {
    const { browser, page } = await openPage(port);
    for (const s of stills.split(',').map(Number)) {
      const t0 = Date.now();
      await page.evaluate(t => window.render(t), s);
      const file = path.join(process.env.STILL_DIR || __dirname, `still3d-${String(s).replace('.', '_')}.png`);
      await page.screenshot({ path: file });
      console.log(file, `${Date.now() - t0}ms`);
    }
    await browser.close(); srv.close(); return;
  }
  const duration = await (async () => { const { browser, page } = await openPage(port); const d = await page.evaluate(() => window.DURATION); await browser.close(); return d; })();
  const total = Math.round(duration * FPS);
  const dir = fs.mkdtempSync(path.join(require('os').tmpdir(), 'echo3d-'));
  const per = Math.ceil(total / workers);
  await Promise.all(Array.from({ length: workers }, (_, w) => renderRange(port, w * per, Math.min(total, (w + 1) * per), dir)));
  srv.close();
  await new Promise((res, rej) => {
    const ff = spawn('ffmpeg', ['-y', '-v', 'error', '-framerate', String(FPS), '-i', path.join(dir, 'f%05d.jpg'),
      '-c:v', 'libx264', '-preset', 'slow', '-crf', '17', '-pix_fmt', 'yuv420p', '-movflags', '+faststart', out], { stdio: 'inherit' });
    ff.on('close', code => (code ? rej(new Error('ffmpeg ' + code)) : res()));
  });
  fs.rmSync(dir, { recursive: true });
  console.log('wrote', out);
})();
