// 所有请求都在本地拦截。指定 ACQUIRE_SHOTS 时另存交互截图。
import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { features, webEntry, noDownload } from './features.ts';
import { launchBrowser } from './browser.mjs';

const assets = fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
const names = ['潮水来信', '远山', '清晨的船', '潮汐', '春风慢', '晚归', '茶色天空'];
const songs = (n) => Array.from({ length: n }, (_, i) => ({
  key: 'demo:' + i, ref: 'on:demo:' + i, title: names[i] ?? '云上漫游 ' + i, artist: i % 2 ? '江晚' : '林间',
  album: '纸风车', duration_ms: 182000, state: 'online', source: 'kuwo', plays: 1, last_ms: Date.now() - i * 60000,
}));
let browser;
before(async () => { browser = await launchBrowser(); });
after(() => browser?.close());

async function open(t, path, { n = 4, width = 390, theme = 'light', old, admin = true, alarms = '*', mode = 'home_control', present = 0, ready = true, readyError = '' } = {}) {
  const page = await browser.newPage({ viewport: { width, height: width === 390 ? 844 : 900 }, serviceWorkers: 'block', colorScheme: theme });
  const errors = [], sent = [], entries = songs(n), reads = [];
  page.setDefaultTimeout(6000);
  page.on('pageerror', (e) => errors.push(e.message));
  t.after(async () => { await page.close(); assert.deepEqual(errors, []); });
  entries.slice(0, present).forEach((e, i) => { e.state = 'library'; e.track = { ...e, id: i + 1, format: 'flac' }; });
  const overview = { batch_supported: old ? undefined : true, settings: { auto_scan: false, subdir: '', layout: 'flat' }, status: { ready, error: ready ? '' : readyError || '还没加或没打开音乐服务器，在「设置 → 找歌 → Subsonic 服务器」里加一台', downloaded_files: 12, downloaded_bytes: 123456789 }, tasks: [] };
  const name = path === 'library/missing' ? '缺歌清单' : '海边散步';
  const used = { songs: 42, bytes: 352321536 };
  const cache = { ...used, on: true, folder: '/cache/songs', by: { 'subsonic-one': used } };
  const list = { guid: 'local:1', name, local: true, trackCount: n };
  const summary = { total: n, online: n - present, library: present, missing: 0, by_name: 0 };
  const batch = { batch_id: 'group', name, total: n, existing: present, submitted: n - present,
    duplicates: 0, already_queued: 0, skipped: 0, retained: 0, finished: false, imported: 0, pending_scan: 0, failed: 0, unsynced: 0 };
  const task = (s, i) => ({ id: s.key ?? s.title, key: s.key, title: s.title, artist: s.artist, status: 'queued', updated_ms: Date.now() - i });
  await page.addInitScript(() => { window.EventSource = class extends EventTarget { close() {} }; });
  await page.route('**/*', async (route) => {
    const req = route.request(), { origin, pathname: url } = new URL(req.url());
    if (origin !== 'http://localhost') return route.abort();
    if (url === '/' || url.startsWith('/assets/')) return route.fulfill({ path: assets + (url === '/' ? '/index.html' : url) });
    if (url.startsWith('/api/acquire')) {
      if (req.method() === 'POST') sent.push({ url, body: req.postDataJSON() });
      else reads.push(url);
    }
    if (url === '/api/acquire/batches') {
      const body = req.postDataJSON();
      if (body.songs) batch.submitted = body.songs.length;
      overview.batches = [batch];
      overview.tasks = [task({ key: 'other', title: '其他批次' }, 0), ...entries.map(task)];
      return route.fulfill({ status: 202, json: batch });
    }
    if (url === '/api/acquire/batches/group') {
      const tasks = entries.slice(present).map(task);
      const results = ['pending_scan', 'failed', 'unsynced', 'imported'];
      const messages = ['已存好，自动扫描已关闭', '没有找到匹配的歌曲', '已入库，歌单未同步', '已入库'];
      if (tasks.length === 4) {
        tasks.forEach((s, i) => Object.assign(s, { status: i === 0 || i === 3 ? 'done' : 'failed', result: results[i], message: messages[i] }));
        Object.assign(batch, { finished: true, imported: 1, pending_scan: 1, failed: 1, unsynced: 1 });
      }
      return route.fulfill({ json: { ...batch, tasks } });
    }
    if (url === '/api/acquire/tasks') {
      const tasks = req.postDataJSON().songs.map(task);
      overview.tasks.push(...tasks);
      return route.fulfill({ status: 202, json: { tasks, overview } });
    }
    if (url === '/api/acquire/tasks/retry') return route.fulfill({ status: 202, json: { tasks: [], overview } });
    if (url.startsWith('/api/library/playlists/')) return route.fulfill({ json: { ...list, entries, total: n, tracks: [] } });
    if (url.startsWith('/api/lists/') && !url.endsWith('cover')) return route.fulfill({ json: { list, entries, tracks: [], summary } });
    const json = {
      '/api/session': { authenticated: true, user: { id: 1, name: '演示', role: admin ? 'admin' : 'member' }, server_id: 'demo',
        experience: { mode, policy: 'switchable', can_change_mode: true }, can: { settings: admin, alarm_devices: alarms }, build: { version: 'test' } },
      '/api/sources/subsonic': { max: 8, servers: [{ id: 'one', name: '海湾电台', source: 'subsonic-one', url: 'https://demo.invalid', user: 'demo',
        keep: true, keep_mp3: false, cast_mp3: false, added_ms: Date.now(), health: { enabled: true, ok: 12, failed: 0, last_at_ms: Date.now(), last_ms: 190 } }] },
      '/api/cache': cache, '/api/storage': { data: { dir: '/data' }, parts: [], songs: cache, songs_place: { place: 'cache', can_cache: true },
        cache_dir: { dir: '/cache', by: 'mount' }, limit_mb: 4096, used_bytes: used.bytes },
      '/api/devices': { devices: [] }, '/api/xiaomi': { account: { linked: true } }, '/api/commands': { commands: [] },
      '/api/sources': { sources: [] }, '/api/library/missing': { songs: entries.map(({ title, artist, last_ms, plays }) => ({ title, artist, last_ms, plays })) }, '/api/acquire': overview,
      '/api/library/online': { songs: entries, sources: [] }, '/api/library': { tracks: [], artists: [], albums: [] },
      '/api/charts': { platforms: [{ key: 'netease', name: '示例', plays: true, charts: [{ key: 'top', title: name }] }] },
      '/api/charts/netease': { charts: [{ ...list, key: 'top', summary }] },
    }[url];
    return json ? route.fulfill({ json }) : route.fulfill({ status: 404, json: {} });
  });
  await page.goto('http://localhost/#/' + path);
  const shot = async (key) => {
    await page.evaluate(() => document.fonts.ready);
    assert.equal(await page.evaluate(() => document.documentElement.dataset.theme), theme);
    assert.ok(await page.evaluate(() => [document.documentElement, ...document.querySelectorAll('dialog[open] .sheet-body')].every((e) => e.scrollWidth <= e.clientWidth + 1)));
    const confirm = page.locator('.acq-confirm');
    if (await confirm.count()) {
      assert.ok(await confirm.evaluate((el) => {
        const range = document.createRange();
        range.selectNodeContents(el);
        return range.getClientRects().length === 1;
      }));
    }
    if (process.env.ACQUIRE_SHOTS) {
      await page.waitForTimeout(600);
      await page.screenshot({ path: `${process.env.ACQUIRE_SHOTS}/${key}-${width}-${theme}.png` });
    }
  };
  const confirm = page.locator('dialog .acq-sheet-foot button');
  return { page, sent, reads, shot, confirm };
}

