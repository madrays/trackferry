import assert from 'node:assert/strict';
import { test, type TestContext } from 'node:test';
import { setImmediate } from 'node:timers/promises';
import { api, ApiError } from '../src/api.ts';
import { bindIdentityScope, holdRemote } from '../src/experience.ts';
import { watchSleepTimer, type TimerView } from '../src/sleepTimer.ts';

const idle = { state: 'idle', server_now_ms: 100_000, deadline_ms: 0, revision: '0' };
const active = { ...idle, state: 'active', deadline_ms: 1_000_000, revision: 'rev/Z' };
const id = '卧室 / 1';
const path = '/api/devices/%E5%8D%A7%E5%AE%A4%20%2F%201/sleep-timer';

function fixture(t: TestContext) {
  const page = { hidden: false };
  const events = new EventTarget();
  const notifications: string[] = [];
  events.addEventListener('trackferry:experience-changed', (e) => notifications.push(e.type));
  Object.assign(globalThis, { document: page, dispatchEvent: events.dispatchEvent.bind(events) });
  t.after(() => {
    Reflect.deleteProperty(globalThis, 'document');
    Reflect.deleteProperty(globalThis, 'dispatchEvent');
    bindIdentityScope(null);
  });
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'], now: 5_000 });
  const signals: AbortSignal[] = [];
  const calls: [string, string, unknown][] = [];
  const replies: (Response | Promise<Response>)[] = [];
  t.mock.method(globalThis, 'fetch', async (url: string, init: RequestInit) => {
    signals.push(init.signal!);
    calls.push([url, init.method!, init.body && JSON.parse(String(init.body))]);
    const answer = replies.shift();
    if (!answer) throw new Error('缺少假接口响应');
    return answer;
  });
  t.after(() => {
    assert.equal(replies.length, 0);
    assert.ok(calls.every(([url]) => url.endsWith('/sleep-timer')));
  });
  let view: TimerView = {};
  function select(target = id) {
    const watch = watchSleepTimer(target, (value) => { view = value; }, Date.now);
    t.after(watch.close);
    return watch;
  }
  return { calls, replies, signals, notifications, select, page, get view() { return view; },
    reply: (value: unknown, status = 200) => replies.push(Response.json(value, { status })),
    async tick(ms: number) { t.mock.timers.tick(ms); await setImmediate(); } };
}

test('按服务端时间倒计时，重新打开后可改时，取消带上最新版本', async (t) => {
  const f = fixture(t);
  const first = f.select();
  f.reply(idle);
  await first.refresh();
  f.reply(active);
  await first.save(15, '0');
  assert.equal(f.view.due! - Date.now(), 900_000);
  await f.tick(3000);
  assert.equal(f.view.due! - Date.now(), 897_000);
  first.close();
  const reopened = f.select();
  f.reply({ ...active, server_now_ms: 103_000 });
  await reopened.refresh();
  assert.equal(f.view.due! - Date.now(), 897_000);
  f.reply({ ...active, deadline_ms: 1_900_000, revision: 'A' });
  await reopened.save(30, active.revision);
  assert.equal(f.view.due! - Date.now(), 1_800_000);
  f.reply(idle);
  await reopened.save(0, 'A');
  assert.deepEqual(f.view.timer, idle);
  assert.deepEqual(f.calls, [
    [path, 'GET', undefined], [path, 'POST', { minutes: 15, expected_revision: '0' }],
    [path, 'GET', undefined], [path, 'POST', { minutes: 30, expected_revision: active.revision }],
    [path, 'POST', { minutes: 0, expected_revision: 'A' }],
  ]);
});

test('另一端设置和取消时同步，后台暂停读取，回前台重读', async (t) => {
  const f = fixture(t), watch = f.select();
  f.reply(idle);
  await watch.refresh();
  f.reply(active);
  await f.tick(12_000);
  assert.deepEqual(f.view.timer, active);
  f.reply(idle);
  await f.tick(12_000);
  assert.deepEqual(f.view.timer, idle);
  f.page.hidden = true;
  await f.tick(12_000);
  assert.equal(f.calls.length, 3);
  f.page.hidden = false;
  f.reply(active);
  await watch.refresh();
  assert.deepEqual(f.view.timer, active);
  assert.ok(f.calls.every(([url, method]) => url === path && method === 'GET'));
});

