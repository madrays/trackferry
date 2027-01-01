// 用内存里的播放会话和音频时钟走 here.ts，不启动浏览器或网络服务。
import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import { afterEach, beforeEach, test } from 'node:test';
import { NAS } from './nas.mjs';
import { shownOutput } from '../src/output-rule.ts';
import { MB, preloadKey } from '../src/preload.ts';
import type { Session } from '../src/api.ts';

const page = new EventTarget();
const network = { onLine: true, connection: new EventTarget() };
const storage = () => {
  const values = new Map<string, string>();
  return { getItem: (k: string) => values.get(k) ?? null, setItem: (k: string, v: string) => values.set(k, v),
    removeItem: (k: string) => values.delete(k), clear: () => values.clear() };
};
// 纯听模式在 playing 时写历史。相邻的同一首会合并，需核对实际写入次数。
function idbResult(result: unknown) {
  const request = { result, onsuccess: () => {} };
  queueMicrotask(() => request.onsuccess());
  return request;
}
const records = new Map<string, unknown>();
const playerStore = {
  get: (key: string) => idbResult(records.get(key)),
  put: (value: unknown, key: string) => records.set(key, value),
};
let audio: FakeAudio;
const wmaType = 'audio/x-ms-wma';
let wmaSupport = '';
class FakeAudio extends EventTarget {
  private path = '';
  get src() { return this.path; }
  set src(path: string) { this.path = path; this.error = null; this.currentTime = 0; }
  paused = true;
  currentTime = 0;
  duration = 90;
  readyState = 4;
  buffered = { length: 1, start: () => 0, end: () => this.duration };
  seekable = this.buffered;
  plays = 0;
  error: { code: number } | null = null;
  setAttribute() {}
  removeAttribute() { this.src = ''; }
  canPlayType(type: string) { return type === wmaType ? wmaSupport : type === 'audio/mpeg' ? 'probably' : ''; }
  load() { this.currentTime = 0; this.error = null; this.plays = 0; }
  pause() { this.paused = true; }
  async play() { this.plays++; this.paused = false; this.emit('play'); }
  emit(name: string) { this.dispatchEvent(new Event(name)); }
  fail(code: number) { this.error = { code }; this.emit('error'); }
  ready() { this.currentTime = 0; this.emit('loadedmetadata'); this.emit('playing'); }
  tick(at: number) { this.currentTime = at; this.emit('timeupdate'); }
}
Object.defineProperties(globalThis, {
  navigator: { value: network, configurable: true },
  localStorage: { value: storage(), configurable: true }, sessionStorage: { value: storage(), configurable: true },
});
Object.assign(globalThis, {
  window: Object.assign(page, { setTimeout, GestureEvent: class {} }), BroadcastChannel: undefined,
  indexedDB: { open: () => idbResult({ transaction: () => ({ objectStore: () => playerStore }) }) },
  addEventListener: page.addEventListener.bind(page), dispatchEvent: page.dispatchEvent.bind(page),
  document: Object.assign(new EventTarget(), { body: { appendChild(a: FakeAudio) { audio = a; } } }),
  matchMedia: () => ({ matches: false }), Audio: FakeAudio, HTMLMediaElement: { HAVE_FUTURE_DATA: 3 },
});

// 仅在导入网页源码时补全相对路径的文件扩展名。
const src = new URL('../src/', import.meta.url).href;
const resolver = registerHooks({ resolve(name, ctx, next) {
  return next(ctx.parentURL?.startsWith(src) && name.startsWith('.') && !name.endsWith('.ts') ? name + '.ts' : name, ctx);
} });
const { bindPlayer, sleepAfter, cachedOriginal, clearPreload, here, hereNow, hereSong, invalidatePreloadOwner, listHere, playingWMA, playSongsHere, preloadNow, setPreload } = await import('../src/here.ts');
const { api } = await import('../src/api.ts');
const { currentPick, HERE, lookAt, syncTarget } = await import('../src/ear.ts');
const { cancelRemotePlay, playOn } = await import('../src/playback.ts');
const { give, take } = await import('../src/handoff.ts');
resolver.deregister();

