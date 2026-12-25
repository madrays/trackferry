// 本机播放会话、迁移、双标签页、接力与诊断的浏览器测试（假音频，不连真实服务端）。
// Run with node tests/here.browser.mjs from web/.
import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { build } from 'vite';
import { launchBrowser } from './browser.mjs';
import { NAS } from './nas.mjs';

const root = fileURLToPath(new URL('..', import.meta.url)), ENTRY = path.join(root, 'src/here-test.ts');
const bundled = await build({
  root, configFile: false, publicDir: false, logLevel: 'error', define: { 'process.env.NODE_ENV': '"production"' },
  build: { write: false, minify: false, lib: { entry: ENTRY, formats: ['iife'], name: 'hereTest' } },
  plugins: [{
    name: 'here-test', enforce: 'pre', resolveId: (id) => (id === ENTRY ? id : null),
    load: (id) => (id !== ENTRY ? null : `
      import * as h from './here';
      import * as pb from './playback';
      import * as ho from './handoff';
      import * as st from './local-player/storage';
      Object.assign(window, h, { playOn: pb.playOn, take: ho.take, give: ho.give, storage: st });
    `),
  }],
});
const code = [bundled].flat()[0].output.find((x) => x.type === 'chunk').code;

const browser = await launchBrowser();

async function world(opts = {}) {
  const nas = new NAS();
  nas.library = opts.library ?? 10;
  nas.names = Object.fromEntries(Array.from({ length: Math.min(nas.library, 30) }, (_, i) => [i + 1, { title: `歌${i + 1}`, artist: '甲', duration_ms: 90000 }]));
  const context = await browser.newContext({ serviceWorkers: 'block', viewport: { width: 1280, height: 800 } });
  const errors = [];
  let audioHandler = null;
  let sessionHook = null;

  await context.route('**/*', async (route) => {
    const q = route.request();
    const u = new URL(q.url());
    const { pathname, search } = u;
    if (q.isNavigationRequest()) return route.fulfill({ contentType: 'text/html', body: '<!doctype html><meta charset="utf-8"><body></body>' });
    if (pathname === '/api/here/audio') {
      if (audioHandler) return audioHandler(route, q, u);
      return route.fulfill({ status: 206, contentType: 'audio/mpeg', body: Buffer.alloc(64) });
    }
    if (pathname.startsWith('/api/client/v1/play-sessions')) {
      if (sessionHook && await sessionHook(route, q, pathname + search) === true) return;
      if (nas.hold) await nas.hold;
      if (nas.offline) return route.abort('failed');
      const r = nas.http(q.method(), pathname + search, q.postDataJSON());
      if (nas.loseReply) { nas.loseReply = false; return route.abort('failed'); }
      return route.fulfill({ status: r.status, json: r.json });
    }
    if (pathname.endsWith('/handoff') && q.method() === 'POST') return route.fulfill({ status: 200, json: { run_id: 99, confirmed: true } });
    return route.fulfill({ json: {} });
  });

  const openTab = async ({ listen = false, hash = '#/home', init } = {}) => {
    const p = await context.newPage();
    p.setDefaultTimeout(6000);
    p.on('pageerror', (e) => errors.push(e.message));
    await p.goto('http://localhost/' + hash);
    if (init) await p.evaluate(init);
    await p.evaluate(() => {
      const ranges = (xs) => ({ length: xs.length, start: (i) => xs[i][0], end: (i) => xs[i][1] });
      window.__audio = { playCalls: 0, loadCalls: 0, writes: [], srcs: [] };
      window.Audio = function () {
        const el = document.createElement('audio');
        let t = 0, src = '';
        const reset = () => Object.assign(el, { paused: true, seeking: false, readyState: 0, seekable: ranges([]), buffered: ranges([]), duration: NaN, ended: false, error: null });
        for (const k of ['paused', 'seeking', 'readyState', 'seekable', 'buffered', 'duration', 'ended', 'error']) Object.defineProperty(el, k, { writable: true });
        Object.defineProperties(el, {
          src: { get: () => src, set(v) { src = v; window.__audio.srcs.push(v); reset(); t = 0; } },
          currentTime: { get: () => t, set(v) { el.seeking = true; t = v; window.__audio.writes.push(v); } },
        });
        reset();
        el.play = async () => { window.__audio.playCalls++; el.paused = false; el.dispatchEvent(new Event('play')); };
        el.pause = () => { el.paused = true; queueMicrotask(() => el.dispatchEvent(new Event('pause'))); };
        el.load = () => { window.__audio.loadCalls++; reset(); t = 0; };
        window.a = el;
        window.emit = (n) => el.dispatchEvent(new Event(n));
        window.tick = (v) => { t = v; el.dispatchEvent(new Event('timeupdate')); };
        window.range = (xs) => { el.seekable = ranges(xs); el.dispatchEvent(new Event('progress')); };
        window.ready = (xs = [[0, 90]], seconds = 90) => {
          el.duration = seconds; el.readyState = 4; el.seekable = ranges(xs);
          el.dispatchEvent(new Event('loadedmetadata'));
          el.dispatchEvent(new Event('canplay'));
          if (!el.paused) el.dispatchEvent(new Event('playing'));
        };
        window.done = () => { el.seeking = false; el.dispatchEvent(new Event('seeked')); };
        return el;
      };
    });
    await p.addScriptTag({ content: code });
    await p.evaluate((isListen) => window.bindPlayer({
      authenticated: true,
      server_id: 's',
      user: { id: 1, name: '测试', role: 'admin' },
      can: { settings: true },
      experience: { mode: isListen ? 'local_player' : 'home_control', policy: 'switchable', can_change_mode: true },
    }), listen);
    return p;
  };

  return { nas, errors, openTab, setAudioHandler: (fn) => { audioHandler = fn; }, setSessionHook: (fn) => { sessionHook = fn; }, close: () => context.close() };
}

