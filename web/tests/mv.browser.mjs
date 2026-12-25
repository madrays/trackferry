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
import { NAS } from './nas.mjs';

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
  old: false, gone: false, stopFails: false, stopDelay: 0, playDelay: 0, infoDelay: 0, noNext: false, runs: [], tv: null, session, folders: { folders: [], auto: [] }, calls: [], asked: [],
  nas: Object.assign(new NAS(), { library: songs.length, names: Object.fromEntries(songs.map((x) => [x.id, x])) }), // 本机的播放列表存在这里
});
const session = { authenticated: true, user: { id: 1, name: '测试', role: 'admin' }, server_id: 'fake', experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true }, can: { settings: true, alarm_devices: '*', manage_lists: 'all' }, build: { version: 'test', commit: 'test' } };
let state;
const speaker = { device_id: 'spk1', name: '客厅小爱', alias: '客厅小爱', model: 'lx06', hardware: 'LX06', presence: 'online', online: true, mode: 'takeover', in_account: true, takeover_allowed: true };
const types = { '.html': 'text/html; charset=utf-8', '.js': 'application/javascript', '.css': 'text/css', '.svg': 'image/svg+xml', '.woff2': 'font/woff2', '.webp': 'image/webp', '.png': 'image/png' };

const wait = (ms) => new Promise((r) => setTimeout(r, ms));
/** 照旧服务端的规则留下「MV 文件夹」：和音乐文件夹重叠的、已经在别的里面的都不单独保存。新服务端肯收音乐文件夹的上级，不会走到那句「没有保存」。 */
function keep(asked) {
  const within = (a, b) => `${a}/`.startsWith(`${b}/`), covered = [];
  let dirs = [];
  for (const dir of asked) {
    if (dirs.includes(dir)) continue;
    if (state.folders.auto.some((f) => within(dir, f.dir) || within(f.dir, dir)) || dirs.some((d) => within(dir, d))) { covered.push(dir); continue; }
    covered.push(...dirs.filter((d) => within(d, dir)));
    dirs = [...dirs.filter((d) => !within(d, dir)), dir];
  }
  return { folders: dirs.map((dir) => ({ dir, videos: 3 })), covered };
}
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
  if (p.startsWith('/api/client/v1/play-sessions')) { const r = state.nas.http(req.method, p + new URL(req.url, 'http://127.0.0.1').search, text ? body : undefined); return json(r.json, r.status); }
  if (req.method !== 'GET' && req.method !== 'HEAD') state.calls.push([req.method, p, body]);
  else state.asked.push(p);
  if (p === '/api/here/audio') return bytes(req, res, wav, 'audio/wav');
  if (p.startsWith('/api/mv')) {
    if (state.old) return json({ error: 'not_found', message: '没有这个接口' }, 404);
    const [, track, stream] = /^\/api\/mv\/(\d+)(\/stream)?$/.exec(p) ?? [], items = state.mvs[track] ?? [];
    if (p === '/api/mv') { const tracks = Object.keys(state.mvs).filter((k) => state.mvs[k].length).map(Number); return json({ rev: tracks.length || state.unmatched ? JSON.stringify(tracks) : '0', tracks }); }
    if (p === '/api/mv/pool') { const all = [mv(11), mv(31, { name: '另一个现场' })].filter((v) => v.name.includes(q.get('q'))); return json({ items: all, total: 2 }); }
    if (p === '/api/mv/folders') {
      if (state.foldersHandler) return await state.foldersHandler(req.method, body, json);
      if (req.method === 'PUT') state.folders = { ...state.folders, ...keep(body.folders) };
      return json(state.folders);
    }
    if (stream) return state.gone || !items.length ? json({ error: 'no_mv', message: '没有这个 MV' }, 404) : bytes(req, res, clip, 'video/mp4');
    if (req.method === 'PUT') state.mvs[track] = body.video ? [mv(body.video, { auto: false })] : body.video === null ? [mv(11)] : [];
    await wait(state.infoDelay);
    if (state.infoFails) return json({ error: 'internal', message: '服务端正忙' }, 500);
    return json({ items: state.mvs[track] ?? [] });
  }
  if (p === '/api/devices/spk1/handoff/pause') await wait(state.stopDelay);
  if (p === '/api/devices/spk1/control' && body.action === 'play') await wait(state.playDelay);
  if (p === '/api/devices/spk1/control' && body.action === 'next' && state.noNext) return json({ error: 'no_song', message: '后面没有能放的歌' }, 409);
  if (p === '/api/tv/outputs/tv1/commands') { state.tv.playback.phase = body.action === 'pause' ? 'paused' : 'playing'; return json({ id: 'c1', state: 'pending' }, 202); }
  if (p === '/api/tv/outputs/tv1/commands/c1') return json({ id: 'c1', state: 'done' });
  if (p === '/api/devices/spk1/handoff/pause') return state.stopFails ? json({ error: 'not_done', message: '小爱没有确认暂停' }, 502) : res.writeHead(204).end();
  if (/\/(cover|art)/.test(p)) return res.writeHead(200, { 'Content-Type': 'image/svg+xml' }).end('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"><rect width="10" height="10" fill="#2c5662"/></svg>');
  const known = {
    '/api/session': state.session, '/api/xiaomi': { account: { linked: true, relink_required: false } }, '/api/devices': { devices: [speaker], takeover_supported: true },
    '/api/tv/outputs': { devices: state.tv ? [state.tv] : [], now_ms: Date.now() }, '/api/library/tracks': { items: songs, total: 3, page: 1, pages: 1 }, '/api/sources': { sources: [] }, '/api/observer': { paused: '', devices: [] },
    '/api/takeover/runs': { runs: state.runs }, '/api/commands': { commands: [] }, '/api/playlists': { playlists: [] }, '/api/favorites': { items: [] }, '/api/brand': { preset: 'koi' }, '/api/network': { current_route: 'home', has_both: false },
    '/api/library/folder/browse': { dir: '', parent: '', dirs: [], authorized: [] },
  }[p];
  if (known || req.method !== 'GET') json(known ?? {});
  else json({ error: 'not_found', message: '没有这个接口' }, 404); // 和真服务端一样，界面就不画那一块
});
await new Promise((r) => server.listen(0, '127.0.0.1', r));
const base = `http://127.0.0.1:${server.address().port}`;
const browser = await launchBrowser();

