import assert from 'node:assert/strict';
import { test } from 'node:test';
import { hasRoom, MB, networkState, NextAudio, readPrefs } from '../src/preload.ts';

test('默认只在能辨认的非计费网络取歌，所有网络也尊重省流量和离线', () => {
  for (const raw of [null, 'null', '{', '{"network":"yes","profile":2,"mb":512}'])
    assert.deepEqual(readPrefs(raw), { network: 'unmetered', profile: 'normal', mb: 64 });
  for (const mb of [32, 64, 128]) {
    const prefs = { network: 'all', profile: 'weak', mb };
    assert.deepEqual(readPrefs(JSON.stringify(prefs)), prefs);
  }
  assert.equal(networkState('off', true, { type: 'wifi' }), 'off');
  assert.equal(networkState('unmetered', true), 'unknown');
  assert.equal(networkState('unmetered', true, { effectiveType: '4g' }), 'unknown');
  assert.equal(networkState('unmetered', true, { type: 'wifi', metered: true }), 'metered');
  assert.equal(networkState('unmetered', true, { type: 'cellular' }), 'metered');
  assert.equal(networkState('unmetered', true, { type: 'ethernet' }), 'allowed');
  assert.equal(networkState('unmetered', true, { type: 'wifi' }), 'allowed');
  assert.equal(networkState('all', true), 'allowed');
  assert.equal(networkState('all', true, { type: 'cellular' }), 'allowed');
  assert.equal(networkState('all', true, { saveData: true }), 'saving');
  assert.equal(networkState('all', false, { type: 'wifi' }), 'offline');
});

test('弱网档更早准备，也留更多余量。缓冲有断点或网络很慢时先保本首', () => {
  const ranges = [{ from: 0, to: 60_000 }, { from: 62_000, to: 90_000 }];
  assert.equal(hasRoom('normal', 10_000, 90_000, ranges), false);
  assert.equal(hasRoom('weak', 10_000, 90_000, ranges), true);
  assert.equal(hasRoom('normal', 40_000, 90_000, ranges), true);
  assert.equal(hasRoom('weak', 40_000, 90_000, ranges), false);
  assert.equal(hasRoom('normal', 59_000, 90_000, ranges), false);
  assert.equal(hasRoom('normal', 61_000, 90_000, ranges), false);
  assert.equal(hasRoom('normal', 40_000, 90_000, ranges, { effectiveType: '2g' }), false);
  assert.equal(hasRoom('weak', 88_000, 90_000, ranges, { effectiveType: '2g' }), true);
});

const next = { key: '本轮第二首', path: '/api/here/audio?track=2', owner: 'demo:1' };
const playable = (type: string) => type === 'audio/mpeg';
const audio = { 'Content-Type': 'audio/mpeg', 'X-TrackFerry-Preload': '1' };
const complete = () => new Response(new Uint8Array([1, 2, 3]), { headers: { ...audio, 'Content-Length': '3' } });

test('刚好放得下，跨多块读到的内容和顺序完整保留', async (t) => {
  const cache = new NextAudio(() => {});
  t.after(() => { cache.reconcile(); cache.release(); });
  const length = 2 * MB + 1;
  t.mock.method(globalThis, 'fetch', async () => new Response(new ReadableStream({
    start(controller) {
      controller.enqueue(new Uint8Array(MB - 1).fill(7));
      controller.enqueue(new Uint8Array(MB + 1).fill(8));
      controller.enqueue(new Uint8Array([9]));
      controller.close();
    },
  }), { status: 206, headers: { ...audio, 'Content-Length': String(length), 'Content-Range': `bytes 0-${length - 1}/${length}` } }));
  let file!: Blob;
  t.mock.method(URL, 'createObjectURL', (blob: Blob) => { file = blob; return 'blob:local'; });
  await cache.prepare(next, length, playable);
  cache.replace({ src: '' }, next.path, next.key);
  assert.equal(file.size, length);
  const bytes = new Uint8Array(await file.arrayBuffer());
  assert.deepEqual([bytes[0], bytes[MB - 2], bytes[MB - 1], bytes[2 * MB - 1], bytes[2 * MB]], [7, 7, 8, 8, 9]);
});