const wait = (ms = 180) => new Promise((r) => setTimeout(r, ms));
const only = process.argv[2], failed = [];
async function check(name, fn, opts) {
  if (only && !name.includes(only)) return;
  const w = await world(opts);
  try {
    await fn(w);
    assert.deepEqual(w.errors, [], '页面异常：' + w.errors.join('; '));
  } catch (e) {
    failed.push(name);
    console.error(`✖ ${name}\n  ${e.message.replaceAll('\n', '\n  ')}`);
  } finally {
    await w.close();
  }
}

await check('旧列表迁移（家庭模式）：迁完不播直接开新页仍有歌和进度，旧数据才删除', async (w) => {
  const t1 = await w.openTab({
    listen: false,
    init: () => {
      const songs = [1, 2, 3].map((id, n) => ({ key: `t${id}`, n, track_id: id, title: `旧歌${id}`, artist: '甲', duration_ms: 90000 }));
      localStorage.setItem('trackferry.here.queue', JSON.stringify({ revision: 'old-rev', songs }));
      localStorage.setItem('trackferry.here', JSON.stringify({ owner: 's:1', revision: 'old-rev', i: 1, at: 37000, list: '旧歌单', mode: 'shuffle', volume: 80, drift: false }));
    },
  });
  await wait(250);
  assert.deepEqual(await t1.evaluate(() => ({ count: hereNow().count, old: localStorage.getItem('trackferry.here'), saved: !!localStorage.getItem('trackferry.play') })), { count: 3, old: null, saved: true });
  await t1.close();
  const t2 = await w.openTab({ listen: false });
  await wait(200);
  assert.deepEqual(await t2.evaluate(() => ({ count: hereNow().count, at: hereNow().at, on: hereNow().songs[hereNow().i]?.track_id, mode: hereNow().mode })), { count: 3, at: 37000, on: 2, mode: 'shuffle' });
  assert.equal(w.nas.all.size, 1);
});