const session = { authenticated: true, server_id: 'demo', user: { id: 1 } } as Session;
const listenSession: Session = { ...session, experience: { policy: 'local_only', mode: 'local_player', can_change_mode: false } };
const requests: { path: string; headers: Headers; signal?: AbortSignal | null }[] = [];
const settle = () => new Promise<void>((done) => setImmediate(done));
const complete = (type = 'audio/mpeg') => new Response(new Uint8Array([1, 2, 3]), { headers: {
  'Content-Type': type, 'Content-Length': '3', 'X-TrackFerry-Preload': '1',
} });
let respond: () => Response | Promise<Response>;
let settings: object;
let nas: NAS;

beforeEach(async (t) => {
  nas = new NAS();
  t.mock.method(api, 'playSession', nas.ask);
  settings = {};
  wmaSupport = '';
  requests.length = 0;
  respond = complete;
  t.mock.method(globalThis, 'fetch', async (path: string, init: RequestInit) => {
    if (path.startsWith('/api/here/audio?')) {
      requests.push({ path, headers: new Headers(init.headers), signal: init.signal });
      return respond();
    }
    if (path === '/api/library' || path === '/api/sources' || path === '/api/sources/subsonic') return Response.json(settings);
    throw new Error('离线');
  });
  network.onLine = true;
  localStorage.clear(); sessionStorage.clear(); records.clear();
  await bindPlayer(session);
  here.setRouteContext('home', false); here.quality(0); here.codec('mp3');
  setPreload({ network: 'all', mb: 64, profile: 'normal' });
});
afterEach(async () => { cancelRemotePlay(); await bindPlayer(null); });

async function play(next: number | string = 2) {
  playSongsHere('虚构列表', [1, next, 3].map((id) => ({
    key: String(id), title: '测试曲', artist: '甲', duration_ms: 90000,
    ...(typeof id === 'string' ? { online: id } : { track_id: id }),
  })));
  await settle();
  audio.ready();
}
async function progress(at = 40) {
  audio.tick(at);
  audio.tick(at + 5);
  await settle();
}

const wmaTech = { origin: 'feiniu', format: 'wma', label: 'WMA 192k', tier: 'standard', known: true } as const;
const folderWMA = { ...wmaTech, origin: 'folder' } as const;
const wmaFile = () => complete(wmaType);

test('会话只给编号时，按实际能力和当前线路选 WMA，保留索引、码率和编码偏好', async () => {
  await play();
  assert.equal(audio.src, '/api/here/audio?track=1&index=1&wma=mp3');
  wmaSupport = 'maybe';
  here.next();
  assert.equal(audio.src, '/api/here/audio?track=2&index=1&wma=original');
  here.codec('aac');
  here.quality(128);
  assert.equal(audio.src, '/api/here/audio?track=2&kbps=128&codec=aac&wma=mp3');
  here.quality(0);
  assert.equal(audio.src, '/api/here/audio?track=2&index=1&wma=original');
  assert.equal(hereNow().codec, 'aac');
  assert.equal(requests.length, 0);
});

