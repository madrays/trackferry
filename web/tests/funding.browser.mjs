// 赞赏进度和同路人名单要去网上读，可能等好几秒：等的时候两处都要有加载动画，读到或读不到都要收起。
// Run with npm run build && node tests/funding.browser.mjs [截图目录] from web/. 全部请求都拦截，不连网。
import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import { launchBrowser } from './browser.mjs';

const assets = fileURLToPath(new URL('../../internal/webui/dist', import.meta.url));
const shots = process.argv[2];
const partners = Array.from({ length: 6 }, (_, i) => ({ id: i + 1, name: `船客${i + 1}`, amount: 5000 - i * 500, count: 1, first_at: '2026-10-01', last_at: '2026-10-01' }));
const betaPage = 'https://github.com/madrays/trackferry/releases/tag/apple-beta';
const funding = { raised: 1280.5, backers: 6, updated: '2026-10-01', from: 'self', note: '演示记录。攒到就开工', goals: [
  { at: 500, title: '安卓 + Windows 原生端', detail: '原生播放；Windows 桌面端同步开工' },
  { at: 3000, was: 1000, title: '下一站：iOS 与 Mac', detail: '锁屏控制；Mac 桌面端同步开工', why: '调整了预算' },
], partners };
// 两页都测宽窄布局下的成功内容。首读失败走同一请求逻辑，但各有自己的回退界面。
const partnersPage = ['partners', '.pt', '.pt-card', '.pt-empty'];
const aboutPage = ['account/about', '.fund', '.fund-door', '.fund[data-bare]'];
const desktop = { width: 1280, height: 900 }, phone = { width: 390, height: 844 };
const cases = [
  [partnersPage, desktop, 'dark', true],
  [partnersPage, phone, 'light', true],
  [partnersPage, phone, 'dark', false],
  [aboutPage, desktop, 'dark', true],
  [aboutPage, phone, 'light', true],
  [aboutPage, { width: 375, height: 812 }, 'light', true],
  [aboutPage, { width: 561, height: 800 }, 'light', true],
  [aboutPage, { width: 320, height: 800 }, 'dark', true],
  [aboutPage, { width: 320, height: 800 }, 'light', true, 'reached'],
  [aboutPage, desktop, 'light', true, 'custom'],
  [aboutPage, desktop, 'light', false],
  [aboutPage, phone, 'dark', false],
];
const browser = await launchBrowser();
try {
  for (const [[hash, box, loaded, fallback], viewport, theme, ok, variant] of cases) {
    const w = viewport.width;
    const data = variant === 'reached' ? { ...funding, raised: 3000, from: 'saved' }
      : variant === 'custom' ? { ...funding, goals: [
        { at: 500, title: 'Windows 桌面歌词', detail: '歌词窗口' },
        { at: 3000, was: 1000, title: 'Mac 另一功能', detail: '键盘快捷键' },
      ] } : funding;
    const context = await browser.newContext({ viewport, colorScheme: theme, serviceWorkers: 'block' });
    const page = await context.newPage();
    const errors = [];
    const unexpected = [];
    page.on('pageerror', (e) => errors.push(e.stack));
    let answer;
    const gate = new Promise((done) => { answer = done; });
    await page.addInitScript(() => { window.EventSource = class extends EventTarget { close() {} }; });
    await page.route('**/*', async (route) => {
      const { origin, pathname } = new URL(route.request().url());
      if (origin !== 'http://localhost' || pathname.startsWith('/api/client/v1/update')) {
        unexpected.push(pathname);
        return route.abort();
      }
      if (!pathname.startsWith('/api/')) return route.fulfill({ path: assets + (pathname === '/' ? '/index.html' : pathname) });
      if (pathname === '/api/about/funding') { await gate; return ok ? route.fulfill({ json: data }) : route.fulfill({ status: 502, json: { message: '读不到' } }); }
      const json = {
        '/api/session': { authenticated: true, user: { id: 1, name: '测试', role: 'member' }, server_id: 'demo', experience: { mode: 'home_control', policy: 'switchable', can_change_mode: true }, can: { settings: false, alarm_devices: [], manage_lists: 'own' }, build: { version: ok ? '1.2.3' : 'test', commit: 'test' } },
        '/api/me': { id: 1, name: '测试电脑' }, '/api/me/devices': { devices: [] },
        '/api/xiaomi': { account: { linked: true, relink_required: false } }, '/api/devices': { devices: [], takeover_supported: true },
      }[pathname] ?? (/^\/api\/tv/.test(pathname) ? { devices: [] } : {});
      return route.fulfill({ json });
    });
    const at = `${hash} ${w} ${theme}`;
    await page.goto(`http://localhost/#/${hash}`);
    const busy = page.locator(`${box}[aria-busy=true]`);
    await busy.waitFor({ timeout: 8000 }).catch(async (e) => { console.error(at, errors, page.url(), await page.locator('body').innerText()); throw e; });
    assert.equal(await page.locator('html').getAttribute('data-theme'), theme, at);
    await busy.getByRole('status').waitFor();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true, `${at} 加载时不能横向溢出`);
    if (hash === 'account/about') {
      assert.ok(await page.locator('.fund-wait-door b').evaluate((title) => title.offsetHeight < 2 * parseFloat(getComputedStyle(title).fontSize)),
        `${at} 等待名单时标题应保持单行`);
    }
    if (shots && ok) {
      await busy.scrollIntoViewIfNeeded();
      await page.waitForTimeout(1200);
      if (hash === 'account/about') {
        await page.setViewportSize({ width: w, height: await page.evaluate(() => document.documentElement.scrollHeight) });
        await page.evaluate(() => scrollTo({ top: 0, behavior: 'instant' }));
      }
      await page.screenshot({ path: `${shots}/${hash.replace('/', '-')}-${w}-${theme}.png`, fullPage: true });
      await page.setViewportSize(viewport);
    }
    answer();
    await page.locator(ok ? loaded : fallback).first().waitFor({ timeout: 5000 });
    await busy.waitFor({ state: 'detached', timeout: 5000 });
    if (hash === 'account/about') {
      const apps = page.locator('.apps-dl');
      const fold = apps.getByRole('button', { name: /iOS.*内测/ });
      const fund = page.locator('.fund');
      const beta = page.locator(`a[href="${betaPage}"]`);
      assert.equal(await beta.count(), 1);
      assert.equal(await fund.getByRole('link', { name: /iOS.*老祖/ }).getAttribute('href'), betaPage);
      assert.match(await beta.getAttribute('rel'), /noreferrer/);
      if (ok) {
        await apps.locator('.apps-dl-all').waitFor();
        const goals = await page.locator('.fund-goals').innerText();
        assert.doesNotMatch(await fund.innerText(), /下一站|开工/);
        assert.match(goals, /1,000/);
        assert.match(goals, /3,000/);
        assert.equal(await fund.getByRole('progressbar').getAttribute('aria-valuenow'), String(data.raised));
        assert.match(await fund.locator('.fund-sum em').innerText(), variant === 'reached' ? /赞赏目标已达成/ : /距赞赏目标还差.*1,719.50/);
        const amount = fund.locator('.fund-sum > b');
        await amount.scrollIntoViewIfNeeded();
        await amount.filter({ hasText: data.raised === 3000 ? '¥3,000' : '¥1,280.50' }).waitFor();
        assert.ok(await amount.evaluate((el) => el.scrollWidth <= el.clientWidth + 1), `${at} 赞赏金额不能盖住进度`);
        if (variant === 'custom') {
          for (const goal of data.goals) assert.ok(goals.includes(goal.title) && goals.includes(goal.detail));
        } else {
          assert.match(goals, /已推出/);
          assert.match(goals, /内测中.*锁屏控制.*开发者账号/);
          assert.match(goals, /调整了预算/);
        }
      } else {
        assert.equal(await fund.getByRole('progressbar').count(), 0);
      }
      if (shots) {
        await page.setViewportSize({ width: w, height: Math.ceil((await fund.boundingBox()).height) + 450 });
        await fund.evaluate((el) => el.scrollIntoView({ block: 'center', behavior: 'instant' }));
        await fund.screenshot({ path: `${shots}/fund-${w}-${theme}-${ok ? variant ?? 'below' : 'failed'}.png`, animations: 'disabled' });
        await page.setViewportSize(viewport);
      }
      const checkEntry = async (state) => {
        assert.ok(await apps.evaluate((el) => {
          for (let parent = el; parent; parent = parent.parentElement) {
            if (parent.scrollWidth > parent.clientWidth + 1) return false;
          }
          return [...el.querySelectorAll('button, a, .app-name > *, .app-name :is(small, span), .app-get, .apps-dl-summary')].every((n) =>
            n.scrollWidth <= n.clientWidth + 1 && n.getBoundingClientRect().right <= innerWidth);
        }), `${at} ${state} 关于容器、文字和操作不能溢出`);
        if (state !== 'folded') {
          const lines = await apps.locator('.app-beta small').evaluate((note) => {
            const range = document.createRange();
            range.selectNodeContents(note);
            const widths = new Map();
            for (const rect of range.getClientRects()) widths.set(rect.top, (widths.get(rect.top) ?? 0) + rect.width);
            return [...widths.values()].map((width) => width / parseFloat(getComputedStyle(note).fontSize));
          });
          assert.ok(lines.every((width) => width > 1.5), `${at} 资格说明不能单字成行`);
          if (w === desktop.width) assert.equal(lines.length, 1, `${at} 宽屏资格说明应在一行`);
        }
        if (shots) {
          await page.setViewportSize({ width: w, height: 1600 });
          await apps.evaluate((el) => el.scrollIntoView({ block: 'center', behavior: 'instant' }));
          await apps.screenshot({ path: `${shots}/apps-${w}-${theme}-${state}${ok ? '' : '-failed'}.png`, animations: 'disabled' });
          await page.setViewportSize(viewport);
        }
      };
      assert.ok(await fold.getByText(/iOS.*内测/).isVisible());
      await checkEntry('folded');
      await fold.click();
      const link = apps.getByRole('link', { name: /iOS/ });
      assert.equal(await link.getAttribute('href'), betaPage);
      assert.equal(await beta.count(), 1, '下载列表展开后只保留下载行入口');
      assert.match(await apps.locator('.app-beta').innerText(), /iOS 18\+.*iPadOS 18\+.*macOS 15\+.*Apple 芯片/);
      if (ok) {
        const row = (name) => apps.getByRole('listitem').filter({ has: page.getByRole('button', { name, exact: true }) });
        assert.match(await row('APK').innerText(), /Android 8\.0.*ARM.*32.*64/);
        assert.match(await row('安装包').innerText(), /Windows 10 2004.*19041.*Windows 11.*x64/);
        for (const [name, file, requirement] of [
          ['64 位', '-android-arm64-v8a.apk', /Android 6\.0.*ARM/],
          ['32 位', '-android-armeabi-v7a.apk', /Android 6\.0.*ARM/],
          ['x86-64', '-fnos-x86.fpk', /fnOS 1\.2\.0401.*Intel.*AMD/],
          ['ARM64', '-fnos-arm.fpk', /fnOS 1\.2\.0401.*ARM64/],
        ]) {
          const action = page.getByRole('link').filter({ hasText: name });
          assert.ok((await action.getAttribute('href')).endsWith(file));
          assert.match(await apps.getByRole('listitem').filter({ has: action }).innerText(), requirement);
        }
      }
      if (!ok) assert.equal(await apps.locator('li :is(a,button)').count(), 1, '非发行版本只显示独立内测页');
      await checkEntry('open');
      await link.focus();
      assert.ok(await link.evaluate((a) => document.activeElement === a));
      if (w === 320) {
        await apps.evaluate((el) => {
          const sizes = [...el.querySelectorAll('h3, small, b, button, a, .app-name span')].map((n) => [n, parseFloat(getComputedStyle(n).fontSize)]);
          for (const [n, size] of sizes) n.style.fontSize = size * 1.4 + 'px';
        });
        await checkEntry('large');
      }
      assert.deepEqual(unexpected, [], '展开下载不应请求外站或准备安装包');
    }
    assert.deepEqual(errors, []);
    await context.close();
  }
  console.log('赞赏与同路人：等待时有动画，读到或读不到都收起');
} finally { await browser.close(); }