test('全在库时不提交，成员没有管理入口', async (t) => {
  const { page, sent, shot, confirm } = await open(t, 'library/playlist/local:1', { present: 4 });
  const more = page.locator('.acq-play button[aria-haspopup=menu]');
  await more.click();
  const item = page.getByRole('menu').getByRole('menuitem');
  await item.waitFor();
  assert.equal(await item.isDisabled(), true);
  assert.equal(await page.getByRole('dialog').count(), 0);
  assert.equal(await confirm.count(), 0);
  await shot('owned');
  await more.press('Escape');
  await item.waitFor({ state: 'hidden' });
  assert.deepEqual(sent, []);
  const member = await open(t, 'library/playlist/local:1', { admin: false });
  await member.page.locator('.entries').waitFor();
  assert.deepEqual(member.reads, []);
});

test('缺歌按来源提交，进度和重试只指向这一批', async (t) => {
  const { page, sent, reads, shot, confirm } = await open(t, 'library/missing', { theme: 'dark' });
  await page.locator('.lack-acts button').click();
  await confirm.click();
  assert.deepEqual(sent, [{ url: '/api/acquire/batches', body: { missing: true } }]);
  await page.locator('.play-act').waitFor();
  await shot('submitted');
  await page.locator('.play-act').click();
  const rows = page.locator('dialog .acq-task');
  await rows.first().waitFor();
  assert.equal(await rows.count(), 4);
  assert.deepEqual((await page.locator('dialog .acq-summary b').innerText()).match(/\d+/g), ['2', '1', '1']);
  assert.ok(reads.includes('/api/acquire/batches/group'));
  await shot('results');
  const summary = page.locator('dialog .acq-summary');
  assert.equal(await summary.innerText(), await summary.locator('b').innerText());
  assert.deepEqual(await rows.locator('.acq-main > small').allTextContents(), ['没有找到匹配的歌曲']);
  const tabs = page.getByRole('dialog').getByRole('tab');
  const values = (await summary.innerText()).split(' · ');
  const expected = [[names[2], names[3]], [names[0]], [names[1]]];
  assert.equal(await tabs.count(), 1 + expected.length);
  for (const [i, titles] of expected.entries()) {
    const tab = tabs.nth(i + 1);
    assert.equal((await tab.innerText()).replace(/\s/g, ''), values[i].replace(/\s/g, ''));
    await tab.click();
    assert.deepEqual(await rows.locator('b').evaluateAll((els) => els.map((el) => el.firstChild.textContent)), titles);
    if (i === 0) await shot('imported');
  }
  await tabs.first().click();
  await rows.first().click();
  assert.equal(await page.locator('dialog .acq-sheet-foot button').count(), 0);
  await page.keyboard.press('Escape');
  await page.locator('.acq-detail-head').waitFor({ state: 'hidden' });
  await rows.nth(1).click();
  await page.locator('.acq-detail-head').waitFor();
  await shot('retry');
  await page.locator('dialog .acq-sheet-foot button').click();
  await page.waitForFunction(() => !document.querySelector('.acq-detail-head'));
  assert.deepEqual(sent.at(-1), { url: '/api/acquire/tasks/retry', body: { id: 'demo:1' } });
});

