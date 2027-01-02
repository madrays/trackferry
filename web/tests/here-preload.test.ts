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
  removeAttribute() { this.path = ''; }
  canPlayType(type: string) { return type === wmaType ? wmaSupport : type === 'audio/mpeg' ? 'probably' : ''; }
  load() { this.currentTime = 0; this.error = null; }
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
const { changed } = await import('../src/experience.ts');
// 正式网页统一由 App 重新确认登录，再把账号和模式交回播放器。
page.addEventListener(changed, () => { void api.session().then(bindPlayer).catch(() => {}); });
const { currentPick, HERE, lookAt, syncTarget } = await import('../src/ear.ts');
const { cancelRemotePlay, playOn } = await import('../src/playback.ts');
const { give, take, HandoffWarning } = await import('../src/handoff.ts');
const { setTook, tookNote } = await import('../src/took.ts');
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
  if (audio) audio.plays = 0; // load() 会用于主动释放断流，不能抹掉本次测试的播放次数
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

test('读完本机快照后重新点了同一首，旧快照也不能再发到目标', async (t) => {
  await play();
  const start = t.mock.method(api, 'speakerReceive', async () => ({ confirmed: true, run_id: 31 }));
  const taken = await take(HERE);
  here.jump(hereSong(hereNow())!.key);
  audio.ready();
  await assert.rejects(give(taken, 'demo', new AbortController().signal));
  assert.equal(start.mock.callCount(), 0);
  assert.equal(audio.paused, false);
});

test('接力等音箱确认时本机切歌，撤回原播放编号，保留新歌', async (t) => {
  await play();
  const receipt = Promise.withResolvers<{ confirmed: true; run_id: number }>();
  t.mock.method(api, 'speakerReceive', () => receipt.promise);
  const pause = t.mock.method(api, 'speakerHandoffPause', async () => {});
  const moving = give(await take(HERE), 'demo', new AbortController().signal);
  here.next();
  audio.ready();
  receipt.resolve({ confirmed: true, run_id: 73 });
  await assert.rejects(moving);
  assert.deepEqual(pause.mock.calls.map(({ arguments: args }) => args.slice(0, 2)), [['demo', 73]]);
  assert.equal(hereSong(hereNow())?.track_id, 2);
  assert.equal(audio.paused, false);
});

test('音箱确认接力只暂停原来的本机播放，切换成功后关面板不会撤回', async (t) => {
  await play();
  const job = new AbortController();
  const receipt = Promise.withResolvers<{ confirmed: true; run_id: number }>();
  t.mock.method(api, 'speakerReceive', () => receipt.promise);
  const pause = t.mock.method(api, 'speakerHandoffPause', async () => {});
  const moving = give(await take(HERE), 'demo', job.signal);
  assert.equal(audio.paused, false);
  receipt.resolve({ confirmed: true, run_id: 73 });
  await moving;
  job.abort();
  await settle();
  assert.equal(audio.paused, true);
  assert.equal(pause.mock.callCount(), 0);
});

test('音箱现转超过 26 秒，本机继续放，迟到的开播只按原编号撤回且不覆盖新提示', async (t) => {
  await play();
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: Date.now() });
  const converted = Promise.withResolvers<Response>();
  const sent: { path: string; body: unknown; signal?: AbortSignal | null }[] = [];
  t.mock.method(globalThis, 'fetch', async (path: string, init: RequestInit) => {
    sent.push({ path, body: JSON.parse(String(init.body)), signal: init.signal });
    if (path === '/api/devices/demo/handoff') return converted.promise;
    return new Response(null, { status: 204 });
  });
  let timedOut = false;
  const moving = assert.rejects(give(await take(HERE), 'demo', new AbortController().signal),
    HandoffWarning).then(() => { timedOut = true; });
  t.mock.timers.tick(25_999);
  await settle();
  assert.equal(timedOut, false);
  t.mock.timers.tick(1);
  await settle();
  assert.equal(timedOut, true);
  assert.equal(sent.length, 1);
  assert.ok(!sent[0].signal?.aborted && !audio.paused);
  setTook('乙', 1);
  const newer = tookNote();
  audio.tick(31);
  converted.resolve(Response.json({ confirmed: true, run_id: 92, took: '甲', skipped: 2 }));
  await moving;
  await settle();
  assert.deepEqual(sent.slice(1).map(({ path, body }) => [path, body]), [['/api/devices/demo/handoff/pause', { run_id: 92 }]]);
  assert.equal(tookNote(), newer);
  assert.ok(hereNow().on && !audio.paused);
  assert.equal(hereSong(hereNow())?.track_id, 1);
  setTook();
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