test('原件解码失败按尚未完成的拖动位置换一次 MP3，保留条目和来源，不重复记历史或改变下次播放', async (t) => {
  await bindPlayer(listenSession);
  const saved = t.mock.method(playerStore, 'put');
  wmaSupport = 'probably';
  respond = wmaFile;
  nas.names[1] = { album_id: 'album', cover: 'cover', duration_ms: 90000 };
  t.mock.method(api, 'tech', async () => wmaTech);
  await play();
  here.mode('one');
  await settle();
  assert.equal(saved.mock.callCount(), 1);
  const song = hereSong(hereNow());
  audio.tick(17);
  here.seek(43000);
  audio.currentTime = 0;
  audio.fail(3);
  audio.emit('error');
  await settle();
  assert.equal(requests.length, 1);
  assert.equal(requests[0].headers.get('Range'), 'bytes=0-1');
  assert.equal(requests[0].path, '/api/here/audio?track=1&index=1&wma=original');
  assert.equal(audio.src, '/api/here/audio?track=1&index=1&wma=mp3');
  assert.equal(playingWMA(1), 'mp3');
  assert.equal(playingWMA(2), undefined);
  assert.equal(hereNow().kbps, 0);
  assert.equal(hereNow().at, 43000);
  audio.ready();
  audio.emit('seeked');
  await settle();
  assert.equal(saved.mock.callCount(), 1);
  assert.equal(audio.currentTime, 43);
  assert.deepEqual(hereSong(hereNow()), song);
  assert.equal(nas.all.size, 1);
  assert.equal(nas.playing(), 1);
  assert.equal(audio.plays, 2);
  respond = complete;
  audio.fail(4);
  await settle();
  assert.equal(requests[1].path, '/api/here/audio?track=1&index=1&wma=mp3');
  assert.equal(audio.plays, 2);
  assert.equal(hereNow().on, false);
  here.jump(song!.key);
  assert.equal(playingWMA(1), 'original');
});

async function swapLibraryVersion(paused: boolean) {
  wmaSupport = 'probably';
  respond = wmaFile;
  setPreload({ network: 'off' });
  nas.names[1] = nas.names[4] = { duration_ms: 90000 };
  await play();
  const before = hereSong(hereNow());
  audio.tick(17);
  if (paused) here.toggle();
  here.swap({ key: 't4', track_id: 4, title: '另一版', artist: '甲', duration_ms: 90000 });
  await settle();
  assert.equal(nas.playing(), 4);
  assert.equal(audio.src, '/api/here/audio?track=4&index=1&wma=original');
  return before;
}

for (const [action, paused, code, seconds] of [
  ['先暂停再换版', true, 3, 17],
  ['换版后暂停并拖动', false, 4, 42],
] as const) {
  test(`${action}，原文件加载失败直接停回原版，不探测、不起播`, async (t) => {
    await bindPlayer(listenSession);
    const saved = t.mock.method(playerStore, 'put');
    const tech = t.mock.method(api, 'tech', async () => folderWMA);
    const before = await swapLibraryVersion(paused);
    if (!paused) { here.toggle(); here.seek(seconds * 1000); }
    audio.fail(code);
    await settle();
    assert.deepEqual(hereSong(hereNow()), before);
    assert.deepEqual(nas.ids(), [1, 2, 3]);
    assert.equal(nas.playing(), 1);
    assert.equal(audio.src, '/api/here/audio?track=1&index=1&wma=original');
    audio.emit('loadedmetadata');
    audio.emit('canplay');
    audio.emit('seeked');
    await settle();
    assert.deepEqual([audio.currentTime, hereNow().at, nas.now.position], [seconds, seconds * 1000, seconds * 1000]);
    assert.deepEqual([audio.paused, hereNow().on, hereNow().waiting], [true, false, false]);
    assert.equal(audio.plays, paused ? 1 : 2);
    assert.equal(requests.length, 0);
    assert.equal(tech.mock.callCount(), 0);
    assert.equal(saved.mock.callCount(), 1);
  });
}

test('暂停换版已收到 canplay，后续解码失败不再回原版', async (t) => {
  const tech = t.mock.method(api, 'tech', async () => folderWMA);
  await swapLibraryVersion(true);
  audio.emit('canplay');
  audio.emit('seeked');
  audio.fail(4);
  await settle();
  assert.equal(hereSong(hereNow())?.track_id, 4);
  assert.equal(nas.playing(), 4);
  assert.deepEqual([hereNow().on, audio.paused, audio.plays], [false, true, 1]);
  assert.equal(requests.length, 0);
  assert.equal(tech.mock.callCount(), 0);
});