async function open(hash, { output = 'here', at = 20000, phone = false, motion = 'reduce', phase = '', side = false, clock = false } = {}) {
  const context = await browser.newContext({ viewport: side ? { width: 667, height: 375 } : phone ? { width: 390, height: 844 } : { width: 1280, height: 800 }, isMobile: phone, hasTouch: phone, reducedMotion: motion, serviceWorkers: 'block' });
  const page = await context.newPage(), errors = [];
  if (clock) await page.clock.install();
  page.setDefaultTimeout(8000);
  page.on('pageerror', (e) => errors.push(e.stack));
  await page.addInitScript(({ output, at, songs, phase }) => {
    localStorage.setItem('trackferry.play-output', output);
    localStorage.setItem('trackferry.speaker', output);
    if (!phase) localStorage.setItem('trackferry.here', JSON.stringify({ owner: 'fake:1', songs: songs.map((s, n) => ({ key: `t${n}`, n, track_id: s.id, title: s.title, artist: s.artist, duration_ms: s.duration_ms })), i: 0, list: '', drift: false, mode: 'loop', volume: 100, at }));
    window.keys = {}; // 媒体键现在归谁管
    const set = navigator.mediaSession.setActionHandler.bind(navigator.mediaSession);
    navigator.mediaSession.setActionHandler = (a, f) => { window.keys[a] = f; set(a, f); };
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
const onSpeaker = () => { state.runs = [{ id: 10, device_id: 'spk1', device_name: '客厅小爱', kind: 'push', source: 'library', started_ms: Date.now() - 25000, outcome: 'confirmed', song: { track_id: 1, title: '虚构歌曲1', artist: '虚构歌手', duration_ms: 62000 }, steps: [] }]; };
/** 音箱那边变了；other 是换成了别的歌，over 是停了、没有歌了。 */
const flow = (page, phase, { other = false, over = false } = {}) => page.evaluate(({ phase, other, over }) => {
  const f = window.flowOf(phase);
  if (other) { Object.assign(f, { id: 2 }); Object.assign(f.run, { id: 11, song: { ...f.run.song, track_id: 2, title: '虚构歌曲2' } }); Object.assign(f.route, { track_id: 2, title: '虚构歌曲2' }); }
  f.done = over;
  window.live.dispatchEvent(new MessageEvent('flow', { data: JSON.stringify(f) }));
}, { phase, other, over });
const finish = (page) => page.evaluate(() => { document.querySelector('.mv-video video').currentTime = 89.3; });
const lock = (page) => page.evaluate(() => { const m = navigator.mediaSession; return { title: m.metadata?.title, album: m.metadata?.album, state: m.playbackState }; });
const press = (page, key) => page.evaluate((k) => window.keys[k]?.(), key);
const sent = (end) => state.calls.filter(([, p]) => p.endsWith(end)).map(([, , b]) => b.action);
const focused = (page) => page.evaluate(() => document.activeElement.textContent.trim() || document.activeElement.getAttribute('aria-label'));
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
  async 手里只有一首也按整份列表算() {
    // 服务端先只给眼前这首，后面的暂时取不来：整份有三首，看完要接着放第二首
    const { nas } = state, page0 = nas.page.bind(nas);
    let cut = true;
    nas.page = (x, from, limit) => (limit > 200 ? page0(x, from, 1) : cut ? nas.fail(503, 'busy') : page0(x, from, limit));
    const { page, video, close } = await open('#/home');
    await playSong(page);
    await tag(page, 1).click();
    await video('!v.paused && v.duration > 80');
    assert.equal(nas.now.order.length, 3);
    await finish(page);
    await closed(page);
    cut = false;
    await page.waitForFunction(() => document.querySelector('.words h1')?.textContent === '虚构歌曲2' && !document.querySelector('audio').paused, null, { timeout: 20000 });
    for (const end = Date.now() + 5000; nas.playing() !== 2 && Date.now() < end;) await page.waitForTimeout(50);
    assert.equal(nas.playing(), 2, '服务端也跟着换到第二首');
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
    onSpeaker();
    const { page, video, close } = await open('#/home', { output: 'spk1', phase: 'playing' });
    await tag(page, 1).click();
    await page.getByText(/客厅小爱没有停下来：小爱没有确认暂停。/).waitFor();
    assert.equal(await page.evaluate(() => document.querySelector('.mv-video video').paused), true, '音箱没停，这边就不出声');
    state.stopFails = false;
    await page.getByRole('button', { name: '重试' }).click();
    await video('!v.paused && v.currentTime > .1');
    await flow(page, 'paused');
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
    await card(t.page).getByRole('status').getByText(/「music」在音乐文件夹里，已经会自动找/).waitFor();
    assert.equal(await card(t.page).getByRole('alert').count(), 0);
    assert.deepEqual(state.calls.at(-1), ['PUT', '/api/mv/folders', { folders: ['/clips', '/music'] }]);
    if (process.argv[3]) await t.page.screenshot({ path: `${process.argv[3]}/set-folders.png` });
    await t.close();
  },
  async MV文件夹没保存要说对原因() {
    const add = async (page, dir) => {
      const card = page.locator('#set-mv');
      const listed = page.waitForResponse(/folder\/browse/);
      await card.getByRole('button', { name: '添加文件夹' }).click();
      await listed;
      await page.waitForTimeout(100); // 列好目录会改写这一格，等它写完再填
      await page.getByLabel('文件夹路径').fill(dir);
      await page.getByRole('button', { name: /^添加/ }).last().click();
      await page.getByLabel('文件夹路径').waitFor({ state: 'detached' });
      return card.getByRole('status').innerText();
    };
    state.folders = { folders: [{ dir: '/clips/live', videos: 2 }], auto: [{ dir: '/media/music', videos: 5 }] };
    const t = await open('#/account');
    await t.page.locator('#set-mv').getByRole('button', { name: 'MV 文件夹' }).first().click();
    assert.equal(await add(t.page, '/media'), '「media」没有保存。');
    assert.equal(await add(t.page, '/clips'), '原来的「live」已包含在「clips」里。');
    assert.equal(await add(t.page, '/clips/old'), '「old」已经包含在「clips」里，不用加。');
    assert.equal(await add(t.page, '/clips'), '「clips」已经添加过了。');
    await t.close();
  },
  async 没挂音乐文件夹折叠时不说() {
    state.folders = { folders: [], auto: [{ dir: '/music', videos: 0, error: 'missing' }] };
    const t = await open('#/account'), card = t.page.locator('#set-mv');
    await card.getByText('和歌放在一起的不用加').waitFor();
    await t.page.waitForTimeout(300);
    const seen = () => card.evaluate((el) => { const n = el.querySelector('.st-note'); return !!n && !n.closest('[aria-hidden=true]'); });
    assert.equal(await seen(), false);
    await card.getByRole('button', { name: 'MV 文件夹' }).first().click();
    await card.getByText(/「\/music」读不到/).waitFor();
    assert.equal(await seen(), true);
    await t.close();
  },
  async 没有视频时不多问() {
    state.mvs = {};
    let t = await open('#/library/tracks');
    await t.page.getByText('虚构歌曲1').first().waitFor();
    await t.page.waitForTimeout(400);
    assert.deepEqual(state.asked.filter((p) => p.startsWith('/api/mv')), ['/api/mv']);
    await t.close();
    state = { ...fresh(), mvs: {}, unmatched: true }; // 有视频、一首都没配上：照样能指定
    t = await open('#/library/tracks');
    await t.page.getByText('虚构歌曲1').first().waitFor();
    await t.page.waitForTimeout(400);
    assert.ok(state.asked.includes('/api/mv/pool'));
    await t.close();
  },
  async 开着更换时看完不锁死() {
    for (const motion of ['reduce', 'no-preference']) {
      const { page, video, close } = await open('#/library/tracks', { motion });
      await tag(page, 1).click();
      await video('!v.paused && v.duration > 80');
      await page.getByRole('button', { name: '更换 MV' }).click();
      await page.locator('.mv-pick').waitFor();
      await finish(page);
      await closed(page);
      await page.locator('.mv-pick .sheet-x').click();
      await page.locator('.mv-pick').waitFor({ state: 'detached' });
      assert.equal(await page.evaluate(() => document.documentElement.style.overflow), '', '页面还能滚动');
      await tag(page, 1).click();
      await video('!v.paused && v.currentTime > .1');
      await close();
    }
  },
  async 原来停着看完还停着() {
    const { page, video, close } = await open('#/home');
    await tag(page, 1).click();
    await video('!v.paused && v.duration > 80');
    await finish(page);
    await closed(page);
    await page.waitForTimeout(300);
    assert.equal((await audio(page)).paused, true);
    assert.equal(await page.locator('.words h1').textContent(), '虚构歌曲1');
    await close();
  },
  async 放不了时键和锁屏还是歌的() {
    state.infoDelay = 150;
    const t = await open('#/home', { motion: 'no-preference' });
    await playSong(t.page);
    await t.page.goto(`${base}/#/library/tracks`);
    await tag(t.page, 2).evaluate((b) => b.click()); // 没有先碰到，还不知道放不了
    await t.page.getByRole('alert').getByText(/声音是 AC3|画面是 HEVC/).waitFor();
    await t.page.waitForFunction(() => !document.querySelector('audio').paused);
    assert.equal((await lock(t.page)).title, '虚构歌曲1');
    await press(t.page, 'pause');
    assert.equal((await audio(t.page)).paused, true);
    await t.close();
  },
  async 放不了时不再占着视频() {
    state.infoDelay = 150;
    const t = await open('#/library/tracks');
    await tag(t.page, 2).evaluate((b) => b.click());
    await t.page.getByRole('alert').getByText(/声音是 AC3|画面是 HEVC/).waitFor();
    assert.equal(await t.page.evaluate(() => document.querySelector('.mv-video video').getAttribute('src')), null);
    await t.close();
  },
  async 点关闭马上把键还给歌() {
    const t = await open('#/home', { motion: 'no-preference' });
    await playSong(t.page);
    await tag(t.page, 1).click();
    await t.page.locator('.mv[data-phase=on]').waitFor();
    await t.video('!v.paused && v.currentTime > .1');
    assert.deepEqual(await lock(t.page), { title: '虚构歌曲1', album: 'MV', state: 'playing' });
    await press(t.page, 'pause');
    await t.video('v.paused');
    await press(t.page, 'play');
    await t.video('!v.paused');
    const during = await t.page.evaluate(async () => {
      document.querySelector('[aria-label="关闭 MV"]').click();
      await new Promise((r) => setTimeout(r, 60));
      return { open: !!document.querySelector('.mv-closing'), album: navigator.mediaSession.metadata?.album };
    });
    assert.deepEqual(during, { open: true, album: '' });
    await closed(t.page);
    await t.page.waitForFunction(() => navigator.mediaSession.playbackState === 'playing');
    await t.close();
  },
  async 切到后台键还给歌小窗除外() {
    const t = await open('#/home');
    await playSong(t.page);
    await tag(t.page, 1).click();
    await t.video('!v.paused && v.currentTime > .1');
    const hide = (hidden, small) => t.page.evaluate(({ hidden, small }) => {
      Object.defineProperty(document, 'hidden', { configurable: true, value: hidden });
      Object.defineProperty(document, 'pictureInPictureElement', { configurable: true, value: small ? document.querySelector('.mv-video video') : null });
      document.dispatchEvent(new Event('visibilitychange'));
    }, { hidden, small });
    const owner = (mv) => t.page.waitForFunction((mv) => (navigator.mediaSession.metadata?.album === 'MV') === mv, mv);
    await hide(true, true);
    await t.page.waitForTimeout(100);
    await owner(true);
    await t.video('!v.paused');
    await hide(false);
    await hide(true);
    await owner(false);
    await t.video('v.paused');
    await hide(false);
    await owner(true);
    await hide(true);
    await owner(false);
    await press(t.page, 'play');
    await closed(t.page);
    assert.equal((await audio(t.page)).paused, false);
    await t.close();
  },
  async 没问到放哪个时歌接着放() {
    for (const set of [{ infoFails: true }, { empty: true }]) {
      const t = await open('#/home');
      await playSong(t.page);
      state.infoFails = set.infoFails;
      state.infoDelay = 150;
      const kept = state.mvs[1];
      if (set.empty) state.mvs[1] = [];
      await tag(t.page, 1).evaluate((b) => b.click());
      await t.page.locator('.mv[data-phase=failed]').waitFor();
      await t.page.waitForFunction(() => !document.querySelector('audio').paused);
      await t.page.waitForTimeout(300);
      assert.equal(await t.page.locator('.mv[data-phase=failed]').count(), 1, '说明留着，不自己关掉');
      state.infoFails = false;
      state.mvs[1] = kept;
      await t.page.getByRole('button', { name: '重试' }).click();
      await t.video('!v.paused && v.currentTime > .1');
      assert.equal((await audio(t.page)).paused, true);
      await t.close();
    }
  },
  async 音箱没停时媒体键放不出MV() {
    state.stopFails = true;
    onSpeaker();
    const t = await open('#/home', { output: 'spk1', phase: 'playing' });
    await tag(t.page, 1).click();
    await t.page.locator('.mv[data-phase=held]').waitFor();
    await press(t.page, 'play');
    await t.page.waitForTimeout(300);
    assert.equal(await t.page.evaluate(() => document.querySelector('.mv-video video').paused), true);
    await t.close();
  },
  async 出问题时焦点在主按钮上() {
    for (const [n, phase, set] of [[2, 'blocked', { infoDelay: 150 }], [1, 'failed', { gone: true }], [1, 'held', { stopFails: true }]]) {
      state = { ...fresh(), ...set };
      if (phase === 'held') onSpeaker();
      const t = await open(phase === 'held' ? '#/home' : '#/library/tracks', phase === 'held' ? { output: 'spk1', phase: 'playing' } : {});
      await tag(t.page, n).evaluate((b) => b.click());
      await t.page.locator(`.mv[data-phase=${phase}]`).waitFor();
      assert.equal(await focused(t.page), phase === 'blocked' ? '回到歌曲' : '重试', phase);
      if (phase === 'failed') { // 重试以后回到播放键上
        state.gone = false;
        await t.page.keyboard.press('Enter');
        await t.video('!v.paused && v.currentTime > .1');
        assert.equal(await focused(t.page), '暂停');
      }
      await t.close();
    }
  },
  async 音箱换了歌就让开() {
    onSpeaker();
    const { page, video, close } = await open('#/home', { output: 'spk1', phase: 'playing' });
    await tag(page, 1).click();
    await video('!v.paused && v.currentTime > .1');
    await flow(page, 'talking'); // 小爱说句话不算
    await flow(page, 'playing'); // 还没报停住，是迟到的旧状态
    await page.waitForTimeout(200);
    assert.equal(await page.locator('.mv-box').count(), 1);
    await flow(page, 'playing', { other: true });
    await closed(page);
    await page.waitForTimeout(200);
    assert.deepEqual(sent('/control'), []);
    await close();
  },
  async 音箱已经停了再试就放() {
    state.stopFails = true;
    onSpeaker();
    const { page, video, close } = await open('#/home', { output: 'spk1', phase: 'playing' });
    await tag(page, 1).click();
    await page.locator('.mv[data-phase=held]').waitFor();
    await flow(page, 'paused', { over: true });
    await page.getByRole('button', { name: '重试' }).click();
    await video('!v.paused && v.currentTime > .1');
    assert.equal(state.calls.filter(([, p]) => p.endsWith('/pause')).length, 1);
    await close();
  },
  async 音箱后面没有歌不报错() {
    onSpeaker();
    state.noNext = true;
    const t = await open('#/home', { output: 'spk1', phase: 'playing' });
    await tag(t.page, 1).click();
    await t.video('!v.paused && v.duration > 80');
    await flow(t.page, 'paused');
    await finish(t.page);
    await closed(t.page);
    await t.page.waitForTimeout(400);
    assert.deepEqual(sent('/control'), ['next']);
    assert.equal(await t.page.getByText(/没能接着放/).count(), 0);
    await t.close();
  },
  async 电视只有一首时不放下一首() {
    for (const count of [1, 3]) {
      state = fresh();
      state.tv = { id: 'tv1', name: '虚构电视', paired_at: '2026-01-01T00:00:00Z', online: true, playback: { revision: 'r1', entry: 'e1', current: { id: 1, title: '虚构歌曲1', artist: '虚构歌手' }, index: 0, count, position_ms: 15000, duration_ms: 62000, phase: 'playing', seekable: true, mode: 'loop', at_ms: Date.now() } };
      const t = await open('#/home', { output: 'tv:tv1' });
      await tag(t.page, 1).click();
      await t.video('!v.paused && v.duration > 80 && v.currentTime > .1');
      await finish(t.page);
      await closed(t.page);
      await t.page.waitForTimeout(500);
      assert.deepEqual(sent('/commands'), count > 1 ? ['pause', 'next'] : ['pause']);
      await t.close();
    }
  },
  async 等的时候别处送来新歌就让开() {
    // 音箱：还在问是哪个视频、还在等它停下，两种时候都不碰新歌
    for (const set of [{ infoDelay: 900 }, { stopDelay: 900 }]) {
      state = { ...fresh(), ...set };
      onSpeaker();
      const { page, close } = await open('#/home', { output: 'spk1', phase: 'playing' });
      await tag(page, 1).evaluate((b) => b.click());
      await page.locator(`.mv[data-phase=${set.infoDelay ? 'opening' : 'hushing'}]`).waitFor();
      await flow(page, 'playing', { other: true });
      await page.locator('.mv-box').waitFor({ state: 'detached', timeout: 700 });
      await page.waitForTimeout(1000);
      assert.equal(state.calls.filter(([, p]) => p.endsWith('/pause')).length, set.infoDelay ? 0 : 1);
      assert.deepEqual(sent('/control'), []);
      await close();
    }
    // 本机：打开前放着的那首已经停下，这时又有歌响起来
    state = { ...fresh(), infoDelay: 900 };
    const { page, close } = await open('#/home');
    await playSong(page);
    await tag(page, 1).evaluate((b) => b.click());
    await page.locator('.mv[data-phase=opening]').waitFor();
    await press(page, 'nexttrack');
    await closed(page);
    await page.waitForTimeout(1000);
    assert.equal((await audio(page)).paused, false);
    assert.equal(await page.locator('.words h1').textContent(), '虚构歌曲2');
    await close();
  },
  async 按过暂停就不自己响() {
    // 页面上按、媒体键按、断流以后按；最后一次是播放的照常接着放
    const pause = (page) => page.getByRole('button', { name: '暂停', exact: true }).click();
    const cut = async (page) => { state.gone = true; await page.evaluate(() => { document.querySelector('.mv-video video').src += '&cut'; }); await page.locator('.mv[data-phase=failed]').waitFor(); };
    for (const [act, sounds] of [
      [pause, false], [(page) => press(page, 'pause'), false],
      [async (page) => { await cut(page); await press(page, 'pause'); }, false],
      [async (page) => { await pause(page); await press(page, 'play'); }, true],
      [cut, true],
    ]) {
      state = fresh();
      const { page, video, close } = await open('#/home');
      await playSong(page);
      await tag(page, 1).click();
      await page.locator('.mv[data-phase=on]').waitFor();
      await video('!v.paused && v.currentTime > .1');
      await act(page);
      await page.getByRole('button', { name: '关闭 MV' }).click();
      await closed(page);
      await page.waitForTimeout(400);
      assert.equal((await audio(page)).paused, !sounds, String(act));
      await close();
    }
  },
  async 开着换一个时断了键还能管歌() {
    state.mvs[1] = [mv(11), mv(12)];
    const { page, video, close } = await open('#/home');
    await playSong(page);
    await tag(page, 1).click();
    await page.locator('.mv[data-phase=on]').waitFor();
    await video('!v.paused && v.currentTime > .1');
    await page.getByRole('button', { name: '换一个' }).click();
    await page.locator('.mv-pick').waitFor();
    state.gone = true;
    await page.evaluate(() => { document.querySelector('.mv-video video').src += '&cut'; });
    await page.locator('.mv[data-phase=failed]').waitFor();
    await press(page, 'play');
    await page.waitForFunction(() => !document.querySelector('audio').paused);
    await closed(page);
    await press(page, 'pause');
    assert.equal((await audio(page)).paused, true);
    await close();
  },
  async 重试的迟到回复不盖掉手动选的() {
    state.mvs[1] = [mv(12, { width: 160, height: 96 }), mv(11)]; // 自动会选清晰的 11
    const { page, video, close } = await open('#/library/tracks');
    await tag(page, 1).click();
    await page.locator('.mv[data-phase=on]').waitFor();
    await video('!v.paused && v.currentTime > .1');
    state.gone = true;
    await page.evaluate(() => { document.querySelector('.mv-video video').src += '&cut'; });
    await page.locator('.mv[data-phase=failed]').waitFor();
    Object.assign(state, { gone: false, infoDelay: 1200 });
    await page.getByRole('button', { name: '重试' }).click();
    await page.getByRole('button', { name: '换一个' }).click();
    await page.getByRole('button', { name: /视频12/ }).click();
    await page.waitForTimeout(1600);
    assert.match(await page.evaluate(() => document.querySelector('.mv-video video').src), /v=12$/);
    await video('!v.paused && v.currentTime > .1');
    await close();
  },
  async 关掉又马上重开不两边响() {
    // 一种是音箱还没停稳就关掉，一种是「接着放」已经发出去、音箱还没响
    for (const set of [{ stopDelay: 900 }, { playDelay: 900 }]) {
      state = { ...fresh(), ...set };
      onSpeaker();
      const { page, video, close } = await open('#/home', { output: 'spk1', phase: 'playing' });
      const pauses = () => state.calls.filter(([, p]) => p.endsWith('/pause')).length, on = page.locator('.mv[data-phase=on]');
      await tag(page, 1).click();
      if (set.playDelay) { await on.waitFor(); await flow(page, 'paused'); }
      else await page.locator('.mv[data-phase=hushing]').waitFor();
      await page.getByRole('button', { name: '关闭 MV' }).click();
      await closed(page);
      if (set.playDelay) for (const end = Date.now() + 2000; !sent('/control').length && Date.now() < end;) await page.waitForTimeout(20);
      const before = sent('/control');
      assert.deepEqual(before, set.playDelay ? ['play'] : []);
      await tag(page, 1).click();
      await on.waitFor();
      await video('!v.paused && v.currentTime > .1');
      assert.deepEqual([sent('/control'), pauses()], [before, set.playDelay ? 2 : 1]);
      await flow(page, 'paused');
      await page.waitForTimeout(200);
      await page.getByRole('button', { name: '关闭 MV' }).click();
      await closed(page);
      await page.waitForTimeout(300);
      assert.deepEqual(sent('/control'), [...before, 'play'], '最后关掉，原来的歌接着放');
      await close();
    }
  },
  async 横屏点按钮不淡出() {
    const { page, video, close } = await open('#/library/tracks', { phone: true, side: true });
    await tag(page, 1).tap();
    await video('!v.paused && v.currentTime > .1');
    await page.waitForTimeout(1800);
    await page.getByRole('button', { name: '前进 10 秒' }).tap();
    await page.waitForTimeout(1700);
    assert.equal(await page.locator('.mv-idle').count(), 0);
    await page.locator('.mv-idle').waitFor(); // 之后不动，照常淡出
    await close();
  },
  async 睡眠定时到了不再放出来() {
    // 纯听模式里定时；点开 MV 后还在问是哪个视频时到点，问到了也不能再放起来
    state.session = { ...session, experience: { ...session.experience, mode: 'local_player' } };
    state.mvs[1] = [mv(12, { audio: 'ac3', container: 'mkv' }), mv(11)]; // 要放的不是默认那个，问到以后会重新开始放
    state.infoDelay = 1500;
    const { page, close } = await open('#/home', { clock: true });
    await page.getByRole('button', { name: '睡眠定时' }).click();
    await page.getByRole('button', { name: '15 分钟后暂停' }).click();
    await page.goto(`${base}/#/library/tracks`);
    await tag(page, 1).evaluate((b) => b.click());
    await page.locator('.mv[data-phase=opening]').waitFor();
    await page.clock.fastForward(15 * 60_000);
    await page.locator('.mv[data-phase=on]').waitFor();
    await page.waitForTimeout(400);
    assert.equal(await page.evaluate(() => document.querySelector('.mv-video video').paused), true);
    await page.getByRole('button', { name: '播放', exact: true }).click(); // 自己再点，照样能放
    await page.waitForFunction(() => !document.querySelector('.mv-video video').paused);
    await close();
  },
  async MV文件夹扫描完成后自己更新() {
    const addFolder = async (page, dir) => {
      const card = page.locator('#set-mv');
      const listed = page.waitForResponse(/folder\/browse/);
      await card.getByRole('button', { name: '添加文件夹' }).click();
      await listed;
      await page.waitForTimeout(100);
      await page.getByLabel('文件夹路径').fill(dir);
      await page.getByRole('button', { name: /^添加/ }).last().click();
      await page.getByLabel('文件夹路径').waitFor({ state: 'detached' });
    };

    // 1. 添加文件夹：扫描中先不写 0 个视频，延迟扫完后自动变成 1 个视频并更新曲库 MV 标与菜单；移除后同样及时更新。
    state.mvs = {};
    let getCount = 0;
    let mode = 'idle'; // idle -> pending -> done -> removed
    state.foldersHandler = async (method, body, json) => {
      if (method === 'PUT') {
        if (body.folders.length === 0) {
          mode = 'removed';
          state.mvs = {};
          return json({ folders: [], auto: [] });
        }
        mode = 'pending';
        getCount = 0;
        return json({ folders: body.folders.map((dir) => ({ dir, videos: 0 })), auto: [], scanning: true });
      }
      if (mode === 'pending') {
        getCount++;
        await wait(80);
        if (getCount < 2) return json({ folders: [{ dir: '/clips', videos: 0 }], auto: [], scanning: true });
        mode = 'done';
        state.mvs = { 1: [mv(11)] };
        return json({ folders: [{ dir: '/clips', videos: 1 }], auto: [] });
      }
      if (mode === 'done') return json({ folders: [{ dir: '/clips', videos: 1 }], auto: [] });
      return json({ folders: [], auto: [] });
    };
    let t = await open('#/account');
    await t.page.evaluate(() => { window.__stay = 1; });
    const goTracks = () => t.page.evaluate(() => { location.hash = '#/library/tracks'; });
    const goAccount = () => t.page.evaluate(() => { location.hash = '#/account'; });
    let card = t.page.locator('#set-mv');
    await card.getByRole('button', { name: 'MV 文件夹' }).first().click();
    await addFolder(t.page, '/clips');
    await card.getByText('正在找视频…').waitFor();
    assert.doesNotMatch(await card.innerText(), /0 个视频/, '没扫完不能把 0 个视频当结论');
    await card.getByText('1 个视频').waitFor({ timeout: 6000 });
    const askedAfterDone = state.asked.filter((p) => p === '/api/mv/folders').length;
    await t.page.waitForTimeout(2200);
    assert.equal(state.asked.filter((p) => p === '/api/mv/folders').length, askedAfterDone, '扫完就停，不再继续取');
    // 不刷新，直接切到曲库歌曲页：MV 标和歌曲菜单里的「看 MV / 更换 MV」都已出现。
    await goTracks();
    assert.equal(await t.page.evaluate(() => window.__stay), 1, '不能刷新页面');
    await tag(t.page, 1).waitFor();
    await t.page.locator('li', { hasText: '虚构歌曲1' }).getByRole('button', { name: /更多|操作/ }).last().click();
    await t.page.getByRole('button', { name: '看 MV' }).waitFor();
    await t.page.getByRole('button', { name: '更换 MV' }).waitFor();
    await t.page.keyboard.press('Escape');
    // 回到设置移除文件夹，再切回曲库：MV 标和菜单立刻消失。
    await goAccount();
    card = t.page.locator('#set-mv');
    await card.getByRole('button', { name: 'MV 文件夹' }).first().click();
    await card.getByRole('button', { name: '移除 clips' }).click();
    await card.getByText('1 个视频').waitFor({ state: 'detached' });
    await goTracks();
    assert.equal(await t.page.evaluate(() => window.__stay), 1, '不能刷新页面');
    await t.page.getByText('虚构歌曲1').first().waitFor();
    await t.page.waitForTimeout(300);
    assert.equal(await t.page.locator('.mv-tag').count(), 0, '移除后 MV 标要及时消失');
    await t.page.locator('li', { hasText: '虚构歌曲1' }).getByRole('button', { name: /更多|操作/ }).last().click();
    assert.equal(await t.page.getByRole('button', { name: /看 MV|指定 MV|更换 MV/ }).count(), 0, '移除后菜单不再有 MV 项');
    await t.close();

    // 2. 扫完确实为空才显示 0 个视频；扫描中切到曲库页也能等到 MV 标自动出现。
    state = fresh();
    state.mvs = {};
    let polls = 0;
    let emptyStarted = false;
    state.foldersHandler = async (method, body, json) => {
      if (method === 'PUT') { emptyStarted = true; polls = 0; return json({ folders: body.folders.map((dir) => ({ dir, videos: 0 })), auto: [], scanning: true }); }
      if (!emptyStarted) return json({ folders: [], auto: [] });
      polls++;
      await wait(60);
      if (polls === 1) return json({ folders: [{ dir: '/empty-like', videos: 0 }], auto: [], scanning: true });
      return json({ folders: [{ dir: '/empty-like', videos: 0 }], auto: [] });
    };
    t = await open('#/account');
    await t.page.evaluate(() => { window.__stay = 2; });
    card = t.page.locator('#set-mv');
    await card.getByRole('button', { name: 'MV 文件夹' }).first().click();
    await addFolder(t.page, '/empty-like');
    await card.getByText('正在找视频…').waitFor();
    await card.getByText('0 个视频').waitFor({ timeout: 6000 });
    // 添加后马上切到曲库页，等后台扫完后 MV 标自己出现。
    let leavePolls = 0;
    state.foldersHandler = async (method, body, json) => {
      if (method === 'PUT') { leavePolls = 0; return json({ folders: body.folders.map((dir) => ({ dir, videos: 0 })), auto: [], scanning: true }); }
      leavePolls++;
      if (leavePolls < 2) return json({ folders: [{ dir: '/clips', videos: 0 }], auto: [], scanning: true });
      state.mvs = { 1: [mv(11)] };
      return json({ folders: [{ dir: '/clips', videos: 1 }], auto: [] });
    };
    await addFolder(t.page, '/clips');
    await t.page.evaluate(() => { location.hash = '#/library/tracks'; });
    assert.equal(await t.page.evaluate(() => window.__stay), 2, '不能刷新页面');
    await tag(t.page, 1).waitFor({ timeout: 6000 });
    await t.close();

    // 3. 扫描出错要停下来不再显示正在找；旧服务端不带 scanning 保持原样且不轮询。
    state = fresh();
    state.mvs = {};
    let errStage = 0;
    state.foldersHandler = async (method, body, json) => {
      if (method === 'PUT') { errStage = 1; return json({ folders: body.folders.map((dir) => ({ dir, videos: 0 })), auto: [], scanning: true }); }
      if (errStage === 1) { errStage = 2; return json({ error: 'internal', message: '暂时读不到' }, 500); }
      return json({ folders: [], auto: [] });
    };
    t = await open('#/account');
    card = t.page.locator('#set-mv');
    await card.getByRole('button', { name: 'MV 文件夹' }).first().click();
    await addFolder(t.page, '/broken');
    await card.getByText('正在找视频…').waitFor();
    await card.getByRole('alert').getByText('暂时读不到').waitFor({ timeout: 5000 });
    await card.getByText('正在找视频…').waitFor({ state: 'detached' });
    const askedAfterErr = state.asked.filter((p) => p === '/api/mv/folders').length;
    await t.page.waitForTimeout(1600);
    assert.equal(state.asked.filter((p) => p === '/api/mv/folders').length, askedAfterErr, '出错后不再继续取');
    await t.close();

    state = fresh();
    state.mvs = {};
    state.foldersHandler = async (method, body, json) => {
      if (method === 'PUT') return json({ folders: body.folders.map((dir) => ({ dir, videos: 0 })), auto: [] });
      return json({ folders: [], auto: [] });
    };
    t = await open('#/account');
    card = t.page.locator('#set-mv');
    await card.getByRole('button', { name: 'MV 文件夹' }).first().click();
    await addFolder(t.page, '/old-srv');
    await card.getByText('0 个视频').waitFor();
    const askedOld = state.asked.filter((p) => p === '/api/mv/folders').length;
    await t.page.waitForTimeout(1600);
    assert.equal(state.asked.filter((p) => p === '/api/mv/folders').length, askedOld, '旧服务端没有 scanning 字段时不轮询');
    await t.close();

    // 4. 扫描中关闭页面后停止再取。
    state = fresh();
    state.mvs = {};
    let staying = false;
    state.foldersHandler = async (method, body, json) => {
      if (method === 'PUT') { staying = true; return json({ folders: body.folders.map((dir) => ({ dir, videos: 0 })), auto: [], scanning: true }); }
      if (staying) return json({ folders: [{ dir: '/big', videos: 0 }], auto: [], scanning: true });
      return json({ folders: [], auto: [] });
    };
    t = await open('#/account');
    card = t.page.locator('#set-mv');
    await card.getByRole('button', { name: 'MV 文件夹' }).first().click();
    await addFolder(t.page, '/big');
    await card.getByText('正在找视频…').waitFor();
    // 等到已经发出至少一次轮询请求。
    for (const end = Date.now() + 4000; state.asked.filter((p) => p === '/api/mv/folders').length < 2 && Date.now() < end;) await t.page.waitForTimeout(50);
    assert.ok(state.asked.filter((p) => p === '/api/mv/folders').length >= 2, '扫描中应已开始再取');
    await t.close();
    const afterClose = state.asked.filter((p) => p === '/api/mv/folders').length;
    await wait(2200);
    assert.equal(state.asked.filter((p) => p === '/api/mv/folders').length, afterClose, '关闭页面后必须停止再取');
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
