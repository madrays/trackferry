// 通过真正的网页接口发请求，把确认、换歌和取消交错在一起。所有响应都在内存里。
import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import { test, type TestContext } from 'node:test';
import { setImmediate } from 'node:timers/promises';
import type { Taken } from '../src/handoff.ts';
import type { Session } from '../src/api.ts';

const page = new EventTarget();
Object.defineProperty(globalThis, 'localStorage', { value: { getItem: () => null, setItem() {} } });
Object.assign(globalThis, {
  window: page, addEventListener: page.addEventListener.bind(page), BroadcastChannel: undefined,
  matchMedia: () => ({ matches: false }), Audio: class {},
});
const src = new URL('../src/', import.meta.url).href;
const resolver = registerHooks({ resolve(name, ctx, next) {
  return next(ctx.parentURL?.startsWith(src) && name.startsWith('.') && !name.endsWith('.ts') ? name + '.ts' : name, ctx);
} });
const { beginHandoff, finishHandoffs, give, HandoffWarning, take } = await import('../src/handoff.ts');
const { bindIdentityScope } = await import('../src/experience.ts');
const { lookAt } = await import('../src/ear.ts');
const { playOn } = await import('../src/playback.ts');
const { tookNote, setTook } = await import('../src/took.ts');
resolver.deregister();

const speaker = '/api/devices/one/handoff', tv = '/api/tv/outputs/screen/commands';
const session = (id: number) => ({ authenticated: true, server_id: 'demo', user: { id } } as Session);
const confirmed = (id: string) => Response.json({ confirmed: true, command: { id, state: 'done' } });
const played = (run_id: number) => Response.json({ confirmed: true, run_id, took: '甲' });
const paused = () => new Response(null, { status: 204 });
const moved = () => Response.json({ error: 'moved' }, { status: 409 });

function fixture(t: TestContext) {
  bindIdentityScope(session(1));
  lookAt('from');
  setTook();
  const calls: { path: string; body: Record<string, unknown>; signal?: AbortSignal | null; keepalive?: boolean }[] = [];
  const replies: (Response | Promise<Response>)[] = [];
  t.mock.method(globalThis, 'fetch', async (path: string, opts: RequestInit) => {
    if (path === '/api/tv/outputs') return Response.json({ devices: [] });
    calls.push({ path, body: opts.body && JSON.parse(String(opts.body)), signal: opts.signal, keepalive: opts.keepalive });
    const reply = replies.shift();
    if (!reply) throw new Error('意外请求');
    return reply;
  });
  const release = t.mock.fn(async () => {});
  const source: Taken = { source: 'from', index: 0, refs: [{ id: 7 }], mode: 'order', playing: false, at: 3000, read: Date.now(), release };
  const job = new AbortController();
  return { calls, replies, source, release, job, send: (target = 'one') => give(source, target, job.signal) };
}

for (const target of ['one', 'tv:screen', 'tv:dlna-1', 'tv:cast-1']) {
  test('取消后仍收开播回执，只撤回原目标和原编号 ' + target, async (t) => {
    const f = fixture(t);
    const receipt = Promise.withResolvers<Response>();
    f.replies.push(receipt.promise, target === 'one' ? paused() : confirmed('pause'));
    const moving = f.send(target);
    f.job.abort();
    receipt.resolve(target === 'one' ? played(44) : confirmed('first'));
    await assert.rejects(moving);
    assert.ok(!f.calls[0].signal?.aborted);
    assert.equal(f.release.mock.callCount(), 0);
    assert.equal(tookNote(), '');
    assert.equal(f.calls.length, 2);
    const [start, undo] = f.calls;
    assert.ok(!undo.signal?.aborted && undo.keepalive);
    if (target === 'one') {
      assert.equal(start.path, speaker);
      assert.equal(undo.path, speaker + '/pause');
      assert.deepEqual(undo.body, { run_id: 44 });
    } else {
      assert.equal(start.path, '/api/tv/outputs/' + target.slice(3) + '/commands');
      assert.deepEqual(start.body, { action: 'load', items: [{ id: 7 }], index: 0, position_ms: 3000, mode: 'order', wait_for_confirmation: true });
      assert.equal(undo.path, start.path);
      assert.deepEqual(undo.body, { action: 'pause', load_id: 'first', wait_for_confirmation: true });
    }
  });
}

test('发出前取消不启动目标', async (t) => {
  const f = fixture(t);
  f.job.abort();
  await assert.rejects(f.send());
  assert.equal(f.calls.length, 0);
});

