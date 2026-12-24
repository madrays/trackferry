// Run with npm run build && node tests/flow.browser.mjs [截图目录] from web/.
// Every request is intercepted, including assets. No live server is needed.
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';

const assets = process.env.FLOW_DIST ?? fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
const shots = process.argv[2];
const cover = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"><rect width="10" height="10" fill="#c46a52"/><circle cx="5" cy="5" r="3" fill="#f3d9a4"/></svg>';
const A = 'subsonic-demo1', B = 'subsonic-demo2';
const layer = (name, state, ms) => ({ name, state, ms, candidates: [] });
const steps = (...list) => list.map(([step, at_ms]) => ({ step, at_ms, ok: true }));
const played = steps(['stop1', 100], ['play', 300], ['fetched', 340], ['confirmed', 600]);
const song = { track_id: 0, title: '夜渡潮声', artist: '林渡舟', cover: 'x', duration_ms: 211000 };
const cases = {
  推送在线歌: { hit: '河口电台', run: { song: { ...song, online: `${A}:1`, source: A }, steps: played } },
  推送曲库歌: { hit: '曲库', run: { song: { ...song, track_id: 7 }, steps: played } },
  取流未确认: { hit: '曲库', status: '已取流，播放未确认', run: { outcome: 'fetched', song: { ...song, track_id: 7 }, steps: played.slice(0, -1) } },
  取流后失败: { hit: '曲库', status: '没有接管成功', run: { outcome: 'failed', song: { ...song, track_id: 7 }, steps: [...played.slice(0, -1), { ...played.at(-1), ok: false }] } },
  推送外部网址: { hit: '外部音频', run: { song: { title: '门铃提示音', artist: '', track_id: 0 }, steps: played } },
  语音点歌: { hit: '酷狗', said: '播放林渡舟的夜渡潮声', all: true,
    route: { preview: false, decision: 'online', source: 'kugou', online: 'kugou:1', ms: 900, ...song, layers: [layer('library', 'miss', 60), layer(A, 'miss', 420), layer(B, 'timeout', 800), layer('kuwo', 'restricted', 300), layer('kugou', 'hit', 640), layer('migu', 'miss', 510), layer('netease', 'miss', 380), layer('xiaomi', 'skipped', 0)] },
    run: { steps: steps(['mute', 80], ['stop1', 200], ['play', 420], ['fetched', 700], ['confirmed', 1300]) } },
  交给小爱: { hit: '小爱', said: '今天天气怎么样', route: { preview: false, decision: 'native', reason: '不是点歌', ms: 4, layers: [] } },
};
// 两种布局的连线路径不同。在线推送、多来源和交还音箱各测两种布局。
const matrix = [
  ['推送在线歌', 1280, 'dark'], ['推送在线歌', 390, 'light'],
  ['推送曲库歌', 1280, 'dark'], ['推送外部网址', 390, 'light'],
  ['取流未确认', 1280, 'light'], ['取流后失败', 390, 'dark'],
  ['语音点歌', 1280, 'light'], ['语音点歌', 390, 'dark'],
  ['交给小爱', 1280, 'dark'], ['交给小爱', 390, 'light'],
];
assert.deepEqual(new Set(matrix.map(([name]) => name)), new Set(Object.keys(cases)));
const browser = await launchBrowser();
try {
  for (const [name, w, theme] of matrix) {
    const c = cases[name], h = w === 390 ? 844 : 1000;
    const context = await browser.newContext({ viewport: { width: w, height: h }, colorScheme: theme, serviceWorkers: 'block', deviceScaleFactor: 2 });
    const page = await context.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.stack));
    const now = Date.now(), push = !c.said, seen = now - 60000;
    const run = c.run && { id: 9, device_id: 'd1', device_name: '客厅音箱', kind: push ? 'push' : 'command', source: 'x', started_ms: push ? seen : seen + 900, outcome: 'confirmed', ...c.run };
    const flow = { id: 1, kind: push ? 'push' : 'command', command_id: push ? undefined : 5, device_id: 'd1', device: '客厅音箱', said: c.said ?? `${c.run.song.artist} - ${c.run.song.title}`, by: push ? '书房电脑' : undefined,
      upstream_ms: push ? 0 : seen - 900, seen_ms: seen, layers: Object.fromEntries((c.route?.layers ?? []).map((l) => [l.name, l])), route: c.route, run, done: !run || !!c.status,
      player: run && !c.status && { status: 1, position: 0, duration: 0, volume: 30, ours: true, elapsed: 58000, phase: 'playing', at_ms: now }, updated_ms: now };
    await page.addInitScript((hello) => {
      window.EventSource = class extends EventTarget {
        readyState = 1;
        constructor() { super(); setTimeout(() => this.dispatchEvent(new MessageEvent('hello', { data: JSON.stringify(hello) })), 30); }
        close() {}
      };
    }, { now_ms: now, flows: [flow], pulses: {} });
    await page.route('**/*', (route) => {
      const { origin, pathname } = new URL(route.request().url());
      if (origin !== 'http://localhost') return route.abort();
      if (/^\/api\/.*(cover|art)/.test(pathname)) return route.fulfill({ contentType: 'image/svg+xml', body: cover });
      if (!pathname.startsWith('/api/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
      const json = {
        '/api/session': { authenticated: true, user: { id: 1, name: '测试', role: 'admin' }, server_id: 'demo', experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true }, can: { settings: true, alarm_devices: '*', manage_lists: 'all' }, build: { version: 'test', commit: 'test' } },
        '/api/sources': { sources: [{ source: A, label: '河口电台', enabled: true }, { source: B, label: '山间唱片', enabled: true }, ...['kuwo', 'kugou', 'migu', 'netease'].map((source) => ({ source, enabled: !!c.all }))] },
        '/api/xiaomi': { account: { linked: true, relink_required: false } }, '/api/devices': { devices: [], takeover_supported: true }, '/api/commands': { commands: [] }, '/api/takeover/runs': { runs: [], stream_ready: true },
      }[pathname] ?? (/^\/api\/tv/.test(pathname) ? { devices: [] } : {});
      return route.fulfill({ json });
    });
    await page.goto('http://localhost/#/flow');
    await page.waitForSelector('.rn-src.hit', { state: 'attached', timeout: 8000 }).catch(async (e) => { console.error(name, w, theme, errors, await page.locator('body').innerText()); throw e; });
    // 历史记录会从头重放，命中来源时连线可能还没画完。
    await page.waitForFunction(() => {
      const bar = document.querySelector('.scrub-bar');
      return bar && Number(bar.ariaValueNow) >= Number(bar.ariaValueMax);
    }, null, { timeout: 5000 });
    const hit = await page.locator('.rn-src.hit b').first().innerText();
    assert.match(hit, new RegExp(c.hit), `${name} 应停在${c.hit}`);
    assert.equal(await page.locator('.rn-src.hit').count(), 1, `${name} 只该有一个来源亮着`);
    if (c.status) {
      await page.getByText(c.status, { exact: true }).first().waitFor({ timeout: 5000 });
      assert.equal(await page.locator('.rn-spk.on').count(), 0);
      assert.doesNotMatch(await page.locator('.rn-spk').innerText(), /秒出声/);
    }
    // 各段线的中点都要有亮色：整条路没有断口。
    const checkLine = (report) => {
      const river = document.querySelector('.river'), cv = river.querySelector('canvas'), g = cv.getContext('2d'), box = river.getBoundingClientRect(), k = cv.width / box.width;
      const at = (q) => { const e = river.querySelector(q); return [parseFloat(e.style.left) / 100 * box.width, parseFloat(e.style.top) / 100 * box.height]; };
      const tall = box.width < 720, src = at('.rn-src.hit'), missing = [];
      for (const d of [-40, 40, 52]) {
        const [x, y] = tall ? [src[0], src[1] + d] : [src[0] + d, src[1]];
        const p = g.getImageData(Math.round((x - 5) * k), Math.round((y - 5) * k), Math.round(10 * k), Math.round(10 * k)).data;
        let most = 0;
        for (let i = 3; i < p.length; i += 4) most = Math.max(most, p[i]);
        if (most < 150) missing.push([d, most]);
      }
      return report ? missing : missing.length === 0;
    };
    const line = `${name} ${w}×${h} ${theme} 的线断了，断口 [偏移像素, 最大透明度] `;
    await page.waitForFunction(checkLine, false, { timeout: 5000 }).catch(async (error) => {
      const gaps = await page.evaluate(checkLine, true);
      throw new Error(line + JSON.stringify(gaps), { cause: error });
    });
    // 首次连通后隔三帧只复查一次，避免短暂亮起就通过。
    await page.evaluate(async () => {
      for (let frame = 0; frame < 3; frame++) await new Promise(requestAnimationFrame);
    });
    const gaps = await page.evaluate(checkLine, true);
    assert.deepEqual(gaps, [], line + JSON.stringify(gaps));
    if (shots) await page.screenshot({ path: `${shots}/${name}-${w}-${theme}.png` });
    assert.deepEqual(errors, []);
    await context.close();
  }
  // 播放选到电视后，流转仍要列出音箱的记录；没有详情时“在听”靠左，不空出一栏。
  {
    const context = await browser.newContext({ viewport: { width: 2000, height: 1000 }, colorScheme: 'dark', serviceWorkers: 'block' });
    const page = await context.newPage();
    const now = Date.now(), names = ['客厅音箱', '卧室音箱'];
    const devices = names.map((name, i) => ({ device_id: `d${i}`, name, alias: '', in_account: true, mode: 'takeover' }));
    const pulses = Object.fromEntries(names.map((name, i) => [`d${i}`, { device_id: `d${i}`, name, state: 'listening', ok: true, ms: 28, ignored: 0, recorded: 0, every_ms: 1000, at_ms: now }]));
    let commands = [{ id: 5, device_id: 'd0', device_name: names[0], query: '播放夜渡潮声', answer: '', answer_types: [], upstream_ms: now - 61000, prev_poll_ms: now - 61000, seen_ms: now - 60000, stale: false, intent_kind: 'song', stage: '', native_note: '', route: null }];
    await page.addInitScript((hello) => {
      localStorage.setItem('trackferry.speaker', 'tv:1');
      localStorage.setItem('trackferry.play-output', 'tv:1');
      window.EventSource = class extends EventTarget {
        readyState = 1;
        constructor() { super(); setTimeout(() => this.dispatchEvent(new MessageEvent('hello', { data: JSON.stringify(hello) })), 30); }
        close() {}
      };
    }, { now_ms: now, flows: [], pulses });
    await page.route('**/*', (route) => {
      const { origin, pathname } = new URL(route.request().url());
      if (origin !== 'http://localhost') return route.abort();
      if (!pathname.startsWith('/api/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
      const json = {
        '/api/session': { authenticated: true, user: { id: 1, name: '测试', role: 'admin' }, server_id: 'demo', experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true }, can: { settings: true, alarm_devices: '*', manage_lists: 'all' }, build: { version: 'test', commit: 'test' } },
        '/api/sources': { sources: [{ source: A, label: '河口电台', enabled: true }] },
        '/api/xiaomi': { account: { linked: true, relink_required: false } }, '/api/devices': { devices, takeover_supported: true }, '/api/commands': { commands }, '/api/takeover/runs': { runs: [], stream_ready: true },
      }[pathname] ?? (/^\/api\/tv/.test(pathname) ? { devices: [] } : {});
      return route.fulfill({ json });
    });
    await page.goto('http://localhost/#/flow');
    await page.locator('.pulses li').first().waitFor({ timeout: 8000 });
    await page.locator('.flow-list li').first().waitFor({ timeout: 8000 });
    if (shots) await page.screenshot({ path: `${shots}/选了电视-2000-dark.png`, fullPage: true });
    assert.equal(await page.locator('.flow-list li').count(), 1, '选了电视也要列出音箱的记录');
    assert.equal(await page.locator('.spks [aria-pressed=true]').innerText().then((s) => s.includes('全部')), true, '选了电视时看全部音箱');
    commands = [];
    const [empty] = await Promise.all([
      page.waitForResponse((response) => new URL(response.url()).pathname === '/api/commands', { timeout: 8000 }),
      page.reload(),
    ]);
    await empty.finished();
    await page.locator('.pulses li').first().waitFor({ timeout: 8000 });
    await page.locator('.flow-head p').filter({ hasText: names.join('、') }).waitFor({ timeout: 8000 });
    if (shots) await page.screenshot({ path: `${shots}/没有记录-2000-dark.png`, fullPage: true });
    assert.equal(await page.locator('.flow-cols > div').count(), 1, '没有详情时不留空栏');
    assert.equal(await page.locator('.flow-head p').innerText(), `${names.join('、')}在听`);
    await context.close();
  }
  console.log('流转连线：各来源、宽窄屏、深浅色都连续');
} finally { await browser.close(); }