test('在线预取交给播放器后，从出声起定期报真实位置', async (t) => {
  let now = Date.now();
  t.mock.method(Date, 'now', () => now);
  await play('demo:2');
  await progress();
  here.next();
  await settle();
  const start = nas.sent.length;
  audio.ready();
  await settle();
  for (let i = 1; i <= 4; i++) {
    now += 5100;
    audio.tick(i * 5.1);
    await settle();
  }
  const positions = nas.sent.slice(start).flatMap(({ body }) => body?.ops ?? [])
    .filter((op) => op.op === 'at' && !op.paused && op.slot === 1)
    .map((op) => op.position_ms);
  assert.equal(positions[0], 0);
  assert.equal(positions.at(-1), 20400);
  assert.ok(positions.some((ms) => ms > 0 && ms < 20000));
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

test('Opus 原件按解码能力请求，预加载同档，解码失败按原进度改取兼容副本', async (t) => {
  t.mock.method(FakeAudio.prototype, 'canPlayType', (type: string) => type.includes('opus') || type === 'audio/mpeg' ? 'probably' : '');
  t.mock.method(api, 'tech', async () => ({ ...wmaTech, format: 'opus', compatibility: true }));
  await play();
  assert.match(audio.src, /originals=opus/);
  await progress();
  assert.match(requests[0].path, /originals=opus/);
  respond = () => complete('audio/ogg');
  audio.tick(48);
  audio.fail(3);
  await settle();
  assert.doesNotMatch(audio.src, /originals=/);
  assert.equal(hereNow().at, 48000);
  assert.equal(hereSong(hereNow())?.track_id, 1);
});

test('投屏首行点选带零下标，整夹从头放不指定首曲', async (t) => {
  let sent = '';
  let body: Record<string, unknown> = {};
  t.mock.method(globalThis, 'fetch', async (path: string, init: RequestInit) => {
    sent = path;
    body = JSON.parse(String(init.body));
    return Response.json({ error: 'cannot_push', message: '当前不能推送' }, { status: 409 });
  });
  const songs = [1, 2].map((id) => ({ id, title: String(id), artist: '甲', duration_ms: 90000 }));
  await assert.rejects(playOn('tv:dlna-demo', { rows: { list: '搜索', songs }, start: 0 }));
  assert.equal(body.index, 0);
  assert.equal(new URL(sent, 'http://localhost').search, '');
  await assert.rejects(playOn('tv:dlna-demo', { collection: { source: 'folder', id: 'songs', from_start: true } }));
  assert.equal(body.from_start, true);
  assert.equal(body.track_id, undefined);
  assert.equal(body.ref, undefined);
});

function interrupt(event = 'error') {
  audio.tick(23);
  network.onLine = false;
  page.dispatchEvent(new Event('offline'));
  if (event === 'error') audio.fail(2);
  else audio.emit(event);
}
async function reconnect(who: Session | null = session) {
  network.onLine = true;
  page.dispatchEvent(new Event('online'));
  await bindPlayer(who); // App 收到 online 后重读登录
}
function playable() {
  audio.emit('loadedmetadata');
  audio.emit('canplay');
  audio.emit('seeked');
}

test('离线耗尽缓冲后核对登录，两次断流各定位一次，不重复记历史', async (t) => {
  await bindPlayer(listenSession);
  const history = t.mock.method(playerStore, 'put');
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() });
  await play();
  const reload = t.mock.setter(audio, 'src');
  interrupt('waiting');
  t.mock.timers.tick(6000);
  assert.ok(audio.paused);
  assert.equal(hereNow().at, 23000);
  await reconnect(listenSession);
  await reconnect(listenSession);
  assert.equal(audio.plays, 1);
  playable();
  audio.emit('playing');
  audio.emit('canplay');
  assert.equal(audio.currentTime, 23);
  assert.equal(audio.plays, 2);
  assert.equal(history.mock.callCount(), 1);
  interrupt();
  await reconnect(listenSession);
  assert.equal(reload.mock.callCount(), 2);
  assert.equal(audio.plays, 2);
  playable();
  audio.emit('playing');
  await settle();
  assert.deepEqual([audio.currentTime, audio.plays, history.mock.callCount()], [23, 3, 1]);
  assert.equal(requests.length, 0);
  assert.equal(hereNow().on, true);
});