test('播放中换版先在同一项试一次 MP3，仍失败才按原进度播放原版', async (t) => {
  const tech = t.mock.method(api, 'tech', async () => folderWMA);
  const before = await swapLibraryVersion(false);
  const swapped = hereSong(hereNow());
  audio.fail(3);
  audio.emit('error');
  await settle();
  assert.deepEqual(hereSong(hereNow()), swapped);
  assert.equal(audio.src, '/api/here/audio?track=4&index=1&wma=mp3');
  assert.equal(audio.plays, 3);
  audio.fail(4);
  await settle();
  assert.deepEqual(hereSong(hereNow()), before);
  assert.deepEqual(nas.ids(), [1, 2, 3]);
  assert.equal(audio.src, '/api/here/audio?track=1&index=1&wma=original');
  audio.ready();
  audio.emit('seeked');
  assert.deepEqual([audio.currentTime, hereNow().on, audio.plays], [17, true, 4]);
  assert.deepEqual(requests.map((r) => r.path), ['/api/here/audio?track=4&index=1&wma=original']);
  assert.equal(tech.mock.callCount(), 1);
});

test('换版报错后才主动暂停，迟到的 WMA 确认不能再切版本或起播', async (t) => {
  const info = Promise.withResolvers<typeof folderWMA>();
  const tech = t.mock.method(api, 'tech', () => info.promise);
  await swapLibraryVersion(false);
  audio.fail(4);
  await settle();
  assert.equal(tech.mock.callCount(), 1);
  here.toggle();
  info.resolve(folderWMA);
  await settle();
  assert.equal(nas.playing(), 4);
  assert.equal(hereSong(hereNow())?.track_id, 4);
  assert.equal(audio.src, '/api/here/audio?track=4&index=1&wma=original');
  assert.deepEqual([hereNow().on, audio.paused, audio.plays], [false, true, 2]);
  assert.equal(requests.length, 1);
});

test('预取命中 WMA 后格式错误，直接按原进度换 MP3 并释放 Blob，不重复拉原件', async (t) => {
  wmaSupport = 'probably';
  respond = wmaFile;
  t.mock.method(api, 'tech', async () => wmaTech);
  await play();
  await progress();
  assert.equal(requests[0].path, '/api/here/audio?track=2&index=1&wma=original');
  here.next();
  assert.match(audio.src, /^blob:/);
  assert.equal(preloadNow().current, 3);
  audio.ready();
  audio.tick(12);
  audio.fail(4);
  await settle();
  assert.equal(audio.src, '/api/here/audio?track=2&index=1&wma=mp3');
  assert.equal(preloadNow().current, 0);
  assert.equal(requests.length, 1);
  audio.ready();
  audio.emit('seeked');
  assert.equal(audio.currentTime, 12);
  assert.equal(audio.plays, 3);
});

test('音乐文件夹 WMA 的原件预取命中后解码失败，在同一项换一次兼容音频', async (t) => {
  wmaSupport = 'maybe';
  respond = wmaFile;
  t.mock.method(api, 'tech', async () => folderWMA);
  await play();
  await progress();
  assert.equal(requests[0].path, '/api/here/audio?track=2&index=1&wma=original');
  here.next();
  assert.match(audio.src, /^blob:/);
  audio.ready();
  await settle();
  const song = hereSong(hereNow());
  audio.tick(19);
  audio.fail(3);
  await settle();
  assert.equal(requests.length, 1);
  assert.equal(audio.src, '/api/here/audio?track=2&index=1&wma=mp3');
  assert.equal(playingWMA(2), 'mp3');
  assert.deepEqual(hereSong(hereNow()), song);
  audio.ready();
  audio.emit('seeked');
  assert.equal(audio.currentTime, 19);
  here.mode('one');
  await settle();
  respond = complete;
  audio.fail(4);
  await settle();
  assert.equal(audio.plays, 3);
  assert.equal(hereNow().on, false);
});

