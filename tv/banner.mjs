// Draws the picture the TV's home screen shows for Stream (320x180 and twice that), and the app's own icon.
// The glass home-screen icon on Stream's night colour with the name beside it, in the app's own font.
import { createRequire } from 'module'; import fs from 'fs';
const require = createRequire(process.env.NODE_ROOT || process.cwd() + '/'); const { chromium } = require('playwright-core');
// Run from anywhere: node tv/banner.mjs. Needs playwright-core (found from NODE_ROOT, else the current folder) and a
// Chromium (CHROMIUM, else playwright-core's own).
const here = new URL('.', import.meta.url).pathname;
const stat = here + '../src/main/resources/static/';
const res = here + 'app/src/main/res/';
const b64 = (f) => fs.readFileSync(stat + f).toString('base64');
const b = await chromium.launch(process.env.CHROMIUM ? { executablePath: process.env.CHROMIUM } : {});

const html = `<style>
@font-face{font-family:Manrope;src:url(data:font/woff2;base64,${b64('fonts/manrope-v23-latin.woff2')}) format('woff2');font-weight:200 800}
html,body{margin:0;width:320px;height:180px;overflow:hidden}
body{background:radial-gradient(120% 140% at 22% 18%,#17302E 0%,#0C1413 62%,#070D0C 100%);display:flex;align-items:center;justify-content:center;gap:18px}
img{width:84px;height:84px;border-radius:19px;box-shadow:0 6px 18px rgba(0,0,0,.45);display:block}
b{font:700 44px/1 Manrope;color:#E9F2F0;letter-spacing:-.02em;padding-bottom:3px}
</style><img src="data:image/png;base64,${b64('icon-512.png')}"><b>Stream</b>`;
for (const [folder, scale] of [['drawable-xhdpi', 1], ['drawable-xxxhdpi', 2]]) {
  const p = await b.newPage({ viewport: { width: 320, height: 180 }, deviceScaleFactor: scale });
  await p.setContent(html); await p.evaluate(() => document.fonts.ready);
  const box = await p.evaluate(() => { const i = document.querySelector('img').getBoundingClientRect(), t = document.querySelector('b').getBoundingClientRect(); return { left: i.left, right: 320 - t.right, iconMid: i.top + i.height / 2, textMid: t.top + t.height / 2, font: getComputedStyle(document.querySelector('b')).fontFamily, ok: document.fonts.check('700 44px Manrope') }; });
  console.log(folder, JSON.stringify(box));
  fs.mkdirSync(res + folder, { recursive: true });
  await p.screenshot({ path: res + folder + '/banner.png' }); await p.close();
}

// The app's icon (Settings, the "update this app?" question): the same glass icon with rounded corners.
for (const [folder, px] of [['mipmap-xhdpi', 96], ['mipmap-xxhdpi', 144], ['mipmap-xxxhdpi', 192]]) {
  const p = await b.newPage({ viewport: { width: px, height: px }, deviceScaleFactor: 1 });
  await p.setContent(`<body style="margin:0;background:transparent"><img src="data:image/png;base64,${b64('icon-512.png')}" style="display:block;width:${px}px;height:${px}px;border-radius:${Math.round(px * .22)}px"></body>`);
  fs.mkdirSync(res + folder, { recursive: true });
  await p.screenshot({ path: res + folder + '/ic_launcher.png', omitBackground: true }); await p.close();
}
await b.close();