test('网络错误不跳歌，收到重复联网和重复媒体事件只从断点播一次', async () => {
  await play();
  interrupt();
  audio.emit('ended');
  await reconnect();
  await reconnect();
  playable();
  audio.emit('playing');
  assert.deepEqual([audio.plays, audio.currentTime, hereSong(hereNow())?.track_id, hereNow().on], [2, 23, 1, true]);
});

for (const [name, action] of [
  ['暂停', () => here.toggle()],
  ['停止', () => here.stop()],
  ['下一首', () => here.next()],
  ['设备换走再换回', () => { lookAt('tv:demo'); lookAt(HERE); }],
  ['接力', async () => { const old = await take(HERE); await old.release(); }],
  ['另一页接手', () => localStorage.setItem('trackferry.play.tab', 'other')],
  ['登录失效', () => bindPlayer(null)],
  ['睡眠定时到点', async () => { sleepAfter(0.0001); await new Promise(r => setTimeout(r, 20)); }],
  ['暂停后同时手动继续', () => { here.toggle(); here.toggle(); }],
] as const) {
  test(`断流后${name}，联网不能再开播`, async (t) => {
    await play();
    interrupt();
    assert.ok(hereNow().reconnecting);
    await action();
    const reload = t.mock.setter(audio, 'src'), calls = audio.plays;
    await reconnect(name === '登录失效' ? null : session);
    playable();
    assert.equal(audio.plays, calls);
    assert.equal(reload.mock.callCount(), 0);
    assert.ok(!hereNow().reconnecting);
  });
}

for (const failure of ['超时', '重试中再断直到超时', '自动播放受限', '定位不到', '回退到零', '取流失败', '就绪前暂停']) {
  test(`续播时${failure}，保留原断点等手动继续`, async (t) => {
    await play();
    interrupt();
    await reconnect();
    const now = Date.now();
    if (failure === '超时') t.mock.method(Date, 'now', () => now + 60_000);
    if (failure === '重试中再断直到超时') {
      let elapsed = 55_000;
      t.mock.method(Date, 'now', () => now + elapsed);
      audio.fail(2);
      await reconnect();
      elapsed = 60_000; // 再次取流还没定位成功，不能重新算一分钟
    }
    if (failure === '自动播放受限') t.mock.method(audio, 'play', async () => { throw new DOMException('', 'NotAllowedError'); });
    if (failure === '定位不到') audio.seekable = { ...audio.buffered, length: 0 };
    if (failure === '回退到零') { audio.emit('loadedmetadata'); audio.currentTime = 0; }
    if (failure === '取流失败') {
      // 单次取流失败保留本次意图，达到重试上限后停在原处。
      for (let n = 0; n < 3; n++) {
        assert.ok(hereNow().reconnecting);
        audio.fail(4);
        await reconnect();
      }
    }
    if (failure === '就绪前暂停') here.toggle();
    playable();
    await settle();
    await reconnect();
    assert.deepEqual([audio.plays, hereNow().on, hereNow().at, hereSong(hereNow())?.track_id], [1, false, 23000, 1]);
    assert.equal(requests.length, 0);
    audio.seekable = audio.buffered;
  });
}