test('浏览器拦截播放不触发回退，明确拒绝格式才换兼容音频', async (t) => {
  wmaSupport = 'probably';
  respond = wmaFile;
  t.mock.method(api, 'tech', async () => wmaTech);
  await play();
  here.toggle();
  const playCall = t.mock.method(audio, 'play');
  playCall.mock.mockImplementationOnce(async () => { throw new DOMException('', 'NotAllowedError'); });
  here.toggle();
  await settle();
  assert.equal(requests.length, 0);
  assert.equal(hereNow().on, false);
  playCall.mock.mockImplementationOnce(async () => { throw new DOMException('', 'NotSupportedError'); });
  here.toggle();
  await settle();
  assert.equal(audio.src, '/api/here/audio?track=1&index=1&wma=mp3');
  assert.equal(requests.length, 1);
});

for (const original of [true, false]) {
  test(`预取${original ? '原件' : '兼容音频'}后浏览器能力改变，正式播放不用另一种表示的缓存`, async () => {
    wmaSupport = original ? 'probably' : '';
    respond = original ? wmaFile : complete;
    await play();
    await progress();
    assert.equal(preloadNow().ready, true);
    assert.equal(requests[0].path, '/api/here/audio?track=2&index=1&wma=' + (original ? 'original' : 'mp3'));
    wmaSupport = original ? '' : 'probably';
    here.next();
    assert.equal(audio.src, '/api/here/audio?track=2&index=1&wma=' + (original ? 'mp3' : 'original'));
    assert.equal(preloadNow().current, 0);
  });
}

test('省流档要求兼容 MP3，即使浏览器能解 WMA，也不接受误回的原件预取', async () => {
  wmaSupport = 'probably';
  respond = wmaFile;
  here.quality(192);
  await play();
  await progress();
  assert.equal(requests[0].path, '/api/here/audio?track=2&kbps=192&wma=mp3');
  assert.equal(preloadNow().ready, false);
  here.next();
  assert.equal(audio.src, requests[0].path);
});

for (const [reason, code, response, tech] of [
  ['中止', 1, wmaFile, wmaTech],
  ['网络中断', 2, wmaFile, wmaTech],
  ['音乐文件夹网络中断', 2, wmaFile, folderWMA],
  ['音乐文件夹指向 WMA 的 STRM', 4, wmaFile, { ...folderWMA, strm: true }],
  ['取流失败', 4, () => new Response(null, { status: 503 }), wmaTech],
  ['断网', 4, () => { throw new Error('离线'); }, wmaTech],
  ['其他音频', 3, complete, wmaTech],
  ['其他来源', 4, wmaFile, { ...wmaTech, origin: 'server' }],
  ['分轨', 4, wmaFile, { ...wmaTech, cue: true }],
  ['DTS', 3, wmaFile, { ...wmaTech, dts: true }],
  ['旧版已转码', 4, wmaFile, { ...wmaTech, wma: true, format: 'mp3' }],
] as const) {
  test(`${reason}不触发 WMA 兼容重试`, async (t) => {
    wmaSupport = 'probably';
    respond = response;
    t.mock.method(api, 'tech', async () => tech);
    await play();
    here.mode('one');
    audio.fail(code);
    await settle();
    assert.equal(audio.src, '/api/here/audio?track=1&index=1&wma=original');
    assert.equal(audio.plays, 1);
    assert.equal(hereNow().on, false);
  });
}

for (const [name, change] of [
  ['暂停', () => here.toggle()],
  ['停止', () => here.stop()],
  ['切歌', () => here.next()],
  ['拖动', () => here.seek(36000)],
  ['改音质', () => here.quality(192)],
  ['切换目标再切回', () => { lookAt('tv:demo'); lookAt(HERE); }],
  ['断网再连上', () => { page.dispatchEvent(new Event('offline')); page.dispatchEvent(new Event('online')); }],
  ['账号待核对', invalidatePreloadOwner],
] as const) {
  test(`确认 WMA 期间${name}，迟到的答复不能重放或跳歌`, async (t) => {
    const info = Promise.withResolvers<typeof wmaTech>();
    wmaSupport = 'probably';
    respond = wmaFile;
    const read = t.mock.method(api, 'tech', () => info.promise);
    await play();
    audio.fail(4);
    await settle();
    assert.equal(requests.length, 1);
    assert.equal(read.mock.callCount(), 1);
    change();
    const snapshot = () => [audio.src, audio.plays, hereSong(hereNow())?.key];
    const before = snapshot();
    info.resolve(wmaTech);
    await settle();
    assert.deepEqual(snapshot(), before);
    assert.equal(requests.length, 1);
    if (name === '拖动') assert.equal(hereNow().at, 36000);
    if (name === '改音质') assert.equal(audio.src, '/api/here/audio?track=1&kbps=192&wma=mp3');
  });
}

