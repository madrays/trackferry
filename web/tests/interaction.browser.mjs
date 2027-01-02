import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';

const assets = fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
const song = { id: 1, title: '清晨', artist: '林间', duration_ms: 60000, format: 'mp3' };
let browser;
before(async () => { browser = await launchBrowser(); });
after(() => browser?.close());

async function phone(t, path = 'library/tracks') {
  const page = await browser.newPage({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true,
    serviceWorkers: 'block', reducedMotion: 'reduce' });
  t.after(() => page.close());
  page.setDefaultTimeout(4000);
  await page.route('**/*', (route) => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || pathname.startsWith('/assets/')) {
      return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    }
    if (pathname === '/api/session') return route.fulfill({ json: {
      authenticated: true, user: { id: 1, name: '示例', role: 'member' }, server_id: 'demo',
      experience: { mode: 'local_player', policy: 'local_only', can_change_mode: false },
      can: { settings: false }, build: { version: 'test', commit: 'test' },
    } });
    if (pathname === '/api/library/tracks') return route.fulfill({ json: { items: [song], total: 1, page: 1, pages: 1 } });
    return route.fulfill({ json: {} });
  });
  await page.goto('http://localhost/#/' + path);
  return page;
}

// 测命中对象，布局宽度算不到 transform 和扩展热区的伪元素。
async function assertTarget(button) {
  assert.ok(await button.evaluate((el) => {
    const r = el.getBoundingClientRect();
    const x = r.left + r.width / 2, y = r.top + r.height / 2;
    return [[-21, 0], [21, 0], [0, -21], [0, 21]].every(([dx, dy]) => el.contains(document.elementFromPoint(x + dx, y + dy)));
  }), await button.getAttribute('aria-label'));
}

test('触屏上点封面、收藏和更多的边缘不会落空或误触邻键', async (t) => {
  const page = await phone(t);
  const row = page.locator('.tracks li').first();
  for (const button of [row.locator('.track-lead button'), row.locator('button[aria-pressed]'), row.locator('button[aria-haspopup]')]) {
    await assertTarget(button);
  }
  await page.locator('.batch-toggle').tap();
  await row.locator('.track-lead').tap();
  assert.equal(await row.getAttribute('aria-checked'), 'true');
});

test('收藏失败有可见的提示，重试成功清掉提示', async (t) => {
  const page = await phone(t);
  let failed = true;
  await page.route('**/tracks/1/favorite', (route) => failed ? route.abort() : route.fulfill({ json: { favorite: true } }));
  const heart = page.locator('.tracks button[aria-pressed]');
  await heart.tap();
  await page.getByRole('alert').waitFor();
  assert.equal(await heart.getAttribute('aria-pressed'), 'false');
  failed = false;
  await heart.tap();
  await page.locator('.tracks button[aria-pressed=true]').waitFor();
  await page.getByRole('alert').waitFor({ state: 'hidden' });
});

test('不同歌曲的收藏失败只提示一次，换一首收藏成功也清掉旧提示', async (t) => {
  const page = await phone(t, 'search');
  const items = [song, { ...song, id: 2, title: '午后' }];
  await page.route('**/api/library/tracks*', (route) => route.fulfill({ json: { items, total: items.length, page: 1, pages: 1 } }));
  let succeed = false;
  await page.route('**/tracks/*/favorite', (route) => succeed ? route.fulfill({ json: { favorite: true } })
    : route.fulfill({ status: 503, json: { message: route.request().url().endsWith('/1/favorite') ? '甲不可用' : '乙不可用' } }));
  await page.goto('http://localhost/#/library/tracks');
  const hearts = page.locator('.tracks button[aria-pressed]');
  const alert = page.getByRole('alert');
  await hearts.first().tap();
  await alert.filter({ hasText: '甲不可用' }).waitFor();
  await hearts.last().tap();
  await alert.filter({ hasText: '乙不可用' }).waitFor();
  assert.equal(await alert.count(), 1);
  await alert.tap();
  await alert.waitFor({ state: 'hidden' });
  await hearts.first().tap();
  await alert.waitFor();
  succeed = true;
  await hearts.last().tap();
  await page.locator('.tracks button[aria-pressed=true]').waitFor();
  assert.equal(await alert.count(), 0);
});

test('换词后曲库断线，旧结果不再留在新词下，切到在线页不显示曲库错误', async (t) => {
  const page = await phone(t, 'search');
  await page.route('**/library/search?*', (route) => new URL(route.request().url()).searchParams.get('q') === song.title
    ? route.fulfill({ json: { tracks: [song] } }) : route.abort());
  const input = page.locator('.search-box input');
  await input.fill(song.title);
  const hit = page.locator('.hits button.hit');
  await hit.waitFor();
  await assertTarget(page.getByRole('tab').last());
  await assertTarget(page.locator('.kind-chips button').first());
  await input.fill('午后');
  await page.getByRole('alert').waitFor();
  assert.equal(await hit.count(), 0);
  await page.getByRole('tab').last().tap();
  await page.getByRole('alert').waitFor({ state: 'hidden' });
});