test('按往返中点校准，到期回读未完成时也不能改时或取消', async (t) => {
  const f = fixture(t), watch = f.select();
  const initial = Promise.withResolvers<Response>(), check = Promise.withResolvers<Response>();
  f.replies.push(initial.promise, check.promise);
  const reading = watch.refresh();
  await f.tick(800);
  initial.resolve(Response.json({ ...active, deadline_ms: 102_000 }));
  await reading;
  assert.equal(f.view.due! - Date.now(), 1600);
  await f.tick(1599);
  assert.equal(f.calls.length, 1);
  await f.tick(1);
  await watch.save(15, active.revision);
  await watch.save(0, active.revision);
  assert.equal(f.signals[1].aborted, false);
  check.resolve(Response.json({ ...active, server_now_ms: active.deadline_ms + 1 }));
  await f.tick(0);
  await watch.save(15, active.revision);
  await watch.save(0, active.revision);
  await f.tick(11_999);
  assert.deepEqual(f.calls.map((c) => c[1]), ['GET', 'GET']);
});

test('到点只回读，一直等到服务端返回执行结果，不密集轮询或重复停止', async (t) => {
  const f = fixture(t), watch = f.select();
  const ending = { ...active, deadline_ms: 102_000 };
  f.reply(ending);
  await watch.refresh();
  await f.tick(1999);
  assert.equal(f.calls.length, 1);
  f.reply({ ...ending, server_now_ms: 102_000 });
  await f.tick(1);
  assert.equal(f.calls.length, 2);
  await watch.save(0, active.revision);
  await f.tick(11_999);
  assert.equal(f.calls.length, 2);
  f.reply({ ...ending, state: 'stopping' });
  await f.tick(1);
  assert.equal(f.view.timer?.state, 'stopping');
  await watch.save(15, active.revision);
  const failed = { ...ending, state: 'failed', message: '未收到音箱回执' };
  f.reply(failed);
  await f.tick(12_000);
  assert.deepEqual(f.view.timer, failed);
  assert.equal(f.calls.length, 4);
  assert.ok(f.calls.every(([url, method]) => url === path && method === 'GET'));
});

test('修改冲突只重读一次，保留提示，重新确认后才可再次取消', async (t) => {
  const f = fixture(t), watch = f.select();
  f.reply(active);
  await watch.refresh();
  f.reply({ error: 'revision_conflict' }, 409);
  f.reply({ ...active, revision: 'new' });
  await watch.save(0, active.revision);
  assert.equal(f.view.conflict, true);
  assert.equal(f.view.timer?.revision, 'new');
  await watch.save(0, active.revision);
  assert.deepEqual(f.calls.map((c) => c[1]), ['GET', 'POST', 'GET']);
  f.reply(idle);
  await watch.save(0, 'new');
  assert.deepEqual(f.calls.at(-1)?.[2], { minutes: 0, expected_revision: 'new' });
  assert.deepEqual(f.view.timer, idle);
  assert.ok(!f.view.writing && !f.view.conflict);
});

test('迟到的读取不能覆盖写入，写入期间不重复提交，切目标不取消旧计划', async (t) => {
  const f = fixture(t), watch = f.select();
  f.reply(idle);
  await watch.refresh();
  const read = Promise.withResolvers<Response>(), write = Promise.withResolvers<Response>();
  f.replies.push(read.promise, write.promise);
  const reading = watch.refresh(), writing = watch.save(15, '0');
  await watch.save(30, '0');
  await watch.refresh();
  assert.equal(f.calls.length, 3);
  write.resolve(Response.json(active));
  await writing;
  read.resolve(Response.json(idle));
  await reading;
  assert.deepEqual(f.view.timer, active);
  const late = Promise.withResolvers<Response>();
  f.replies.push(late.promise);
  const old = watch.save(45, active.revision);
  watch.close();
  f.reply(idle);
  await f.select('other').refresh();
  late.resolve(Response.json({ ...active, revision: 'late' }));
  await old;
  assert.deepEqual(f.view.timer, idle);
  assert.equal(f.calls.length, 5);
  assert.deepEqual(f.calls.at(-1), ['/api/devices/other/sleep-timer', 'GET', undefined]);
});