test('缓冲耗尽后仍能手动切到预加载好的下一首，联网不再换回原曲', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() });
  await play();
  await progress();
  assert.equal(preloadNow().ready, true);
  network.onLine = false;
  page.dispatchEvent(new Event('offline'));
  audio.emit('waiting');
  t.mock.timers.tick(6000);
  here.next();
  assert.match(audio.src, /^blob:/);
  audio.ready();
  await reconnect();
  assert.equal(hereSong(hereNow())?.track_id, 2);
  assert.equal(audio.plays, 2);
});

test('仅断网有缓冲不动音频，缓冲用完前换过输出也不自动接', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() });
  await play();
  interrupt('stalled');
  assert.equal(audio.paused, false);
  assert.ok(!hereNow().reconnecting);
  lookAt('tv:demo');
  lookAt(HERE);
  audio.tick(27);
  audio.emit('waiting');
  t.mock.timers.tick(6000);
  await reconnect();
  playable();
  assert.deepEqual([audio.plays, hereNow().on, hereNow().at], [1, false, 27000]);
});

test('拖动中断网，过夜才收到定位和开播事件也停在拖到的位置', async (t) => {
  await play();
  audio.tick(17);
  here.seek(43000);
  network.onLine = false;
  page.dispatchEvent(new Event('offline'));
  audio.emit('waiting');
  await settle();
  const now = Date.now();
  t.mock.method(Date, 'now', () => now + 10 * 3600_000);
  document.dispatchEvent(new Event('visibilitychange'));
  await reconnect();
  playable();
  audio.emit('playing');
  assert.deepEqual([audio.paused, audio.plays, hereNow().on, hereNow().at], [true, 1, false, 43000]);
  assert.equal(JSON.parse(sessionStorage.getItem('trackferry.play')!).at, 43000);
});

test('误报离线但局域网能通，慢缓冲不暂停、不重取、不修改播放位置', async (t) => {
  await play();
  const checks = t.mock.method(api, 'session', async () => session);
  const reload = t.mock.setter(audio, 'src');
  interrupt('waiting');
  await settle();
  assert.deepEqual([audio.paused, !!hereNow().reconnecting, checks.mock.callCount()], [false, false, 0]);
  audio.tick(23.5);
  audio.emit('playing');
  await reconnect();
  assert.deepEqual([audio.plays, audio.currentTime, reload.mock.callCount()], [1, 23.5, 0]);
});

test('网络错误先于离线通知，恢复后仍从原处放', async () => {
  await play();
  audio.tick(19);
  audio.fail(2);
  await settle();
  network.onLine = false;
  page.dispatchEvent(new Event('offline'));
  await reconnect();
  playable();
  audio.emit('playing');
  assert.deepEqual([audio.plays, audio.currentTime, hereNow().on], [2, 19, true]);
});

test('切 Wi-Fi 时始终在线，首次登录检查失败仍能再试，刚接上又断也可继续', async (t) => {
  await play();
  const reload = t.mock.setter(audio, 'src');
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() });
  let available = false;
  const checks = t.mock.method(api, 'session', async () => {
    if (!available) throw new Error('暂时连不上');
    return session;
  });
  audio.tick(21);
  audio.fail(2);
  await settle();
  t.mock.timers.tick(5000);
  await settle();
  assert.ok(checks.mock.callCount() >= 1);
  assert.equal(reload.mock.callCount(), 0);
  available = true;
  for (const at of [21, 22]) {
    if (at === 22) { audio.tick(22); audio.fail(2); }
    t.mock.timers.tick(5000);
    await settle();
    playable();
    audio.emit('playing');
    assert.deepEqual([audio.currentTime, audio.plays, hereNow().on], [at, at - 19, true]);
  }
  assert.deepEqual([reload.mock.callCount(), network.onLine], [2, true]);
});