test('搜不到长词时仍能在屏内点到在线查找', async (t) => {
  const page = await phone(t, 'search');
  await page.route('**/library/search?*', (route) => route.fulfill({ json: { tracks: [] } }));
  await page.locator('.search-box input').fill('MorningWind'.repeat(8));
  const next = page.locator('.search-none button');
  await next.waitFor();
  assert.ok(await next.evaluate((el) => el.getBoundingClientRect().right <= innerWidth));
  await next.tap();
  assert.equal(await page.getByRole('tab').last().getAttribute('aria-selected'), 'true');
});

test('歌曲菜单关闭后焦点回到原来的更多按钮', async (t) => {
  const page = await phone(t);
  const more = page.locator('.tracks button[aria-haspopup]').first();
  await more.press('Enter');
  await page.getByRole('dialog').waitFor();
  await page.keyboard.press('Escape');
  await page.getByRole('dialog').waitFor({ state: 'hidden' });
  assert.ok(await more.evaluate((el) => el === document.activeElement));
});

test('长歌手名不撑开歌曲菜单，收藏错误留在可操作的弹窗内', async (t) => {
  const page = await phone(t, 'search');
  const track = { ...song, artist: 'LakeSide'.repeat(12) };
  await page.route('**/library/search?*', (route) => route.fulfill({ json: { tracks: [track] } }));
  await page.route('**/favorite', (route) => route.abort());
  await page.locator('.search-box input').fill(song.title);
  await page.locator('.hit-more').tap();
  const dialog = page.getByRole('dialog');
  const heart = dialog.locator('button[aria-pressed]').first();
  await heart.waitFor();
  assert.ok(await dialog.locator('.sheet-body').evaluate((el) => el.scrollWidth <= el.clientWidth));
  await heart.tap();
  await dialog.getByRole('alert').waitFor();
  assert.equal(await page.getByRole('alert').count(), 1);
});

test('歌曲菜单里关闭移除或重试弹窗就清掉错误，晚到的失败只提示一次', async (t) => {
  const page = await phone(t, 'search');
  const locations = [{ id: 'a', name: '甲' }, { id: 'b', name: '乙' }];
  await page.route('**/library/search?*', (route) => route.fulfill({ json: { tracks: [song] } }));
  let delay = false, release;
  const pending = new Promise((resolve) => { release = resolve; });
  await page.route('**/favorite', async (route) => {
    if (route.request().method() === 'GET') return route.fulfill({ json: { favorite: true, locations } });
    if (!route.request().postDataJSON().targets) return route.fulfill({ json: { favorite: true, targets: [
      { ...locations[0], status: 'changed' }, { ...locations[1], status: 'failed' },
    ] } });
    if (delay) await pending;
    await route.abort();
  });
  await page.locator('.search-box input').fill(song.title);
  await page.locator('.hit-more').tap();
  const menu = page.getByRole('dialog', { name: song.title });
  const heart = menu.locator('button[aria-pressed=true]');
  const inner = page.locator('dialog').nth(1);
  for (const retry of [false, true]) {
    await heart.tap();
    if (retry) {
      await inner.locator('.picks button').first().tap();
      await inner.locator('.card-actions button').tap();
    } else await inner.getByRole('button', { name: locations[0].name }).tap();
    await inner.getByRole('alert').waitFor();
    await inner.locator('.sheet-x').tap();
    await heart.waitFor();
    assert.equal(await page.getByRole('alert').count(), 0);
  }
  delay = true;
  await heart.tap();
  await inner.getByRole('button', { name: locations[1].name }).tap();
  await inner.locator('.sheet-x').tap();
  await menu.waitFor();
  release();
  const alert = page.getByRole('alert');
  await alert.waitFor();
  assert.equal(await menu.locator('.sheet-by [role=alert]').count(), 0);
  await alert.tap();
  await alert.waitFor({ state: 'hidden' });
});

