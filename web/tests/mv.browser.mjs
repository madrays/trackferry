// 看 MV 的真实浏览器测试：小标、打开、拖动、全屏、关掉、看完，音箱先停再放，放不了和文件没了怎么说，改配和 MV 文件夹。
// 只连本机假服务；视频由 cmd/demo 现做，都是虚构内容。先 npm run build，再 node tests/mv.browser.mjs。
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';

const root = fileURLToPath(new URL('../../', import.meta.url)), dist = path.join(root, 'internal/webui/dist');
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'trackferry-mv-'));
execFileSync('go', ['run', './cmd/demo', 'music', tmp], { cwd: root, stdio: ['ignore', 'ignore', 'inherit'] });
const clip = fs.readFileSync(path.join(tmp, '雾港乐队/MV/灯塔.mp4')); // 90 秒，没有声音
const wav = fs.readFileSync(path.join(tmp, '雾港乐队/潮汐', fs.readdirSync(path.join(tmp, '雾港乐队/潮汐')).find((f) => f.endsWith('.wav'))));
fs.rmSync(tmp, { recursive: true });

const mv = (id, x = {}) => ({ id, name: `视频${id}`, container: 'mp4', video: 'h264', audio: '', width: 320, height: 192, duration_ms: 90000, size: clip.length, auto: true, ...x });
const songs = [1, 2, 3].map((id) => ({ id, title: `虚构歌曲${id}`, artist: '虚构歌手', album: '', format: 'wav', duration_ms: 62000 }));
const fresh = () => ({
  mvs: { 1: [mv(11)], 2: [mv(21, { video: 'hevc', audio: 'ac3', container: 'mkv' })] },
  old: false, gone: false, stopFails: false, runs: [], folders: { folders: [], auto: [] }, calls: [],
});
let state = fresh();

const session = { authenticated: true, user: { id: 1, name: '测试', role: 'admin' }, server_id: 'fake', experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true }, can: { settings: true, alarm_devices: '*', manage_lists: 'all' }, build: { version: 'test', commit: 'test' } };
const speaker = { device_id: 'spk1', name: '客厅小爱', alias: '客厅小爱', model: 'lx06', hardware: 'LX06', presence: 'online', online: true, mode: 'takeover', in_account: true, takeover_allowed: true };
const types = { '.html': 'text/html; charset=utf-8', '.js': 'application/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.woff2': 'font/woff2', '.webp': 'image/webp', '.png': 'image/png' };

