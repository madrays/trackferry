// 只读出图产物，在离线浏览器里量实际边界。运行 node --test design/posters/readme/layout.test.mjs
import { after, before, test } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { readFileSync, readdirSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { blocks } from './page.mjs'

const root = new URL('../../../', import.meta.url)
const dir = new URL('docs/images/readme/', root)
const { chromium } = createRequire(new URL('web/package.json', root))('playwright')
let browser
before(async () => { browser = await chromium.launch() })
after(async () => { await browser?.close() })

test('图标、文字和箭头都留在画布和按钮底色内', async () => {
  const page = await browser.newPage({ offline: true })
  const files = readdirSync(dir).filter(f => f.endsWith('.svg'))
  const data = files.map(f => [f, readFileSync(new URL(f, dir), 'utf8')])
  const overflow = await page.evaluate(items => {
    const bad = []
    for (const [file, svg] of items) {
      document.body.innerHTML = svg
      const image = document.querySelector('svg'), canvas = image.getBoundingClientRect()
      const button = /^(nav|btn|join)-/.test(file) && image.querySelector('rect')
      for (const shape of image.querySelectorAll('path,rect,ellipse,circle')) {
        const bounds = button && shape !== button ? button.getBoundingClientRect() : canvas
        const r = shape.getBoundingClientRect(), pad = button && shape !== button ? 2 : -.1
        if (r.left < bounds.left + pad || r.top < bounds.top + pad || r.right > bounds.right - pad || r.bottom > bounds.bottom - pad) {
          bad.push([file, r.toJSON()])
          break
        }
      }
    }
    return bad
  }, data)
  assert.deepEqual(overflow, [])
  await page.close()
})

test('手机和宽屏的首屏图片齐边，换行间距和列距相等', async () => {
  const { notice, hero } = blocks()['README.md']
  const page = await browser.newPage({ offline: true })
  await page.route('**/*', route => {
    const url = new URL(route.request().url())
    if (url.hostname === 'shieldcn.dev') return route.fulfill({
      contentType: 'image/svg+xml', body: '<svg xmlns="http://www.w3.org/2000/svg" width="175" height="36"/>',
    })
    if (url.pathname.startsWith('/docs/images/')) return route.fulfill({ path: fileURLToPath(new URL(url.pathname.slice(1), root)) })
    return route.fulfill({ contentType: 'text/html', body: `<!doctype html><style>
      body { margin:16px; line-height:1.5 } article { max-width:838px; margin:auto } img { max-width:100% }
    </style><article>${notice}${hero}</article>` })
  })
  for (const width of [320, 360, 390, 1280]) {
    await page.setViewportSize({ width, height: 900 })
    await page.goto('https://readme.test/')
    const [banner, nav, poster, actions, badges, stack] = await page.evaluate(() => {
      // 透明留白在画布里面。读实际像素，才能发现按钮贴在一起或整排向内缩。
      function bounds(img) {
        const { left, right, top, bottom, width, height } = img.getBoundingClientRect()
        if (!img.currentSrc.includes('/nav-')) return { left, right, top, bottom }
        const w = img.naturalWidth, h = img.naturalHeight
        const ctx = new OffscreenCanvas(w, h).getContext('2d')
        ctx.drawImage(img, 0, 0)
        const pixels = ctx.getImageData(0, 0, w, h).data
        let l = w, r = 0, t = h, b = 0
        for (let y = 0; y < h; y++) for (let x = 0; x < w; x++) {
          if (pixels[(y * w + x) * 4 + 3] < 128) continue
          l = Math.min(l, x); r = Math.max(r, x + 1)
          t = Math.min(t, y); b = Math.max(b, y + 1)
        }
        return { left: left + l * width / w, right: left + r * width / w, top: top + t * height / h, bottom: top + b * height / h }
      }
      return [...document.querySelectorAll('p')].map(p => [...p.querySelectorAll('img')].filter(i => i.alt).map(bounds))
    })
    const close = (a, b) => assert.ok(Math.abs(a - b) < .2, `${width} 宽：${a} ≠ ${b}`)
    const mobile = width < 768, cols = mobile ? 2 : 4
    const [frame] = poster
    close(banner[0].left, frame.left)
    close(banner[0].right, frame.right)
    for (const [group, count] of [[nav, cols], [badges, cols], [stack, cols * 2], [actions, mobile ? 2 : 3]]) {
      for (let i = 0; i < group.length; i += count) {
        const row = group.slice(i, i + count)
        close(row[0].left, frame.left)
        close(row.at(-1).right, frame.right)
        for (const item of row) close(item.top, row[0].top)
      }
    }
    close(nav[0].top - banner[0].bottom, 16)
    close(frame.top - nav.at(-1).bottom, 16)
    close(actions[0].top - frame.bottom, 16)
    close(badges[0].top - actions.at(-1).bottom, 16)
    close(stack[0].top - badges.at(-1).bottom, 16)
    const scale = (frame.right - frame.left) / (mobile ? 358 : 816)
    for (const item of [...nav, ...actions]) close(item.bottom - item.top, 44 * scale)
    for (const group of [nav, badges, actions]) {
      for (let i = 1; i < group.length; i++) {
        const a = group[i - 1], b = group[i]
        close(b.top === a.top ? b.left - a.right : b.top - a.bottom, 8 * scale)
      }
    }
  }
  await page.close()
})