test('窄屏切换文件夹视图时排序仍在同一行，播放键边缘不打开文件夹', async (t) => {
  const page = await phone(t);
  await page.setViewportSize({ width: 360, height: 844 });
  const root = { id: 'r', name: '音乐', direct_tracks: 0, total_tracks: 1, child_count: 1 };
  const child = { ...root, id: 'c', parent_id: root.id, name: '清晨', child_count: 0, direct_tracks: 1 };
  await page.route('**/api/library/folders/*', (route) => route.fulfill({ json:
    route.request().url().endsWith('/tree') ? { enabled: true, available: true, root_id: root.id, nodes: [root, child] }
      : { folder: root, breadcrumbs: [root], children: [child], tracks: [], listening: { ordered: false, remember: false, by_title: false } },
  }));
  await page.goto('http://localhost/#/library/folders');
  const views = page.locator('.folder-layout-seg button');
  await views.first().waitFor();
  await assertTarget(page.locator('.folders-mobile-tree-btn'));
  await assertTarget(views.first());
  await assertTarget(views.last());
  const header = page.locator('.folder-section-head').first();
  await header.getByRole('combobox').tap();
  // 排序会重读目录，刷新期间旧的按钮还在，但整块内容暂时不能点。
  const sorted = page.waitForResponse((response) => {
    const url = new URL(response.url());
    return url.pathname === `/api/library/folders/${root.id}` && url.searchParams.get('child_sort') === 'tracks';
  });
  await header.getByRole('option').last().tap();
  const response = await sorted;
  assert.ok(response.ok());
  await response.finished();
  await page.locator('.folders-stage[aria-busy=false]:not([inert])').waitFor();
  const title = await header.locator('h2').boundingBox();
  const layout = await views.first().boundingBox();
  assert.ok(title.y < layout.y + layout.height && layout.y < title.y + title.height);
  const play = page.locator('.folder-card-play button');
  await assertTarget(play);
  await views.last().tap();
  await assertTarget(play);
});

test('榜单切换和筛选的上下边缘可点，更多不会点到整行', async (t) => {
  const page = await phone(t);
  const charts = [{ key: 'first', title: '新歌', platform: 'demo' }];
  await page.route('**/api/charts', (route) => route.fulfill({ json: { platforms: [{ key: 'demo', name: '示例', charts }] } }));
  await page.route('**/api/charts/*', (route) => route.fulfill({ json: { charts: [] } }));
  await page.route('**/api/lists/chart*', (route) => route.fulfill({ json: {
    list: { name: '新歌', guid: 'chart:demo:first' }, summary: { library: 1, total: 1, online: 0, missing: 0 },
    entries: [{ ref: 'lib:1', state: 'library', track: song, ...song }], tracks: [song],
  } }));
  await page.goto('http://localhost/#/charts');
  await page.locator('.bd-row').waitFor();
  for (const selector of ['.bd-plats button', '.bd-charts button', '.bd-filter button', '.bd-row .track-more']) {
    await assertTarget(page.locator(selector).first());
  }
});

test('减少动态效果时，重按底栏当前页直接回到顶部', async (t) => {
  const page = await phone(t, 'search');
  const items = Array.from({ length: 20 }, (_, i) => ({ ...song, id: i + 1 }));
  await page.route('**/api/library/tracks*', (route) => route.fulfill({ json: { items, total: items.length, page: 1, pages: 1 } }));
  await page.goto('http://localhost/#/library/tracks');
  await page.locator('.tracks li').last().waitFor();
  // 只滚一小段，让当前页按钮可直接点按。
  const tab = page.locator('.capsule a[aria-current=page]');
  await page.evaluate(() => scrollTo(0, 32));
  await page.waitForFunction(() => scrollY === 32);
  await tab.tap();
  assert.equal(await page.evaluate(() => scrollY), 0);
});

test('读不到曲库时只提示来源不可用，不把收藏和歌单说成空的', async (t) => {
  const page = await phone(t);
  const unavailable = [{ id: 'offline', name: '示例曲库' }];
  for (const path of ['favorites', 'playlists']) {
    await page.route('**/api/library/' + path + '*', (route) => route.fulfill({ json: { total: 0, tracks: [], playlists: [], unavailable } }));
    await page.goto('http://localhost/#/library/' + path);
    await page.locator('.artist .notice[role=status]').waitFor();
    assert.equal(await page.locator('.artist').getByRole('status').count(), 1);
  }
});

test('歌曲总数返回时，随机播放按钮留在原处', async (t) => {
  const page = await phone(t, 'search');
  let reply;
  const pending = new Promise((resolve) => { reply = resolve; });
  await page.route('**/api/library/tracks*', async (route) => {
    await pending;
    await route.fulfill({ json: { items: [song], total: 170000, page: 1, pages: 1700 } });
  });
  await page.goto('http://localhost/#/library/tracks');
  const button = page.locator('.catalog-head button');
  const before = await button.boundingBox();
  reply();
  await page.locator('.tracks li').first().waitFor();
  const after = await button.boundingBox();
  assert.ok(Math.abs(before.x - after.x) < 1 && Math.abs(before.y - after.y) < 1);
});

