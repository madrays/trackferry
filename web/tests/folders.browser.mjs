// Run with npm run build && node tests/folders.browser.mjs from web/.
// Every request is intercepted, including assets. No live server is needed.
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';
import { NAS } from './nas.mjs';

const assets = fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
const root = { id: 'r', name: '样例目录', direct_tracks: 0, total_tracks: 1000, child_count: 1000 };
const children = Array.from({ length: root.child_count }, (_, i) => ({
  id: String(i), parent_id: root.id, name: '示例' + i, direct_tracks: 1, total_tracks: 1, child_count: 0,
}));
const browser = await launchBrowser();
try {
  const page = await browser.newPage({ serviceWorkers: 'block', reducedMotion: 'reduce' });
  page.setDefaultTimeout(15000);
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  let fail = true;
  let rules = { ordered: false, remember: false, by_title: false };
  const saved = { index: 1, ref: 'lib:chapter2', track_id: 2, position_ms: 49000, title: '章节2' };
  const nas = new NAS();
  let treeReads = 0;
  await page.route('**/*', async (route) => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || /^\/assets\/[\w.-]+$/.test(pathname)) {
      return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    }
    let json = {};
    if (pathname === '/api/session') {
      json = {
        authenticated: true, user: { id: 1, name: '测试', role: 'member' }, server_id: 'demo',
        experience: { mode: 'local_player', policy: 'local_only', can_change_mode: false },
        can: { settings: false }, build: { version: 'test', commit: 'test' },
      };
    } else if (pathname === '/api/library/folders/tree') {
      treeReads++;
      json = { enabled: true, available: true, root_id: root.id, nodes: [root, ...children] };
    } else if (pathname.endsWith('/listening')) {
      rules = route.request().postDataJSON();
      json = rules;
    } else if (pathname.startsWith('/api/client/v1/play-sessions')) {
      const { search } = new URL(route.request().url()), r = nas.http(route.request().method(), pathname + search, route.request().postDataJSON());
      return route.fulfill({ status: r.status, json: r.json });
    } else if (pathname === '/api/here/audio') {
      return route.abort();
    } else if (pathname.startsWith('/api/library/folders/')) {
      const id = pathname.split('/').pop();
      if (id === '1' && fail) return route.fulfill({ status: 503, json: { error: 'offline', message: '模拟目录故障' } });
      const folder = id === root.id ? root : children[Number(id)];
      json = {
        folder, breadcrumbs: folder === root ? [root] : [root, folder],
        children: folder === root ? children : [],
        tracks: folder === root ? [] : [{ title: '曲目' + id, artist: '示例', id: 1, format: 'mp3', duration_ms: 60000 }],
        list_id: 'libfolder:' + id, listening: rules, resume: rules.remember ? saved : null,
        random_excluded: false,
      };
    }
    return route.fulfill({ json });
  });
  await page.goto('http://localhost/#/library/folders');
  const cards = page.locator('.folder-card-link');
  await cards.first().waitFor();
  const rows = page.getByRole('treeitem');
  const counts = { cards: await cards.count(), tree: await rows.count() };
  assert.ok(counts.cards < 100 && counts.tree > 0 && counts.tree < 100, JSON.stringify(counts));
  const tree = page.locator('.folders-tree-list');
  await tree.evaluate((el) => { el.scrollTop = el.scrollHeight; });
  await tree.getByText('示例999', { exact: true }).waitFor();
  await tree.evaluate((el) => { el.scrollTop = 0; });
  await cards.first().click();
  await page.getByText('曲目0', { exact: true }).first().waitFor();
  await tree.getByText('示例1', { exact: true }).click();
  await page.getByText('模拟目录故障', { exact: true }).waitFor();
  assert.equal(await page.locator('.folder-rules-trigger, .folder-hero').count(), 0);
  fail = false;
  await page.getByRole('button', { name: '重试' }).click();
  await page.getByText('曲目1', { exact: true }).first().waitFor();
  await page.locator('.folder-rules-trigger').click();
  const before = treeReads;
  const labels = page.locator('.folder-rules-body label');
  await labels.nth(1).click();
  await page.locator('.folder-rules-body input:checked').waitFor();
  await labels.nth(2).click();
  await page.locator('.folder-resume').waitFor();
  assert.deepEqual(rules, { ordered: true, remember: true, by_title: false });
  assert.equal(treeReads, before, '修改顺序与进度无需重读目录树');
  const change = page.waitForRequest((req) => req.url().endsWith('/random-exclusion'));
  await page.locator('.folder-rules-body label').first().click();
  assert.equal(decodeURIComponent(new URL((await change).url()).pathname), '/api/lists/libfolder:1/random-exclusion');
  for (const width of [390, 320]) {
    await page.setViewportSize({ width, height: 720 });
    await page.locator('.folders-sidebar').waitFor({ state: 'detached' });
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width);
  }
  await page.setViewportSize({ width: 1280, height: 800 });
  const firstAudio = page.waitForRequest((req) => req.url().includes('/api/here/audio?'));
  await page.getByRole('button', { name: '按顺序从头放', exact: true }).click();
  assert.equal(new URL((await firstAudio).url()).searchParams.get('track'), '1');
  assert.deepEqual(errors, []);
  console.log('目录浏览、虚拟滚动、故障重试与移动布局通过', counts);
} finally {
  await browser.close();
}
