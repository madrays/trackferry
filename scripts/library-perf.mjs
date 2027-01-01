// 由本地 Go 测试启动。使用构建产物、真实页面和临时测试会话。
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { launchBrowser } from '../web/tests/browser.mjs';

const [base, list] = process.argv.slice(2);
assert.match(base, /^http:\/\/127\.0\.0\.1:\d+$/);
const browser = await launchBrowser();
const page = await browser.newPage({ viewport: { width: 1280, height: 720 }, serviceWorkers: 'block' });
const [name, value] = fs.readFileSync(0, 'utf8').split(';')[0].split('=');
const result = {};
const errors = [];
page.on('pageerror', e => errors.push(e.message));
page.setDefaultTimeout(10000);

async function shown(key, selector, since) {
  await page.waitForFunction(sel => document.querySelector(sel)?.getClientRects().length, selector);
  result['ui.' + key] = await page.evaluate(() => new Promise(done =>
    requestAnimationFrame(() => done(performance.now())))) - since;
}

async function open(key, path, selector, scroll = true) {
  const start = await page.evaluate(path => {
    const start = performance.now();
    location.hash = path;
    return start;
  }, path);
  await shown(key, selector, start);
  if (!scroll) return;
  await page.waitForTimeout(400);
  result['ui.scroll.' + key] = await page.evaluate(async sel => {
    const node = document.querySelector(sel);
    const box = node.closest('.folders-tree-list') ?? document.scrollingElement;
    const step = Math.min(64, (box.scrollHeight - box.clientHeight) / 24);
    if (step <= 0) throw new Error('列表不可滚动 ' + sel);
    box.scrollTop = 0;
    const frame = () => new Promise(done => requestAnimationFrame(done));
    let last = await frame();
    const times = [];
    for (let i = 0; i < 24; i++) {
      box.scrollTop += step;
      const t = await frame();
      times.push(t - last);
      last = t;
    }
    if (!box.scrollTop) throw new Error('列表没有移动 ' + sel);
    return times.sort((a, b) => a - b)[22]; // 第 95 百分位帧间隔
  }, selector);
}

// evaluate 中的帧回调在浏览器卡住时没有 Playwright 的默认超时。
const deadline = setTimeout(() => {
  console.error('网页计时超时', page.url());
  void browser.close();
}, 45000);

try {
  await page.context().addCookies([{ name, value, url: base }]);
  await page.route('**/*', route => new URL(route.request().url()).origin === base ? route.continue() : route.abort());
  await page.addInitScript(() => {
    localStorage.setItem('trackferry.speaker', 'here');
    localStorage.setItem('trackferry.play-output', 'here');
    localStorage.setItem('trackferry.preload', JSON.stringify({network: 'all'}));
    // 仅探测解码后的非静音样本，输出增益为零。不能据此判断声卡何时出声。
    // 分开记媒体事件和采样。首次建立测量用的音频图也有开销，不能归给取流接口。
    let analyser;
    document.addEventListener('loadedmetadata', e => {
      if (e.target.tagName === 'AUDIO') window.metadata = performance.now();
    }, true);
    document.addEventListener('playing', e => {
      if (e.target.tagName !== 'AUDIO') return;
      window.started = performance.now();
      if (!analyser) {
        const ctx = new AudioContext();
        analyser = ctx.createAnalyser();
        analyser.fftSize = 256;
        const silent = ctx.createGain();
        silent.gain.value = 0;
        ctx.createMediaElementSource(e.target).connect(analyser).connect(silent).connect(ctx.destination);
      }
      const pcm = new Float32Array(analyser.fftSize);
      const read = () => {
        analyser.getFloatTimeDomainData(pcm);
        if (pcm.some(x => Math.abs(x) > 0.0001)) window.signal = performance.now();
        else requestAnimationFrame(read);
      };
      requestAnimationFrame(read);
    }, true);
    document.addEventListener('click', () => { window.signal = 0; window.tap = performance.now(); }, true);
    document.addEventListener('input', () => { window.typed = performance.now(); }, true);
  });
  await page.goto(base + '/#/library', { waitUntil: 'commit' });
  await shown('ready', '.lib-search', 0);
  await shown('library', '.library .shelf .track-name', 0);
  await open('folders', '/library/folders', '.folders-tree-item');
  await open('artists', '/library/artists', '.catalog-artists .artist-tile');
  await open('playlist', '/library/playlist/' + encodeURIComponent(list), '.entry-play');
  await open('searchBox', '/search', '.search-box input', false);
  await page.fill('.search-box input', '海');
  await shown('search', '.hits:not(.stale) .hit', await page.evaluate(() => window.typed));
  await open('tracks', '/library/tracks', '.catalog .track-name');
  for (const [key, selector] of [['play', '.catalog .track-lead button'], ['next', '.nowbar-next:visible']]) {
    await page.locator(selector).first().click();
    await page.waitForFunction(() => window.signal > window.tap);
    const [meta, playing, pcm] = await page.evaluate(() =>
      [window.metadata, window.started, window.signal].map(t => t - window.tap));
    assert.ok(meta >= 0 && playing >= meta && pcm >= playing);
    result['ui.' + key + 'Metadata'] = meta;
    result['ui.' + key + 'Playing'] = playing;
    result['ui.' + key + 'PCM'] = pcm;
    if (key === 'play') {
      await page.waitForEvent('requestfinished', request => !!request.headers()['x-trackferry-preload']);
      await page.waitForTimeout(200);
    }
  }
  assert.ok(await page.evaluate(() => document.querySelector('audio').currentSrc.startsWith('blob:')), '未命中预加载');
  result['ui.jsHeap.MiB'] = await page.evaluate(() => performance.memory.usedJSHeapSize / 1048576);
  assert.deepEqual(errors, []);
  console.log('PERF', JSON.stringify(result));
} catch (error) {
  console.error(page.url(), errors);
  throw error;
} finally {
  clearTimeout(deadline);
  await browser.close();
}