test('接管和历史流转打开同一份脱敏现场，原曲复测不重选随机歌曲', async (t) => {
  const page = await browser.newPage({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true,
    serviceWorkers: 'block', reducedMotion: 'reduce' });
  t.after(() => page.close());
  page.setDefaultTimeout(6000);
  await page.addInitScript(() => {
    window.EventSource = class extends EventTarget { close() {} };
    Object.defineProperty(navigator, 'clipboard', { value: { writeText: async s => { window.copied = s; } } });
  });
  const diagnosis = { code: 'F01', action: 'mp3', button: 'verify', copy: 'safe', reason: 'r', fields: [['format', 'FLAC']],
    timeline: ['12:00:01–12:00:06 +10ms x'], evidence: 'e', advice: 'a' };
  const run = { id: 12, device_id: 'd1', kind: 'test', started_ms: Date.now() - 12000, source: 'sample',
    outcome: 'fetched', steps: [], detail: 'private', diagnosis };
  let check;
  await page.route('**/*', (route) => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || pathname.startsWith('/assets/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    if (pathname === '/api/devices/d1/takeover-test') {
      check = route.request().postDataJSON();
      return route.fulfill({ json: { ...diagnosis, copy: 'both', check: { ...diagnosis, code: 'S01', action: undefined } } });
    }
    return route.fulfill({ json: {
      '/api/session': { authenticated: true, user: { id: 1, name: '演示', role: 'admin' }, server_id: 'test', can: { settings: true, alarm_devices: '*', manage_lists: 'all' },
        experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true }, build: { version: 'test', commit: 'test' } },
      '/api/devices': { devices: [{ device_id: 'd1', name: 'sample', hardware: 'L05B', mode: 'takeover', alias: '', presence: 'online', model: '', notes: [], in_account: true, takeover_allowed: true, hush: 'normal' }] },
      '/api/xiaomi': { account: { linked: true } }, '/api/observer': { devices: [] },
      '/api/ai-mode': { config: { devices: [], chat: {}, speech: {} } },
      '/api/commands': { commands: [] }, '/api/sources': { sources: [] }, '/api/tv/outputs': { devices: [] },
      '/api/takeover/runs': { runs: [run], stream_ready: true },
    }[pathname] ?? {} });
  });
  await page.goto('http://localhost/#/speakers');
  await page.locator('.spk-row button').first().tap();
  const segment = page.getByRole('dialog').getByRole('tab').last();
  await segment.tap();
  assert.equal(await segment.getAttribute('aria-selected'), 'true');
  await page.locator('.diag-row').tap();
  const report = page.locator('dialog.diag');
  assert.ok(!(await report.innerText()).includes(run.detail));
  await report.getByRole('button', { name: diagnosis.button }).tap();
  await report.getByText(/S01/).waitFor();
  assert.deepEqual(check, { source: 'check', run_id: 12, action: 'mp3' });
  await report.locator('.diag-actions button').last().tap();
  assert.equal(await page.evaluate(() => window.copied), 'both');
  await page.goto('http://localhost/#/flow');
  await page.reload();
  await page.locator('.flow-more .diag-link').first().tap();
  assert.equal(await report.locator('.diag-step').count(), 1);
});

async function settingsPage(t, path = 'account') {
  const page = await phone(t, 'more');
  const permissions = { admin: true, alarms: [] };
  const requests = [];
  await page.route('**/api/**', async (route) => {
    const path = new URL(route.request().url()).pathname;
    requests.push(path);
    const { admin, alarms } = permissions;
    const json = {
      '/api/session': { authenticated: true, server_id: 'demo', build: { version: 'test' },
        user: { id: 1, name: '示例', role: admin ? 'admin' : 'member' },
        can: { settings: admin, alarm_devices: admin ? '*' : alarms },
        experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true } },
      '/api/devices': { devices: [] }, '/api/xiaomi': { account: { linked: false } },
      '/api/me': { name: '模拟设备' }, '/api/me/devices': { devices: [] },
      '/api/network': { can_edit: admin, current_route: 'home' },
      '/api/library': { sources: [], quality: 'high', library: { tracks: 1, artists: 1 }, every_minutes: 60 },
    }[path];
    // 其他接口不可用时仍要能查找、展开和返回。
    return json ? route.fulfill({ json }) : route.fulfill({ status: 503, json: { message: '暂不可用' } });
  });
  await page.goto('http://localhost/?admin#/' + path);
  return { page, permissions, requests };
}