test('只用完整、已核对身份、长度在上限内的音频，失败不会在每次进度更新时重试', async (t) => {
  const cache = new NextAudio(() => {});
  t.after(() => cache.reconcile());
  const cases = [
    { status: 200, headers: audio },
    { status: 200, headers: { 'Content-Type': 'audio/mpeg', 'Content-Length': '3' } },
    { status: 200, headers: { ...audio, 'Content-Length': '3', 'Content-Type': 'audio/unsupported' } },
    { status: 200, headers: { ...audio, 'Content-Length': '3', 'Content-Encoding': 'gzip' } },
    { status: 200, headers: { ...audio, 'Content-Length': '5' } },
    { status: 200, headers: { ...audio, 'Content-Length': '4' } },
    { status: 200, headers: { ...audio, 'Content-Length': '2' } },
    { status: 206, headers: { ...audio, 'Content-Length': '3' } },
    { status: 206, headers: { ...audio, 'Content-Length': '3', 'Content-Range': 'bytes 0-2/8' } },
    { status: 206, headers: { ...audio, 'Content-Length': '3', 'Content-Range': 'bytes 1-3/4' } },
    { status: 401, headers: { ...audio, 'Content-Length': '3' } },
    { status: 503, headers: { ...audio, 'Content-Length': '3' } },
  ];
  let count = 0;
  t.mock.method(globalThis, 'fetch', async () => {
    const init = cases[count++];
    if (!init) throw new Error('断网');
    return new Response(new Uint8Array([1, 2, 3]), init);
  });
  for (let i = 0; i <= cases.length; i++) {
    const candidate = { ...next, key: String(i) };
    await cache.prepare(candidate, 4, playable);
    await cache.prepare(candidate, 4, playable);
    assert.equal(count, i + 1);
    assert.deepEqual(cache.usage, { bytes: 0, current: 0, ready: false, pending: false });
    const player = { src: '' };
    cache.replace(player, next.path, candidate.key);
    assert.equal(player.src, next.path);
  }
});

test('清空后旧请求晚到，不能覆盖新账号的缓存。命中后当前音频继续占用额度，离开才释放', async (t) => {
  const cache = new NextAudio(() => {}), player = { src: '' };
  t.after(() => { cache.reconcile(); cache.release(); });
  let finish!: (r: Response) => void;
  const calls: RequestInit[] = [];
  t.mock.method(globalThis, 'fetch', async (_: string, options: RequestInit) => {
    calls.push(options);
    return calls.length === 1 ? new Promise<Response>((resolve) => { finish = resolve; }) : complete();
  });
  const late = cache.prepare(next, 5, playable);
  await cache.prepare(next, 5, playable);
  assert.equal(calls.length, 1);
  cache.reconcile();
  assert.ok(calls[0].signal?.aborted);
  const other = { ...next, key: '新账号', owner: 'demo:2' };
  await cache.prepare(other, 5, playable);
  finish(new Response(new Uint8Array([7]), { headers: { ...audio, 'Content-Length': '1' } }));
  await late;
  assert.equal(cache.usage.bytes, 3);
  const urls: Blob[] = [], revoked: string[] = [];
  t.mock.method(URL, 'createObjectURL', (blob: Blob) => { urls.push(blob); return 'blob:playing'; });
  t.mock.method(URL, 'revokeObjectURL', (url: string) => revoked.push(url));
  cache.replace(player, next.path, other.key);
  assert.equal(player.src, 'blob:playing');
  assert.deepEqual([...new Uint8Array(await urls[0].arrayBuffer())], [1, 2, 3]);
  assert.equal(calls.length, 2);
  await cache.prepare(next, 2, playable);
  assert.equal(calls.length, 2);
  await cache.prepare(next, 5, playable);
  assert.equal(new Headers(calls[2].headers).get('Range'), 'bytes=0-1');
  cache.reconcile();
  assert.deepEqual(cache.usage, { bytes: 0, current: 3, ready: false, pending: false });
  assert.deepEqual(revoked, []);
  cache.replace(player, '/api/here/audio?track=3');
  assert.deepEqual(revoked, ['blob:playing']);
  assert.equal(cache.usage.current, 0);
});