test('大清单不截屏幕首段，旧服逐批确认', async (t) => {
  for (const old of [false, true]) {
    const { page, sent, shot, confirm } = await open(t, 'library/missing', { n: 517, old, width: 1280, theme: old ? 'dark' : 'light' });
    await page.locator('.lack-acts button').click();
    assert.match(await confirm.innerText(), /517/);
    await shot(old ? 'legacy' : 'missing');
    await confirm.click();
    await page.locator('.play-act').waitFor();
    if (old) {
      assert.deepEqual(sent.map((s) => s.body.songs.length), [...Array(10).fill(50), 17]);
      assert.equal(new Set(sent.flatMap((s) => s.body.songs.map((song) => song.title))).size, 517);
    }
    else assert.deepEqual(sent.map((s) => s.body), [{ missing: true }]);
  }
});

test('歌单筛选默认只交所见，可切回整份', async (t) => {
  const { page, sent, shot, confirm } = await open(t, 'library/playlist/local:1', { n: 40, theme: 'dark' });
  await page.locator('.filter input').fill('潮');
  await page.locator('.acq-play button[aria-haspopup=dialog]').last().click();
  const tabs = page.getByRole('dialog').getByRole('tab');
  await tabs.last().click();
  assert.match(await confirm.innerText(), /40/);
  await tabs.first().click();
  assert.match(await confirm.innerText(), /2/);
  await shot('filtered');
  await confirm.click();
  assert.deepEqual(sent[0].body.songs.map((s) => s.key), ['demo:0', 'demo:3']);
});

test('同步歌单、在线专辑、歌手和榜单都提交完整来源编号', async (t) => {
  for (const id of ['mirror:1', 'album:netease:1', 'artist:netease:1', 'chart:netease:top']) {
    const chart = id.startsWith('chart:');
    const { page, sent, confirm } = await open(t, chart ? 'charts/netease/top' : 'library/playlist/' + id, { n: 66, present: 3 });
    await page.getByRole('button', { name: '更多', exact: true }).last().click();
    await confirm.click();
    assert.deepEqual(sent.map((s) => s.body), [{ playlist_id: id }]);
  }
});

test('在线搜索只转存勾选的歌曲', async (t) => {
  const { page, sent, shot, confirm } = await open(t, 'search', { width: 1280 });
  await page.locator('.search-box input').fill('潮');
  await page.getByText('在线音源', { exact: true }).first().click();
  await page.locator('.acq-select button').click();
  const picks = page.locator('.hit[role=checkbox]');
  await picks.first().click();
  await picks.last().click();
  await shot('search');
  await page.locator('.acq-select .btn-primary').click();
  await confirm.click();
  assert.deepEqual(sent[0].body.songs.map((s) => s.key), ['demo:0', 'demo:3']);
});