test('登录检查的迟到答复不能越过一分钟，也不能在取消后取流', async (t) => {
  await play();
  const login = Promise.withResolvers<Session>();
  t.mock.method(api, 'session', () => login.promise);
  const reload = t.mock.setter(audio, 'src');
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() });
  audio.tick(32);
  audio.fail(2);
  t.mock.timers.tick(3500);
  t.mock.timers.setTime(Date.now() + 60_000); // 系统挂起，定时器暂时没有机会运行
  login.resolve(session);
  await settle();
  assert.deepEqual([audio.paused, audio.plays, reload.mock.callCount(), hereNow().at, hereNow().on], [true, 1, 0, 32000, false]);
});

test('一分钟内反复断流，最多自动重取三次，手动继续仍用最后断点', async (t) => {
  await play();
  const reload = t.mock.setter(audio, 'src');
  for (let n = 1; n <= 4; n++) {
    audio.tick(15 + n);
    audio.fail(2);
    await reconnect();
    playable();
    audio.emit('playing');
  }
  assert.deepEqual([reload.mock.callCount(), audio.plays, hereNow().on, hereNow().at], [3, 4, false, 19000]);
  here.toggle();
  playable();
  assert.deepEqual([audio.currentTime, audio.plays], [19, 5]);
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

test('首包未到就拖动，断网过期后不能从头响起来，继续时仍定位到目标', async (t) => {
  playSongsHere('虚构列表', [{ key: 't1', track_id: 1, title: '第一首', artist: '甲', duration_ms: 90000 }]);
  await settle();
  audio.seekable = { ...audio.buffered, length: 0 };
  try {
    here.seek(38000);
    audio.emit('waiting');
    network.onLine = false;
    page.dispatchEvent(new Event('offline'));
    await settle();
    const now = Date.now();
    t.mock.method(Date, 'now', () => now + 60_000);
    document.dispatchEvent(new Event('visibilitychange'));
    await reconnect();
    audio.seekable = audio.buffered;
    playable();
    audio.emit('playing');
    assert.deepEqual([audio.paused, hereNow().on, hereNow().at], [true, false, 38000]);
    here.toggle();
    playable();
    assert.deepEqual([audio.currentTime, audio.plays], [38, 2]);
  } finally { audio.seekable = audio.buffered; }
});

test('换版时网络出错仍从原版原位置播放，不能重试坏版本', async () => {
  const before = await swapLibraryVersion(false);
  audio.fail(2);
  await settle();
  assert.equal(hereSong(hereNow())?.track_id, before?.track_id);
  assert.deepEqual([hereNow().at, !!hereNow().reconnecting, nas.playing()], [17000, false, 1]);
});

test('断流等待时换音质按新码率从断点手动重载，不再从旧地址重试', async () => {
  await play();
  interrupt();
  here.quality(128);
  await reconnect();
  assert.match(audio.src, /kbps=128/);
  playable();
  assert.deepEqual([audio.currentTime, !!hereNow().reconnecting, audio.plays], [23, false, 2]);
});

test('断流等待时拖动保留新位置，原流不能在稍后复活', async () => {
  await play();
  interrupt();
  here.seek(35000);
  await reconnect();
  assert.deepEqual([audio.src, hereNow().on, hereNow().at], ['', false, 35000]);
  here.toggle();
  playable();
  assert.equal(audio.currentTime, 35);
});

test('长音频第 5 分钟续播成功，第 30 分钟再断流有新的一分钟和三次机会', async (t) => {
  playSongsHere('有声书', [{ key: 't1', track_id: 1, title: '第一章', artist: '甲', duration_ms: 3600000 }]);
  await settle();
  const duration = audio.duration;
  t.after(() => { audio.duration = duration; });
  audio.duration = 3600;
  audio.ready();
  const start = Date.now();
  let time = start;
  t.mock.method(Date, 'now', () => time);
  for (const at of [300, 1800, 1801, 1802]) {
    time = start + at * 1000;
    audio.tick(at);
    audio.fail(2);
    await reconnect();
    playable();
    audio.emit('playing');
    assert.deepEqual([hereNow().on, audio.currentTime], [true, at]);
  }
  assert.equal(audio.plays, 5);
});

test('短时间内第二次断流仍用第一次的截止点', async (t) => {
  await play();
  const now = Date.now();
  let time = now;
  t.mock.method(Date, 'now', () => time);
  interrupt();
  time += 50000;
  await reconnect();
  playable();
  audio.emit('playing');
  audio.tick(24);
  audio.fail(2);
  time += 10000;
  await reconnect();
  playable();
  assert.deepEqual([audio.plays, hereNow().on, hereNow().at], [2, false, 24000]);
});

test('定位处缓冲还在增长，即使后面另有一段缓存也不算断流', async (t) => {
  await play();
  const original = audio.buffered;
  let end = 30;
  const ranges = { length: 2, start: (i: number) => i ? 70 : 0, end: (i: number) => i ? 90 : end };
  t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() });
  try {
    Object.assign(audio, { buffered: ranges });
    audio.tick(30);
    audio.emit('waiting');
    for (let i = 0; i < 4; i++) {
      end += 0.5;
      audio.emit('progress');
      t.mock.timers.tick(3000);
    }
    assert.deepEqual([audio.paused, audio.plays, !!hereNow().reconnecting], [false, 1, false]);
  } finally { audio.buffered = original; }
});

