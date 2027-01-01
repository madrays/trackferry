// README 图的公共零件：配色、文字、细线图标、按钮、列表行。坐标一律是 CSS 像素。
import { text, measure, wrap } from './svg.mjs'

// 中性灰底、一种金色。深浅两套，手机图用 auto，自己跟随系统。
export const pal = {
  dark: { ink: '#eceff1', sub: '#9aa3ab', line: '#30363d', gold: '#e8bd5a', on: '#211704', fill: '#21272d', mark: '#aab2b9', siteBlue: '#153d64', onSiteBlue: '#e7f2ff', sitePink: '#372837', onSitePink: '#f0cee5' },
  light: { ink: '#1b1f23', sub: '#5b646d', line: '#d9dde1', gold: '#efc050', on: '#211704', fill: '#eef0f2', mark: '#59626b', siteBlue: '#225589', onSiteBlue: '#ffffff', sitePink: '#f8edf4', onSitePink: '#713d64' },
}
const keys = Object.keys(pal.dark)
pal.auto = Object.fromEntries(keys.map(k => [k, `var(--${k})`]))

export const n = v => +v.toFixed(2)
const Z = 2 // 放大排字再缩回来，坐标精确到八分之一像素
export const T = (s, x, y, size, weight, fill, anchor = 'start') =>
  `<g transform="translate(${n(x)} ${n(y)}) scale(${1 / Z})">${text(s, { size: size * Z, weight, fill, anchor }).svg}</g>`
export const M = (s, size, weight) => measure(s, { size, weight })
export const W = (s, size, weight, room) => wrap(s, { size, weight, room })
export const mid = (cy, size) => cy + size * .37 // 汉字的视觉中线在基线上方约 0.37 字高
export const box = (x, y, w, h, fill, r = 6) => `<rect x="${n(x)}" y="${n(y)}" width="${n(w)}" height="${n(h)}" rx="${r}" fill="${fill}"/>`
export const hair = (x, y, w, p) => `<path d="M${n(x)} ${n(y)}h${n(w)}" stroke="${p.line}"/>`

// shown 允许把不同画布的图换算到相同的显示宽度。
export function svg(w, h, title, body, { auto = false, shown = w } = {}) {
  const used = keys.filter(k => body.includes(`var(--${k})`)), vars = p => used.map(k => `--${k}:${p[k]}`).join(';')
  const css = auto ? `<style>:root{${vars(pal.light)}}@media(prefers-color-scheme:dark){:root{${vars(pal.dark)}}}</style>` : ''
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${n(w)} ${n(h)}" width="${n(shown)}" height="${n(h * shown / w)}" role="img" aria-label="${title}"><title>${title}</title>${css}${body}</svg>\n`
}
// draw(p, 手机?) 返回 [宽, 高, 内容, 显示宽度]，一次写出宽屏深、宽屏浅和手机三张。
export function trio(name, title, draw) {
  const one = (p, m) => { const [w, h, b, shown] = draw(p, m); return svg(w, h, title, b, { auto: m, shown }) }
  return { [`${name}-dark.svg`]: one(pal.dark, false), [`${name}-light.svg`]: one(pal.light, false), [`${name}-m.svg`]: one(pal.auto, true) }
}