test('一次导入多张歌单后能打开第二张，导入本身不转存', async (t) => {
  const { page, sent, confirm } = await open(t, 'library/playlists');
  const lists = ['落日', '海边散步'].map((name, i) => ({ name, id: 'local:' + (i + 1), added: 1, action: 'created' }));
  await page.route('**/api/lists/import/preview', (route) => route.fulfill({ json: {
    detected_format: 'text', playlists: lists.map(({ name }) => ({ name, stats: { total: 1, matched_library: 0,
      matched_online: 0, fallback_name: 1, unmatched: 0 }, items: [{ index: 1, status: 'fallback', raw_title: name }] })),
  } }));
  await page.route('**/api/lists/import/commit', (route) => route.fulfill({ json: { imported: lists } }));
  await page.locator('.list-head-icons button[aria-label="更多歌单操作"]').click();
  await page.locator('.head-tool-row').first().click();
  await page.locator('.pt-wrap [role=tab]').last().click();
  await page.locator('.pt-textarea').fill('落日\n海边散步');
  await page.locator('.pt-actions .btn-primary').click();
  await page.locator('.pt-pl-tabs').waitFor();
  await page.locator('.pt-actions .btn-primary').click();
  await page.locator('.pt-done-list button').last().click();
  await page.locator('.acq-play .btn-quiet').last().click();
  assert.deepEqual(sent, []);
  await confirm.click();
  await page.locator('.play-act').waitFor();
  assert.deepEqual(sent.map((s) => s.body), [{ playlist_id: 'local:2' }]);
});