test('整单从零进度接到音箱或投屏，来源暂停成功后才显示跳过的首数', async (t) => {
  const f = fixture(t);
  f.source.index = -1;
  f.source.refs = [{ id: 7 }, { id: 8 }, { id: 9 }];
  f.source.playing = true;
  f.replies.push(Response.json({ confirmed: true, run_id: 56, took: '甲', skipped: 2 }),
    Response.json({ confirmed: true, command: { id: 'second', state: 'done' }, skipped: 1 }));
  const pending = Promise.withResolvers<void>();
  f.source.release = () => pending.promise;
  const moving = f.send();
  await setImmediate();
  assert.equal(tookNote(), '');
  pending.resolve();
  await moving;
  assert.ok(tookNote().includes('甲') && tookNote().includes('2'));
  f.source.relay = { session: 'whole' };
  await f.send('tv:dlna-1');
  assert.ok(tookNote().includes('1') && !tookNote().includes('甲'));
  assert.deepEqual(f.calls.map(({ body }) => [body.index, body.position_ms]), [[-1, 0], [-1, 0]]);
  assert.deepEqual(f.calls[1].body.from, { session: 'whole' });
  assert.equal(f.calls[1].body.wait_for_confirmation, true);
});

test('读取来源时已改选其他目标，旧快照不能启动播放', async (t) => {
  const f = fixture(t);
  const first = beginHandoff();
  const read = Promise.withResolvers<Response>();
  f.replies.push(read.promise, played(67));
  const old = take('from').then((s) => give(s, 'tv:screen', f.job.signal, first));
  await f.send();
  read.resolve(Response.json({ items: [{ id: 7 }], index: 0, run_id: 39, position_ms: 3000, mode: 'loop' }));
  await assert.rejects(old);
  assert.deepEqual(f.calls.map((c) => c.path), ['/api/devices/from/handoff?relay=1', speaker]);
});

test('来源没有播放编号或条目就不能发送暂停', async (t) => {
  const f = fixture(t);
  f.replies.push(Response.json({ items: [{ id: 7 }], index: 0 }),
    Response.json({ items: [{ id: 7 }], playback: { revision: 'v', index: 0, phase: 'playing' } }));
  await assert.rejects(take('from'));
  await assert.rejects(take('tv:screen'));
  assert.deepEqual(f.calls.map((c) => c.path), ['/api/devices/from/handoff?relay=1', '/api/tv/outputs/screen/snapshot?relay=1']);
});

test('音箱长列表送到电视，来源已换歌，只按加载编号撤回，冲突后不重试', async (t) => {
  const f = fixture(t);
  f.replies.push(Response.json({ whole: false, items: [{ id: 7 }], index: 0, run_id: 39, position_ms: 3000, mode: 'loop' }),
    confirmed('first'), moved(), moved());
  await assert.rejects(give(await take('from'), 'tv:screen', f.job.signal));
  assert.deepEqual(f.calls.map((c) => c.path), ['/api/devices/from/handoff?relay=1', tv, '/api/devices/from/handoff/pause', tv]);
  assert.deepEqual(f.calls[1].body.from, { output: 'from', run_id: 39 });
  assert.deepEqual(f.calls[2].body, { run_id: 39 });
  assert.deepEqual(f.calls[3].body, { action: 'pause', load_id: 'first', wait_for_confirmation: true });
});

test('来源是电视，暂停要核对快照的版本和条目，未停成则撤回音箱', async (t) => {
  const f = fixture(t);
  f.replies.push(Response.json({ playback: { revision: 'r', entry: 'e', index: 0, mode: 'loop', phase: 'paused', position_ms: 123 }, items: [{ id: 7 }] }),
    played(81), moved(), paused());
  await assert.rejects(give(await take('tv:screen'), 'one', f.job.signal));
  assert.deepEqual(f.calls.map((c) => c.path), ['/api/tv/outputs/screen/snapshot?relay=1', speaker, tv, speaker + '/pause']);
  assert.deepEqual(f.calls[2].body, { action: 'pause', revision: 'r', entry: 'e' });
  assert.deepEqual(f.calls[3].body, { run_id: 81 });
});

test('目标已开播，正在等来源暂停时取消也只撤回一次', async (t) => {
  const f = fixture(t);
  const pending = Promise.withResolvers<void>();
  f.source.release = () => pending.promise;
  f.replies.push(played(67), paused());
  const moving = f.send();
  await setImmediate();
  assert.equal(f.calls.length, 1);
  page.dispatchEvent(new Event('pagehide'));
  assert.equal(f.calls[1].keepalive, true);
  f.job.abort();
  pending.resolve();
  await assert.rejects(moving);
  assert.deepEqual(f.calls.slice(1).map((c) => c.body), [{ run_id: 67 }]);
});

test('连续切两个目标，后发先确认，迟到的目标不能暂停来源或覆盖新提示', async (t) => {
  const f = fixture(t);
  const late = Promise.withResolvers<Response>();
  f.replies.push(late.promise, confirmed('win'), paused());
  const prior = f.send();
  await f.send('tv:screen');
  assert.equal(f.release.mock.callCount(), 1);
  late.resolve(played(67));
  await assert.rejects(prior);
  assert.equal(f.release.mock.callCount(), 1);
  assert.equal(tookNote(), '');
  assert.deepEqual(f.calls.map((c) => c.path), [speaker, tv, speaker + '/pause']);
  assert.deepEqual(f.calls[2].body, { run_id: 67 });
});

