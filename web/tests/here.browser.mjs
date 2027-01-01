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
      import { leave } from './mv';
      import { lookAt } from './ear';
      import { createElement } from 'react';
      import { createRoot } from 'react-dom/client';
      import { PreloadOptions } from './components/PreloadCard';
      Object.assign(window, h, { playOn: pb.playOn, take: ho.take, give: ho.give, storage: st, leave, lookAt,
        options: () => createRoot(document.body.appendChild(document.createElement('main'))).render(createElement(PreloadOptions)) });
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
        // Capability belongs to the playback element, not the volume probe.
        el.canPlayType = (type) => type === 'audio/mpeg' || window.supportsOpus && type.includes('opus') ? 'probably' : '';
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
        window.buffer = (xs) => { el.buffered = ranges(xs); el.dispatchEvent(new Event('progress')); };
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

await check('会话恢复：新页可继续翻长列表，窗口变化只读不接管', async (w) => {
  const a = await w.openTab();
  await a.evaluate(() => listHere({ source: 'library' }, { start: 1 }));
  await a.waitForFunction(() => JSON.parse(localStorage.getItem('trackferry.play'))?.line.id);
  const b = await w.openTab();
  assert.equal(await b.evaluate(() => hereNow().more), true);
  w.nas.boot++;
  const before = w.nas.sent.length;
  w.setSessionHook(async (route) => {
    if (w.nas.sent.length - before < 5) return false;
    await route.abort(); return true;
  });
  await b.evaluate(() => here.more());
  await b.waitForFunction(() => hereNow().songs.some((x) => x.track_id === 350));
  const reads = w.nas.sent.slice(before);
  assert.ok(reads.length <= 4 && reads.every((x) => x.method === 'GET'));
  assert.equal(w.nas.all.size, 1);
}, { library: 700 });

await check('会话恢复：放回别页的列表不抢占，清空只清自己的', async (w) => {
  const a = await w.openTab();
  await a.evaluate(() => {
    playSongsHere('甲', [1, 2, 3].map((id) => ({ key: 't' + id, track_id: id, title: '歌' + id, artist: '甲', duration_ms: 90000 })), 1);
    ready();
  });
  await a.waitForFunction(() => JSON.parse(sessionStorage.getItem('trackferry.play'))?.line.id);
  await a.evaluate(() => { tick(12); here.toggle(); });
  await wait();
  const original = w.nas.now;
  assert.equal(original.position, 12000);
  const b = await w.openTab();
  await b.evaluate(() => playSongsHere('乙', [{ key: 't5', track_id: 5, title: '歌5', artist: '甲', duration_ms: 90000 }]));
  await b.waitForFunction(() => JSON.parse(sessionStorage.getItem('trackferry.play'))?.line.id);
  const before = original.seq;
  const calls = await b.evaluate(() => __audio.playCalls);
  await b.evaluate((id) => here.back(id), original.id);
  await wait();
  const idle = original.seq;
  assert.deepEqual(await b.evaluate(() => [hereSong(hereNow()).track_id, hereNow().at, hereNow().on, __audio.playCalls]), [2, 12000, false, calls]);
  await b.evaluate(() => here.clearUpcoming());
  await wait();
  assert.deepEqual(w.nas.ids(original), [1, 2, 3]);
  assert.deepEqual(w.nas.ids(), [2]);
  assert.equal(idle, before, '放回本身不报位置');
});

await check('会话恢复：离线插播后关页，新页播放才补发，补发前也看得到插入的歌', async (w) => {
  const a = await w.openTab();
  await a.evaluate(() => playSongsHere('甲', [1, 2, 3].map((id) => ({ key: 't' + id, track_id: id, title: '歌' + id, artist: '甲', duration_ms: 90000 }))));
  await a.waitForFunction(() => JSON.parse(localStorage.getItem('trackferry.play'))?.line.id);
  w.nas.offline = true;
  await a.evaluate(() => playHere({ key: 't7', track_id: 7, title: '歌7', artist: '甲', duration_ms: 90000 }, 'next'));
  await a.close();
  w.nas.offline = false;
  const b = await w.openTab();
  assert.deepEqual(await b.evaluate(() => [hereNow().songs[1].track_id, __audio.playCalls]), [7, 0]);
  assert.deepEqual(w.nas.ids(), [1, 2, 3]);
  await b.evaluate(() => here.toggle());
  await b.waitForFunction(() => {
    const line = JSON.parse(sessionStorage.getItem('trackferry.play'))?.line;
    return line?.id && !line.shared && !line.ops.length;
  });
  assert.deepEqual(w.nas.ids(), [1, 7, 2, 3]);
  assert.equal(w.nas.all.size, 1);
});

await check('会话恢复：旧版五百首迁移后重登，保住整份和进度，进度存盘不反复写大列表', async (w) => {
  const a = await w.openTab({ init: () => {
    const songs = Array.from({ length: 500 }, (_, n) => ({ key: 't' + (n + 1), track_id: n + 1, title: '旧歌' + n, artist: '甲', duration_ms: 90000 }));
    localStorage.setItem('trackferry.here', JSON.stringify({ owner: 's:1', songs, i: 0, at: 12000, mode: 'order', drift: false }));
  } });
  await a.waitForFunction(() => !localStorage.getItem('trackferry.here'));
  const writes = await a.evaluate(() => {
    const put = Storage.prototype.setItem, sizes = [];
    Storage.prototype.setItem = function (key, value) { sizes.push(value.length); put.call(this, key, value); };
    for (const ms of [13000, 14000, 15000]) here.seek(ms);
    return sizes;
  });
  assert.ok(writes.length >= 3 && Math.max(...writes) < 4000, '仅进度变化时应只写小记录');
  await a.close();
  w.nas.all.clear(); // 退出登录时服务端删掉全部会话
  const b = await w.openTab();
  assert.deepEqual(await b.evaluate(() => [hereNow().count, hereNow().at, __audio.playCalls]), [500, 15000, 0]);
  await b.evaluate(() => here.toggle());
  await b.waitForFunction(() => JSON.parse(sessionStorage.getItem('trackferry.play'))?.line.id && !JSON.parse(sessionStorage.getItem('trackferry.play')).line.shared);
  assert.equal(w.nas.ids().length, 500);
  assert.deepEqual(w.nas.ids(), Array.from({ length: 500 }, (_, i) => i + 1));
  assert.equal(w.nas.now.position, 15000);
});