function bytes(req, res, data, type) {
  const m = /^bytes=(\d+)-(\d*)$/.exec(req.headers.range ?? '');
  const from = m ? Number(m[1]) : 0, to = m?.[2] ? Math.min(Number(m[2]), data.length - 1) : data.length - 1;
  res.writeHead(m ? 206 : 200, { 'Content-Type': type, 'Accept-Ranges': 'bytes', 'Content-Length': to - from + 1, ...(m && { 'Content-Range': `bytes ${from}-${to}/${data.length}` }) });
  res.end(req.method === 'HEAD' ? undefined : data.subarray(from, to + 1));
}
const server = http.createServer(async (req, res) => {
  const { pathname: p, searchParams: q } = new URL(req.url, 'http://127.0.0.1');
  if (!p.startsWith('/api/')) {
    const file = path.join(dist, p === '/' ? 'index.html' : p);
    if (!fs.existsSync(file)) return res.writeHead(404).end();
    res.writeHead(200, { 'Content-Type': types[path.extname(file)] ?? 'application/octet-stream' });
    return fs.createReadStream(file).pipe(res);
  }
  let text = '';
  for await (const c of req) text += c;
  const body = text ? JSON.parse(text) : {};
  const json = (x, code = 200) => res.writeHead(code, { 'Content-Type': 'application/json' }).end(JSON.stringify(x));
  if (req.method !== 'GET' && req.method !== 'HEAD') state.calls.push([req.method, p, body]);
  if (p === '/api/here/audio') return bytes(req, res, wav, 'audio/wav');
  if (p.startsWith('/api/mv')) {
    if (state.old) return json({ error: 'not_found', message: '没有这个接口' }, 404);
    const [, track, stream] = /^\/api\/mv\/(\d+)(\/stream)?$/.exec(p) ?? [], items = state.mvs[track] ?? [];
    if (p === '/api/mv') { const tracks = Object.keys(state.mvs).filter((k) => state.mvs[k].length).map(Number); return json({ rev: JSON.stringify(tracks), tracks }); }
    if (p === '/api/mv/pool') { const all = [mv(11), mv(31, { name: '另一个现场' })].filter((v) => v.name.includes(q.get('q'))); return json({ items: all, total: 2 }); }
    if (p === '/api/mv/folders') {
      if (req.method === 'PUT') state.folders = { ...state.folders, folders: body.folders.filter((d) => d !== '/music').map((dir) => ({ dir, videos: 3 })), covered: body.folders.filter((d) => d === '/music') };
      return json(state.folders);
    }
    if (stream) return state.gone || !items.length ? json({ error: 'no_mv', message: '没有这个 MV' }, 404) : bytes(req, res, clip, 'video/mp4');
    if (req.method === 'PUT') state.mvs[track] = body.video ? [mv(body.video, { auto: false })] : body.video === null ? [mv(11)] : [];
    return json({ items: state.mvs[track] ?? [] });
  }
  if (p === '/api/devices/spk1/handoff/pause') return state.stopFails ? json({ error: 'not_done', message: '小爱没有确认暂停' }, 502) : res.writeHead(204).end();
  if (/\/(cover|art)/.test(p)) return res.writeHead(200, { 'Content-Type': 'image/svg+xml' }).end('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"><rect width="10" height="10" fill="#2c5662"/></svg>');
  const known = {
    '/api/session': session, '/api/xiaomi': { account: { linked: true, relink_required: false } }, '/api/devices': { devices: [speaker], takeover_supported: true },
    '/api/tv/outputs': { devices: [], now_ms: Date.now() }, '/api/library/tracks': { items: songs, total: 3, page: 1, pages: 1 }, '/api/sources': { sources: [] }, '/api/observer': { paused: '', devices: [] },
    '/api/takeover/runs': { runs: state.runs }, '/api/commands': { commands: [] }, '/api/playlists': { playlists: [] }, '/api/favorites': { items: [] }, '/api/brand': { preset: 'koi' }, '/api/network': { current_route: 'home', has_both: false },
    '/api/library/folder/browse': { dir: '', parent: '', dirs: [], authorized: [] },
  }[p];
  if (known || req.method !== 'GET') json(known ?? {});
  else json({ error: 'not_found', message: '没有这个接口' }, 404); // 和真服务端一样，界面就不画那一块
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const base = `http://127.0.0.1:${server.address().port}`;
const browser = await launchBrowser();

async function open(hash, { output = 'here', at = 20000, phone = false, motion = 'reduce', phase = '' } = {}) {
  const context = await browser.newContext({ viewport: phone ? { width: 390, height: 844 } : { width: 1280, height: 800 }, isMobile: phone, hasTouch: phone, reducedMotion: motion, serviceWorkers: 'block' });
  const page = await context.newPage(), errors = [];
  page.setDefaultTimeout(8000);
  page.on('pageerror', (e) => errors.push(e.stack));
  await page.addInitScript(({ output, at, songs, phase }) => {
    localStorage.setItem('trackferry.play-output', output);
    localStorage.setItem('trackferry.speaker', output);
    if (!phase) localStorage.setItem('trackferry.here', JSON.stringify({ owner: 'fake:1', songs: songs.map((s, n) => ({ key: `t${n}`, n, track_id: s.id, title: s.title, artist: s.artist, duration_ms: s.duration_ms })), i: 0, list: '', drift: false, mode: 'loop', volume: 100, at }));
    window.flowOf = (ph) => ({ id: 1, kind: 'push', device_id: 'spk1', device: '客厅小爱', said: '', seen_ms: Date.now() - 25000, updated_ms: Date.now(), done: false,
      route: { preview: false, decision: 'local', source: 'library', ms: 10, layers: [], track_id: 1, title: songs[0].title, artist: songs[0].artist, duration_ms: 62000 },
      run: { id: 10, device_id: 'spk1', device_name: '客厅小爱', kind: 'push', source: 'library', started_ms: Date.now() - 25000, outcome: 'confirmed', song: { track_id: 1, title: songs[0].title, artist: songs[0].artist, duration_ms: 62000 }, steps: [] },
      player: { status: 1, position: 15000, duration: 62000, volume: 40, ours: true, elapsed: 15000, phase: ph, seek: 'ok', at_ms: Date.now() } });
    window.EventSource = class extends EventTarget {
      readyState = 1;
      constructor() { super(); window.live = this; setTimeout(() => this.dispatchEvent(new MessageEvent('hello', { data: JSON.stringify({ now_ms: Date.now(), flows: phase ? [window.flowOf(phase)] : [], pulses: {} }) })), 30); }
      close() {}
    };
    // 记下声音有没有同时响：歌和 MV 只该有一个在放
    window.both = false;
    addEventListener('playing', () => { const a = document.querySelector('audio'), v = document.querySelector('.mv-video video'); if (a && v && !a.paused && !v.paused) window.both = true; }, true);
  }, { output, at, songs, phase });
  await page.goto(`${base}/${hash}`);
  const video = (f, arg) => page.waitForFunction(({ f, arg }) => { const v = document.querySelector('.mv-video video'); return v && new Function('v', 'arg', `return ${f}`)(v, arg); }, { f, arg });
  return { page, video, async close() { assert.deepEqual(errors, []); assert.equal(await page.evaluate(() => window.both), false, '歌和 MV 不能一起响'); await context.close(); } };
}
const audio = (page) => page.evaluate(() => { const a = document.querySelector('audio'); return { paused: a?.paused ?? true, at: a?.currentTime ?? 0 }; });
const playSong = async (page) => { await page.locator('.ctl-main').click(); await page.waitForFunction(() => { const a = document.querySelector('audio'); return a && !a.paused && a.currentTime > 19; }); };
const closed = (page) => page.locator('.mv-box').waitFor({ state: 'detached' });
const tag = (page, n) => page.getByRole('button', { name: `看《虚构歌曲${n}》的 MV` });

const checks = {
  async 有才显示() {
    let t = await open('#/library/tracks');
    await tag(t.page, 1).waitFor();
    assert.equal(await t.page.locator('.mv-tag').count(), 2);
    await t.page.getByRole('button', { name: '多选' }).click();
    await t.page.waitForFunction(() => !document.querySelector('.mv-tag'));
    await t.close();
    for (const set of [{ mvs: {} }, { old: true }]) {
      state = { ...fresh(), ...set };
      t = await open('#/library/tracks');
      await t.page.getByText('虚构歌曲1').first().waitFor();
      await t.page.waitForTimeout(300);
      assert.equal(await t.page.locator('.mv-tag').count(), 0, '没有 MV 或旧服务端，什么都不多出来');
      await t.close();
    }
  },
  async 打开拖动全屏关掉() {
    const { page, video, close } = await open('#/home', { motion: 'no-preference' });
    await playSong(page);
    await page.waitForTimeout(300);
    await tag(page, 1).click();
    await page.waitForFunction(() => document.querySelector('audio').paused);
    const before = (await audio(page)).at;
    // 有画面以前一直是封面，不露黑底
    assert.equal(await page.evaluate(() => { const m = document.querySelector('.mv'); return !!m.dataset.seen || getComputedStyle(m.querySelector('.mv-cover')).opacity === '1'; }), true);
    await video('!v.paused && v.currentTime > .3');
    await page.locator('.mv[data-seen]').waitFor();
    assert.equal(await page.evaluate(() => document.activeElement.getAttribute('aria-label')), '暂停', '焦点在播放键上');

    const bar = await page.getByRole('slider', { name: 'MV 进度' }).boundingBox();
    await page.mouse.move(bar.x + 10, bar.y + bar.height / 2);
    await page.mouse.down();
    await page.mouse.move(bar.x + bar.width / 2, bar.y + bar.height / 2, { steps: 5 });
    await page.mouse.up();
    await video('!v.seeking && Math.abs(v.currentTime - 45) < 3');
    await page.getByRole('button', { name: '暂停', exact: true }).focus();
    await page.keyboard.press('Space');
    await video('v.paused');
    const at = await page.evaluate(() => document.querySelector('.mv-video video').currentTime);
    await page.keyboard.press('ArrowRight');
    await video('Math.abs(v.currentTime - arg - 5) < .2', at);
    await page.keyboard.press('ArrowLeft');
    await video('Math.abs(v.currentTime - arg) < .2', at);
    await page.keyboard.press('Space');
    await video('!v.paused');

    await page.keyboard.press('f');
    await page.waitForFunction(() => document.fullscreenElement?.classList.contains('mv') && document.querySelector('.mv-wide'));
    await page.locator('.mv-idle').waitFor(); // 三秒不动，按钮淡出
    await page.mouse.move(500, 300);
    await page.waitForFunction(() => !document.querySelector('.mv-idle'));
    await page.keyboard.press('Escape');
    await page.waitForFunction(() => !document.fullscreenElement);
    assert.equal(await page.locator('.mv-box').count(), 1, 'Esc 先退全屏');
    await page.waitForTimeout(500);
    await page.keyboard.press('Escape');
    await closed(page);
    await page.waitForFunction(() => !document.querySelector('audio').paused);
    const after = (await audio(page)).at;
    assert.ok(after >= before - .5 && after < before + 3, `回到原来那一秒：${before} → ${after}`);
    assert.equal(await page.evaluate(() => document.activeElement.dataset.mv), '1', '焦点回到刚才的按钮');
    assert.ok(!state.calls.some(([, p]) => /history|play|listen/.test(p)), '看 MV 不记听歌记录：' + JSON.stringify(state.calls));
    await close();
  },
  async 看完放下一首() {
    const { page, video, close } = await open('#/home');
    await playSong(page);
    await tag(page, 1).click();
    await video('!v.paused && v.duration > 80');
    await page.evaluate(() => { document.querySelector('.mv-video video').currentTime = 89.3; });
    await closed(page);
    await page.waitForFunction(() => document.querySelector('.words h1')?.textContent === '虚构歌曲2' && !document.querySelector('audio').paused);
    await close();
  },
  async 放不了要说原因歌不停() {
    const { page, close } = await open('#/home');
    await playSong(page);
    await page.goto(`${base}/#/library/tracks`);
    await tag(page, 2).click();
    await page.getByRole('alert').getByText(/声音是 AC3|画面是 HEVC/).waitFor();
    await page.waitForFunction(() => !document.querySelector('audio').paused);
    await page.getByRole('button', { name: '回到歌曲' }).click();
    await closed(page);
    assert.equal((await audio(page)).paused, false);
    await close();
  },
  async 文件没了能重试() {
    state.gone = true;
    const { page, video, close } = await open('#/library/tracks', { phone: true });
    await tag(page, 1).tap();
    await page.getByText(/文件不在了/).waitFor();
    state.gone = false;
    await page.getByRole('button', { name: '重试' }).tap();
    await video('!v.paused && v.currentTime > .1');
    const box = await page.locator('.mv-frame').boundingBox();
    assert.ok(box.x <= 0 && box.width >= 389, '竖着时画面占满屏宽');
    assert.ok((await page.getByRole('button', { name: '暂停', exact: true }).boundingBox()).y > box.y + box.height, '按钮在画面下面');
    await close();
  },
  async 音箱先停再放关掉接着响() {
    state.stopFails = true;
    state.runs = [{ id: 10, device_id: 'spk1', device_name: '客厅小爱', kind: 'push', source: 'library', started_ms: Date.now() - 25000, outcome: 'confirmed', song: { track_id: 1, title: '虚构歌曲1', artist: '虚构歌手', duration_ms: 62000 }, steps: [] }];
    const { page, video, close } = await open('#/home', { output: 'spk1', phase: 'playing' });
    const flow = (ph) => page.evaluate((x) => window.live.dispatchEvent(new MessageEvent('flow', { data: JSON.stringify(window.flowOf(x)) })), ph);
    await tag(page, 1).click();
    await page.getByText(/客厅小爱没有停下来：小爱没有确认暂停。/).waitFor();
    assert.equal(await page.evaluate(() => document.querySelector('.mv-video video').paused), true, '音箱没停，这边就不出声');
    state.stopFails = false;
    await page.getByRole('button', { name: '重试' }).click();
    await video('!v.paused && v.currentTime > .1');
    await flow('paused');
    assert.deepEqual(state.calls.filter(([, p]) => p.endsWith('/pause')).map(([, , b]) => b.run_id), [10, 10]);
    await page.waitForTimeout(100);
    await page.getByRole('button', { name: '关闭 MV' }).click();
    await closed(page);
    for (const end = Date.now() + 4000; !state.calls.some(([, p]) => p.endsWith('/control')) && Date.now() < end;) await page.waitForTimeout(30);
    assert.deepEqual(state.calls.filter(([, p]) => p.endsWith('/control')).map(([, , b]) => b.action), ['play']);
    await close();
  },
  async 管理员改配() {
    const { page, close } = await open('#/library/tracks');
    const menu = async () => { await page.locator('li', { hasText: '虚构歌曲1' }).getByRole('button', { name: /更多|操作/ }).last().click(); };
    await tag(page, 1).waitFor();
    await menu();
    await page.getByRole('button', { name: '更换 MV' }).click();
    await page.getByRole('searchbox', { name: '按文件名找视频' }).fill('现场');
    await page.getByRole('button', { name: /另一个现场/ }).click();
    await page.locator('.mv-pick').waitFor({ state: 'detached' });
    await menu();
    await page.getByRole('button', { name: '更换 MV' }).click();
    await page.getByText('手动指定').waitFor();
    await page.getByRole('button', { name: '恢复自动' }).waitFor();
    await page.getByRole('button', { name: '不要 MV' }).click();
    await tag(page, 1).waitFor({ state: 'detached' });
    assert.deepEqual(state.calls.filter(([m]) => m === 'PUT').map(([, p, b]) => [p, b.video]), [['/api/mv/1', 31], ['/api/mv/1', 0]]);
    await close();
  },
  async MV文件夹只说该说的() {
    let t = await open('#/account');
    const card = (page) => page.locator('#set-mv');
    await card(t.page).getByText('和歌放在一起的不用加').waitFor();
    assert.doesNotMatch(await card(t.page).innerText(), /读不到|10 个|24 小时/);
    await t.close();
    state.folders = { folders: [{ dir: '/clips', videos: 3 }], auto: [{ dir: '/vol2/歌', videos: 0, error: 'denied' }, { dir: '/music', videos: 5 }, { dir: '/空', videos: 0, error: 'empty' }] };
    t = await open('#/account');
    await card(t.page).getByText(/「\/vol2\/歌」读不到/).waitFor();
    assert.doesNotMatch(await card(t.page).innerText(), /「\/music」|「\/空」/);
    // 和自动找的重叠：提示一句，不是错误
    await card(t.page).getByRole('button', { name: 'MV 文件夹' }).first().click();
    await card(t.page).getByRole('button', { name: '添加文件夹' }).click();
    await t.page.getByLabel('文件夹路径').fill('/music');
    await t.page.getByRole('button', { name: /^添加/ }).last().click();
    await card(t.page).getByRole('status').getByText(/「music」这里已经会自动找/).waitFor();
    assert.equal(await card(t.page).getByRole('alert').count(), 0);
    assert.deepEqual(state.calls.at(-1), ['PUT', '/api/mv/folders', { folders: ['/clips', '/music'] }]);
    if (process.argv[3]) await t.page.screenshot({ path: `${process.argv[3]}/set-folders.png` });
    await t.close();
  },
};
try {
  for (const [name, check] of Object.entries(checks)) {
    if (process.argv[2] && !name.includes(process.argv[2])) continue;
    state = fresh();
    try { await check(); } catch (e) { e.message = `${name}：${e.message}`; throw e; }
    console.log('✓', name);
  }
} finally {
  await browser.close();
  server.closeAllConnections();
  server.close();
}