test('读到一半就让出网络，及时取消响应体。过期的完整文件不再命中', async (t) => {
  const cache = new NextAudio(() => {});
  t.after(() => { cache.reconcile(); cache.release(); });
  let cancelled = false, time = Date.now();
  t.mock.method(Date, 'now', () => time);
  t.mock.method(globalThis, 'fetch', async () => cancelled ? complete() : new Response(new ReadableStream({
    start(c) { c.enqueue(new Uint8Array([1])); },
    cancel() { cancelled = true; },
  }), { headers: { ...audio, 'Content-Length': '3' } }));
  const reading = cache.prepare(next, 4, playable);
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(cache.usage.bytes, 1);
  cache.interrupt();
  await reading;
  assert.ok(cancelled);
  assert.equal(cache.usage.bytes, 0);
  await cache.prepare(next, 4, playable);
  assert.ok(cache.usage.ready);
  time += 180_000;
  const player = { src: '' };
  cache.replace(player, next.path, next.key);
  assert.equal(player.src, next.path);
});

test('缩小上限按本首和下一首合计，刚好够用就留，超限只撤待播且不再反复尝试', async (t) => {
  const cache = new NextAudio(() => {}), player = { src: '' };
  t.after(() => { cache.reconcile(); cache.release(); });
  const request = t.mock.method(globalThis, 'fetch', complete);
  await cache.prepare(next, 10, playable);
  cache.replace(player, next.path, next.key);
  const following = { ...next, key: '第三首' };
  await cache.prepare(following, 10, playable);
  cache.trim(6);
  assert.deepEqual(cache.usage, { current: 3, bytes: 3, ready: true, pending: false });
  cache.trim(5);
  await cache.prepare(following, 5, playable);
  assert.deepEqual(cache.usage, { current: 3, bytes: 0, ready: false, pending: false });
  assert.equal(cache.playing, player.src);
  assert.equal(request.mock.callCount(), 2);
});

test('待播过期后即使网络恢复、容量增加，同一候选也不自动重下', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] });
  const cache = new NextAudio(() => {});
  t.after(() => cache.reconcile());
  const request = t.mock.method(globalThis, 'fetch', complete);
  await cache.prepare(next, 5, playable);
  assert.equal(cache.usage.ready, true);
  t.mock.timers.tick(180_000);
  assert.equal(cache.usage.ready, false);
  cache.interrupt();
  await cache.prepare(next, 10, playable);
  assert.equal(request.mock.callCount(), 1);
});

test('淡化借用不消耗下一首，中断还能普通切歌，接棒不重复占配额', async (t) => {
  t.mock.method(globalThis, 'fetch', async () => complete());
  const cache = new NextAudio(() => {});
  t.after(() => { cache.reconcile(); cache.release(); });
  await cache.prepare(next, MB, playable);
  const first = cache.stage(next.key)!;
  first.cancel();
  assert.equal(first.take(), false);
  assert.equal(cache.usage.ready, true);
  const incoming = cache.stage(next.key)!;
  assert.equal(incoming.take(), true);
  assert.equal(incoming.take(), false);
  assert.equal(cache.playing, incoming.url);
  assert.deepEqual(cache.usage, { current: 3, bytes: 0, pending: false, ready: false });
  await cache.prepare(next, MB, playable);
  const late = cache.stage(next.key)!;
  cache.reconcile('已换歌');
  assert.equal(late.take(), false);
  late.cancel();
  assert.equal(cache.playing, incoming.url);
});