test('设置搜索恢复原词和位置，旧链接展开对应组和页签，降权后不能再查管理项', async (t) => {
  const { page, permissions, requests } = await settingsPage(t, 'account/speaker-voice');
  const input = page.getByRole('searchbox');
  const results = page.locator('.st-results button');
  await page.locator('#set-speaker-voice.open #set-listen').waitFor();
  for (const [query, card] of [['取歌地址', 'address'], ['下载转存', 'acquire'], ['运行日志', 'logs']]) {
    await input.fill(query);
    await results.first().click();
    await page.locator(`#set-${card}`).waitFor();
    await page.locator('.st-located').first().waitFor();
    assert.equal(new URL(page.url()).hash, '#/account/' + card);
    await page.goBack();
    await results.first().waitFor();
    assert.equal(await input.inputValue(), query);
  }
  await input.fill('设备与安全');
  await results.last().scrollIntoViewIfNeeded();
  const top = await page.evaluate(() => scrollY);
  await results.last().click();
  await page.locator('#set-ops-storage.open #set-backup').waitFor();
  await page.goBack();
  await page.waitForFunction((y) => Math.abs(scrollY - y) < 2, top);
  await input.fill('');
  await page.getByRole('tab', { name: '找歌' }).click();
  await page.locator('#set-sources .st-toggle').click();
  await page.locator('#set-sources .kept button').first().click();
  await page.locator('#set-quality.open #set-online-quality').waitFor();
  assert.equal(await page.getByRole('tab', { name: '播放' }).getAttribute('aria-selected'), 'true');
  await input.fill('运行日志');
  await results.first().waitFor();
  permissions.admin = false;
  await page.evaluate(() => dispatchEvent(new Event('online')));
  await page.locator('#set-logs').waitFor({ state: 'detached' });
  await input.fill('运行日志');
  assert.equal(await results.count(), 0);
  requests.length = 0;
  await page.goto('http://localhost/#/account/ops-storage');
  await page.locator('#set-quality').waitFor();
  assert.equal(await page.locator('#set-alarms, #set-online-quality, #set-logs').count(), 0);
  assert.ok(!requests.some((p) => ['/api/storage', '/api/update', '/api/users', '/api/xiaomi', '/api/sources/subsonic'].includes(p)));
  permissions.alarms = ['d1'];
  await page.evaluate(() => dispatchEvent(new Event('online')));
  await page.locator('#set-alarms').waitFor();
  await page.locator('#set-alarms').click();
  await page.waitForURL('**/#/speakers/alarms');
  await page.locator('.speakers').waitFor();
  assert.equal(await page.locator('.spk-tabs, .spk-list').count(), 0);
});

test('纯听搜索只打开个人面板，旧的管理链接不会请求家庭接口', async (t) => {
  const page = await phone(t, 'account/logs');
  const input = page.getByRole('searchbox');
  await input.fill('取歌地址');
  assert.equal(await page.locator('.st-results button').count(), 0);
  await input.fill('弱网');
  await page.locator('.st-results button').first().click();
  await page.locator('.listen-sheet .q-preload').waitFor();
  await page.goBack();
  await page.locator('.st-results button').first().waitFor();
  assert.equal(await input.inputValue(), '弱网');
});

test('诊断操作直接打开音箱取歌地址和小米重新登录', async (t) => {
  const { page } = await settingsPage(t);
  const report = { fields: [], copy: 'sample', reason: 'r', evidence: 'e', advice: 'a' };
  await page.route('**/api/xiaomi', (route) => route.fulfill({ json: { account: { linked: true, relink_required: true,
    diagnosis: { ...report, code: 'X01', action: 'xiaomi', button: 'login' } } } }));
  await page.route('**/api/library', (route) => route.fulfill({ json: {
    sources: [{ source: 'kuwo', enabled: true, diagnosis: { ...report, code: 'A01', action: 'address', button: 'open' } }],
    library: { tracks: 1, artists: 1 }, every_minutes: 60,
  } }));
  await page.goto('http://localhost/?diagnosis#/account/sources');
  await page.locator('#set-sources .diag-link').click();
  await page.locator('dialog.diag .btn-primary').click();
  await page.locator('#set-address.open input').waitFor();
  assert.equal(new URL(page.url()).hash, '#/account/address');
  await page.locator('#set-xiaomi .diag-link').click();
  await page.locator('dialog.diag .btn-primary').click();
  await page.locator('#set-xiaomi.open .link-account').waitFor();
  assert.equal(new URL(page.url()).hash, '#/account/xiaomi');
  assert.equal(await page.getByRole('tab', { name: '小爱音箱' }).getAttribute('aria-selected'), 'true');
});

test('设置行在宽窄屏共用图标、标题和控件对齐线，搜索前后正文同宽', async (t) => {
  const { page } = await settingsPage(t);
  await page.locator('#set-lyrics').waitFor();
  for (const width of [1280, 390]) {
    await page.setViewportSize({ width, height: 844 });
    const rows = await page.locator('.st-list .st-head:visible').evaluateAll((heads) => heads.map((head) => {
      const rect = (el) => el.getBoundingClientRect();
      const center = (el) => rect(el).top + rect(el).height / 2;
      const icon = head.querySelector('.st-icon');
      const title = head.querySelector('h2');
      const controls = [...head.querySelectorAll('.st-state,.switch,.st-chev')].filter((el) => el.offsetWidth);
      return {
        title: title.textContent, icon: icon.querySelector('path').getAttribute('d'),
        layout: [rect(head).height, rect(icon).width, rect(icon).height, rect(title).left],
        centered: controls.every((el) => Math.abs(center(el) - center(icon)) <= 0.5),
        clipped: title.scrollWidth > title.clientWidth,
      };
    }));
    assert.ok(rows.length > 20);
    assert.equal(new Set(rows.map((r) => r.icon)).size, rows.length);
    for (const r of rows) {
      assert.ok(r.icon && r.centered && !r.clipped, r.title);
      assert.deepEqual(r.layout, rows[0].layout, r.title);
    }
    const before = await page.locator('.st-group-box').first().boundingBox();
    await page.getByRole('searchbox').fill('运行日志');
    const after = await page.locator('.st-results').boundingBox();
    assert.deepEqual([after.x, after.width], [before.x, before.width]);
    await page.getByRole('searchbox').fill('');
  }
});

