// README 最上面的停更与苹果端内测告示：小船靠岸，感谢同路人撑出苹果端内测，攒满后再起锚。
import { T, M, mid, box, n } from './kit.mjs'

export const BETA = 'https://github.com/madrays/trackferry/releases/tag/apple-beta'
export const notice = {
  title: '船靠岸啦，喇叭照响', to: BETA,
  alt: '船靠岸啦，喇叭照响。谢谢一百多位同路人一笔一笔撑到今天，苹果端才能先做出来。服务端、安卓、Windows 现有版本照常下载、照常用，暂不加新功能。苹果端（iPhone / iPad / Mac）内测已开放，暂无开发者账号只能发自签包。只为控制分发，首次打开需联网激活一次：赞赏过满 ¥20 的同路人，用那笔微信交易单号，每个单号可激活 iPhone、iPad、Mac 各一台。赞赏记录是手动登记的，刚赞赏完查不到正常，登记好用同一单号再激活。攒满 ¥3000 办好账号，改走 TestFlight 或上架后激活就取消。点这里前往苹果端内测下载页',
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

const pill = (s, x, y, h, w, p) => box(x, y, w, h, p.gold) + T(s, x + 18, mid(y + h / 2, 15), 15, 600, p.on) +
  `<path d="M${n(x + w - 26)} ${y + h / 2 - 5}l5 5l-5 5" fill="none" stroke="${p.on}" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/>`
const cta = '苹果端内测下载', ctaW = Math.ceil(M(cta, 15, 600)) + 52
const lead = '谢谢一百多位同路人一笔一笔撑到今天，苹果端才能先做出来。'
const leadM = ['谢谢一百多位同路人一笔一笔撑到今天，', '苹果端才能先做出来。']
const bodyD = [
  [126, '服务端、安卓、Windows 现有版本照常下载、照常用，暂不加新功能。'],
  [154, '苹果端（iPhone / iPad / Mac）内测已开放，暂无开发者账号只能发自签包。'],
  [178, '只为控制分发，首次打开需联网激活一次：赞赏过满 ¥20 的同路人，'],
  [202, '用那笔微信交易单号，每个单号可激活 iPhone、iPad、Mac 各一台。'],
  [226, '赞赏记录是手动登记的，刚赞赏完查不到正常，登记好用同一单号再激活。'],
  [254, '攒满 ¥3000 办好账号，改走 TestFlight 或上架后激活就取消。'],
]
const bodyM = [
  [322, '服务端、安卓、Windows 现有版本照常下载、'],
  [344, '照常用，暂不加新功能。'],
  [370, '苹果端（iPhone / iPad / Mac）内测已开放，'],
  [392, '暂无开发者账号只能发自签包。'],
  [418, '只为控制分发，首次打开需联网激活一次：'],
  [440, '赞赏过满 ¥20 的同路人，用那笔微信交易单号，'],
  [462, '每个单号可激活 iPhone、iPad、Mac 各一台。'],
  [488, '赞赏记录是手动登记的，刚赞赏完查不到正常，'],
  [510, '登记好用同一单号再激活。'],
  [536, '攒满 ¥3000 办好账号，改走 TestFlight 或'],
  [558, '上架后激活就取消。'],
]
const at = (x, y, s, body) => `<g transform="translate(${x} ${y}) scale(${s})">${body}</g>`

export function draw(p, m) {
  if (m) return [358, 648, box(0, 0, 358, 648, p.fill) + at(46, 6, .95, scene(p)) +
    T(notice.title, 24, 236, 30, 680, p.ink) +
    leadM.map((s, i) => T(s, 24, 268 + i * 24, 15.5, 600, p.ink)).join('') +
    bodyM.map(([y, s]) => T(s, 24, y, 14, 400, p.sub)).join('') +
    pill(cta, 24, 580, 44, ctaW, p)]
  return [824, 354, box(4, 0, 816, 354, p.fill) + at(520, 75, 1, scene(p)) +
    T(notice.title, 36, 60, 34, 680, p.ink) + T(lead, 36, 96, 16, 600, p.ink) +
    bodyD.map(([y, s]) => T(s, 36, y, 14, 400, p.sub)).join('') +
    pill(cta, 36, 280, 42, ctaW, p)]
}