test('旧版接口缺失、代理错误和网络故障都不会启用客户端定时', async (t) => {
  const f = fixture(t);
  const session = { authenticated: true, server_id: 'demo', user: { id: 1, name: '测试', role: 'member' },
    setup_required: false, build: { version: 'test', commit: '' } } as const;
  bindIdentityScope(session);
  const watch = f.select();
  f.reply({ error: 'not_found' }, 404);
  await watch.refresh();
  const upgrade = f.view.error;
  assert.ok(upgrade && !f.view.timer);
  await watch.save(15, '0');
  for (const answer of [new Response('', { status: 404 }), new Response('', { status: 405 }),
    Response.json({ error: 'proxy_error' }, { status: 404 }), null]) {
    f.replies.push(answer ?? Promise.reject(new TypeError('offline')));
    await watch.refresh();
    assert.ok(f.view.error && !f.view.timer);
    assert.notEqual(f.view.error, upgrade);
    await watch.save(15, '0');
  }
  f.reply(active);
  await watch.refresh();
  watch.close();
  const reopened = f.select();
  f.reply({ error: 'not_found' }, 404);
  await reopened.refresh();
  assert.ok(f.view.error && !f.view.timer);
  assert.notEqual(f.view.error, upgrade);
  await reopened.save(15, active.revision);
  bindIdentityScope({ ...session, server_id: 'other' });
  f.reply({ error: 'not_found' }, 404);
  await f.select().refresh();
  assert.equal(f.view.error, upgrade);
  assert.deepEqual(f.calls.map((c) => c[1]), Array(8).fill('GET'));
});

test('非 200、HTML、空包和字段不合法的回包都不能用于写入', async (t) => {
  const f = fixture(t), watch = f.select();
  for (const reply of [Response.json(active, { status: 202 }), Response.json(idle, { status: 201 }),
    new Response('<html>旧版</html>'), new Response(null, { status: 204 }), ...[{}, { ...active, state: 'other' },
      { ...active, deadline_ms: 0 }, { ...active, server_now_ms: 1.5 }, { ...active, revision: '' },
      { ...active, server_now_ms: 0 }, { ...active, server_now_ms: -1 }, { ...active, deadline_ms: 1.1 }, { ...active, message: null },
      { ...active, deadline_ms: Number.MAX_SAFE_INTEGER + 1 }, { ...active, revision: ' \t ' },
      { ...active, revision: 12 }, { ...idle, deadline_ms: 1 }, { ...idle, revision: active.revision },
      ...['active', 'stopping', 'failed'].map((state) => ({ ...active, state, revision: '0' })),
    ].map((data) => Response.json(data))]) {
    f.replies.push(reply);
    await watch.refresh();
    assert.ok(f.view.error && !f.view.timer);
    await watch.save(15, '0');
  }
  assert.ok(f.calls.every(([, method]) => method === 'GET'));
});

test('其他接口仍接受正常的 202 和 204', async (t) => {
  const result = { devices: [], now_ms: 100_000 };
  const replies = [Response.json(result, { status: 202 }), new Response(null, { status: 204 })];
  t.mock.method(globalThis, 'fetch', async () => replies.shift());
  assert.deepEqual(await api.tvOutputs(), result);
  assert.equal(await api.tvCancel('demo', 'test'), undefined);
});

test('未接管、设备不存在和纯听权限分别处理，失权即清除计时信息', async (t) => {
  const f = fixture(t), watch = f.select();
  for (const [status, error] of [[409, 'device_off'], [404, 'no_device'], [403, 'local_only']] as const) {
    f.reply(active);
    await watch.refresh();
    f.reply({ error }, status);
    await assert.rejects(api.speakerSleepTimer(id, new AbortController().signal),
      (e: unknown) => e instanceof ApiError && e.status === status && e.code === error);
    f.reply({ error }, status);
    await watch.save(0, active.revision);
    assert.ok(f.view.error && !f.view.timer && !f.view.conflict);
    assert.equal(f.replies.length, 0);
    assert.equal(f.calls.at(-1)?.[1], 'POST');
  }
  assert.equal(f.notifications.length, 2);
  holdRemote(true);
  await watch.refresh();
  await assert.rejects(api.speakerHandoffPause(id, 42), { code: 'local_only' });
  await assert.rejects(api.press(id, 'play', { run_id: 42 }), { code: 'local_only' });
  await assert.rejects(api.press(id, 'next', { run_id: 42 }), { code: 'local_only' });
  assert.equal(f.calls.length, 9);
});

test('切换登录身份后不显示迟到回包，旧观察也不能借新身份发请求', async (t) => {
  const f = fixture(t), watch = f.select();
  const result = Promise.withResolvers<Response>();
  f.replies.push(result.promise);
  const reading = watch.refresh();
  bindIdentityScope({ authenticated: true, user: { id: 12, name: '测试', role: 'member' }, setup_required: false, build: { version: 'test', commit: '' } });
  result.resolve(Response.json(active));
  await reading;
  await watch.refresh();
  assert.deepEqual(f.view, {});
  assert.equal(f.calls.length, 1);
});