test('断网后调高上限、改时机或降低到仍放得下，切歌仍同步命中，关闭只清待播', async () => {
  await play();
  await progress();
  assert.equal(preloadNow().ready, true);
  network.onLine = false;
  page.dispatchEvent(new Event('offline'));
  setPreload({ mb: 128 });
  setPreload({ mb: 32, profile: 'weak' });
  here.setRouteContext('home', true);
  audio.emit('ended');
  const playing = audio.src;
  assert.match(playing, /^blob:/);
  assert.equal(hereSong(hereNow())?.track_id, 2);
  assert.equal(audio.plays, 2);
  network.onLine = true;
  audio.ready();
  await progress();
  assert.equal(preloadNow().ready, true);
  setPreload({ network: 'off' });
  assert.equal(preloadNow().ready, false);
  assert.equal(preloadNow().current, 3);
  assert.equal(audio.src, playing);
  assert.equal(requests.length, 2);
});

test('手动清理只限制本次播放，设置和跨页同步均不能解除', async () => {
  await play();
  await progress();
  clearPreload();
  setPreload({ mb: 128 });
  await progress(50);
  localStorage.setItem(preloadKey, JSON.stringify({ network: 'all', mb: 32 }));
  page.dispatchEvent(Object.assign(new Event('storage'), { key: preloadKey }));
  assert.equal(preloadNow().prefs.mb, 32);
  await progress(60);
  assert.equal(requests.length, 1);
  here.next();
  assert.doesNotMatch(audio.src, /^blob:/);
  audio.ready();
  await progress();
  assert.equal(requests.length, 2);
  assert.equal(requests[1].headers.get('Range'), 'bytes=0-' + (32 * MB - 1));
});

test('电视掉线时按页面回到本机，重新上线时仍选电视并撤销本机预取', async () => {
  await play();
  const tv = 'tv:demo';
  lookAt(tv);
  await progress();
  assert.equal(requests.length, 0);
  const outputs = [{ id: HERE, song: true, playing: true }];
  syncTarget(tv, shownOutput(tv, new Set([HERE]), outputs));
  await progress(50);
  assert.equal(preloadNow().ready, true);
  assert.equal(localStorage.getItem('trackferry.play-output'), tv);
  syncTarget(tv, shownOutput(tv, new Set([HERE, tv]), outputs));
  assert.equal(currentPick(), tv);
  assert.equal(preloadNow().ready, false);
  assert.equal(audio.plays, 1);
});

test('远端立即播放失败和接力取消各自让路，回稳期间不重发，结束后本机继续', async (t) => {
  await play();
  let finish!: (response: Response) => void;
  respond = () => new Promise<Response>((resolve) => { finish = resolve; });
  audio.tick(40);
  const send = Promise.withResolvers<never>();
  const receive = Promise.withResolvers<never>();
  t.mock.method(api, 'play', () => send.promise);
  t.mock.method(api, 'speakerReceive', () => receive.promise);
  const pending = playOn('demo', { single: { source: 'track', track_id: 4 }, song: { key: 't4', title: '歌', artist: '甲', duration_ms: 90000, track_id: 4 } });
  assert.equal(requests[0].signal?.aborted, true);
  finish(complete());
  await progress(45);
  assert.equal(requests.length, 1);
  const job = new AbortController();
  const moving = give(await take(HERE, job.signal), 'demo', job.signal);
  send.reject(new Error('未接上'));
  await assert.rejects(pending);
  await progress(55);
  assert.equal(requests.length, 1);
  job.abort();
  respond = complete;
  await progress(65);
  assert.equal(requests.length, 2);
  assert.equal(preloadNow().ready, true);
  receive.reject(job.signal.reason);
  await assert.rejects(moving);
  assert.equal(hereNow().on, true);
  assert.equal(audio.plays, 1);
});

