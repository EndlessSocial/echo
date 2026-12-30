import { execFileSync } from 'node:child_process';
import { readdir } from 'node:fs/promises';

import { mkdir, readFile, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import sharp from 'sharp';

const rootDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const publicDir = path.join(rootDir, 'public');
const resourcesDir = path.join(rootDir, 'resources');

function createIco(images) {
  const headerSize = 6;
  const entrySize = 16;
  let imageOffset = headerSize + entrySize * images.length;
  const header = Buffer.alloc(headerSize);
  header.writeUInt16LE(0, 0);
  header.writeUInt16LE(1, 2);
  header.writeUInt16LE(images.length, 4);

  const entries = images.map(({ size, data }) => {
    const entry = Buffer.alloc(entrySize);
    entry.writeUInt8(size === 256 ? 0 : size, 0);
    entry.writeUInt8(size === 256 ? 0 : size, 1);
    entry.writeUInt8(0, 2);
    entry.writeUInt8(0, 3);
    entry.writeUInt16LE(1, 4);
    entry.writeUInt16LE(32, 6);
    entry.writeUInt32LE(data.length, 8);
    entry.writeUInt32LE(imageOffset, 12);
    imageOffset += data.length;
    return entry;
  });

  return Buffer.concat([header, ...entries, ...images.map(({ data }) => data)]);
}

async function renderPng(svg, size, outputPath) {
  const png = await sharp(svg, { density: 72 })
    .resize(size, size, { kernel: 'nearest' })
    .png({ compressionLevel: 9, palette: true })
    .toBuffer();
  await writeFile(outputPath, png);
}

await mkdir(publicDir, { recursive: true });
await mkdir(resourcesDir, { recursive: true });

// BitMascot's waving pose. Keep each pixel aligned at favicon sizes.
const bit = `<g shape-rendering="crispEdges">
    <path fill="#3dff7a" d="M2 0h2v1h1v2h2V1h1V0h2v1h2v7h-1v2H9V9H8v1H4V9H3v1H1V8H0V3h1V1h1Z"/>
    <path fill="white" d="M2 1h2v2H2zM8 1h2v2H8z"/>
    <path fill="black" d="M2 2h1v1H2zM8 2h1v1H8zM3 6h1v1H3zM8 6h1v1H8zM4 7h4v1H4z"/>
    <path fill="#ff8fb3" d="M1 5h2v1H1zM9 5h2v1H9z"/>
    <path fill="#1f9e4b" d="M1 10h2v1H1zM9 10h2v1H9z"/>
    <path fill="#ffd84a" d="M11 0h1v1h-1z"/>
  </g>`;
const background = '#09110f';
function icon(grid, radius = 0, color = background) {
  const offset = (grid - 12) / 2;
  return Buffer.from(`<svg xmlns="http://www.w3.org/2000/svg" width="512" height="512" viewBox="0 0 ${grid} ${grid}">
  <title>Echo ? Green Bit</title>
  <rect width="${grid}" height="${grid}" rx="${radius}" fill="${color}"/>
  <g transform="translate(${offset} ${offset})">${bit}</g>
</svg>\n`);
}
const iconSvg = icon(16, 3.5);
const maskableSvg = icon(22);
await writeFile(path.join(publicDir, 'pwa-icon.svg'), iconSvg);
await writeFile(path.join(publicDir, 'pwa-maskable-icon.svg'), maskableSvg);
for (const [svg, size, outputPath] of [
  [iconSvg, 16, path.join(publicDir, 'favicon-16x16.png')],
  [iconSvg, 32, path.join(publicDir, 'favicon-32x32.png')],
  [icon(16), 180, path.join(publicDir, 'apple-touch-icon.png')],
  [iconSvg, 192, path.join(publicDir, 'pwa-192.png')],
  [iconSvg, 512, path.join(publicDir, 'pwa-512.png')],
  [iconSvg, 1024, path.join(resourcesDir, 'icon.png')],
  [maskableSvg, 512, path.join(publicDir, 'pwa-maskable-512.png')],
]) {
  await renderPng(svg, size, outputPath);
}

const previewFile = path.join(publicDir, 'og-preview.svg');
const preview = (await readFile(previewFile, 'utf8')).replace(/<!-- Green Bit -->[\s\S]*?<!-- end Bit -->/,
  `<!-- Green Bit --><g transform="translate(825 155) scale(24)">${bit}</g><!-- end Bit -->`);
await writeFile(previewFile, preview);
const socialPreview = await sharp(previewFile)
  .webp({ quality: 90 })
  .toBuffer();
await writeFile(path.join(publicDir, 'og-preview.webp'), socialPreview);

const icoImages = await Promise.all([16, 32, 48].map(async (size) => ({
  size,
  data: await sharp(iconSvg, { density: 72 })
    .resize(size, size, { kernel: 'nearest' })
    .png({ compressionLevel: 9 })
    .toBuffer(),
})));

await writeFile(path.join(publicDir, 'favicon.ico'), createIco(icoImages));


const tauri = path.join(rootDir, 'src-tauri/icons');
execFileSync(process.execPath, [path.join(rootDir, 'node_modules/@tauri-apps/cli/tauri.js'),
  'icon', path.join(publicDir, 'pwa-icon.svg'), '--ios-color', background, '-o', tauri], { cwd: rootDir });

const android = path.join(rootDir, 'android/app/src/main/res');
for (const dir of [android, path.join(tauri, 'android')]) {
  await writeFile(path.join(dir, 'values/ic_launcher_background.xml'),
    `<?xml version="1.0" encoding="utf-8"?>\n<resources>\n    <color name="ic_launcher_background">${background}</color>\n</resources>\n`);
  for (const [dpi, scale] of Object.entries({ mdpi:1, hdpi:1.5, xhdpi:2, xxhdpi:3, xxxhdpi:4 })) {
    const folder = path.join(dir, 'mipmap-' + dpi);
    await renderPng(iconSvg, 48 * scale, path.join(folder, 'ic_launcher.png'));
    await renderPng(icon(18, 9), 48 * scale, path.join(folder, 'ic_launcher_round.png'));
    // Keep even the spark inside the 66 dp adaptive icon safe circle.
    await renderPng(icon(27, 0, 'none'), 108 * scale, path.join(folder, 'ic_launcher_foreground.png'));
  }
}
const splashes = (await readdir(android)).filter(name => /^drawable(-(?:land|port)-\w+)?$/.test(name))
  .map(name => path.join(android, name, 'splash.png'));
for (const file of [path.join(resourcesDir, 'splash.png'), ...splashes]) {
  const { width, height } = await sharp(file).metadata();
  const size = 16 * Math.round(Math.min(width, height) / 48);
  const input = await sharp(iconSvg).resize(size, size, { kernel: 'nearest' }).png().toBuffer();
  await sharp({ create: { width, height, channels: 4, background } })
    .composite([{ input }]).png({ palette: true }).toFile(file);
}
console.log('Generated Echo web, desktop and Android icons and splash screens.');