await check('旧列表迁移（纯听模式）：迁完不播直接开新页仍有歌、进度和来源，旧 IndexedDB 已删', async (w) => {
  const t1 = await w.openTab({
    listen: true,
    init: () => new Promise((resolve, reject) => {
      const req = indexedDB.open('trackferry-listen', 1);
      req.onupgradeneeded = () => req.result.createObjectStore('player');
      req.onerror = () => reject(req.error);
      req.onsuccess = () => {
        const db = req.result, tx = db.transaction('player', 'readwrite'), st = tx.objectStore('player');
        const songs = [1, 2, 3].map((id, n) => ({ key: `t${id}`, n, track_id: id, title: `纯听旧${id}`, artist: '甲', duration_ms: 90000 }));
        st.put({ revision: 'r1', songs }, 's:1/queue');
        st.put({ schema: 1, revision: 'r1', current: 't2', i: 1, at: 41000, list: '纯听旧单', drift: false, mode: 'loop', volume: 90, source: { place: { page: 'library', kind: 'playlist', id: 'p1' }, name: '纯听旧单', scroll: 0 } }, 's:1');
        tx.oncomplete = () => { db.close(); resolve(); };
      };
    }),
  });
  await wait(250);
  assert.equal(await t1.evaluate(async () => !!(await window.storage.readPlayer('s:1')).old), false);
  await t1.close();
  const t2 = await w.openTab({ listen: true });
  await wait(200);
  assert.deepEqual(await t2.evaluate(() => ({ count: hereNow().count, at: hereNow().at, on: hereNow().songs[hereNow().i]?.track_id, src: JSON.parse(localStorage.getItem('trackferry.play') ?? 'null')?.source?.name })), { count: 3, at: 41000, on: 2, src: '纯听旧单' });
  assert.equal(w.nas.all.size, 1);
});

await check('旧列表迁移：丢回包后重开用固定键不建两份，断网恢复与刷新都不丢歌和进度', async (w) => {
  // 丢回包后关页重开：服务端只建 1 份，且重开成功后才删旧列表
  w.nas.loseReply = true;
  const t1 = await w.openTab({
    listen: false,
    init: () => {
      const songs = [1, 2, 3].map((id, n) => ({ key: `t${id}`, n, track_id: id, title: `旧${id}`, artist: '甲', duration_ms: 90000 }));
      localStorage.setItem('trackferry.here.queue', JSON.stringify({ revision: 'r1', songs }));
      localStorage.setItem('trackferry.here', JSON.stringify({ owner: 's:1', revision: 'r1', i: 1, at: 15000, list: '搬家', mode: 'loop', volume: 100, drift: false }));
    },
  });
  await wait(200);
  assert.equal(await t1.evaluate(() => !!localStorage.getItem('trackferry.here')), true, '未确认收到建好前不删旧列表');
  assert.equal(w.nas.all.size, 1);
  await t1.close();

  const t2 = await w.openTab({ listen: false });
  await wait(250);
  assert.equal(w.nas.all.size, 1, '重复迁移用固定 key，服务端绝不建两份');
  assert.equal(await t2.evaluate(() => localStorage.getItem('trackferry.here')), null, '确认建好并写入后才删旧列表');
  assert.deepEqual(await t2.evaluate(() => ({ count: hereNow().count, at: hereNow().at, on: hereNow().songs[hereNow().i]?.track_id })), { count: 3, at: 15000, on: 2 });
});