// 细线图标，40 见方、原点居中，画的时候缩到要用的大小。
const paths = {
  start: 'M-10-15V15L15 0Z', docs: 'M0-11C-7-17-14-17-21-15V14C-14 12-7 12 0 18C7 12 14 12 21 14V-15C14-17 7-17 0-11ZM0-11V18',
  download: 'M0-19V8M-10-2L0 8L10-2M-17 18H17', star: 'M0-20L6-6L20-5L9 5L13 19L0 11L-13 19L-9 5L-20-5L-6-6Z',
  ship: 'M-20 6H20L14 17H-14ZM-10 6V-5H10V6M0-5V-17', say: 'M-19-15H19V9H1L-9 19V9H-19Z', phone: 'M-11-20H11V20H-11ZM-3 13H3',
  tv: 'M-20-15H20V11H-20ZM-9 19H9', app: 'M-18-18H-4V-4H-18ZM5-18H19V-4H5ZM-18 5H-4V19H-18ZM5 5H19V19H5Z', home: 'M-20-1L0-19L20-1M-14-5V18H14V-5M-4 18V6H4V18',
  gear: 'M-20-10H-2M10-10H20M-20 10H-10M2 10H20M4-16V-4M-4 4V16', heal: 'M0-19A19 19 0 1 0 0 19A19 19 0 1 0 0-19M0-10V2M0 9V10', lock: 'M-15-3H15V19H-15ZM-9-3V-9A9 9 0 0 1 9-9V-3',
  pin: 'M0 21C-12 7-15 1-15-6A15 15 0 0 1 15-6C15 1 12 7 0 21ZM0-11A5 5 0 1 0 0-1A5 5 0 1 0 0-11', box: 'M-18-9L0-19L18-9V10L0 20L-18 10ZM-18-9L0 1L18-9M0 1V20',
  disc: 'M0-19A19 19 0 1 0 0 19A19 19 0 1 0 0-19M0-5A5 5 0 1 0 0 5A5 5 0 1 0 0-5', rank: 'M-15 17V3M0 17V-17M15 17V-7', flow: 'M-20 0H-12C-2 0-4-13 6-13H19M-12 0C-2 0-4 13 6 13H19M13-19L19-13L13-7M13 7L19 13L13 19',
  plug: 'M-8-19V-9M8-19V-9M-14-9H14V0A14 12 0 0 1-14 0ZM0 12V20', loop: 'M-19-2A18 14 0 0 1 14-12M19 2A18 14 0 0 1-14 12M14-20V-11H5M-14 20V11H-5', ear: 'M-18 8V0A18 18 0 0 1 18 0V8M-18 4H-11V18H-18ZM11 4H18V18H11Z',
  code: 'M-9-13L-21 0L-9 13M9-13L21 0L9 13', pen: 'M-17 18L-13 5L9-17L18-8L-4 14ZM4-12L13-3', bell: 'M0-19C-11-19-12-9-13 2L-18 11H18L13 2C12-9 11-19 0-19ZM-5 18H5',
  clock: 'M0-18A18 18 0 1 0 0 18A18 18 0 1 0 0-18M0-10V0L7 5', chat: 'M0-19Q0 0 19 0Q0 0 0 19Q0 0-19 0Q0 0 0-19Z', heart: 'M0 17C-24 3-19-15-9-15C-3-15 0-10 0-8C0-10 3-15 9-15C19-15 24 3 0 17Z',
  back: 'M-17-4A18 18 0 1 1-13 13M-19-17V-3H-5', save: 'M-18-6A18 6 0 0 0 18-6A18 6 0 0 0-18-6V12A18 6 0 0 0 18 12V-6M-18 3A18 6 0 0 0 18 3', list: 'M-19-13H19M-19 0H19M-19 13H7', sun: 'M0-8A8 8 0 1 0 0 8A8 8 0 1 0 0-8M0-20V-16M0 16V20M-20 0H-16M16 0H20M-14-14L-11-11M11 11L14 14M-14 14L-11 11M11-11L14-14',
}
export const icon = (id, cx, cy, size, c, solid) => {
  const s = size / 40
  return `<path transform="translate(${n(cx)} ${n(cy)}) scale(${n(s)})" d="${paths[id]}" fill="${solid ? c : 'none'}" stroke="${c}" stroke-width="${n(1.4 / s)}" stroke-linecap="round" stroke-linejoin="round"/>`
}
export const chevron = (x, cy, p) => `<path d="M${n(x - 5)} ${n(cy - 5)}l5 5l-5 5" fill="none" stroke="${p.sub}" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"/>`

// 网格只在相邻两格之间留白，外侧和整行的海报齐边。换行时只给上一行留底。
// 最后一行没排满时，把这一行单独等分。
export const GAP = 8
export const pageWidth = mobile => mobile ? 358 : 816
export function cell(i, count, columns, mobile) {
  const col = i % columns, row = i - col, cols = Math.min(columns, count - row)
  const width = pageWidth(mobile) / cols
  return { cols, width, x: GAP * col / cols, w: width - GAP * (1 - 1 / cols), gap: row + cols < count ? GAP : 0 }
}

// 星标的分隔线和箭头也算进内容宽度，一起居中。
export function button(name, ic, { main = false, fs = 15, h = 44, slot, p }) {
  const wt = main ? 600 : 520, star = ic === 'star'
  const label = 24 + M(name, fs, wt), inner = label + (star ? 32 : 0)
  const { width, x, w, gap } = slot
  const left = x + (w - inner) / 2, cy = h / 2, c = main ? p.on : p.ink
  if (w - inner < 12) throw new Error(`「${name}」按钮放不下，需要 ${Math.ceil(inner + 12)} 像素`)
  const body = box(x, 0, w, h, main ? p.gold : p.fill)
    + icon(ic, left + 8, cy, 16, star ? '#e3a92b' : main ? c : p.sub, ic === 'start')
    + T(name, left + 24, mid(cy, fs), fs, wt, c)
  const div = left + label + 10
  const tail = star ? `<path d="M${n(div)} ${cy - 9}v18" stroke="${p.line}"/>`
    + `<path transform="translate(${n(div + 16.5)} ${cy})" d="M-4 4L4-4M-1-4H4V1" fill="none" stroke="${p.sub}" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"/>` : ''
  return [width, h + gap, body + tail]
}
