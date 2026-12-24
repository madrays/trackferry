// 登录页无需曲库或设备。所有请求都在本地拦截，用四种纯色辨认实际画到屏幕上的格子。
import assert from 'node:assert/strict';
import { readdir } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';

const dist = fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
const sheet = '<svg xmlns="http://www.w3.org/2000/svg" width="256" height="256"><path fill="red" d="M0 0h128v128H0z"/><path fill="lime" d="M128 0h128v128H128z"/><path fill="blue" d="M0 128h128v128H0z"/><path fill="yellow" d="M128 128h128v128H128z"/></svg>';
const browser = await launchBrowser();
try {
  const page = await browser.newPage({ serviceWorkers: 'block' });
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  let config = { preset: 'soundwave' };
  await page.route('**/*', route => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/api/brand') return route.fulfill({ json: config });
    if ((config.preset === 'soundwave' && pathname.includes('soundwave-atlas-')) || pathname === '/api/brand/image') {
      return route.fulfill({ contentType: 'image/svg+xml', body: sheet });
    }
    if (config.preset === 'ferry' && pathname.includes('ferry-atlas-')) return route.abort();
    if (pathname.startsWith('/api/')) return route.fulfill({ json: { authenticated: false } });
    return route.fulfill({ path: dist + (pathname === '/' ? '/index.html' : pathname) });
  });
  await page.goto('http://localhost/');
  const emblem = page.locator('.auth-raft canvas');
  const sample = (cv, points) => {
    const ctx = cv.getContext('2d');
    return points.map(([x, y]) => [...ctx.getImageData(x * cv.width, y * cv.width, 1, 1).data]);
  };
  const center = [[.5, .63]];
  const seen = new Set();
  const limit = Date.now() + 8000;
  while (seen.size < 4 && Date.now() < limit) {
    const [[r, g, b, a]] = await emblem.evaluate(sample, center);
    if (a > 220 && [r, g, b].every(v => v === 0 || v === 255)) seen.add([r, g, b].join(','));
    await page.waitForTimeout(32);
  }
  assert.deepEqual(seen, new Set(['255,0,0', '0,255,0', '0,0,255', '255,255,0']));
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await page.waitForTimeout(120);
  const still = await emblem.evaluate(cv => cv.toDataURL());
  await page.waitForTimeout(450);
  assert.equal(await emblem.evaluate(cv => cv.toDataURL()), still);

  config = { preset: 'custom', custom: true, image_url: '/api/brand/image' };
  await page.reload();
  await page.waitForFunction(() => {
    const cv = document.querySelector('.auth-raft canvas');
    return cv?.width && cv.getContext('2d').getImageData(cv.width * .7, cv.width * .8, 1, 1).data[0] === 255;
  });
  assert.deepEqual(await emblem.evaluate(sample, [[.3, .4], [.7, .4], [.3, .8], [.7, .8]]),
    [[255, 0, 0, 255], [0, 255, 0, 255], [0, 0, 255, 255], [255, 255, 0, 255]]);
  config = { preset: 'ferry' };
  await page.reload();
  await page.waitForFunction(() => {
    const cv = document.querySelector('.auth-raft canvas');
    if (!cv?.width) return false;
    const [r, g, b, a] = cv.getContext('2d').getImageData(cv.width * .5, cv.width * .63, 1, 1).data;
    return a > 180 && Math.min(r, g, b) > 60;
  });
  // 用实际打包的透明素材检查每格有内容、边缘未裁断、没有复制同一帧。
  config = { preset: 'koi' };
  const files = await readdir(dist + '/assets');
  for (const name of ['fish', 'ferry', 'vinyl', 'glass_note', 'cassette', 'headphones', 'soundwave', 'kitten']) {
    const file = files.find(f => f.startsWith(name + '-atlas-') && f.endsWith('.webp'));
    assert.ok(file, name);
    const result = await page.evaluate(async url => {
      const image = new Image();
      image.src = url;
      await image.decode();
      const cv = document.createElement('canvas');
      cv.width = cv.height = image.width / 2;
      const g = cv.getContext('2d');
      const frames = new Set();
      for (let i = 0; i < 4; i++) {
        const n = cv.width;
        g.clearRect(0, 0, n, n);
        g.drawImage(image, i % 2 * n, Math.floor(i / 2) * n, n, n, 0, 0, n, n);
        const data = g.getImageData(0, 0, n, n).data;
        let visible = 0;
        for (let j = 0; j < n * n; j++) {
          if (data[j * 4 + 3] < 128) continue;
          if (j < n || j >= n * (n - 1) || j % n === 0 || j % n === n - 1) return 'clipped';
          visible++;
        }
        if (visible < n * n * .05) return 'empty';
        frames.add(cv.toDataURL());
      }
      return [image.width, image.height, frames.size];
    }, '/assets/' + file);
    assert.deepEqual(result, [1024, 1024, 4], name);
  }
  assert.deepEqual(errors, []);
  console.log('四帧动画、减少动态效果、自定义整图和图集缺失时的静态回退均正常');
} finally { await browser.close(); }