await check('会话恢复：手选列表超过存储配额仍能播放、切歌', async (w) => {
  const a = await w.openTab({ init: () => {
    const put = Storage.prototype.setItem;
    window.tooBig = 0;
    Storage.prototype.setItem = function (key, value) {
      if (value.length > 10000) { window.tooBig++; throw new DOMException('full', 'QuotaExceededError'); }
      put.call(this, key, value);
    };
  } });
  await a.evaluate(() => {
    playSongsHere('手选', Array.from({ length: 700 }, (_, i) => ({ key: 't' + (i + 1), track_id: i + 1, title: '歌' + i, artist: '甲', duration_ms: 90000 })));
    ready(); here.next();
  });
  await a.waitForFunction(() => hereNow().songs[hereNow().i]?.slot !== undefined);
  assert.deepEqual(await a.evaluate(() => [hereSong(hereNow()).track_id, hereNow().count, __audio.playCalls]), [2, 700, 2]);
  assert.equal(w.nas.ids().length, 700);
  assert.deepEqual(await a.evaluate(() => {
    const before = tooBig;
    for (const v of [80, 90, 100]) here.volume(v);
    return [before > 0, tooBig - before];
  }), [true, 0], '存不下也不能每次存进度都重试大列表');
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

await check('接力：小列表略过已删/放不了的歌且保持当前歌与顺序，未建好长列表走 relay', async (w) => {
  // 7a: 第 2 首已从曲库删除（id=0, playable=false），当前放第 3 首，接力应略过第 2 首且保持 [1, 3, 4] 与 index=1
  w.setSessionHook(async (route, q, p) => {
    const r = w.nas.http(q.method(), p, q.postDataJSON());
    if (r.json?.window) {
      r.json.window = r.json.window.map((e) => (e.id === 2 ? { slot: e.slot, index: e.index, round: e.round, kind: e.kind, playable: false, why: '曲库里没有这首歌了' } : e));
    }
    await route.fulfill({ status: r.status, json: r.json });
    return true;
  });
  const t = await w.openTab({ listen: false });
  const r7a = await t.evaluate(async () => {
    playSongsHere('小单', [1, 2, 3, 4].map((id) => ({ key: `t${id}`, track_id: id, title: `歌${id}`, artist: '甲', duration_ms: 90000 })), 2);
    ready();
    await new Promise((r) => setTimeout(r, 150));
    const tr = hereTransfer();
    const taken = await window.take('here');
    await window.give(taken, 'spk1', new AbortController().signal);
    return { ids: tr?.items?.map((x) => x.id), index: tr?.index, relay: !!tr?.relay };
  });
  assert.deepEqual(r7a, { ids: [1, 3, 4], index: 1, relay: false });

  // 7b: 1000 首长列表建会话未返回前接力，应走 relay 等建好并带走完整会话
  const w2 = await world({ library: 1000 });
  try {
    let release;
    w2.nas.hold = new Promise((r) => { release = r; });
    const t2 = await w2.openTab({ listen: false });
    const pending = t2.evaluate(async () => {
      const page50 = Array.from({ length: 50 }, (_, i) => ({ id: i + 1, title: `歌${i + 1}`, artist: '甲', duration_ms: 90000 }));
      await listHere({ source: 'library', order: 'added' }, { start: 1, songs: page50, part: true });
      ready();
      const tr = hereTransfer();
      if (!tr?.relay) return { hasRelay: false, itemsLen: tr?.items?.length };
      const from = await tr.relay();
      return { hasRelay: true, from };
    });
    await wait(120);
    w2.nas.hold = undefined;
    release();
    const r7b = await pending;
    assert.equal(r7b.hasRelay, true, '长列表未建好会话时接力必须走 relay');
    assert.deepEqual(r7b.from, { session: w2.nas.now.id });
  } finally {
    await w2.close();
  }
});

await check('接回本机：中途拖动停播并还原原列表不双播，relay 确认失败清理幽灵会话', async (w) => {
  const t = await w.openTab({ listen: false });
  const res8a = await t.evaluate(async () => {
    playSongsHere('原列表', [1, 2].map((id) => ({ key: `t${id}`, track_id: id, title: `原歌${id}`, artist: '甲', duration_ms: 90000 })), 0);
    ready();
    await new Promise((r) => setTimeout(r, 120));
    const tvSongs = [8, 9].map((id) => ({ id, title: `电视歌${id}`, artist: '乙', duration_ms: 90000 }));
    let released = false;
    const p = receiveHere(tvSongs, 0, 7000, { mode: 'loop', list: '电视列表' }, new AbortController().signal, async () => { released = true; })
      .then(() => 'ok', (e) => e.message);
    here.seek(36000);
    ready(); done(); tick(36); tick(36.2);
    const msg = await p;
    return { msg, released, localPlaying: hereNow().on, localList: hereNow().list, localSong: hereNow().songs[hereNow().i]?.track_id, seeking: hereNow().seeking };
  });
  assert.deepEqual(res8a, { msg: '本机播放已变化，电视继续播放', released: false, localPlaying: false, localList: '原列表', localSong: 1, seeking: null });

  const w2 = await world({ library: 500 });
  try {
    const t2 = await w2.openTab({ listen: false });
    const res8b = await t2.evaluate(async () => {
      playSongsHere('原列表', [{ key: 't1', track_id: 1, title: '原歌1', artist: '甲', duration_ms: 90000 }], 0);
      ready();
      await new Promise((r) => setTimeout(r, 120));
      const tvOne = [{ id: 8, title: '长列表歌8', artist: '乙', duration_ms: 90000 }];
      const p = receiveHere(tvOne, 0, 7000, { mode: 'loop', list: '超长电视' }, new AbortController().signal,
        async () => { throw new Error('音箱没确认暂停'); },
        { output: 'd1', run_id: 42 }).then(() => 'ok', (e) => e.message);
      ready(); done(); tick(7); tick(7.2);
      const err = await p;
      await new Promise((r) => setTimeout(r, 150));
      return { err, restoredList: hereNow().list, restoredSong: hereNow().songs[hereNow().i]?.track_id };
    });
    assert.deepEqual(res8b, { err: '音箱没确认暂停', restoredList: '原列表', restoredSong: 1 });
    assert.equal(w2.nas.all.size, 1, '失败的 relay 接力会话必须从服务端删掉，不能留幽灵会话');
  } finally {
    await w2.close();
  }
});

await check('纯听模式来源胶囊：专辑立即显示名字，歌单无 snapshot 回包后补齐真名', async (w) => {
  w.setSessionHook(async (route, q, p) => {
    const body = q.postDataJSON();
    const r = w.nas.http(q.method(), p, body);
    if (body?.source?.type === 'playlist' && r.json) r.json.list = '深夜歌单';
    await route.fulfill({ status: r.status, json: r.json });
    return true;
  });
  const t = await w.openTab({ listen: true, hash: '#/library/album/a1' });
  const r9a = await t.evaluate(async () => {
    const tracks = [1, 2, 3].map((id) => ({ id, title: `歌${id}`, artist: '甲', duration_ms: 90000 }));
    await window.playOn('here', {
      collection: { source: 'album', id: 'a1' },
      start: 1,
      song: { key: 't1', track_id: 1, title: '歌1', artist: '甲', duration_ms: 90000 },
      snapshot: { list: '专辑“夜航船”', tracks },
    });
    const immediate = JSON.parse(sessionStorage.getItem('trackferry.play') ?? 'null')?.source?.name;
    await new Promise((r) => setTimeout(r, 150));
    const after = JSON.parse(sessionStorage.getItem('trackferry.play') ?? 'null')?.source?.name;
    return { immediate, after };
  });
  assert.deepEqual(r9a, { immediate: '专辑“夜航船”', after: '专辑“夜航船”' });

  const r9b = await t.evaluate(async () => {
    await window.playOn('here', {
      collection: { source: 'playlist', id: 'p1' },
      ref: 'r1',
      song: { key: 't1', track_id: 1, title: '歌1', artist: '甲', duration_ms: 90000 },
    });
    await new Promise((r) => setTimeout(r, 150));
    return JSON.parse(sessionStorage.getItem('trackferry.play') ?? 'null')?.source?.name;
  });
  assert.equal(r9b, '深夜歌单', '服务端回包后纯听来源名应补齐歌单真名');
});

for (const action of ['另一页接手', '暂停时定时到点', '合盖期间定时到点']) {
  await check('搜索跳转 · ' + action, async (w) => {
    const a = await w.openTab();
    await a.evaluate(async () => {
      await listHere({ source: 'library' }, { start: 1 });
      ready();
      here.toggle();
    });
    const release = Promise.withResolvers();
    w.setSessionHook(async (_, req, path) => {
      if (req.method() === 'GET' && path.includes('/window?')) await release.promise;
      return false;
    });
    const pending = a.waitForRequest('**/window?*around=*');
    const jump = a.evaluate(async () => {
      const signal = new AbortController().signal;
      const found = await here.find('歌999', signal);
      return here.jumpFound(found.songs[0], found.version, signal);
    });
    await pending;
    if (action === '另一页接手') {
      const b = await w.openTab();
      await b.evaluate(() => playHere({ key: 't8', track_id: 8, title: '歌8', duration_ms: 90000 }));
      await b.waitForFunction(() => JSON.parse(localStorage.getItem('trackferry.play')).line.count < 1000);
    } else if (action === '暂停时定时到点') {
      await a.evaluate(() => sleepAfter(0.0001));
      await wait(40);
    } else {
      await a.evaluate(() => {
        sleepAfter(1);
        const now = Date.now();
        Date.now = () => now + 3600000;
      });
    }
    const before = await a.evaluate(() => localStorage.getItem('trackferry.play.tab'));
    release.resolve();
    assert.equal(await jump, false);
    assert.deepEqual(await a.evaluate(() => [__audio.playCalls, hereNow().on, hereSong(hereNow()).track_id,
      localStorage.getItem('trackferry.play.tab')]), [1, false, 1, before]);
  }, { library: 1000 });
}

for (const shuffled of [true, false]) {
  await check('搜索跳转 · 借用千首' + (shuffled ? '随机列表' : '含插播列表'), async (w) => {
    const a = await w.openTab();
    await a.evaluate(async (random) => {
      await listHere({ source: random ? 'library_random' : 'library' }, { start: 1 });
      if (!random) playHere({ key: 't1001', title: '歌1001', artist: '甲', duration_ms: 90000, track_id: 1001 }, 'last');
    }, shuffled);
    await a.waitForFunction(() => !JSON.parse(localStorage.getItem('trackferry.play')).line.ops.length);
    const id = w.nas.now.id, before = w.nas.ids(), target = shuffled ? 501 : 1001;
    const b = await w.openTab();
    const jump = () => b.evaluate(async (song) => {
      const signal = new AbortController().signal;
      const found = await here.find('歌' + song, signal);
      return here.jumpFound(found.songs[0], found.version, signal).catch(() => false);
    }, target);
    assert.equal(await jump(), false, '原页仍在，不能抢走列表或另建');
    assert.equal(await b.evaluate(() => __audio.playCalls), 0);
    await a.close();
    const reported = b.waitForResponse((r) => r.url().endsWith('/' + id + '/ops') && r.ok());
    assert.equal(await jump(), true);
    await reported;
    assert.deepEqual(await b.evaluate(() => [__audio.playCalls, hereSong(hereNow()).index, hereSong(hereNow()).track_id]),
      [1, before.indexOf(target), target]);
    assert.deepEqual([w.nas.all.size, w.nas.now.id, w.nas.playing()], [1, id, target]);
    assert.deepEqual(w.nas.ids(), before);
  }, { library: 1000 });
}

for (const target of [1001, 2]) {
  await check('搜索跳转 · 离线插播关页后跳到' + target, async (w) => {
    const a = await w.openTab();
    await a.evaluate(() => listHere({ source: 'library' }, { start: 1 }));
    const id = w.nas.now.id;
    w.nas.offline = true;
    await a.evaluate(() => playHere({ key: 't1001', title: '插播曲', artist: '甲', track_id: 1001, duration_ms: 90000 }, 'next'));
    await a.close();
    w.nas.offline = false;
    const b = await w.openTab();
    const reported = b.waitForResponse(async (r) => r.url().endsWith('/' + id + '/ops') && r.ok() &&
      (await r.json()).index === (target === 1001 ? 1 : 2));
    assert.equal(await b.evaluate(async (song) => {
      const signal = new AbortController().signal;
      const result = await here.find(song === 1001 ? '插播曲' : '歌2', signal);
      return here.jumpFound(result.songs[0], result.version, signal);
    }, target), true);
    await reported;
    await b.waitForFunction(() => !JSON.parse(sessionStorage.getItem('trackferry.play')).line.ops.length);
    await b.waitForFunction((song) => hereSong(hereNow()).track_id === song && hereSong(hereNow()).slot !== undefined, target);
    assert.deepEqual([w.nas.now.id, w.nas.all.size, w.nas.ids().slice(0, 4), w.nas.playing()], [id, 1, [1, 1001, 2, 3], target]);
  }, { library: 1000 });
}

await check('断网续播 · 换输出再切回，不依赖 stalled 先到', async (w) => {
  const p = await w.openTab();
  await p.evaluate(async () => {
    await listHere({ source: 'library' }, { start: 1 });
    ready();
    tick(25);
    lookAt('tv:demo');
    lookAt('here');
    a.error = { code: 2 };
    emit('error');
    await bindPlayer({ authenticated: true, server_id: 's', user: { id: 1 } });
    ready();
    done();
  });
  assert.deepEqual(await p.evaluate(() => [__audio.playCalls, hereNow().on, hereNow().at]), [1, false, 25000]);
});

for (const action of ['续播', '暂停', '停止', '切歌', '换输出', '接力', '另一页接手', '登录失效', '定时到点', '过夜', '手动继续', '拦截', '无法定位', '加载中暂停', '再次离线']) {
  await check('断网续播 · ' + action, async (w) => {
    const p = await w.openTab();
    const other = action === '另一页接手' && await w.openTab();
    await p.evaluate(() => {
      playSongsHere('两首', [1, 2].map(id => ({ key: 't' + id, track_id: id, title: '歌' + id, duration_ms: 90000 })));
      ready();
      tick(27);
    });
    await p.waitForFunction(() => JSON.parse(sessionStorage.getItem('trackferry.play')).line.id);
    await p.context().setOffline(true);
    await p.waitForFunction(() => !navigator.onLine);
    await p.evaluate(async (action) => {
      a.error = { code: 2 };
      emit('error');
      emit('error');
      if (!hereNow().reconnecting || !a.paused) throw Error('断网时没有停在断点');
      if (action === '暂停') here.toggle();
      if (action === '停止') here.stop();
      if (action === '切歌') here.next();
      if (action === '换输出') { lookAt('tv:demo'); lookAt('here'); }
      if (action === '接力') await give(await take('here'), 'demo', new AbortController().signal);
      if (action === '定时到点') sleepAfter(1);
      if (action === '过夜' || action === '定时到点') {
        const now = Date.now();
        Date.now = () => now + (action === '过夜' ? 36000000 : 60000);
      }
    }, action);
    if (other) {
      await other.evaluate(() => playHere({ key: 't3', track_id: 3, title: '歌3', duration_ms: 90000 }));
      await p.waitForFunction(() => !hereNow().on);
    }
    await p.context().setOffline(false);
    await p.waitForFunction(() => navigator.onLine);
    await p.evaluate(async (action) => {
      if (action === '手动继续') { here.toggle(); here.toggle(); }
      for (let n = 0; n < 2; n++) {
        dispatchEvent(new Event('online'));
        await bindPlayer(action === '登录失效' ? null : { authenticated: true, server_id: 's', user: { id: 1 } });
      }
      if (action === '加载中暂停') here.toggle();
      if (action === '拦截') a.play = async () => { __audio.playCalls++; throw new DOMException('', 'NotAllowedError'); };
    }, action);
    if (action === '再次离线') {
      await p.context().setOffline(true);
      // 仅有离线通知不能打断新流。媒体再次确认断流才等下一次登录检查。
      await p.evaluate(() => { a.error = { code: 2 }; emit('error'); });
      await p.context().setOffline(false);
      await p.evaluate(() => bindPlayer({ authenticated: true, server_id: 's', user: { id: 1 } }));
    }
    const result = await p.evaluate(async (action) => {
      ready(action === '无法定位' ? [] : [[0, 90]]);
      done();
      emit('canplay');
      if (!a.paused) emit('playing');
      await Promise.resolve();
      return [__audio.playCalls, __audio.srcs.length, hereNow().on, hereNow().at, hereSong(hereNow())?.track_id];
    }, action);
    const changed = action === '切歌', gone = action === '停止' || action === '登录失效';
    const playing = changed || action === '手动继续' || action === '续播' || action === '再次离线';
    const tried = playing || action === '拦截';
    const reload = tried || ['无法定位', '加载中暂停'].includes(action);
    assert.deepEqual(result, [tried ? 2 : 1, action === '再次离线' ? 3 : reload ? 2 : 1, playing, gone || changed ? 0 : 27000, gone ? undefined : changed ? 2 : 1]);
  });
}

await check('播放错误区分：网络抖动和登录过期停下说明，解不开的坏文件仍跳过且连坏 5 首停', async (w) => {
  // 10a: 网络错误（MEDIA_ERR_NETWORK=2）且诊断恢复 206 OK -> 停下说明，不跳过
  w.setAudioHandler((route) => route.fulfill({ status: 206, contentType: 'audio/mpeg', body: Buffer.alloc(16) }));
  const t10a = await w.openTab({ listen: false });
  const r10a = await t10a.evaluate(async () => {
    playSongsHere('五首', [1, 2, 3, 4, 5].map((id) => ({ key: `t${id}`, track_id: id, title: `歌${id}`, artist: '甲', duration_ms: 90000 })), 0);
    a.error = { code: 2 };
    emit('error');
    await new Promise((r) => setTimeout(r, 120));
    return { on: hereNow().songs[hereNow().i]?.track_id, playing: hereNow().on, said: hereNow().said?.text };
  });
  assert.equal(r10a.on, 1, '网络抖动不应跳过当前歌');
  assert.equal(r10a.playing, false);
  assert.match(r10a.said, /网络/);

  // 10b: 诊断返回 JSON 401 -> 停在第 1 首并说明，不再连跳
  w.setAudioHandler((route) => route.fulfill({ status: 401, json: { error: 'unauthorized', message: '请先登录' } }));
  const t10b = await w.openTab({ listen: false });
  const r10b = await t10b.evaluate(async () => {
    playSongsHere('五首', [1, 2, 3, 4, 5].map((id) => ({ key: `t${id}`, track_id: id, title: `歌${id}`, artist: '甲', duration_ms: 90000 })), 0);
    a.error = { code: 4 };
    emit('error');
    await new Promise((r) => setTimeout(r, 120));
    return { on: hereNow().songs[hereNow().i]?.track_id, playing: hereNow().on, said: hereNow().said?.text };
  });
  assert.deepEqual(r10b, { on: 1, playing: false, said: '《歌1》请先登录' });

  // 10c: 确实解不开的文件（MEDIA_ERR_DECODE=3），即使诊断 206 OK 也要跳过，连着 5 首解不开就停
  w.setAudioHandler((route) => route.fulfill({ status: 206, contentType: 'audio/mpeg', body: Buffer.alloc(16) }));
  const t10c = await w.openTab({ listen: false });
  const r10c = await t10c.evaluate(async () => {
    playSongsHere('六首', [1, 2, 3, 4, 5, 6].map((id) => ({ key: `t${id}`, track_id: id, title: `歌${id}`, artist: '甲', duration_ms: 90000 })), 0);
    const seen = [];
    for (let k = 0; k < 6; k++) {
      seen.push(hereNow().songs[hereNow().i]?.track_id);
      if (!hereNow().on) break;
      a.error = { code: k === 0 ? 3 : 4 };
      emit('error');
      await new Promise((r) => setTimeout(r, 80));
    }
    return { seen, finalOn: hereNow().songs[hereNow().i]?.track_id, playing: hereNow().on };
  });
  assert.deepEqual(r10c, { seen: [1, 2, 3, 4, 5, 5], finalOn: 5, playing: false });
});

await check('一家音源连不上时跳过这首接着放，连着 5 首才停；TrackFerry 自己的问题仍立刻停', async (w) => {
  const cut = '暂时连不上音源，请稍后再试';
  for (let n = 0; n < 7; n++) w.nas.names[`test:${n}`] = { title: `歌${n + 1}`, artist: '甲', duration_ms: 90000 };
  let reply = (route) => route.fulfill({ status: 503, json: { error: 'source_unavailable', message: cut } });
  w.setAudioHandler((route, q, u) => (u.searchParams.has('online') ? reply(route) : route.fulfill({ status: 206, contentType: 'audio/mpeg', body: Buffer.alloc(16) })));
  const play = async (kinds, code = 4) => {
    const t = await w.openTab({ listen: false });
    const r = await t.evaluate(async ({ kinds, code }) => {
      playSongsHere('混放', [...kinds].map((k, n) => ({ key: `k${n}`, ...(k === '线' ? { online: `test:${n}` } : { track_id: n + 1 }), title: `歌${n + 1}`, artist: '甲', duration_ms: 90000 })), 0);
      const seen = [];
      for (let k = 0; k < 12 && hereNow().on; k++) {
        const x = hereNow().songs[hereNow().i];
        seen.push(x.title);
        if (!x.online) { ready(); break; }
        a.error = { code };
        emit('error');
        await new Promise((r) => setTimeout(r, 100));
      }
      return { seen, playing: hereNow().on, said: hereNow().said?.text };
    }, { kinds, code });
    await t.close();
    return r;
  };
  assert.deepEqual(await play('线线本'), { seen: ['歌1', '歌2', '歌3'], playing: true, said: `《歌2》${cut}` });
  assert.deepEqual(await play('线线线线线线线'), { seen: ['歌1', '歌2', '歌3', '歌4', '歌5'], playing: false, said: `《歌5》${cut}` });
  assert.deepEqual(await play('线线线'), { seen: ['歌1', '歌2', '歌3'], playing: false, said: `《歌3》${cut}` });
  for (const [fail, why] of [
    [(route) => route.fulfill({ status: 503, json: { error: 'busy', message: '服务正忙' } }), '服务正忙'],
    [(route) => route.fulfill({ status: 429, json: { error: 'too_many', message: '太频繁了' } }), '太频繁了'],
    [(route) => route.fulfill({ status: 503, body: '<html>网关</html>' }), '连不上 TrackFerry'],
    [(route) => route.abort('failed'), '连不上 TrackFerry'],
  ]) {
    reply = fail;
    assert.deepEqual(await play('线本', 2), { seen: ['歌1'], playing: false, said: `《歌1》${why}` });
  }
});

const unavailable = (route) => route.fulfill({ status: 503, json: { error: 'source_unavailable', message: '音源断开' } });

await check('音源断开时单曲循环留在本首，仍能手动切下一首', async (w) => {
  w.setAudioHandler(unavailable);
  const t = await w.openTab();
  await t.evaluate(() => {
    here.mode('one');
    playSongsHere('混放', [
      { key: 'test:1', online: 'test:1', title: '线上', artist: '甲', duration_ms: 90000 },
      { key: 't2', track_id: 2, title: '本地', artist: '甲', duration_ms: 90000 },
    ]);
    a.error = { code: 4 };
    emit('error');
  });
  await t.waitForFunction(() => (hereNow().said && !hereNow().waiting) || hereNow().i !== 0);
  assert.deepEqual(await t.evaluate(() => [hereSong(hereNow()).online, hereNow().on, __audio.srcs.length]), ['test:1', false, 1]);
  await t.evaluate(() => here.next());
  assert.equal(await t.evaluate(() => hereSong(hereNow()).track_id), 2);
});

for (const listen of [false, true]) {
  await check('换版本失败保留最后选的进度和播放状态（' + (listen ? '纯听' : '家庭') + '）', async (w) => {
    w.setAudioHandler(unavailable);
    const t = await w.openTab({ listen });
    await t.evaluate(() => {
      playSongsHere('两首', [1, 2].map((id) => ({ key: 't' + id, track_id: id, title: '歌' + id, artist: '甲', duration_ms: 90000 })));
      ready();
    });
    await t.waitForFunction(() => hereSong(hereNow()).slot !== undefined);
    for (const [action, initial, playing, seconds] of [
      ['播放中', true, true, 17], ['已暂停', false, false, 17],
      ['暂停后拖动', true, false, 42], ['继续后拖动', false, true, 42],
      ['新版较短', true, true, 42],
      ['打开 MV', true, false, 17], ['睡眠到点', true, false, 17],
      ['暂停时已就绪', true, false, 17],
    ]) {
      await t.evaluate(({ initial, action }) => {
        tick(17);
        if (hereNow().on !== initial) here.toggle();
        here.swap({ key: 'test:3', online: 'test:3', title: '另一个版本', artist: '甲', duration_ms: 90000 });
        if (action === '打开 MV') {
          leave(2, { ...here, song: () => ({ ...hereSong(hereNow()), on: hereNow().on }) }, null, () => {});
        } else if (action === '睡眠到点') sleepAfter(1 / 60000);
        else if (action === '暂停时已就绪') { here.toggle(); ready(); done(); }
        else if (action === '新版较短') { here.seek(42000); a.duration = 30; range([[0, 30]]); done(); }
        else if (action.endsWith('拖动')) { here.toggle(); here.seek(42000); }
      }, { initial, action });
      await t.waitForFunction((on) => hereNow().on === on && JSON.parse(sessionStorage.getItem('trackferry.play'))?.line.ops.length === 0, playing);
      assert.equal(w.nas.playing(), 'test:3');
      const said = await t.evaluate(() => {
        const n = hereNow().said?.n ?? 0;
        a.error = { code: 4 }; emit('error');
        return n;
      });
      await t.waitForFunction((n) => hereNow().said?.n > n && JSON.parse(sessionStorage.getItem('trackferry.play'))?.line.ops.length === 0, said);
      const id = action === '暂停时已就绪' ? 'test:3' : 1;
      assert.deepEqual(await t.evaluate(() => {
        const song = hereSong(hereNow());
        if (!song.online) { ready(); done(); }
        return [song.online ?? song.track_id, a.currentTime, hereNow().on, a.paused];
      }), [id, seconds, playing, !playing], action);
      assert.deepEqual(w.nas.ids(), [id, 2], action);
    }
  });
}

await check('未播放直接切模式：写入 localStorage，新开页保留新模式', async (w) => {
  const t1 = await w.openTab({ listen: false });
  await t1.evaluate(async () => {
    playSongsHere('三首', [1, 2, 3].map((id) => ({ key: `t${id}`, track_id: id, title: `歌${id}`, artist: '甲', duration_ms: 90000 })), 0);
    ready();
    here.toggle();
    await new Promise((r) => setTimeout(r, 150));
  });
  const t2 = await w.openTab({ listen: false });
  await t2.evaluate(async () => {
    here.mode('shuffle');
    await new Promise((r) => setTimeout(r, 180));
  });
  const t3 = await w.openTab({ listen: false });
  assert.equal(await t3.evaluate(() => hereNow().mode), 'shuffle', '新开页应保持切后的模式');
});

await check('已知首曲当场出声：传 song 时不等待建会话即调用 audio.play()，无 song 时保持原样', async (w) => {
  let release;
  w.nas.hold = new Promise((r) => { release = r; });
  const t = await w.openTab({ listen: false });
  const res = await t.evaluate(async () => {
    const p1 = listHere({ source: 'folder', id: 'f1', only: 'direct', order: 'source' }, { start: 2, ref: 'lib:c2', at: 49000 });
    p1.catch(() => {});
    const noSong = { playCalls: window.__audio.playCalls, loadCalls: window.__audio.loadCalls };
    const p2 = listHere({ source: 'folder', id: 'f1', only: 'direct', order: 'source' }, { start: 2, ref: 'lib:c2', at: 49000, song: { key: 't2', track_id: 2, title: '歌2', artist: '甲', duration_ms: 90000 } });
    const withSong = { playCalls: window.__audio.playCalls };
    await p2;
    return { noSong, withSong };
  });
  w.nas.hold = undefined;
  release();
  assert.equal(res.noSong.playCalls, 0);
  assert.equal(res.withSong.playCalls, 1);
});

async function playingList(w, ids = [1, 2, 3], listen = false) {
  const t = await w.openTab({ listen, init: () => {
    Object.defineProperty(navigator, 'connection', { value: new EventTarget() });
    Object.defineProperty(navigator, 'onLine', { value: true, writable: true });
  } });
  await t.evaluate((ids) => {
    playSongsHere('虚构歌单', ids.map((id) => ({
      key: String(id), title: '歌' + id, artist: '甲', duration_ms: 90000,
      ...(typeof id === 'number' ? { track_id: id } : { online: id }),
    })));
  }, ids);
  await t.waitForFunction(() => hereSong(hereNow()).slot !== undefined);
  return t;
}

function preloadAudio(w) {
  const requests = [];
  w.setAudioHandler((route, request, url) => {
    requests.push({ query: url.search, scope: request.headers()['x-trackferry-preload'], range: request.headers().range });
    return route.fulfill({ status: 206, headers: {
      'X-TrackFerry-Preload': '1', 'Content-Length': '3', 'Content-Range': 'bytes 0-2/3', 'Content-Type': 'audio/mpeg',
    }, body: Buffer.from([1, 2, 3]) });
  });
  return requests;
}

await check('WMA 原件开始播放后解码失败，换兼容音频不再记一次历史或重新选歌', async (w) => {
  const t = await playingList(w, [1, 2, 3], true);
  w.setAudioHandler((route) => route.fulfill({ status: 206, contentType: 'audio/x-ms-wma', body: Buffer.from([1, 2]) }));
  await t.route('**/api/tech?*', (route) => route.fulfill({ json: { format: 'wma', origin: 'feiniu', label: 'WMA' } }));
  await t.evaluate(() => {
    a.canPlayType = (type) => type === 'audio/x-ms-wma' || type === 'audio/mpeg' ? 'probably' : '';
    here.next();
    ready();
    tick(17);
  });
  await t.waitForFunction(async () => (await storage.readPlayer('s:1')).history[0]?.song.track_id === 2);
  const before = await t.evaluate(async () => {
    const history = (await storage.readPlayer('s:1')).history;
    a.error = { code: 3 }; emit('error');
    return history;
  });
  await t.waitForFunction(() => a.src.endsWith('wma=mp3'));
  assert.deepEqual(await t.evaluate(() => {
    ready(); done();
    return [hereSong(hereNow()).track_id, a.currentTime, __audio.srcs.slice(1)];
  }), [2, 17, ['/api/here/audio?track=2&wma=original', '/api/here/audio?track=2&wma=mp3']]);
  await t.waitForFunction(() => !hereNow().waiting && hereNow().seeking === null);
  assert.deepEqual(await t.evaluate(async () => (await storage.readPlayer('s:1')).history), before);
  assert.equal(w.nas.all.size, 1);
  assert.equal(w.nas.playing(), 2);
});

await check('预加载只取真实下一首，断网切歌同步复用，清理不打断本首也不多记历史', async (w) => {
  w.nas.dead.add(2);
  const requests = preloadAudio(w);
  const t = await playingList(w, [1, 2, 3, 4], true);
  await t.evaluate(() => {
    setPreload({ network: 'all', mb: 32 });
    ready(); buffer([[0, 90]]); tick(10); tick(32); tick(33);
  });
  await t.waitForFunction(() => preloadNow().ready);
  assert.deepEqual(requests, [{ query: '?track=3&wma=mp3', scope: 's:1', range: 'bytes=0-33554431' }]);
  assert.equal(w.nas.playing(), 1);
  assert.equal(w.nas.all.size, 1);
  assert.deepEqual(await t.evaluate(async () => [
    __audio.playCalls, __audio.srcs.length, document.querySelectorAll('audio').length,
    (await storage.readPlayer('s:1')).history.map((x) => x.song.track_id),
  ]), [1, 1, 1, [1]]);
  const switched = await t.evaluate(async () => {
    navigator.onLine = false;
    dispatchEvent(new Event('offline'));
    a.ended = true; emit('ended');
    const immediate = [hereSong(hereNow()).track_id, __audio.playCalls, a.src.startsWith('blob:'), preloadNow().current];
    ready(); here.seek(12000); done();
    clearPreload(); setPreload({ network: 'off' });
    const contents = await (await fetch(a.src)).arrayBuffer();
    const position = a.currentTime;
    here.next();
    return { immediate, contents: [...new Uint8Array(contents)], position, next: a.src, current: preloadNow().current };
  });
  assert.deepEqual(switched, { immediate: [3, 2, true, 3], contents: [1, 2, 3], position: 12, next: '/api/here/audio?track=4&wma=mp3', current: 0 });
  assert.equal(requests.length, 1);
});

await check('预加载在线歌不走正式取歌，缓存解码出错只回原流一次，保留进度和当前条目', async (w) => {
  w.nas.names['test:3'] = { title: '雨点', artist: '甲', duration_ms: 90000 };
  const requests = preloadAudio(w);
  const t = await playingList(w, [1, 'test:3', 2]);
  await t.evaluate(() => { setPreload({ network: 'all' }); ready(); buffer([[0, 90]]); tick(40); });
  await t.waitForFunction(() => preloadNow().ready);
  assert.equal(requests[0].query, '?preload_online=test%3A3');
  const result = await t.evaluate(() => {
    here.next();
    const hit = a.src.startsWith('blob:');
    ready(); tick(12);
    a.error = { code: 3 }; emit('error');
    const url = new URL(a.src, location.href);
    ready(); done();
    return [hit, hereSong(hereNow()).online, url.pathname, url.searchParams.get('online'), a.currentTime, __audio.playCalls, hereNow().said, preloadNow().current];
  });
  assert.deepEqual(result, [true, 'test:3', '/api/here/audio', 'test:3', 12, 3, null, 0]);
  assert.equal(requests.length, 1);
});

await check('预加载等随机顺序确定，睡眠本首到点和单曲循环时不取下一首', async (w) => {
  const requests = preloadAudio(w);
  const t = await playingList(w, [1, 2, 3, 4], true);
  let release;
  w.nas.hold = new Promise((resolve) => { release = resolve; });
  assert.deepEqual(await t.evaluate(() => {
    setPreload({ network: 'all' });
    ready(); buffer([[0, 90]]);
    sleepAfter(0.2); tick(40);
    const sleeping = preloadNow().pending;
    sleepAfter(0);
    here.mode('shuffle'); tick(42);
    return [sleeping, preloadNow().pending];
  }), [false, false]);
  w.nas.hold = undefined;
  release();
  await t.waitForFunction(() => hereNow().songs[1]?.track_id === 4);
  await t.evaluate(() => tick(43));
  await t.waitForFunction(() => preloadNow().ready);
  assert.deepEqual(await t.evaluate(() => {
    here.mode('one'); tick(48); tick(55);
    return [preloadNow().ready, preloadNow().pending, __audio.playCalls];
  }), [false, false, 1]);
  assert.deepEqual(requests.map((r) => r.query), ['?track=4&wma=mp3']);
});

await check('预加载只认当前切片可播放的下一条，不另取列表，切片前移仍能命中', async (w) => {
  const requests = preloadAudio(w);
  const t = await w.openTab();
  await t.evaluate(() => {
    window.supportsOpus = true;
    setPreload({ network: 'all' });
    void listHere({ source: 'library', order: 'name' }, { start: 500, ordered: true, song: listedHere({ id: 500, title: '虚构', artist: '甲', duration_ms: 90000 }) });
  });
  await t.waitForFunction(() => hereSong(hereNow()).slot !== undefined);
  const before = w.nas.sent.length;
  await t.evaluate(() => { ready(); buffer([[0, 90]]); tick(32); });
  await t.waitForFunction(() => preloadNow().ready);
  assert.equal(w.nas.sent.length, before);
  assert.deepEqual(requests.map((r) => r.query), ['?track=501&wma=mp3&originals=opus']);
  await t.evaluate(async () => { await here.more(); });
  await t.waitForFunction(() => hereNow().songs.at(-1).track_id >= 900);
  assert.deepEqual(await t.evaluate(() => {
    here.next();
    return [hereSong(hereNow()).track_id, a.src.startsWith('blob:')];
  }), [501, true]);
}, { library: 1100 });

await check('播放设置在未知网络默认不取，手动允许后弱网档提前取，清理不立刻重取', async (w) => {
  const requests = preloadAudio(w);
  const t = await playingList(w);
  assert.deepEqual(await t.evaluate(() => {
    options(); ready(); buffer([[0, 90]]); tick(40);
    return [preloadNow().network, preloadNow().pending];
  }), ['unknown', false]);
  const groups = t.getByRole('radiogroup');
  await groups.nth(0).getByRole('radio').nth(2).click();
  await groups.nth(1).getByRole('radio').nth(1).click();
  await groups.nth(2).getByRole('radio').nth(2).click();
  assert.deepEqual(await t.evaluate(() => JSON.parse(localStorage.getItem('trackferry.preload'))), { network: 'all', profile: 'weak', mb: 128 });
  assert.deepEqual(await t.evaluate(() => {
    ready([[0, 180]], 180); buffer([[0, 85]]);
    tick(70);
    const low = preloadNow().pending;
    buffer([[0, 115]]); tick(75);
    return [low, preloadNow().pending];
  }), [false, true]);
  await t.waitForFunction(() => preloadNow().ready);
  await t.locator('main button.link').click();
  assert.deepEqual(await t.evaluate(() => {
    buffer([[0, 180]]); tick(121); tick(135);
    return [preloadNow().bytes, preloadNow().pending, a.src, __audio.playCalls];
  }), [0, false, '/api/here/audio?track=1&wma=mp3', 1]);
  assert.equal(requests.length, 1);
});

await check('预取中暂停、拖动、卡顿、重排、投送、换源、换账号或离开，晚到的音频不能复活', async (w) => {
  for (const action of ['pause', 'seek', 'stall', 'shuffle', 'next', 'remote', 'mv', 'rate', 'source', 'off', 'clear', 'offline', 'account', 'page']) {
    const t = await playingList(w);
    const result = await t.evaluate(async (action) => {
      const real = fetch;
      let finish, signal;
      window.fetch = (url, options) => String(url).startsWith('/api/here/audio?') ? new Promise((resolve) => { finish = resolve; signal = options.signal; }) : real(url, options);
      setPreload({ network: 'all' });
      ready(); buffer([[0, 90]]); tick(40);
      if (!finish) return '没有开始预加载';
      await ({
        pause: () => here.toggle(), seek: () => here.seek(52000), stall: () => emit('waiting'),
        shuffle: () => here.mode('shuffle'), next: () => here.next(), remote: () => lookAt('tv:demo'),
        mv: () => setMVMediaKeys(true), rate: () => here.quality(192),
        source: () => dispatchEvent(new Event('trackferry:audio-sources-changed')),
        off: () => setPreload({ network: 'off' }), clear: clearPreload,
        offline: () => dispatchEvent(new Event('offline')),
        account: () => bindPlayer({ authenticated: true, server_id: 'other', user: { id: 1 } }),
        page: () => dispatchEvent(new Event('pagehide')),
      })[action]();
      finish(new Response(new Uint8Array([1, 2, 3]), { headers: { 'X-TrackFerry-Preload': '1', 'Content-Length': '3', 'Content-Type': 'audio/mpeg' } }));
      await new Promise((resolve) => setTimeout(resolve, 0));
      return [signal.aborted, preloadNow().ready, preloadNow().pending, preloadNow().bytes, hereNow().said, a.src.startsWith('blob:')];
    }, action);
    assert.deepEqual(result, [true, false, false, 0, null, false], action);
    await t.close();
  }
});

await browser.close();
if (failed.length) { console.error(`${failed.length} 项没过`); process.exit(1); }
console.log('本机播放会话、迁移、双标签页、接力与诊断测试通过');