test('导入时勾选自动转存后直达批次进度，旧服和未就绪按规则处理', async (t) => {
  // 1. 管理员 + 就绪：默认不勾，勾上提交 acquire_missing: true，结果页点「看进度」直达这一批。
  const { page, reads, shot } = await open(t, 'library/playlists', { width: 1280 });
  const commits = [];
  await page.route('**/api/lists/import/preview', (route) => route.fulfill({ json: {
    detected_format: 'text',
    playlists: [{
      name: 'QQ红心',
      stats: { total: 3, matched_library: 1, matched_online: 0, fallback_name: 2, unmatched: 0 },
      items: [
        { index: 1, status: 'library', raw_title: '虚构歌曲000001', raw_artist: '虚构歌手0', track_id: 1, matched_title: '虚构歌曲000001', matched_artist: '虚构歌手0', matched_format: 'flac' },
        { index: 2, status: 'fallback', raw_title: '抽离', raw_artist: '徐良 / 刘丹萌' },
        { index: 3, status: 'fallback', raw_title: '晴天 (Live)', raw_artist: '周杰伦' },
      ],
    }],
  } }));
  await page.route('**/api/lists/import/commit', (route) => {
    commits.push(route.request().postDataJSON());
    return route.fulfill({ json: {
      imported: [{ id: 'local:9', name: 'QQ红心', action: 'created', added: 3, skipped: 0, total: 3 }],
      acquire_requested: true,
      acquire_batch_id: 'group',
      acquire_batch_name: 'QQ红心',
      acquire_submitted: 2,
      acquire_existing: 1,
      acquire_total: 3,
    } });
  });
  let batchReads = 0;
  await page.route('**/api/acquire/batches/group', (route) => {
    batchReads++;
    return route.fulfill({ json: {
      batch_id: 'group', name: 'QQ红心', total: 3, existing: 1, submitted: 2,
      duplicates: 0, already_queued: 0, skipped: 0, retained: 0, finished: false,
      imported: 0, pending_scan: 0, failed: 0, unsynced: 0,
      tasks: [
        { id: 't1', title: '抽离', artist: '徐良 / 刘丹萌', status: 'downloading', updated_ms: Date.now() },
        { id: 't2', title: '晴天 (Live)', artist: '周杰伦', status: 'queued', updated_ms: Date.now() - 10 },
      ],
    } });
  });
  await page.locator('.list-head-icons button[aria-label="更多歌单操作"]').click();
  await page.locator('.head-tool-row').first().click();
  await page.locator('.pt-wrap [role=tab]').last().click();
  await page.locator('.pt-textarea').fill('虚构歌手0 - 虚构歌曲000001\n徐良 / 刘丹萌 - 抽离\n周杰伦 - 晴天 (Live)');
  await page.locator('.pt-actions .btn-primary').click();
  const check = page.locator('.pt-acquire-check input');
  await check.waitFor();
  assert.equal(await check.isChecked(), false);
  assert.equal(await check.isDisabled(), false);
  await check.check();
  await shot('import-check');
  await page.locator('.pt-actions .btn-primary').click();
  const resultBar = page.locator('.pt-acquire-result');
  await resultBar.waitFor();
  assert.equal(commits.length, 1);
  assert.equal(commits[0].acquire_missing, true);
  assert.match(await resultBar.innerText(), /2/);
  await shot('import-result');
  await resultBar.locator('button').click();
  await page.locator('dialog.acq-sheet .acq-task').first().waitFor();
  assert.equal(await page.locator('dialog.acq-sheet .acq-task').count(), 2);
  assert.ok(batchReads >= 1);
  await shot('import-batch');

  // 2. 转存未就绪时：显示勾选框但禁用，并展示未就绪说明。
  const unready = await open(t, 'library/playlists', { width: 390, ready: false });
  await unready.page.route('**/api/lists/import/preview', (route) => route.fulfill({ json: {
    detected_format: 'text',
    playlists: [{ name: 'QQ红心', stats: { total: 1, matched_library: 0, matched_online: 0, fallback_name: 1, unmatched: 0 },
      items: [{ index: 1, status: 'fallback', raw_title: '抽离', raw_artist: '徐良 / 刘丹萌' }] }],
  } }));
  await unready.page.locator('.list-head-icons button[aria-label="更多歌单操作"]').click();
  await unready.page.locator('.head-tool-row').first().click();
  await unready.page.locator('.pt-wrap [role=tab]').last().click();
  await unready.page.locator('.pt-textarea').fill('徐良 / 刘丹萌 - 抽离');
  await unready.page.locator('.pt-actions .btn-primary').click();
  const disabledCheck = unready.page.locator('.pt-acquire-check input');
  await disabledCheck.waitFor();
  assert.equal(await disabledCheck.isDisabled(), true);
  assert.match(await unready.page.locator('.pt-acquire-check small').innerText(), /音乐服务器|Subsonic/);
  await unready.shot('import-unready');

  // 3. 旧服务端、非管理员、纯听模式：均不显示自动转存勾选。
  for (const opts of [{ old: true }, { admin: false }, { mode: 'local_player' }]) {
    const view = await open(t, 'library/playlists', opts);
    await view.page.route('**/api/lists/import/preview', (route) => route.fulfill({ json: {
      detected_format: 'text',
      playlists: [{ name: 'QQ红心', stats: { total: 1, matched_library: 0, matched_online: 0, fallback_name: 1, unmatched: 0 },
        items: [{ index: 1, status: 'fallback', raw_title: '抽离', raw_artist: '徐良 / 刘丹萌' }] }],
    } }));
    await view.page.locator('.list-head-icons button[aria-label="更多歌单操作"]').click();
    await view.page.locator('.head-tool-row').first().click();
    await view.page.locator('.pt-wrap [role=tab]').last().click();
    await view.page.locator('.pt-textarea').fill('徐良 / 刘丹萌 - 抽离');
    await view.page.locator('.pt-actions .btn-primary').click();
    await view.page.locator('.pt-check').first().waitFor();
    assert.equal(await view.page.locator('.pt-acquire-check').count(), 0);
  }
});

test('批次失效时保留错误提示，不改走单曲排队', async (t) => {
  const { page, sent, confirm } = await open(t, 'library/missing');
  await page.route('**/api/acquire/batches/group', (route) => route.fulfill({ status: 404, json: { error: 'batch_expired' } }));
  await page.locator('.lack-acts button').click();
  await confirm.click();
  await page.locator('.play-act').click();
  await page.locator('dialog [role=alert]').waitFor();
  assert.equal(await page.locator('dialog .acq-task').count(), 0);
  assert.equal(sent.length, 1);
});

test('缺歌单曲已落盘但扫描失败时不显示排队成功', async (t) => {
  const { page } = await open(t, 'library/missing');
  await page.route('**/api/acquire/tasks', (route) => route.fulfill({ status: 202, json: {
    tasks: [{ id: 'single', title: names[0], status: 'failed', result: 'pending_scan', track_id: 8 }],
  } }));
  await page.locator('.lack-dl').first().click();
  await page.locator('.play-state [role=alert]').waitFor();
  assert.equal(await page.locator('.play-act').count(), 0);
});