for (const action of ['换输出再切回', '另点一首', '离开页面']) {
  test(action + '后，晚到的接力不暂停来源', async (t) => {
    const f = fixture(t);
    const late = Promise.withResolvers<Response>();
    f.replies.push(late.promise);
    const moving = f.send();
    if (action === '换输出再切回') { lookAt('two'); lookAt('from'); }
    if (action === '另点一首') {
      f.replies.push(Response.json({}));
      await playOn('one', { collection: { source: 'library', order: 'added' }, start: 7 });
    }
    if (action === '离开页面') page.dispatchEvent(new Event('pagehide'));
    f.replies.push(moved());
    late.resolve(played(88));
    await assert.rejects(moving);
    assert.equal(f.release.mock.callCount(), 0);
    assert.equal(f.calls.at(-1)?.path, speaker + '/pause');
    assert.deepEqual(f.calls.at(-1)?.body, { run_id: 88 });
    assert.equal(f.calls.length, action === '另点一首' ? 3 : 2);
  });
}

test('目标超时先通知网页，继续收迟到的成功回执并撤回', async (t) => {
  const f = fixture(t);
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] });
  const receipt = Promise.withResolvers<Response>();
  f.replies.push(receipt.promise, confirmed('pause'));
  let timedOut = false;
  const moving = assert.rejects(f.send('tv:screen'), HandoffWarning).then(() => { timedOut = true; });
  t.mock.timers.tick(26_001);
  await setImmediate();
  assert.equal(timedOut, true);
  assert.ok(!f.calls[0].signal?.aborted);
  receipt.resolve(confirmed('late'));
  await moving;
  await setImmediate();
  assert.deepEqual(f.calls.slice(1).map((c) => c.body), [{ action: 'pause', load_id: 'late', wait_for_confirmation: true }]);
  assert.equal(f.release.mock.callCount(), 0);
});

test('旧服没给有效编号，不按当前歌曲猜测或发普通暂停', async (t) => {
  const f = fixture(t);
  f.source.release = async () => { throw new Error('来源已变化'); };
  for (const [target, reply] of [['one', {}], ['one', { run_id: 0 }], ['one', { run_id: 2 ** 53 }], ['tv:screen', {}], ['tv:screen', { command: { id: ' ' } }]] as const) {
    f.replies.push(Response.json({ confirmed: true, ...reply }));
    await assert.rejects(f.send(target), HandoffWarning);
  }
  assert.equal(f.calls.length, 5);
  assert.ok(f.calls.every((c) => c.path === speaker || c.body.action === 'load'));
});

test('受理或未确认不能算开播，也不能按错误回执里的编号撤回', async (t) => {
  const f = fixture(t);
  f.replies.push(Response.json({ confirmed: false, run_id: 99 }), Response.json({ state: 'pending', id: 'queued' }, { status: 202 }),
    Response.json({ run_id: 77 }, { status: 202 }));
  await assert.rejects(f.send());
  await assert.rejects(f.send('tv:screen'));
  await assert.rejects(f.send());
  assert.equal(f.release.mock.callCount(), 0);
  assert.equal(f.calls.length, 3);
});

test('旧音箱接口只回编号仍可接力，撤回只受理未确认时需要提示', async (t) => {
  const f = fixture(t);
  f.replies.push(Response.json({ run_id: 43 }), Response.json({ run_id: 44 }), Response.json({}, { status: 202 }));
  await f.send();
  const moving = f.send();
  f.job.abort();
  await assert.rejects(moving, HandoffWarning);
  assert.equal(f.release.mock.callCount(), 1);
  assert.deepEqual(f.calls.slice(2).map((c) => c.body), [{ run_id: 44 }]);
});

test('主动退出等所有未决接力按原回执收尾，不能只等最后一个', async (t) => {
  const f = fixture(t);
  const one = Promise.withResolvers<Response>(), two = Promise.withResolvers<Response>();
  f.replies.push(one.promise, two.promise, confirmed('pause'), paused());
  const first = assert.rejects(f.send()), second = assert.rejects(f.send('tv:screen'));
  let done = false;
  const leaving = finishHandoffs().then(() => { done = true; });
  two.resolve(confirmed('second'));
  await second;
  assert.equal(done, false);
  one.resolve(played(47));
  await leaving;
  await first;
  assert.equal(f.release.mock.callCount(), 0);
  assert.deepEqual(f.calls.slice(2).map((c) => c.body), [{ action: 'pause', load_id: 'second', wait_for_confirmation: true }, { run_id: 47 }]);
});

test('其他页退出或切账号后，不借用后来登录的身份暂停来源或目标', async (t) => {
  const f = fixture(t);
  for (const next of [null, session(2)]) {
    bindIdentityScope(session(1));
    const late = Promise.withResolvers<Response>();
    f.replies.push(late.promise);
    const moving = f.send();
    bindIdentityScope(next);
    late.resolve(played(55));
    await assert.rejects(moving);
  }
  assert.equal(f.release.mock.callCount(), 0);
  assert.deepEqual(f.calls.map((c) => c.path), [speaker, speaker]);
  assert.equal(tookNote(), '');
});
