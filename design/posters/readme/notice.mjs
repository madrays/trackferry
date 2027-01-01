// README 最上面的停更与苹果端内测告示。
import { T, M, mid, box, hair, n } from './kit.mjs'

export const BETA = 'https://github.com/madrays/trackferry/releases/tag/apple-beta'
const title = '船靠岸啦，喇叭照响'
const pause = ['这次把攒下的功能一起发出来。', '服务端、安卓和 Windows 暂停加新功能。', '现有版本照常下载、使用。']
const beta = '苹果端内测已开放'
const details = [
  ['谢谢一百多位同路人的支持。', '暂无开发者账号，暂发自签包。'],
  ['内测仅限「老祖」，首次打开需联网激活一次。'],
  ['凭单笔满 ¥20 的微信赞赏交易单号，', '可激活 iPhone、iPad、Mac 各一台。'],
  ['赞赏记录手动登记，刚赞赏完可能查不到。', '登记后用同一单号再试。'],
  ['攒满 ¥3000 办好开发者账号，', '改走 TestFlight 或上架后就取消激活。'],
]
const cta = '苹果端内测下载'
export const notice = {
  title, to: BETA,
  alt: [title + '。', ...pause, beta + '。', ...details.flat(), '点这里前往苹果端内测下载页'].join(''),
}
const wave = (x, y, w, c, o) => { // 一格 24 像素的水波
  let d = `M${x} ${y}`
  for (let i = 0; i < w / 24; i++) d += `q6-6 12 0t12 0`
  return `<path d="${d}" fill="none" stroke="${c}" stroke-width="2" stroke-linecap="round" opacity="${o}"/>`
}
const note = (x, y, s, c) => `<g transform="translate(${x} ${y}) scale(${s})" fill="${c}"><ellipse cx="-5" cy="9" rx="5" ry="4" transform="rotate(-18 -5 9)"/><path d="M-1.6 8V-12C2-8 9-8 8 0C6-4 2-4 .6-4V8Z"/></g>`

// 画在 280 × 200 里：太阳落在海平线上，船身是一只音箱，缆绳系在右边的桩子上。
const scene = p => `<circle cx="112" cy="104" r="62" fill="${p.gold}"/>` +
  `<path d="M34 120h150l-22 40H60z" fill="${p.ink}"/>` + box(66, 70, 84, 50, p.ink, 8) +
  `<circle cx="91" cy="95" r="15" fill="${p.gold}"/><circle cx="91" cy="95" r="6" fill="${p.ink}"/>` +
  `<circle cx="127" cy="95" r="10" fill="${p.gold}"/><circle cx="127" cy="95" r="4" fill="${p.ink}"/>` +
  `<path d="M108 70V34" stroke="${p.ink}" stroke-width="4" stroke-linecap="round"/><path d="M110 34l30 9l-30 10z" fill="${p.ink}"/>` +
  `<path d="M178 130Q206 152 236 126" fill="none" stroke="${p.sub}" stroke-width="2.5" stroke-linecap="round"/>` +
  box(230, 116, 14, 60, p.sub, 4) + box(225, 112, 24, 9, p.sub, 4) +
  note(192, 84, 1.1, p.ink) + note(212, 46, .9, p.sub) + note(240, 74, .75, p.sub) +
  `<path d="M0 160h280v40H0z" fill="${p.fill}"/>` + wave(8, 163, 264, p.ink, 1) + wave(32, 176, 192, p.sub, .8) + wave(80, 188, 120, p.sub, .5)

const pill = (s, x, y, h, w, p) => box(x, y, w, h, p.gold, n(6 * h / 44)) + T(s, x + 18, mid(y + h / 2, 15), 15, 600, p.on) +
  `<path d="M${n(x + w - 26)} ${n(y + h / 2 - 5)}l5 5l-5 5" fill="none" stroke="${p.on}" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>`
const ctaW = Math.ceil(M(cta, 15, 600)) + 52
const at = (x, y, s, body) => `<g transform="translate(${x} ${y}) scale(${s})">${body}</g>`

export function draw(p, m) {
  const x = m ? 18 : 36
  const line = (s, y, size, weight, color) => T(s, x, y, size, weight, color)
  const rows = (ls, y, step, size, weight, color) => ls.map((s, i) =>
    line(s, y + i * step, size, weight, color)).join('')
  if (m) return [320, 510, box(0, 0, 320, 510, p.fill) + at(80, -4, .58, scene(p)) +
    line(title, 136, 27, 680, p.ink) + rows(pause, 162, 21, 14, 510, p.ink) +
    hair(x, 224, 320 - 2 * x, p) + line(beta, 252, 18, 650, p.ink) +
    rows(details.flat(), 277, 19.5, 14, 400, p.sub) +
    pill(cta, x, 448, 44 * 320 / 358, ctaW, p), 358]
  return [816, 358, box(0, 0, 816, 358, p.fill) + at(518, 70, 1, scene(p)) +
    line(title, 56, 34, 680, p.ink) + line(pause[0], 87, 16, 550, p.ink) +
    line(pause.slice(1).join(''), 112, 14, 510, p.ink) + hair(x, 133, 466, p) +
    line(beta, 162, 20, 650, p.ink) + rows(details.map(ls => ls.join('')), 188, 21.5, 14, 400, p.sub) +
    pill(cta, x, 298, 44, ctaW, p)]
}