test('等待时合盖，醒来先收到网络错误也不能把一分钟重新起算', async (t) => {
  await play();
  audio.tick(27);
  audio.emit('waiting');
  const now = Date.now();
  t.mock.method(Date, 'now', () => now + 70000);
  audio.fail(2);
  await reconnect();
  playable();
  assert.deepEqual([audio.plays, hereNow().on, hereNow().at], [1, false, 27000]);
});

for (const origin of ['兼容回退', '断点续播']) {
  test(`${origin}在等转码首包时，六秒计时不能反复换流`, async (t) => {
    t.mock.method(FakeAudio.prototype, 'canPlayType', (type: string) => type.includes('opus') || type === 'audio/mpeg' ? 'probably' : '');
    t.mock.method(api, 'tech', async () => ({ ...wmaTech, format: 'opus', compatibility: true }));
    const login = t.mock.method(api, 'session', async () => session);
    t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() });
    await play();
    audio.tick(24);
    const ranges = audio.buffered;
    try {
      audio.readyState = 0;
      audio.buffered = audio.seekable = { ...ranges, length: 0 };
      if (origin === '兼容回退') {
        respond = () => complete('audio/ogg');
        audio.fail(3);
        await settle();
        assert.doesNotMatch(audio.src, /originals=/);
        audio.emit('waiting');
      } else {
        audio.fail(2);
        await reconnect();
      }
      const path = audio.src;
      assert.match(path, /track=1/);
      const reload = t.mock.setter(audio, 'src');
      for (let n = 0; n < 4; n++) {
        t.mock.timers.tick(6000);
        await settle();
        assert.equal(audio.src, path);
      }
      assert.equal(reload.mock.callCount(), 0);
      assert.equal(login.mock.callCount(), 0);
      audio.readyState = 4;
      audio.buffered = audio.seekable = ranges;
      playable();
      audio.emit('playing');
      assert.deepEqual([audio.currentTime, hereNow().on, !!hereNow().reconnecting], [24, true, false]);
    } finally {
      audio.readyState = 4;
      audio.buffered = audio.seekable = ranges;
    }
  });
}

test('断流重连的 Opus 原件解码失败仍可在断点换一次兼容版', async (t) => {
  t.mock.method(FakeAudio.prototype, 'canPlayType', (type: string) => type.includes('opus') || type === 'audio/mpeg' ? 'probably' : '');
  t.mock.method(api, 'tech', async () => ({ ...wmaTech, format: 'opus', compatibility: true }));
  await play();
  interrupt();
  await reconnect();
  assert.match(audio.src, /originals=opus/);
  respond = () => complete('audio/ogg');
  audio.fail(3);
  await settle();
  assert.match(audio.src, /track=1/);
  assert.doesNotMatch(audio.src, /originals=/);
  playable();
  audio.emit('playing');
  assert.deepEqual([audio.plays, audio.currentTime, hereSong(hereNow())?.track_id], [2, 23, 1]);
});

