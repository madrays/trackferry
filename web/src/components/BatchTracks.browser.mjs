// 在 web 目录运行 npm run build && node --test src/components/BatchTracks.browser.mjs
import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from '../../tests/browser.mjs';

const assets = fileURLToPath(new URL('../../../internal/webui/dist', import.meta.url));
let browser;
before(async () => { browser = await launchBrowser(); });
after(() => browser?.close());

async function selectTrack(t) {
  const page = await browser.newPage({ serviceWorkers: 'block', reducedMotion: 'reduce' });
  t.after(() => page.close());
  page.setDefaultTimeout(5000);
  await page.route('**/*', (route) => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== 'http://localhost') return route.abort();
    if (pathname === '/' || /^\/assets\/[\w.-]+$/.test(pathname)) {
      return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
    }
    if (pathname === '/api/session') return route.fulfill({ json: {
      authenticated: true, user: { id: 1, name: '示例', role: 'member' }, server_id: 'demo',
      experience: { mode: 'local_player', policy: 'local_only', can_change_mode: false },
      can: { settings: false }, build: { version: 'test', commit: 'test' },
    } });
    if (pathname === '/api/library/tracks') return route.fulfill({ json: {
      items: [{ id: 1, title: '示例曲目', artist: '示例', duration_ms: 60000, format: 'mp3' }], total: 1, page: 1, pages: 1,
    } });
    return route.fulfill({ json: {} });
  });
  await page.goto('http://localhost/#/library/tracks');
  await page.locator('.batch-toggle').click();
  await page.getByRole('checkbox').press('Space');
  return page;
}

test('Esc 关闭排序弹窗时保留已选歌曲', async (t) => {
  const page = await selectTrack(t);
  await page.locator('.catalog-sort[aria-haspopup]').click();
  await page.getByRole('dialog').waitFor();
  await page.keyboard.press('Escape');
  await page.getByRole('dialog').waitFor({ state: 'hidden' });
  assert.equal(await page.getByRole('checkbox', { checked: true }).count(), 1);
});

test('从歌曲按 Esc 或用键盘取消多选后，焦点回到多选按钮', async (t) => {
  const page = await selectTrack(t);
  await page.keyboard.press('Escape');
  await page.locator('.batch-toggle:focus[aria-pressed=false]').waitFor();
  await page.keyboard.press('Enter');
  await page.getByRole('button', { name: '取消', exact: true }).press('Enter');
  await page.locator('.batch-toggle:focus[aria-pressed=false]').waitFor();
});

test('同名歌单按编号显示结果，只重试失败的一张，再直接打开它', async (t) => {
  const page = await selectTrack(t);
  const lists = [
    { guid: 'local:1', name: '通勤', local: true, trackCount: 0 },
    { guid: 'demo~2', name: '通勤', from: '示例曲库', trackCount: 0 },
  ];
  const writes = [];
  await page.route('**/api/library/playlists?*', (r) => r.fulfill({ json: { playlists: lists } }));
  await page.route('**/api/lists/playlist-writes/batch', (r) => {
    writes.push(r.request().postDataJSON().ids);
    return r.fulfill({ json: { targets: writes.length === 1
      ? [{ id: 'demo~2', status: 'failed', message: '歌单已满' }, { id: 'local:1', status: 'changed', added: 1 }]
      : [{ id: 'demo~2', status: 'unchanged', unchanged: 1 }] } });
  });
  await page.locator('.batch-bar .btn-primary').click();
  await page.locator('.pick-all').click();
  const result = page.locator('.playlist-result');
  await result.getByText(/示例曲库.*歌单已满/).waitFor();
  await result.getByRole('button', { name: '重试' }).click();
  await result.locator('.playlist-line.ok').nth(1).waitFor();
  assert.deepEqual(writes, [['local:1', 'demo~2'], ['demo~2']]);
  await result.locator('.playlist-line').filter({ hasText: '示例曲库' }).getByRole('button', { name: '看歌单' }).click();
  await page.waitForURL('**/#/library/playlist/demo~2');
});

test('长专辑全选后操作条始终在屏内，丢回复只补最后一批的缺歌', async (t) => {
  const page = await selectTrack(t);
  await page.setViewportSize({width: 390, height: 844});
  const tracks = Array.from({ length: 2003 }, (_, k) => ({ id: k + 1, title: '示例曲目' + k, artist: '示例', duration_ms: 60000, format: 'mp3' }));
  const target = { guid: 'demo~1', name: '通勤', from: '示例曲库', trackCount: 1 };
  await page.route('**/api/library/albums/long*', (r) => r.fulfill({ json: { album: { id: 'long', name: '长专辑', tracks: tracks.length }, tracks } }));
  await page.route('**/api/library/playlists?*', (r) => r.fulfill({ json: { playlists: [target] } }));
  const writes = [];
  await page.route('**/api/lists/playlist-writes/batch', (r) => {
    const { songs } = r.request().postDataJSON();
    writes.push(songs.map((s) => s.track_id));
    if (writes.length === 2) return r.abort();
    return r.fulfill({ json: { targets: [{ id: target.guid, status: 'changed', added: songs.length }] } });
  });
  await page.route('**/api/library/playlists/demo~1', (r) => r.fulfill({ json: {
    entries: [{ track: tracks[2000] }, { track: tracks[2002] }], total: 2,
  } }));
  await page.goto('http://localhost/#/library/album/long');
  await page.locator('.album .batch-toggle').click();
  const add = page.locator('.batch-bar .btn-primary');
  const inside = () => add.evaluate((b) => {
    const r = b.getBoundingClientRect();
    return r.left >= 0 && r.right <= innerWidth && r.top > 0 && r.bottom < innerHeight &&
      b.contains(document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2));
  });
  await add.waitFor();
  assert.equal(await inside(), true);
  await page.locator('.batch-bar-all').click();
  await page.evaluate(() => scrollTo(0, 1000));
  assert.equal(await inside(), true);
  await add.click();
  await page.locator('.picks').getByText('通勤').click();
  await page.locator('.playlist-result').getByRole('button', { name: '重试' }).click();
  await page.locator('.playlist-result .playlist-line.ok').waitFor();
  await page.locator('.batch-bar').waitFor({ state: 'detached' });
  assert.deepEqual(writes.map((w) => w.length), [2000, 3, 1]);
  assert.deepEqual(writes[2], [2002]);
});