await check('旧列表迁移：断网时保留旧数据，断网改进度并同页刷新后联网恢复不丢进度且删旧数据', async (w) => {
  w.nas.offline = true;
  const t1 = await w.openTab({
    listen: false,
    init: () => {
      const songs = [1, 2, 3].map((id, n) => ({ key: `t${id}`, n, track_id: id, title: `旧${id}`, artist: '甲', duration_ms: 90000 }));
      localStorage.setItem('trackferry.here.queue', JSON.stringify({ revision: 'r2', songs }));
      localStorage.setItem('trackferry.here', JSON.stringify({ owner: 's:1', revision: 'r2', i: 0, at: 22000, list: '离线搬家', mode: 'loop', volume: 100, drift: false }));
    },
  });
  await wait(200);
  assert.equal(await t1.evaluate(() => !!localStorage.getItem('trackferry.here')), true);
  assert.equal(w.nas.all.size, 0);
  // 断网期间拖动进度并刷新同一标签页
  await t1.evaluate(() => here.seek(48000));
  await t1.reload();
  await t1.addScriptTag({ content: code });
  await t1.evaluate(() => window.bindPlayer({
    authenticated: true, server_id: 's', user: { id: 1, name: '测试', role: 'admin' },
    can: { settings: true }, experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true },
  }));
  await wait(150);
  assert.equal(await t1.evaluate(() => hereNow().at), 48000, '断网刷新不应丢进度');
  assert.equal(await t1.evaluate(() => !!localStorage.getItem('trackferry.here')), true, '联网建好前不删旧列表');
  w.nas.offline = false;
  await t1.evaluate(() => dispatchEvent(new Event('online')));
  await wait(250);
  assert.equal(w.nas.all.size, 1);
  assert.equal(await t1.evaluate(() => localStorage.getItem('trackferry.here')), null, '后台重试建好后应删旧列表');
  await t1.close();
  const t2 = await w.openTab({ listen: false });
  await wait(200);
  assert.deepEqual(await t2.evaluate(() => ({ count: hereNow().count, at: hereNow().at })), { count: 3, at: 48000 });
});

await check('旧列表迁移：写不进 localStorage 时不删旧列表', async (w) => {
  const t1 = await w.openTab({
    listen: false,
    init: () => {
      const songs = [1, 2, 3].map((id, n) => ({ key: `t${id}`, n, track_id: id, title: `旧${id}`, artist: '甲', duration_ms: 90000 }));
      localStorage.setItem('trackferry.here.queue', JSON.stringify({ revision: 'r3', songs }));
      localStorage.setItem('trackferry.here', JSON.stringify({ owner: 's:1', revision: 'r3', i: 0, at: 12000, list: '配额满', mode: 'loop', volume: 100, drift: false }));
      const orig = Storage.prototype.setItem;
      Storage.prototype.setItem = function (k, v) {
        if (this === localStorage && String(k).startsWith('trackferry.play')) throw new DOMException('full', 'QuotaExceededError');
        return orig.call(this, k, v);
      };
    },
  });
  await wait(250);
  assert.equal(await t1.evaluate(() => !!localStorage.getItem('trackferry.here')), true, '新页找不到时绝不能删旧列表');
});