test('重连核对原件期间的登录回包和暂停不会启动第二条流', async (t) => {
  t.mock.method(FakeAudio.prototype, 'canPlayType', (type: string) => type.includes('opus') ? 'probably' : '');
  const pending = Promise.withResolvers<Response>();
  respond = () => pending.promise;
  await play();
  interrupt();
  await reconnect();
  const reload = t.mock.setter(audio, 'src');
  audio.fail(3);
  await reconnect();
  here.toggle();
  pending.resolve(complete('audio/ogg'));
  await settle();
  await reconnect();
  assert.deepEqual([reload.mock.callCount(), audio.plays, hereNow().on, hereNow().at], [0, 1, false, 23000]);
});

test('重连未收到音频时，浏览器把 HTTP 失败报成不支持格式也不额外取流', async (t) => {
  t.mock.method(FakeAudio.prototype, 'canPlayType', (type: string) => type.includes('opus') ? 'probably' : '');
  respond = () => Response.json({ message: '暂时不能播放' }, { status: 502 });
  await play();
  interrupt();
  const reload = t.mock.setter(audio, 'src');
  try {
    audio.readyState = 0;
    for (let i = 0; i < 3; i++) {
      await reconnect();
      audio.fail(4);
      await settle();
    }
    assert.equal(requests.length, 0);
    assert.equal(reload.mock.callCount(), 3);
    assert.deepEqual([hereNow().on, hereNow().at], [false, 23000]);
  } finally { audio.readyState = 4; }
});

for (const mode of [session, listenSession]) {
  test((mode === session ? '全功能' : '纯听') + '曲终优先于单曲循环，切换查看和定位不取消', async () => {
    await bindPlayer(mode);
    await play();
    here.mode('one');
    sleepAfter('song');
    here.seek(12000);
    audio.emit('seeked');
    if (mode === session) { lookAt('speaker'); lookAt(HERE); }
    const plays = audio.plays;
    audio.tick(90);
    audio.emit('ended');
    assert.equal(hereNow().on, false);
    assert.equal(hereSong(hereNow()).track_id, 1);
    assert.equal(audio.plays, plays);
    here.toggle();
    audio.ready();
    audio.emit('ended');
    assert.equal(audio.plays, plays + 2);
  });
}

test('手动切歌只取消曲终，分钟定时仍生效', async () => {
  await play();
  here.mode('loop');
  sleepAfter('song');
  here.next();
  audio.ready();
  audio.emit('ended');
  assert.equal(hereSong(hereNow()).track_id, 3);
  sleepAfter(0.0002);
  here.next();
  audio.ready();
  await new Promise((r) => setTimeout(r, 35));
  assert.equal(hereNow().on, false);
});

test('只播当前页按点击时的末页排队，翻页不改它，发送到音箱也只带这一页', async (t) => {
  const { pagePlayback } = await import('../src/playback.ts');
  const rows = [9, 2].map((id) => ({ id, title: '测试' + id, artist: '甲', duration_ms: 90000 }));
  const request = pagePlayback(3, rows);
  rows.splice(0, 2);
  await playOn(HERE, request);
  await settle();
  assert.deepEqual(nas.ids(), [9,2]);
  assert.equal(hereSong(hereNow()).track_id, 9);
  const sent = t.mock.method(api, 'play', async () => ({}));
  await playOn('demo', request);
  const body = sent.mock.calls[0].arguments[1];
  assert.equal(body.source, 'songs');
  assert.deepEqual(body.songs.map((s) => s.track_id), [9,2]);
});

test('批量移出不让旧接力快照接管，确认之前不转出半份列表', async () => {
  await play();
  const { hereTransfer } = await import('../src/here.ts');
  const before = hereTransfer()!;
  const { version, songs } = await here.whole();
  const blocked = Promise.withResolvers<void>();
  nas.hold = blocked.promise;
  const removing = here.removeMany(version, [songs[1]]);
  await settle();
  assert.equal(before.isCurrent(), false);
  assert.equal(hereTransfer(), null);
  blocked.resolve();
  await removing;
  assert.deepEqual(hereTransfer()?.items.map((x) => x.id), [1, 3]);
});