test('切组从第一项开始，滚动和切换页签后侧栏跟随可见项，歌词行只展开', async (t) => {
  const { page } = await settingsPage(t);
  await page.setViewportSize({ width: 1280, height: 460 });
  const nav = page.getByRole('navigation', { name: '设置分类' });
  const current = nav.locator('[aria-current=true]');
  const check = async (id) => {
    const title = await page.locator('#set-' + id + ' .st-head h2').innerText();
    await page.waitForFunction((text) => document.querySelector('.st-nav [aria-current=true]')?.textContent === text, title);
    assert.equal(await current.count(), 1);
  };
  for (const [group, first] of [['小爱音箱', 'xiaomi'], ['设备与安全', 'connection'], ['播放', 'experience']]) {
    await nav.getByRole('button', { name: group, exact: true }).click();
    await check(first);
  }
  await page.locator('#set-preload').evaluate((el) => el.scrollIntoView());
  await check('preload');
  await page.evaluate(() => scrollTo(0, 0));
  await check('experience');
  const lyrics = page.locator('#set-lyrics');
  assert.equal(await lyrics.locator('.st-head [role=switch]').count(), 0);
  await lyrics.locator('.st-toggle').click();
  const bubbles = lyrics.getByRole('switch', { name: '热评气泡' });
  assert.ok(await bubbles.isChecked());
  const state = lyrics.locator('.st-state');
  const was = await state.innerText();
  await lyrics.locator('label.switch').click();
  assert.equal(await bubbles.isChecked(), false);
  assert.notEqual(await state.innerText(), was);
  assert.equal(await page.evaluate(() => localStorage.getItem('trackferry.bubbles')), '0');
  await nav.getByRole('button', { name: '设备与安全', exact: true }).click();
  await nav.getByRole('button', { name: '家庭成员', exact: true }).click();
  await page.locator('#set-family').waitFor();
  assert.equal(await current.innerText(), '家庭成员');
  await page.locator('#set-account-family [role=tab]').first().click();
  await page.waitForFunction(() => document.querySelector('.st-nav [aria-current=true]')?.textContent === '我的账号');
});

test('在线单曲排队后能直接进入转存进度，关闭自动扫描时没有成功或重试操作', async (t) => {
  const { page } = await settingsPage(t, 'search');
  const list = { guid: 'demo~1', name: '通勤', from: '示例曲库', trackCount: 1 };
  await page.route('**/api/library/online?*', (route) => route.fulfill({ json: {
    songs: [{ key: 'demo:1', title: '清晨', artist: '示例', source: 'kuwo', duration_ms: 60000 }], sources: [],
  } }));
  await page.route('**/api/acquire', (route) => route.fulfill({ json: {
    status: { ready: true, downloaded_files: 0, downloaded_bytes: 0 },
    settings: { auto_playlist: true, auto_scan: false, subdir: '' }, tasks: [],
  } }));
  await page.route('**/api/library/playlists?*', (route) => route.fulfill({ json: { playlists: [list] } }));
  await page.route('**/api/lists/playlist-writes', (route) => route.fulfill({ json: {
    targets: [{ id: list.guid, name: list.from, status: 'queued' }],
  } }));
  await page.locator('.search-box input').fill('清晨');
  await page.getByText('在线音源', { exact: true }).first().tap();
  await page.locator('.hit-more').first().tap();
  await page.getByRole('dialog').getByRole('button', { name: '加入歌单' }).tap();
  await page.getByRole('dialog').getByRole('button', { name: /通勤/ }).tap();
  const result = page.locator('.playlist-result');
  await result.getByText(/通勤.*手动加入/).waitFor();
  assert.equal(await result.locator('.playlist-line.ok, .playlist-line.bad').count(), 0);
  await result.getByRole('button', { name: '看进度' }).tap();
  await page.locator('#set-acquire.open #acq-g0').waitFor();
});