test('交接失败后原来的完整音频仍在，本机不必联网等确认', async (t) => {
  await play();
  await progress();
  const sent = Promise.withResolvers<never>();
  t.mock.method(api, 'speakerReceive', () => sent.promise);
  const job = new AbortController();
  const pending = give(await take(HERE, job.signal), 'demo', job.signal);
  await progress(50);
  sent.reject(new Error('未确认'));
  await assert.rejects(pending);
  network.onLine = false;
  here.next();
  assert.match(audio.src, /^blob:/);
  assert.equal(requests.length, 1);
});

test('两次主动取消发送不耗尽预取机会，迟到的回执不能暂停本机', async (t) => {
  await play();
  const sent = Promise.withResolvers<{ took: string }>();
  t.mock.method(api, 'play', () => sent.promise);
  const pending = [];
  for (const at of [40, 50]) {
    const reading = Promise.withResolvers<Response>();
    respond = () => reading.promise;
    audio.tick(at);
    pending.push(playOn('demo', { collection: { source: 'library', order: 'name' } }));
    assert.equal(requests.at(-1)?.signal?.aborted, true);
    cancelRemotePlay();
    reading.resolve(complete());
    await settle();
  }
  respond = complete;
  await progress(60);
  assert.equal(requests.length, 3);
  assert.equal(preloadNow().ready, true);
  sent.resolve({ took: '' });
  assert.deepEqual(await Promise.all(pending), [undefined, undefined]);
  assert.equal(hereNow().on, true);
});

test('账号变化先撤销待播，确认仍是本人可恢复，换人连正在用的文件也释放', async () => {
  await play();
  await progress();
  invalidatePreloadOwner();
  assert.equal(preloadNow().ready, false);
  setPreload({ mb: 128 });
  await progress(50);
  assert.equal(requests.length, 1);
  await bindPlayer(session);
  await progress(60);
  here.next();
  assert.match(audio.src, /^blob:/);
  await bindPlayer({ ...session, server_id: 'other' });
  assert.equal(audio.src, '');
  assert.equal(preloadNow().current, 0);
  assert.equal(hereSong(hereNow()), null);
});

test('预取不记播放，命中在线原版本时不沿用旧代放音源，解码回退后恢复普通取流', async () => {
  const key = 'demo:2';
  const previous = { source: 'other', upstream: 'other', kbps: 128 };
  nas.names[key] = { origin: 'demo-origin' };
  await play(key);
  await progress();
  assert.equal(requests[0].path, '/api/here/audio?preload_online=demo%3A2');
  assert.equal(nas.playing(), 1);
  assert.equal(audio.plays, 1);
  assert.equal(cachedOriginal(key), undefined);
  here.next();
  assert.deepEqual(cachedOriginal(key, previous), { source: 'demo', origin: 'demo-origin', stale: true });
  assert.equal(cachedOriginal(key, {})?.stale, false);
  assert.equal(cachedOriginal('other:2'), undefined);
  audio.ready();
  audio.error = { code: 3 };
  audio.emit('error');
  assert.equal(cachedOriginal(key, previous), undefined);
  assert.match(audio.src, /\?online=demo%3A2&/);
  assert.equal(requests.length, 1);
});