test('服务器缓存用量能直达明细，窄屏下开关与用量同行', async (t) => {
  const { page, shot } = await open(t, 'account/servers', { theme: 'light' });
  const row = page.locator('.srv-opts li').first();
  await row.getByRole('switch').waitFor();
  await row.scrollIntoViewIfNeeded();
  assert.ok(await row.evaluate((r) => {
    const mid = (el) => { const b = el.getBoundingClientRect(); return b.y + b.height / 2; };
    return Math.abs(mid(r.querySelector('b')) - mid(r.querySelector('.switch'))) < 2;
  }));
  await page.locator('#set-servers.st-located').waitFor({ state: 'hidden' });
  await shot('cache');
  await row.getByRole('button').click();
  const usage = page.locator('.sto-usage').first();
  await usage.locator('summary').click();
  await usage.locator('.sto-by').waitFor();
});

test('单曲菜单能直接提交，转存设置保留扫描控制', async (t) => {
  const { page, shot, sent } = await open(t, 'library/playlist/local:1', { theme: 'dark' });
  await page.locator('.entry .track-more').first().click();
  const action = page.getByRole('button', { name: '转存到曲库', exact: true });
  await action.waitFor();
  await shot('song');
  await action.click();
  await page.locator('.play-act').waitFor();
  assert.deepEqual(sent[0].body.songs.map((s) => s.key), ['demo:0']);
  await page.goto('http://localhost/#/account/acquire');
  await page.locator('#set-acquire.open .acq-opt [role=switch]').first().waitFor();
});

test('功能目录从设置行进入对应卡片、传声弹层和闹钟页', async (t) => {
  const destinations = {
    acquire: '#set-acquire.open .acq-opt [role=switch]',
    'folders-view': '#set-folders-view.open .st-body',
    announce: 'dialog.announce-sheet .announce-ball', alarms: '.alarms-wrap',
  };
  for (const f of features.filter(f => f.surface === 'settings')) {
    const { page } = await open(t, 'account');
    const button = page.locator(`#set-${f.id} .st-toggle`);
    await button.waitFor();
    webEntry(f.id, await button.count());
    await button.click();
    await page.locator(destinations[f.id]).first().waitFor();
  }
  const personal = await open(t, 'more', { mode: 'local_player' });
  const field = personal.page.locator('.more-head input[type=search]');
  for (const id of [...Object.keys(destinations), 'servers']) {
    await field.fill(id);
    await personal.page.locator('.st-results').waitFor();
    assert.equal(await personal.page.locator('.st-results button').count(), 0, `web localPlayer ${id}`);
  }
  for (const granted of [false, true]) {
    const { page } = await open(t, 'account', { admin: false, alarms: granted ? ['one'] : [] });
    await page.locator('#set-announce .st-toggle').waitFor();
    assert.equal(await page.locator('#set-acquire,#set-folders-view,#set-servers').count(), 0);
    const alarm = page.locator('#set-alarms .st-toggle');
    assert.equal(await alarm.count(), Number(granted));
    if (granted) {
      await alarm.click();
      await page.locator(destinations.alarms).waitFor();
    }
  }
});

test('功能目录核对单曲去向和服务器缓存开关', async (t) => {
  const { page, sent } = await open(t, 'library/playlist/local:1', { present: 1 });
  await page.locator('.entry .track-more').first().click();
  await noDownload(page.locator('dialog.track-menu-sheet'), 'song.download');
  await page.keyboard.press('Escape');
  await page.locator('.entry .track-more').nth(1).click();
  const action = page.locator('dialog.track-menu-sheet .picks button').filter({ hasText: /转存|下载|缓存/ });
  await action.waitFor();
  assert.equal(await action.locator('b').innerText(), webEntry('song.acquire', await action.count()));
  await action.click();
  await page.locator('.play-act').waitFor();
  assert.equal(sent[0].url, '/api/acquire/tasks');
  assert.deepEqual(sent[0].body.songs.map(s => s.key), ['demo:1']);

  await page.goto('http://localhost/#/account/servers');
  const row = page.locator('#set-servers .srv-opts li').filter({ has: page.getByRole('switch') });
  await row.waitFor();
  assert.equal(await row.locator('.srv-opt-text b').innerText(), webEntry('server.cache', await row.count()));
  const change = page.waitForRequest(r => r.method() === 'PUT' && r.url().endsWith('/api/sources/subsonic/one/keep'));
  await row.locator('label.switch').click();
  assert.deepEqual((await change).postDataJSON(), { keep: false });
});