await check('双标签页独立会话：空闲页不建会话、操作才分叉、关页重开复用不挤掉原列表', async (w) => {
  // 先建一份「原来的列表」s1，再换成当前列表 s2
  const a = await w.openTab({ listen: false });
  await a.evaluate(async () => {
    playSongsHere('原来的列表', [1, 2].map((id) => ({ key: `t${id}`, track_id: id, title: `歌${id}`, artist: '甲', duration_ms: 90000 })), 0);
    await new Promise((r) => setTimeout(r, 150));
    await listHere({ source: 'library', order: 'added' }, { start: 1, songs: Array.from({ length: 10 }, (_, i) => ({ id: i + 1, title: `歌${i + 1}`, artist: '甲', duration_ms: 90000 })) });
    ready();
    await new Promise((r) => setTimeout(r, 150));
  });
  assert.equal(w.nas.all.size, 2);
  const [keptID, aID] = [...w.nas.all.keys()];

  // 开新标签页 B 但不操作：不建新会话，不挤掉原来的列表
  const bIdle = await w.openTab({ listen: false });
  await wait(150);
  assert.equal(w.nas.all.size, 2, '只打开不播放不改列表不应建新会话');
  await bIdle.close();

  // 开标签页 B 并实际操作：A 活着，B 应建独立会话 s3，且 A 与 B 互不干扰
  const b = await w.openTab({ listen: false });
  await wait(100);
  await b.evaluate(async () => {
    here.jump('t6');
    ready();
    await new Promise((r) => setTimeout(r, 180));
  });
  assert.equal(w.nas.all.size, 3, 'B 首次播放应建自己的独立会话');
  assert.equal(w.nas.all.has(keptID), true, '原来的列表仍在');
  const tabSessionID = (p, label) => p.evaluate((name) => {
    const raw = sessionStorage.getItem('trackferry.play');
    if (!raw) throw new Error(`${name}: sessionStorage 为空，here=${JSON.stringify({ count: hereNow().count, i: hereNow().i, on: hereNow().on })} ls=${localStorage.getItem('trackferry.play')}`);
    return JSON.parse(raw).line.id;
  }, label);
  const bID = await tabSessionID(b, 'b');
  assert.notEqual(bID, aID);

  // A 推进进度后，B 插播歌 99：插在 B 的歌 6 后，A 的列表不受影响；A 清空不影响 B
  await a.evaluate(async () => {
    for (let k = 1; k <= 4; k++) { tick(k * 5); await new Promise((r) => setTimeout(r, 40)); }
  });
  await b.evaluate(async () => {
    playHere({ key: 't99', track_id: 99, title: '歌99', artist: '甲', duration_ms: 90000 }, 'next');
    await new Promise((r) => setTimeout(r, 150));
  });
  const bOrder = w.nas.ids(w.nas.all.get(bID));
  assert.equal(bOrder.indexOf(99), bOrder.indexOf(6) + 1, `B 的 99 应插在歌 6 后，实得 ${bOrder}`);
  assert.equal(w.nas.ids(w.nas.all.get(aID)).includes(99), false, 'A 不受 B 插播影响');

  await a.evaluate(async () => { here.clearUpcoming(); await new Promise((r) => setTimeout(r, 150)); });
  assert.equal(w.nas.ids(w.nas.all.get(aID)).length, 1);
  assert.equal(w.nas.ids(w.nas.all.get(bID)).length, 11, 'A 清空不能盖掉 B');

  // B 成为最近使用的会话，然后关掉 A 和 B；重开 C 并操作应直接复用 bID，不再新建，不挤掉原来的列表
  await b.evaluate(async () => { here.jump('t3'); ready(); await new Promise((r) => setTimeout(r, 150)); });
  await a.close();
  await b.close();
  const c = await w.openTab({ listen: false });
  await wait(120);
  await c.evaluate(async () => {
    here.jump('t2');
    ready();
    await new Promise((r) => setTimeout(r, 200));
  });
  const cID = await tabSessionID(c, 'c');
  assert.equal(cID, bID, '原页已关闭，重开操作应复用原会话');
  assert.equal(w.nas.all.has(keptID), true, '重开操作不能挤掉原来的列表');

  // 刷新同一页 C（sessionStorage 保留）：仍接着用原会话 bID，不新建副本
  await c.reload();
  await c.addScriptTag({ content: code });
  await c.evaluate(() => window.bindPlayer({
    authenticated: true, server_id: 's', user: { id: 1, name: '测试', role: 'admin' },
    can: { settings: true }, experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true },
  }));
  await wait(120);
  await c.evaluate(async () => { here.seek(25000); await new Promise((r) => setTimeout(r, 150)); });
  assert.equal(await tabSessionID(c, 'c-reload'), bID, '同页刷新应继续使用原会话');
  assert.equal(w.nas.all.has(keptID), true, '同页刷新不能挤掉原来的列表');
});

await browser.close();
if (failed.length) { console.error(`${failed.length} 项没过`); process.exit(1); }
console.log('本机播放会话、迁移、双标签页、接力与诊断测试通过');