test('读取设置、名称和不相关的开关不清待播，收到当前音源关闭或在线音质变化才丢', async () => {
  const source = { source: 'demo', enabled: true, ok: 1 };
  await play('demo:2');
  await progress();
  settings = { quality: 'high', sources: [source, { ...source, source: 'other' }] };
  await api.library();
  settings = { servers: [], max: 3 };
  await api.servers();
  assert.equal(preloadNow().ready, true);
  settings = { sources: [{ ...source, ok: 2, label: '新名称' }, { ...source, source: 'other', enabled: false }] };
  await api.sources();
  await assert.rejects(api.setSource('demo', false));
  await progress(50);
  assert.equal(requests.length, 1);
  assert.equal(preloadNow().ready, true);
  settings = { quality: 'standard' };
  await api.library();
  assert.equal(preloadNow().ready, false);
  await progress(60);
  assert.equal(preloadNow().ready, true);
  settings = { sources: [{ ...source, enabled: false }] };
  await api.sources();
  assert.equal(preloadNow().ready, false);
  here.next();
  assert.doesNotMatch(audio.src, /^blob:/);
});

test('曲库候选不受在线音质变化影响，收到曲库来源顺序变化才丢', async () => {
  await play();
  await progress();
  settings = { quality: 'high', use: { order: ['files', 'demo'] } };
  await api.library();
  settings = { quality: 'standard' };
  await api.library();
  assert.equal(preloadNow().ready, true);
  settings = { use: { order: ['demo', 'files'] } };
  await api.library();
  assert.equal(preloadNow().ready, false);
});

test('未知网络和刚定位时不预热，允许后只按正式播放的索引或转码参数预取一次', async () => {
  setPreload({ network: 'unmetered' });
  await play();
  await progress();
  assert.equal(requests.length, 0);
  setPreload({ network: 'all' });
  await progress(50);
  assert.equal(requests[0].path, '/api/here/audio?track=2&index=1&wma=mp3');
  here.next();
  here.setRouteContext('away', true);
  here.codec('aac');
  audio.ready();
  here.seek(88500);
  audio.emit('seeked');
  audio.tick(89);
  assert.equal(requests.length, 1);
  here.seek(40000);
  audio.emit('seeked');
  await progress(44);
  assert.equal(requests.length, 2);
  assert.equal(requests[1].path, '/api/here/audio?track=3&kbps=320&codec=aac&wma=mp3');
  for (const { headers } of requests) {
    assert.equal(headers.get('Range'), 'bytes=0-' + (64 * MB - 1));
    assert.equal(headers.get('X-TrackFerry-Preload'), 'demo:1');
  }
});

for (const action of ['另一页接手', '存储通知还没到', '暂停时定时到点', '合盖期间定时到点', '用户暂停', '切歌', '换输出再换回']) {
  test('搜索跳转等窗口时' + action + '，迟到窗口不能开播或抢回存盘权', async (t) => {
    nas.library = 1000;
    await listHere({ source: 'library' }, { start: 1 });
    audio.ready();
    if (action.includes('定时')) here.toggle();
    await settle();
    const signal = new AbortController().signal;
    const r = (await here.find('歌999', signal))!;
    const hold = Promise.withResolvers<void>();
    nas.hold = hold.promise;
    const work = here.jumpFound(r.songs[0], r.version, signal);
    if (action === '另一页接手' || action === '存储通知还没到') localStorage.setItem('trackferry.play.tab', 'other');
    if (action === '另一页接手') {
      page.dispatchEvent(Object.assign(new Event('storage'), { key: 'trackferry.play.tab', newValue: 'other' }));
      localStorage.removeItem('trackferry.play.tab');
    }
    if (action === '换输出再换回') { lookAt('tv:demo'); lookAt(HERE); }
    if (action === '暂停时定时到点') { sleepAfter(0.0001); await new Promise(r => setTimeout(r, 20)); }
    if (action === '合盖期间定时到点') {
      sleepAfter(1);
      const now = Date.now();
      t.mock.method(Date, 'now', () => now + 60_000);
    }
    if (action === '用户暂停') here.toggle();
    if (action === '切歌') here.next();
    const before = [audio.plays, hereSong(hereNow())?.track_id, localStorage.getItem('trackferry.play.tab')];
    hold.resolve();
    await work;
    await settle();
    assert.deepEqual([audio.plays, hereSong(hereNow())?.track_id, localStorage.getItem('trackferry.play.tab')], before);
  });
}