test('放行词按保存结果重试，关预设、单独加回、输入加回和恢复均保留自定义词', async (t) => {
  const { page } = await settingsPage(t, 'account/non-music');
  const state = { builtin: ['故事', '睡前'], off: [], custom: ['小熊'], max: 200 };
  const writes = [];
  await page.route('**/api/intent/non-music', (route) => {
    if (route.request().method() === 'PUT') {
      const body = route.request().postDataJSON();
      writes.push(body);
      state.custom = body.words;
      state.off = body.off;
    }
    return route.fulfill({ json: state });
  });
  await page.route('**/api/intent', (route) => {
    const { text } = route.request().postDataJSON();
    const word = state.builtin.find((w) => !state.off.includes(w) && text.includes(w));
    return route.fulfill({ json: word ? { why: 'not_music', word } : { why: 'song', kind: 'song' } });
  });
  await page.reload();
  const card = page.locator('#set-non-music');
  const preset = (word) => card.locator('.nm-chips button').filter({ hasText: word });
  await card.locator('.nm-try input').fill('播放睡前故事');
  await card.locator('.nm-try button').click();
  await card.locator('.nm-verdict').filter({ hasText: '故事' }).waitFor();
  await preset('故事').click();
  await card.locator('.nm-verdict').filter({ hasText: '睡前' }).waitFor();
  assert.equal(await preset('故事').getAttribute('aria-pressed'), 'false');
  await preset('故事').click();
  await card.locator('.nm-verdict').filter({ hasText: '故事' }).waitFor();
  await preset('故事').click();
  await card.locator('.nm-add input').fill('故事，树叶');
  await card.locator('.nm-add button').click();
  await preset('树叶').waitFor();
  await preset('睡前').click();
  await preset('故事').click();
  await card.locator('.nm-head button').first().click();
  await card.locator('.nm-verdict').filter({ hasText: '故事' }).waitFor();
  assert.deepEqual(writes.map((w) => w.off), [['故事'], [], ['故事'], [], ['睡前'], ['睡前', '故事'], []]);
  assert.deepEqual(state.custom, ['小熊', '树叶']);

  // 旧服拒收不认识的字段，仍可编辑自定义词。
  delete state.off;
  await page.reload();
  await preset('故事').waitFor();
  assert.ok(await preset('故事').isDisabled());
  await preset('树叶').click();
  await preset('树叶').waitFor({ state: 'detached' });
  assert.deepEqual(writes.at(-1), { words: ['小熊'] });
});

test('本机头像可预设、裁图、还原，退出清理且不写全家形象', async (t) => {
  const page = await phone(t, 'more');
  const writes = [];
  page.on('request', (r) => { if (r.url().includes('/api/brand') && r.method() !== 'GET') writes.push(r.method()); });
  const open = page.getByRole('button', { name: '更换本机头像' });
  await page.locator('.more-page a[href="#/account"]').tap();
  await open.tap();
  await page.locator('.avatar-options button').first().tap();
  await open.locator('img').waitFor();
  await open.tap();
  const png = await page.evaluate(() => {
    const c = document.createElement('canvas');
    c.width = 256; c.height = 128;
    const g = c.getContext('2d');
    g.fillStyle = '#ff8000'; g.fillRect(0, 0, 256, 128);
    g.fillStyle = '#88ccff'; g.fillRect(128, 0, 128, 128);
    return c.toDataURL().split(',')[1];
  });
  await page.getByRole('dialog', { name: '本机头像' }).locator('input[type=file]').setInputFiles({
    name: '头像.png', mimeType: 'image/png', buffer: Buffer.from(png, 'base64'),
  });
  await page.locator('.brand-crop-stage canvas').waitFor();
  await page.getByRole('button', { name: '保存并应用' }).tap();
  await open.locator('img[src^="data:image/"]').waitFor();
  assert.equal(await open.locator('img').evaluate(async (img) => { await img.decode(); return img.naturalWidth; }), 256);
  await open.tap();
  await page.getByRole('button', { name: '恢复默认' }).tap();
  await open.locator('img').waitFor({ state: 'detached' });
  await open.tap();
  await page.locator('.avatar-options button').last().tap();
  const saved = () => page.evaluate(() => Object.keys(localStorage).filter((k) => k.startsWith('trackferry.avatar.')).length);
  await open.locator('img').waitFor();
  assert.equal(await saved(), 1);
  await page.locator('.listen-logout').tap();
  await open.waitFor({ state: 'detached' });
  assert.equal(await saved(), 0);
  assert.deepEqual(writes, []);
});

test('全功能空闲可在设置开启本机分钟定时，不发送音箱指令', async (t) => {
  const { page, requests } = await settingsPage(t, 'account/timer');
  const row = page.locator('#set-timer');
  await row.click();
  const dialog = page.getByRole('dialog', { name: '本机睡眠定时' });
  assert.equal(await dialog.getByText('播完这首暂停').count(), 0);
  await dialog.getByText('15 分钟后暂停').tap();
  await row.click();
  await dialog.getByText('取消定时').tap();
  assert.ok(!requests.some((p) => p.includes('sleep-timer')));
});

