// Run with npm run build && node tests/longlist.browser.mjs from web/.
// 曲库比一台设备能装的还长时：各输出点「全部歌曲」发什么，投屏的长列表怎么一段段看。
// Every request is intercepted, including assets. No live server is needed.
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';
import { makeMp3, NAS } from './nas.mjs';

const assets = fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
const TOTAL = 171188, AT = 100000, PAGE = 60;
const song = (id) => ({ id, title: `虚构歌曲${id}`, artist: '虚构歌手', album: '', format: 'flac', duration_ms: 200000 });
const speaker = { device_id: 'd1', name: '书房音箱', alias: '', in_account: true, mode: 'takeover', online: true };
const playback = { revision: 'r1', entry: 'e1', count: TOTAL, index: AT, current: song(AT + 1), phase: 'playing', mode: 'loop', position_ms: 1000, duration_ms: 200000, at_ms: Date.now(), list: '全部歌曲' };
const outputs = [
  { id: 'dlna-1', name: '客厅音响', kind: 'dlna', online: true, playback },
  { id: 'tv1', name: '卧室电视', online: true, playback: { ...playback, count: 0, index: 0, current: { title: '' }, phase: 'idle' } },
];
const sound = makeMp3(30);
const browser = await launchBrowser();

async function open(output, hash, { phone = false, theme, listen = false, count = TOTAL } = {}) {
  const viewport = phone ? { width: 390, height: 844 } : { width: 1280, height: 900 };
  const context = await browser.newContext({ viewport, hasTouch: phone, isMobile: phone, colorScheme: theme, serviceWorkers: 'block', reducedMotion: 'reduce' });
  const page = await context.newPage();
  page.setDefaultTimeout(8000);
  const sent = [], asked = [], errors = [], nas = new NAS();
  nas.library = count;
  page.on('pageerror', (e) => errors.push(e.stack));
  await page.addInitScript(({ output, now }) => {
    localStorage.setItem('trackferry.speaker', output);
    localStorage.setItem('trackferry.play-output', output);
    window.EventSource = class extends EventTarget {
      readyState = 1;
      constructor() { super(); setTimeout(() => this.dispatchEvent(new MessageEvent('hello', { data: JSON.stringify({ now_ms: now, flows: [], pulses: {} }) })), 30); }
      close() {}
    };
  }, { output, now: Date.now() });
  await page.route('**/*', (route) => {
    const request = route.request(), { origin, pathname, searchParams } = new URL(request.url());
    if (origin !== 'http://localhost') return route.abort();
    if (!pathname.startsWith('/api/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    if (pathname.startsWith('/api/client/v1/play-sessions')) { const r = nas.http(request.method(), pathname + new URL(request.url()).search, request.postDataJSON()); return route.fulfill({ status: r.status, json: r.json }); }
    if (pathname === '/api/here/audio') {
      const from = Number(/bytes=(\d+)/.exec(request.headers().range ?? '')?.[1] ?? 0);
      return route.fulfill({ status: 206, contentType: 'audio/mpeg', body: sound.subarray(from), headers: { 'Accept-Ranges': 'bytes', 'Content-Range': `bytes ${from}-${sound.length - 1}/${sound.length}` } });
    }
    if (request.method() === 'POST' && /\/(play|commands|handoff)$/.test(pathname)) sent.push({ path: pathname, body: request.postDataJSON() });
    if (pathname.endsWith('/snapshot')) {
      asked.push(searchParams.toString());
      const from = Number(searchParams.get('from'));
      const items = searchParams.has('from') ? Array.from({ length: Math.min(PAGE, TOTAL - from) }, (_, i) => song(from + i + 1)) : [song(AT + 1)];
      return route.fulfill({ json: { playback, from, items, ...(searchParams.has('from') ? {} : { whole: false }) } });
    }
    const json = {
      '/api/session': { authenticated: true, user: { id: 1, name: '测试', role: 'admin' }, server_id: 'demo', experience: { mode: listen ? 'local_player' : 'home_control', policy: 'switchable', can_change_mode: true }, can: { settings: true, alarm_devices: '*', manage_lists: 'all' }, build: { version: 'test', commit: 'test' } },
      '/api/xiaomi': { account: { linked: true, relink_required: false } }, '/api/devices': { devices: [speaker], takeover_supported: true },
      '/api/tv/outputs': { devices: (output === 'here' ? [] : outputs).map((d) => ({ ...d, playback: { ...d.playback, at_ms: Date.now() } })), now_ms: Date.now() },
      '/api/library/tracks': { items: Array.from({ length: Math.min(50, count) }, (_, i) => song(i + 1)), total: count, page: 1, pages: Math.ceil(count / 50) },
      '/api/devices/d1/play': { outcome: '' }, '/api/sources': { sources: [] }, '/api/observer': { devices: [] }, '/api/takeover/runs': { runs: [], stream_ready: true }, '/api/commands': { commands: [] },
    }[pathname] ?? (/\/commands(\/|$)/.test(pathname) ? { id: 'c1', state: 'done' } : {});
    return route.fulfill({ json });
  });
  await page.goto('http://localhost/' + hash);
  return { page, sent, asked, errors, nas, close: () => context.close() };
}

const far = 165021;
const names = {
  7: { title: '晚风序曲', artist: '湖上', album: '暮色' },
  3564: { title: '灯塔以北', artist: '南岸乐队', album: '白昼航线' },
  81232: { title: '南岸来信', artist: '云杉', album: '夏日邮局' },
  128076: { title: '山间列车驶过洒满阳光的原野', artist: '微光与松林', album: '南岸纪行' },
  [far]: { title: '落日长廊', artist: '薄雾合唱团', album: '南岸纪行' },
};
const finds = (nas) => nas.sent.filter((r) => r.path.includes('/find?'));

async function queue({ phone, theme, shuffle, count = 170000, before } = {}) {
  const t = await open('here', '#/library/tracks', { phone, theme, listen: phone, count });
  const { nas, page } = t;
  nas.names = names;
  await before?.(t);
  await page.getByRole('button', { name: shuffle ? /曲库随机歌曲/ : /^播放虚构歌曲7，/ }).first().click();
  await page.waitForFunction(() => document.querySelector('audio')?.currentTime > 0);
  if (!phone) await page.goto('http://localhost/#/home');
  await page.getByRole('button', { name: /播放列表/ }).first().click();
  await page.locator('.q-now').waitFor();
  return { ...t, input: page.locator('.q input[type="search"]'), hits: page.locator('.q-songs button.q-song') };
}

async function checkFind(phone, theme) {
  const t = await queue({ phone, theme, shuffle: phone });
  const { page, nas, hits, input } = t;
  const order = nas.now.order.slice(), at = order.indexOf(far - 1);
  assert.equal(nas.now.mode, phone ? 'shuffle' : 'loop');
  assert.equal(await page.locator('html').getAttribute('data-theme'), theme);
  const top = (await input.boundingBox()).y;
  await input.fill('南');
  await input.fill('南岸');
  await hits.nth(3).waitFor();
  assert.equal(finds(nas).length, 1);
  const matches = [3564, 81232, 128076, far].sort((a, b) => order.indexOf(a - 1) - order.indexOf(b - 1));
  assert.deepEqual(await hits.locator('b').allTextContents(), matches.map((id) => names[id].title));
  assert.ok(Math.abs((await input.boundingBox()).y - top) < 2, '输入框不随结果上下跳动');
  const hit = hits.filter({ hasText: names[far].title });
  assert.ok((await hit.innerText()).includes(String(at + 1)));
  await page.evaluate(() => document.fonts.ready);
  assert.ok(await page.locator('.sheet-body').evaluate((el) => el.scrollWidth <= el.clientWidth && document.documentElement.scrollWidth <= innerWidth));
  assert.ok(await hit.evaluate((el) => {
    const r = el.getBoundingClientRect();
    return r.height >= 44 && el.contains(document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2));
  }));
  if (process.argv[2]) await page.screenshot({ path: `${process.argv[2]}/queue-${phone ? 'phone' : 'desktop'}-${theme}.png` });
  if (phone) await hit.tap();
  else {
    await input.fill('长廊');
    await page.waitForFunction(() => document.querySelectorAll('.q-songs button.q-song').length === 1);
    await input.press('ArrowDown');
    assert.ok(await hit.evaluate((el) => document.activeElement === el));
    await page.keyboard.press('Enter');
  }
  await page.locator('.q-now').filter({ hasText: names[far].title }).waitFor();
  await page.waitForFunction((id) => {
    const a = document.querySelector('audio');
    return a?.currentTime > 0 && new URL(a.currentSrc).searchParams.get('track') === String(id);
  }, far);
  assert.equal(nas.playing(), far);
  assert.equal(await input.inputValue(), '');
  assert.equal(await hits.first().locator('b').textContent(), `歌${order[at + 1] + 1}`);
  assert.deepEqual(nas.now.order, order);
  assert.equal(nas.all.size, 1);
  assert.equal(nas.sent.filter((r) => r.path.includes('/window?')).length, 1);
  assert.deepEqual(t.errors, []);
  await t.close();
}

async function changingQueue() {
  const t = await queue();
  const { page, nas, input, hits } = t;
  const body = page.locator('.sheet-body');
  const down = () => body.evaluate((el) => { el.scrollTop = el.scrollHeight; });
  const paused = page.waitForRequest('**/play-sessions/*/find?*'), release = Promise.withResolvers();
  await page.route('**/play-sessions/*/find?*', async (route) => {
    const url = new URL(route.request().url());
    const reply = nas.http('GET', url.pathname + url.search);
    await release.promise;
    await route.fulfill(reply);
  }, { times: 1 });
  await input.fill('来信');
  await paused;
  await input.fill('薄雾');
  const target = hits.filter({ hasText: names[far].title });
  await target.waitFor();
  release.resolve();
  await page.waitForLoadState('networkidle');
  assert.deepEqual(await hits.locator('b').allTextContents(), [names[far].title]);
  // 原曲自然结束，面板里的旧结果跟着刷新。
  const sent = page.waitForRequest('**/play-sessions/*/find?*');
  await page.locator('audio').evaluate((a) => a.dispatchEvent(new Event('ended')));
  await sent;
  await target.waitFor();
  assert.equal(nas.playing(), 8);
  // 别页在结果返回后插播，旧行不再可用。新位置确认前不能改放别的歌。
  nas.ops(nas.now, { ops: [{ op: 'insert', key: 'extra', where: 'next', source: { type: 'songs', songs: [{ id: 170001 }] } }] });
  await target.click();
  await target.filter({ hasText: String(far + 1) }).waitFor();
  assert.equal(nas.playing(), 8);
  nas.ops(nas.now, { ops: [{ op: 'remove', key: 'gone', slot: far - 1 }] });
  await target.click();
  await page.locator('.q-none[role="status"]').waitFor();
  assert.equal(nas.playing(), 8);
  assert.equal(await hits.count(), 0);
  // 结果滚动只追加已经命中的歌，不能把普通列表也一页页取过来。
  const before = nas.sent.filter((r) => r.path.includes('/window?')).length;
  await input.fill('虚拟歌手');
  await hits.nth(59).waitFor();
  const count = await page.locator('.q h3').innerText();
  assert.ok(count.includes('169996') && count.includes('100'));
  await down();
  await hits.nth(99).waitFor();
  assert.equal(nas.sent.filter((r) => r.path.includes('/window?')).length, before);
  await input.press('Escape');
  assert.equal(await input.inputValue(), '');
  await page.locator('.q-now').waitFor();
  await down();
  await hits.nth(60).waitFor();
  await input.press('Escape');
  await page.locator('.q').waitFor({ state: 'detached' });
  assert.deepEqual(t.errors, []);
  await t.close();
}

async function replacedQueue() {
  const t = await queue();
  const { page, nas, hits, input } = t;
  const old = nas.now;
  await input.fill('薄雾');
  const release = Promise.withResolvers();
  await page.route('**/play-sessions/*/window?*around=*', async (route) => {
    const url = new URL(route.request().url());
    const reply = nas.http('GET', url.pathname + url.search);
    await release.promise;
    await route.fulfill(reply);
  }, { times: 1 });
  const pending = page.waitForRequest('**/play-sessions/*/window?*around=*');
  await hits.filter({ hasText: names[far].title }).click();
  await pending;
  await page.locator('.sheet-x').click();
  await page.goto('http://localhost/#/library/tracks');
  const created = page.waitForResponse((r) => r.url().endsWith('/play-sessions') && r.request().method() === 'POST');
  await page.getByRole('button', { name: /^播放虚构歌曲8，/ }).click();
  await created;
  release.resolve();
  await page.waitForLoadState('networkidle');
  assert.notEqual(nas.now.id, old.id);
  assert.equal(nas.playing(), 8);
  assert.equal(await page.locator('audio').evaluate((a) => new URL(a.currentSrc).searchParams.get('track')), '8');
  assert.deepEqual(t.errors, []);
  await t.close();
}

async function oldQueue() {
  const short = await queue({ count: 10 });
  assert.equal(await short.input.count(), 0);
  await short.hits.first().click();
  await short.page.locator('.q-now').filter({ hasText: '歌8' }).waitFor();
  assert.equal(finds(short.nas).length, 0);
  await short.close();

  const made = Promise.withResolvers();
  let calls = 0;
  const t = await queue({ before: async ({ page }) => {
    await page.route('**/api/client/v1/play-sessions', async (route) => {
      if (route.request().method() === 'POST') await made.promise;
      await route.fallback();
    });
    await page.route('**/play-sessions/*/find?*', (route) => {
      calls++;
      return route.fulfill({ status: 404, json: { error: 'not_found' } });
    });
  } });
  await t.input.fill('虚构歌曲28');
  await t.hits.filter({ hasText: '虚构歌曲28' }).waitFor();
  assert.equal(calls, 0);
  made.resolve();
  await t.page.locator('.q-none[role="status"]').waitFor();
  assert.equal(calls, 1);
  await t.input.fill('歌28');
  await t.hits.filter({ hasText: '歌28' }).click();
  await t.page.locator('.q-now').filter({ hasText: '歌28' }).waitFor();
  assert.equal(calls, 1);
  assert.equal(await t.page.locator('.q [role="alert"]').count(), 0);
  assert.deepEqual(t.errors, []);
  await t.close();
}

async function switchWhileLoading(logout) {
  const t = await open('here', '#/library/tracks');
  const { page } = t;
  const receipts = [], pauses = [];
  await page.route('**/api/devices/d1/handoff', async (route) => {
    const receipt = Promise.withResolvers();
    receipts.push(receipt);
    await route.fulfill({ json: await receipt.promise });
  });
  await page.route('**/api/devices/d1/handoff/pause', (route) => {
    pauses.push(route.request().postDataJSON());
    return route.fulfill({ status: 204 });
  });
  await page.getByRole('button', { name: /^播放虚构歌曲7，/ }).click();
  await page.waitForFunction(() => document.querySelector('audio')?.currentTime > 0);
  await page.goto('http://localhost/#/home');
  const sheet = page.getByRole('dialog', { name: '切换输出' });
  const send = async () => {
    await page.getByRole('button', { name: '切换输出' }).click();
    const request = page.waitForRequest('**/api/devices/d1/handoff');
    await sheet.getByRole('button', { name: /书房音箱/ }).click();
    assert.deepEqual((await request).postDataJSON().from, { session: t.nas.now.id });
  };
  await send();
  await sheet.getByRole('button', { name: '关闭' }).click();
  await sheet.waitFor({ state: 'detached' });
  if (logout) {
    // 这个假服务仅提供播放和登录接口，其他设置按旧服缺接口处理。
    await page.route('**/api/**', (route) => route.request().method() === 'GET'
      ? route.fulfill({ status: 404, json: { error: 'not_found' } }) : route.fallback());
    await page.goto('http://localhost/#/account');
    await page.locator('#set-account-family .st-toggle').click();
    const leaving = page.waitForRequest('**/api/logout').then(() => [...pauses]);
    await page.getByRole('button', { name: '退出登录' }).click();
    receipts[0].resolve({ confirmed: true, run_id: 51 });
    assert.deepEqual(await leaving, [{ run_id: 51 }], '原登录退出前要撤回仍在路上的接力');
  } else {
    // 旧服没给编号，关闭后仍能看到提示，原播放继续。
    receipts[0].resolve({ confirmed: true });
    await page.locator('.ferry-error').waitFor();
    assert.equal(await page.locator('audio').evaluate((a) => a.paused), false);
    assert.deepEqual(pauses, []);
    await page.route('**/api/tv/outputs', (route) => route.fulfill({ json: { devices: outputs, now_ms: Date.now() } }));
    await page.route('**/api/tv/outputs/tv1/commands', (route) =>
      route.fulfill({ json: { confirmed: true, command: { id: 'second', state: 'done' } } }));
    await send();
    await sheet.getByRole('button', { name: /卧室电视/ }).click();
    await page.waitForFunction(() => localStorage.getItem('trackferry.play-output') === 'tv:tv1');
    const undo = page.waitForResponse('**/api/devices/d1/handoff/pause');
    receipts[1].resolve({ confirmed: true, run_id: 61 });
    await undo;
    assert.deepEqual(pauses, [{ run_id: 61 }]);
    assert.equal(await page.locator('audio').evaluate((a) => a.paused), true);
    assert.equal(await page.evaluate(() => localStorage.getItem('trackferry.play-output')), 'tv:tv1');
  }
  assert.deepEqual(t.errors, []);
  await t.close();
}

try {
  await switchWhileLoading(false);
  await switchWhileLoading(true);
  console.log('长列表接力：取消、迟到的音箱回执、改选电视和退出登录');
  for (const [output, whole] of [['d1', true], ['tv:dlna-1', true], ['tv:tv1', false]]) {
    const t = await open(output, '#/library/tracks');
    await t.page.getByRole('button', { name: /^播放虚构歌曲7，/ }).click();
    for (const end = Date.now() + 8000; !t.sent.length && Date.now() < end;) await t.page.waitForTimeout(30);
    assert.equal(t.sent.length, 1, output);
    const { body } = t.sent[0];
    assert.equal(body.track_id, 7, output);
    if (whole) assert.deepEqual([body.source, body.order, body.track_ids], ['library', 'added', undefined], `${output} 应从点的那首放整个曲库`);
    else assert.deepEqual([body.source, body.track_ids?.length], ['picks', 50], '电视自己放，仍只带这一页');
    assert.deepEqual(t.errors, []);
    await t.close();
  }
  const t = await open('tv:dlna-1', '#/');
  await t.page.getByRole('button', { name: /播放列表/ }).first().click();
  await t.page.getByText(`虚构歌曲${AT + 2}`, { exact: true }).first().waitFor();
  if (process.argv[2]) await t.page.screenshot({ path: `${process.argv[2]}/投屏长列表.png` });
  assert.ok(t.asked.length && t.asked.every((q) => q.startsWith('from=')), '长列表只能一段段要：' + t.asked);
  assert.ok(t.asked.length <= 3, '打开列表只该要眼前这几段：' + t.asked);
  assert.deepEqual(t.errors, []);
  // 逐页往后，取数仍按原队列的下标。
  for (let page = 2; page <= 6; page++) {
    await t.page.locator('.q').evaluate(el => {
      const body = el.closest('.sheet-body');
      body.scrollTop = body.scrollHeight;
    });
    await t.page.getByText('虚构歌曲' + (AT + (page - 1) * PAGE + 2), { exact: true }).first().waitFor();
  }
  assert.deepEqual(t.errors, []);
  await t.close();
  // 本机：点哪首从哪首放起，整份在服务端；转到音箱时由服务端直接交过去，这里不经手。
  const h = await open('here', '#/library/tracks');
  await h.page.getByRole('button', { name: /^播放虚构歌曲7，/ }).click();
  await h.page.waitForFunction(() => document.querySelector('audio')?.currentTime > 0);
  await h.page.goto('http://localhost/#/home');
  await h.page.locator(`.ctl-list[title*="${TOTAL}"]`).waitFor();
  assert.equal(h.nas.playing(), 7);
  assert.deepEqual([h.nas.sent[0].body.source, h.nas.sent[0].body.track_id], [{ type: 'library', sort: 'added' }, 7]);
  await h.page.getByRole('button', { name: '切换输出' }).click();
  await h.page.getByRole('button', { name: /书房音箱/ }).last().click();
  for (const end = Date.now() + 8000; !h.sent.length && Date.now() < end;) await h.page.waitForTimeout(30);
  assert.deepEqual([h.sent[0]?.path, h.sent[0]?.body.from, h.sent[0]?.body.items], ['/api/devices/d1/handoff', { session: h.nas.now.id }, undefined]);
  assert.deepEqual(h.errors, []);
  await h.close();
  console.log('长列表：本机、音箱和投屏放整个曲库，电视只带一页，投屏列表分段取');
  for (const phone of [false, true]) for (const theme of ['light', 'dark']) await checkFind(phone, theme);
  console.log('整份搜索：17 万首，桌面和手机明暗主题，键盘与触屏跳转，随机不重排');
  await changingQueue();
  await replacedQueue();
  await oldQueue();
  console.log('播放列表：旧回包、切歌、插播和移出、结果上限和滚动、短列表及旧服');
} finally { await browser.close(); }
