// Run with npm run build && node tests/longlist.browser.mjs from web/.
// 曲库比一台设备能装的还长时：各输出点「全部歌曲」发什么，投屏的长列表怎么一段段看。
// Every request is intercepted, including assets. No live server is needed.
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';

const assets = fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
const TOTAL = 171188, AT = 100000, PAGE = 60;
const song = (id) => ({ id, title: `虚构歌曲${id}`, artist: '虚构歌手', album: '', format: 'flac', duration_ms: 200000 });
const speaker = { device_id: 'd1', name: '书房音箱', alias: '', in_account: true, mode: 'takeover', online: true };
const playback = { revision: 'r1', entry: 'e1', count: TOTAL, index: AT, current: song(AT + 1), phase: 'playing', mode: 'loop', position_ms: 1000, duration_ms: 200000, at_ms: Date.now(), list: '全部歌曲' };
const outputs = [
  { id: 'dlna-1', name: '客厅音响', kind: 'dlna', online: true, playback },
  { id: 'tv1', name: '卧室电视', online: true, playback: { ...playback, count: 0, index: 0, current: { title: '' }, phase: 'idle' } },
];
const browser = await launchBrowser();

async function open(output, hash) {
  const context = await browser.newContext({ viewport: { width: 1280, height: 900 }, serviceWorkers: 'block', reducedMotion: 'reduce' });
  const page = await context.newPage();
  page.setDefaultTimeout(8000);
  const sent = [], asked = [], errors = [];
  page.on('pageerror', (e) => errors.push(e.stack));
  await page.addInitScript(({ output, now }) => {
    localStorage.setItem('trackferry.speaker', output);
    localStorage.setItem('trackferry.play-output', output);
    window.EventSource = class extends EventTarget {
      readyState = 1;
      constructor() { super(); setTimeout(() => this.dispatchEvent(new MessageEvent('hello', { data: JSON.stringify({ now_ms: now, flows: [], pulses: {} }) })), 30); }
      close() {}
    };
  }, { output, now: Date.now() });
  await page.route('**/*', (route) => {
    const request = route.request(), { origin, pathname, searchParams } = new URL(request.url());
    if (origin !== 'http://localhost') return route.abort();
    if (!pathname.startsWith('/api/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    if (request.method() === 'POST' && /\/(play|commands)$/.test(pathname)) sent.push({ path: pathname, body: request.postDataJSON() });
    if (pathname.endsWith('/snapshot')) {
      asked.push(searchParams.toString());
      const from = Number(searchParams.get('from'));
      const items = searchParams.has('from') ? Array.from({ length: Math.min(PAGE, TOTAL - from) }, (_, i) => song(from + i + 1)) : [song(AT + 1)];
      return route.fulfill({ json: { playback, from, items, ...(searchParams.has('from') ? {} : { whole: false }) } });
    }
    const json = {
      '/api/session': { authenticated: true, user: { id: 1, name: '测试', role: 'admin' }, server_id: 'demo', experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true }, can: { settings: true, alarm_devices: '*', manage_lists: 'all' }, build: { version: 'test', commit: 'test' } },
      '/api/xiaomi': { account: { linked: true, relink_required: false } }, '/api/devices': { devices: [speaker], takeover_supported: true },
      '/api/tv/outputs': { devices: outputs.map((d) => ({ ...d, playback: { ...d.playback, at_ms: Date.now() } })), now_ms: Date.now() },
      '/api/library/tracks': { items: Array.from({ length: 50 }, (_, i) => song(i + 1)), total: TOTAL, page: 1, pages: Math.ceil(TOTAL / 50) },
      '/api/devices/d1/play': { outcome: '' }, '/api/sources': { sources: [] }, '/api/observer': { devices: [] }, '/api/takeover/runs': { runs: [], stream_ready: true }, '/api/commands': { commands: [] },
    }[pathname] ?? (/\/commands(\/|$)/.test(pathname) ? { id: 'c1', state: 'done' } : {});
    return route.fulfill({ json });
  });
  await page.goto('http://localhost/' + hash);
  return { page, sent, asked, errors, close: () => context.close() };
}

try {
  for (const [output, whole] of [['d1', true], ['tv:dlna-1', true], ['tv:tv1', false]]) {
    const t = await open(output, '#/library/tracks');
    await t.page.getByRole('button', { name: /^播放虚构歌曲7，/ }).click();
    for (const end = Date.now() + 8000; !t.sent.length && Date.now() < end;) await t.page.waitForTimeout(30);
    assert.equal(t.sent.length, 1, output);
    const { body } = t.sent[0];
    assert.equal(body.track_id, 7, output);
    if (whole) assert.deepEqual([body.source, body.order, body.track_ids], ['library', 'added', undefined], `${output} 应从点的那首放整个曲库`);
    else assert.deepEqual([body.source, body.track_ids?.length], ['picks', 50], '电视自己放，仍只带这一页');
    assert.deepEqual(t.errors, []);
    await t.close();
  }
  const t = await open('tv:dlna-1', '#/');
  await t.page.getByRole('button', { name: /播放列表/ }).first().click();
  await t.page.getByText(`虚构歌曲${AT + 2}`, { exact: true }).first().waitFor();
  if (process.argv[2]) await t.page.screenshot({ path: `${process.argv[2]}/投屏长列表.png` });
  assert.ok(t.asked.length && t.asked.every((q) => q.startsWith('from=')), '长列表只能一段段要：' + t.asked);
  assert.ok(t.asked.length <= 3, '打开列表只该要眼前这几段：' + t.asked);
  assert.deepEqual(t.errors, []);
  await t.close();
  console.log('长列表：音箱和投屏放整个曲库，电视只带一页，投屏列表分段取');
} finally { await browser.close(); }