test('本页播放后顺着听、保存整队及跨筛选移出都保留当前歌曲', async (t) => {
  const { NAS, makeMp3 } = await import('./nas.mjs');
  const page = await phone(t, 'search');
  const nas = new NAS();
  const items = ['清晨', '云间', '湖畔', '晚风'].map((title, i) => ({ ...song, id: i + 1, title, album_id: 'demo', album: '小岛' }));
  nas.names = Object.fromEntries(items.map((s) => [s.id, s]));
  await page.route('**/api/client/v1/play-sessions**', (r) => {
    const q = r.request(), u = new URL(q.url());
    const { status, json } = nas.http(q.method(), u.pathname + u.search, q.postDataJSON());
    return r.fulfill({ status, json });
  });
  await page.route('**/api/here/audio?*', (r) => r.fulfill({ contentType: 'audio/mpeg', body: makeMp3(60) }));
  await page.route('**/api/library/tracks?*', (r) => r.fulfill({ json: { items: items.slice(0, 3), page: 1, pages: 1, total: 3 } }));
  await page.route('**/api/library/artist?*', (r) => r.fulfill({ json: { tracks: items } }));
  await page.route('**/api/library/albums/demo*', (r) => r.fulfill({ json: { tracks: items } }));
  await page.route('**/api/library/online/**', (r) => r.fulfill({ json: { items: [] } }));
  const saves = [];
  await page.route('**/api/lists', (r) => r.fulfill({ json: { guid: 'local:1', local: true } }));
  await page.route('**/api/lists/playlist-writes/batch', (r) => {
    const { songs, ids } = r.request().postDataJSON();
    saves.push(songs.map((s) => s.track_id));
    return r.fulfill({ json: { targets: [{ id: ids[0], added: songs.length, status: 'changed' }] } });
  });
  await page.goto('http://localhost/#/library/tracks');
  await page.locator('.catalog-tools .play button').tap();
  await page.waitForFunction(() => document.querySelector('audio')?.currentTime > 0);
  assert.deepEqual(nas.ids(), [1,2,3]);
  await page.goto('http://localhost/#/home');
  await page.getByRole('button', { name: '顺着听' }).tap();
  const insert = page.waitForResponse(/\/ops$/);
  await page.locator('.follow-group header button').first().tap();
  await insert;
  assert.deepEqual(nas.ids(), [1,2,3,4]);
  await page.locator('.ctl-list').tap();
  await page.getByText('存成歌单', { exact: true }).tap();
  await page.locator('.new-list .btn-primary').tap();
  await page.getByText('完成', { exact: true }).tap();
  assert.deepEqual(saves, [[1,2,3,4]]);
  await page.getByText('批量移出', { exact: true }).tap();
  const panel = page.getByRole('dialog', { name: '批量移出' });
  await panel.getByText('云间').tap();
  await panel.getByRole('searchbox').fill('晚风');
  await panel.getByText('晚风').tap();
  const remove = panel.locator('.remove-actions .btn-primary');
  for (const approved of [false,true]) {
    const asked = page.waitForEvent('dialog').then((d) => approved ? d.accept() : d.dismiss());
    await Promise.all([asked, remove.tap()]);
    if (!approved) assert.deepEqual(nas.ids(), [1,2,3,4]);
  }
  await panel.waitFor({ state: 'detached' });
  assert.deepEqual(nas.ids(), [1,3]);
  assert.equal(nas.playing(), 1);
});

test('榜单和在线歌手保留缺失条目，播放缺歌只请求曲库外的可播部分', async (t) => {
  const page = await phone(t, 'search');
  const entries = [
    { ...song, state: 'library', track: song, ref: 'lib:1' },
    { title: '晚风', artist: '林间', state: 'online', ref: 'on:demo:2', key: 'demo:2' },
    { title: '未收录', artist: '林间', state: 'missing', ref: 'm3' },
  ];
  const charts = [{ key: 'first', title: '新歌' }];
  await page.route('**/api/charts', (r) => r.fulfill({ json: { platforms: [{ key: 'demo', name: '示例', plays: true, charts }] } }));
  await page.route('**/api/charts/*', (r) => r.fulfill({ json: { charts: [] } }));
  await page.route('**/api/lists/**', (r) => r.fulfill({ json: {
    list: { name: '新歌', guid: 'chart:demo:first' }, entries, tracks: [song],
    summary: { library: 1, total: 3, online: 1, missing: 1, by_name: 0 },
  } }));
  await page.route('**/api/library/online/**', (r) => r.fulfill({ json: { items: [] } }));
  for (const [path, rows] of [['charts', '.bd-row'], ['library/playlist/artist:demo:1', '.entry']]) {
    await page.goto('http://localhost/#/' + path);
    await page.getByRole('button', { name: '只看可播' }).tap();
    assert.equal(await page.locator(rows).count(), 2);
    assert.equal(await page.locator(rows).filter({ hasText: '未收录' }).count(), 0);
    await page.getByRole('button', { name: '只看缺歌' }).tap();
    assert.equal(await page.locator(rows).count(), 2);
    assert.equal(await page.locator(rows).filter({ hasText: '未收录' }).count(), 1);
  }
  const request = page.waitForRequest((r) => r.method() === 'POST' && r.url().endsWith('/play-sessions'));
  await page.locator('.fixed-acts .play button').first().tap();
  assert.deepEqual((await request).postDataJSON().source, { type: 'playlist', id: 'artist:demo:1', only: 'online' });
});
