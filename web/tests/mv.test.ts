import test from 'node:test';
import assert from 'node:assert/strict';
import type { MVItem } from '../src/api.ts';
import { choose, leave, sharpness, verdict, whyNot, type Far } from '../src/mv.ts';

// 一个认得 MP4、H.264、AAC 的普通浏览器；不认的一律空字符串。
const plain = (type: string) => (/^(video\/(mp4|webm)|audio\/mpeg)$|avc1|vp9|mp4a|opus/.test(type) ? 'probably' : '');
const apple = (type: string) => (/hvc1|ac-3|quicktime/.test(type) ? 'probably' : plain(type));
const item = (x: Partial<MVItem>): MVItem => ({ id: 1, name: 'x', container: 'mp4', video: 'h264', audio: 'aac', width: 1920, height: 1080, duration_ms: 1000, ...x } as MVItem);

test('画面和声音都认识才算能放', () => {
  assert.equal(verdict(item({}), plain).fit, 'yes');
  assert.equal(verdict(item({ video: 'hevc' }), plain).fit, 'no');
  assert.equal(verdict(item({ video: 'hevc' }), apple).fit, 'yes');
  assert.equal(verdict(item({ audio: '' }), plain).fit, 'yes', '没有声音的视频照样能放');
});

test('声音放不出来要提前说，浏览器自己不会报错', () => {
  assert.deepEqual(verdict(item({ audio: 'ac3' }), plain), { fit: 'no', part: 'sound', what: 'AC3' });
  assert.match(whyNot(item({ audio: 'ac3' }), plain), /声音.*AC3/);
  assert.match(whyNot(item({ video: 'hevc' }), plain), /画面.*HEVC/);
  assert.match(whyNot(item({ container: 'wmv', video: '', audio: '' }), plain), /WMV/);
});

test('没读出格式的先试着放', () => {
  assert.equal(verdict(item({ video: '', audio: '' }), plain).fit, 'try');
  assert.equal(verdict(item({ video: 'h264', audio: '没见过' }), plain).fit, 'try');
  assert.equal(verdict(item({ container: 'mov' }), plain).fit, 'try');
});

test('先选放得了的，再选清晰的，一样时听服务端的', () => {
  const uhd = item({ id: 1, video: 'hevc', width: 3840, height: 2160 }), low = item({ id: 2, width: 640, height: 360 }), hd = item({ id: 3 }), hd2 = item({ id: 4 });
  assert.equal(choose([uhd, low, hd, hd2], plain)?.id, 3);
  assert.equal(choose([uhd, low, hd], apple)?.id, 1);
  assert.equal(choose([uhd], plain), null);
  assert.equal(choose([], plain), null);
});

test('清晰度按常见叫法', () => {
  assert.deepEqual([[3840, 2160], [1920, 800], [1080, 1920], [1280, 720], [640, 360], [0, 0]].map(([w, h]) => sharpness(w, h)), ['4K', '1080p', '1080p', '720p', '360p', '']);
});

function deck(track: number | null, on = true, count = 3) {
  const calls: string[] = [];
  const s = { key: 'a', track: track ?? undefined, on, count };
  return { calls, s, player: { song: () => (track === null ? null : { ...s }), toggle: () => { s.on = !s.on; calls.push(s.on ? '放' : '停'); }, next: () => { s.key = 'b'; s.on = true; calls.push('下一首'); } } };
}
const said: string[] = [];
const say = (t: string) => { said.push(t); };
const settle = () => new Promise((r) => setTimeout(r, 0));

test('中途关掉，歌接着放；看完放下一首', () => {
  const a = deck(1);
  leave(1, a.player, null, say).back();
  assert.deepEqual(a.calls, ['停', '放']);
  const b = deck(1);
  const lv = leave(1, b.player, null, say);
  lv.done();
  lv.back();
  assert.deepEqual(b.calls, ['停', '下一首'], '只接一次');
});

test('看的不是眼前这首：看完回到原来的歌', () => {
  const a = deck(2);
  leave(1, a.player, null, say).done();
  assert.deepEqual(a.calls, ['停', '放']);
});

test('原来停着的不去动它，只有一首时看完就停', () => {
  const a = deck(1, false);
  leave(1, a.player, null, say).back();
  assert.deepEqual(a.calls, []);
  const b = deck(1, true, 1);
  leave(1, b.player, null, say).done();
  assert.deepEqual(b.calls, ['停']);
});

test('看的时候换了歌或歌又响了，关掉时不碰', () => {
  const a = deck(1), x = leave(1, a.player, null, say);
  a.s.key = 'z';
  x.back();
  assert.deepEqual(a.calls, ['停']);
  const b = deck(1), y = leave(1, b.player, null, say);
  b.s.on = true;
  y.back();
  assert.deepEqual(b.calls, ['停']);
  const c = deck(1), z = leave(1, c.player, null, say);
  z.drop();
  z.back();
  assert.deepEqual(c.calls, ['停'], '睡眠定时到了以后不再响');
});

function speaker(over: Partial<Far> = {}) {
  const calls: string[] = [];
  const far: Far = { name: '客厅小爱', stop: async () => { calls.push('停'); }, state: () => 'held', resume: async () => { calls.push('接着放'); }, next: async () => { calls.push('下一首'); }, ...over };
  return { far, calls };
}

test('音箱：先停，关掉接着放，看完放下一首', async () => {
  const a = speaker(), x = leave(1, deck(null).player, a.far, say);
  await x.hush();
  x.back();
  await settle();
  assert.deepEqual(a.calls, ['停', '接着放']);
  const b = speaker(), y = leave(1, deck(null).player, b.far, say);
  await y.hush();
  y.done();
  await settle();
  assert.deepEqual(b.calls, ['停', '下一首']);
});

test('音箱停不下来：说出来，可以再试，关掉时不去动它', async () => {
  let bad = true;
  const calls: string[] = [];
  const { far } = speaker({ stop: async () => { calls.push('停'); if (bad) throw new Error('没有回应'); }, resume: async () => { calls.push('接着放'); } });
  const x = leave(1, deck(null).player, far, say);
  await assert.rejects(x.hush(), /没有回应/);
  x.back();
  await settle();
  assert.deepEqual(calls, ['停']);
  const y = leave(1, deck(null).player, far, say);
  await assert.rejects(y.hush());
  bad = false;
  await y.hush();
  y.back();
  await settle();
  assert.deepEqual(calls, ['停', '停', '停', '接着放']);
});

test('还没停稳就关掉，等停稳了再接着放', async () => {
  let stopped = () => {};
  const { far, calls } = speaker({ stop: () => new Promise<void>((r) => { stopped = r; }) });
  const x = leave(1, deck(null).player, far, say);
  void x.hush();
  x.back();
  await settle();
  assert.deepEqual(calls, []);
  stopped();
  await settle();
  assert.deepEqual(calls, ['接着放']);
});

test('音箱上的歌已经没了就说一声，换了别的歌就不打扰', async () => {
  said.length = 0;
  const a = speaker({ state: () => 'gone' }), x = leave(1, deck(null).player, a.far, say);
  await x.hush();
  x.back();
  await settle();
  assert.deepEqual(a.calls, ['停']);
  assert.match(said[0], /客厅小爱.*重新点/);
  const b = speaker({ state: () => 'other' }), y = leave(1, deck(null).player, b.far, say);
  await y.hush();
  y.done();
  await settle();
  assert.deepEqual([b.calls, said.length], [['停'], 1]);
});