test('写入断网或收到不一致回包都不报告成功，后续只重读', async (t) => {
  const f = fixture(t), watch = f.select();
  for (const answer of [Response.json(idle), new Response('<html>旧版</html>'), null]) {
    f.reply(idle);
    await watch.refresh();
    f.replies.push(answer ?? Promise.reject(new TypeError('offline')));
    await watch.save(15, '0');
    assert.ok(f.view.error && !f.view.timer && !f.view.writing);
  }
  f.reply(active);
  await watch.refresh();
  assert.deepEqual(f.view.timer, active);
  assert.deepEqual(f.calls.map((c) => c[1]), ['GET', 'POST', 'GET', 'POST', 'GET', 'POST', 'GET']);
});

test('改时和取消只接受对应的确认，异常或明确失败后按原节奏只读', async (t) => {
  const f = fixture(t), watch = f.select();
  const changed = { ...active, revision: 'next' };
  const failed = { ...changed, state: 'failed', message: '音箱未响应' };
  f.reply(active);
  await watch.refresh();
  for (const [minutes, answer] of [
    [30, Response.json(changed, { status: 202 })], [0, Response.json(idle, { status: 202 })],
    [30, Response.json(active)], [30, Response.json(idle)], [0, Response.json(changed)],
    [30, Response.json({ ...changed, state: 'stopping' })], [0, Response.json({ ...idle, revision: 'next' })],
    [30, Response.json(failed)], [0, Response.json(failed)], [30, Response.json({ error: 'not_found' }, { status: 404 })],
  ] as const) {
    const before = f.calls.length;
    f.replies.push(answer);
    await watch.save(minutes, active.revision);
    assert.ok(f.view.error && !f.view.timer && !f.view.writing);
    await watch.save(minutes, active.revision);
    await f.tick(11_999);
    assert.deepEqual(f.calls.slice(before), [[path, 'POST', { minutes, expected_revision: active.revision }]]);
    f.reply(active);
    await f.tick(1);
    assert.deepEqual(f.view.timer, active);
    assert.deepEqual(f.calls.slice(before + 1), [[path, 'GET', undefined]]);
  }
});

test('写入明确失败先显示原因，重读到失败状态后才可手动重设', async (t) => {
  const f = fixture(t), watch = f.select();
  const failed = { ...active, state: 'failed', message: '音箱没有响应' };
  f.reply(idle);
  await watch.refresh();
  f.reply(failed);
  await watch.save(15, '0');
  assert.ok(f.view.error?.includes(failed.message) && !f.view.timer);
  await watch.save(30, failed.revision);
  f.reply(failed);
  await watch.refresh();
  assert.deepEqual(f.view.timer, failed);
  assert.ok(!f.view.error);
  const replacement = { ...active, revision: 'retry', deadline_ms: 1_900_000 };
  f.reply(replacement);
  await watch.save(30, failed.revision);
  assert.deepEqual(f.view.timer, replacement);
  assert.deepEqual(f.calls.map((c) => c[1]), ['GET', 'POST', 'GET', 'POST']);
  assert.deepEqual(f.calls.at(-1)?.[2], { minutes: 30, expected_revision: failed.revision });
});

test('设置超时不补写，恢复后只能通过读取确认计划', async (t) => {
  const f = fixture(t), watch = f.select();
  f.reply(idle);
  await watch.refresh();
  const pending = Promise.withResolvers<Response>();
  f.replies.push(pending.promise);
  const writing = watch.save(60, '0');
  const signal = f.signals.at(-1)!;
  signal.addEventListener('abort', () => pending.reject(signal.reason));
  await f.tick(10_000);
  assert.equal(signal.aborted, true);
  await writing;
  assert.ok(f.view.error && !f.view.timer && !f.view.writing);
  await watch.save(60, '0');
  f.reply(active);
  await f.tick(12_000);
  assert.deepEqual(f.view.timer, active);
  assert.deepEqual(f.calls.map((c) => c[1]), ['GET', 'POST', 'GET']);
});

test('冲突后回读失败也保留提示，不能拿冲突前的版本再次写入', async (t) => {
  const f = fixture(t), watch = f.select();
  f.reply(active);
  await watch.refresh();
  f.reply({ error: 'revision_conflict' }, 409);
  f.reply({}, 503);
  await watch.save(45, active.revision);
  assert.ok(f.view.error && f.view.conflict && !f.view.timer);
  await watch.save(45, active.revision);
  assert.deepEqual(f.calls.map((c) => c[1]), ['GET', 'POST', 'GET']);
  f.reply(idle);
  await watch.refresh();
  assert.deepEqual(f.view.timer, idle);
});
