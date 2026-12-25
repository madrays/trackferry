import type { MVItem } from './api.ts';

// 歌曲的 MV：这个浏览器放不放得了、选哪一个，以及看的时候原来的歌怎么停、看完怎么接。
// 这里不碰页面和播放器，真正的暂停、继续由调用的人给进来，方便测试。

/** 浏览器对一种格式的说法，就是 canPlayType；空字符串是放不了。 */
export type Can = (type: string) => string;

const boxes: Record<string, string> = { mp4: 'video/mp4', mov: 'video/quicktime', mkv: 'video/x-matroska', webm: 'video/webm', avi: 'video/x-msvideo', ts: 'video/mp2t', mpeg: 'video/mpeg', wmv: 'video/x-ms-wmv', flv: 'video/x-flv' };
const pictures: Record<string, { name: string; types: string[] }> = {
  h264: { name: 'H.264', types: ['video/mp4; codecs="avc1.640028"'] },
  hevc: { name: 'HEVC（H.265）', types: ['video/mp4; codecs="hvc1.1.6.L120.90"', 'video/mp4; codecs="hev1.1.6.L120.90"'] },
  av1: { name: 'AV1', types: ['video/mp4; codecs="av01.0.08M.08"'] },
  vp9: { name: 'VP9', types: ['video/webm; codecs="vp9"', 'video/mp4; codecs="vp09.00.40.08"'] },
  vp8: { name: 'VP8', types: ['video/webm; codecs="vp8"'] },
  mpeg4: { name: 'MPEG-4', types: ['video/mp4; codecs="mp4v.20.9"'] },
};
const sounds: Record<string, { name: string; types: string[] }> = {
  aac: { name: 'AAC', types: ['audio/mp4; codecs="mp4a.40.2"'] },
  mp3: { name: 'MP3', types: ['audio/mpeg'] },
  opus: { name: 'Opus', types: ['audio/webm; codecs="opus"', 'audio/ogg; codecs="opus"', 'audio/mp4; codecs="opus"'] },
  vorbis: { name: 'Vorbis', types: ['audio/webm; codecs="vorbis"', 'audio/ogg; codecs="vorbis"'] },
  flac: { name: 'FLAC', types: ['audio/flac', 'audio/mp4; codecs="flac"'] },
  ac3: { name: 'AC3', types: ['audio/mp4; codecs="ac-3"'] },
  eac3: { name: 'E-AC3', types: ['audio/mp4; codecs="ec-3"'] },
  dts: { name: 'DTS', types: ['audio/mp4; codecs="dtsc"'] },
  truehd: { name: 'TrueHD', types: ['audio/mp4; codecs="mlpa"'] },
};

export interface Verdict {
  /** yes：能放；try：说不准，放放看；no：放不了 */
  fit: 'yes' | 'try' | 'no';
  /** 放不了的是哪一样 */
  part?: 'picture' | 'sound' | 'box';
  /** 那一样叫什么 */
  what?: string;
}

/** 开始之前就要判断：声音不认识时，浏览器常常照样出画面，既没声音也不报错。 */
export function verdict(v: Pick<MVItem, 'container' | 'video' | 'audio'>, can: Can): Verdict {
  const known = (types: string[]) => types.some((t) => can(t) !== '');
  const picture = pictures[v.video], sound = sounds[v.audio];
  if (picture && !known(picture.types)) return { fit: 'no', part: 'picture', what: picture.name };
  if (sound && !known(sound.types)) return { fit: 'no', part: 'sound', what: sound.name };
  const box = boxes[v.container];
  // Chromium 能放 MOV，却不肯承认，所以只当说不准。
  if (box && can(box) === '') return v.container === 'mov' ? { fit: 'try' } : { fit: 'no', part: 'box', what: v.container.toUpperCase() };
  return { fit: picture && (sound || !v.audio) ? 'yes' : 'try' };
}

const rank = { yes: 0, try: 1, no: 2 };
/** 先选放得了的，再选清晰的；一样时听服务端的，它把默认的排在第一个。 */
export function choose(items: MVItem[], can: Can): MVItem | null {
  const fits = items.map((v) => ({ v, r: rank[verdict(v, can).fit] })).filter((x) => x.r < 2);
  fits.sort((a, b) => a.r - b.r || b.v.width * b.v.height - a.v.width * a.v.height);
  return fits[0]?.v ?? null;
}

/** 为什么放不了，说给听歌的人。 */
export function whyNot(v: Pick<MVItem, 'container' | 'video' | 'audio'>, can: Can): string {
  const { fit, part, what } = verdict(v, can);
  if (fit !== 'no') return '这个浏览器解不开这个 MV，文件也可能不完整。';
  if (part === 'sound') return `这个 MV 的声音是 ${what} 格式，这个浏览器只能放出画面，放不出声音。`;
  if (part === 'picture') return `这个 MV 的画面是 ${what} 格式，这个浏览器放不了。`;
  return `这个 MV 是 ${what} 文件，这个浏览器打不开。`;
}

/** 清晰度的叫法。电影画幅上下裁过，按宽来算；竖屏的反过来。 */
export function sharpness(width: number, height: number): string {
  const long = Math.max(width, height), short = Math.min(width, height);
  if (!short) return '';
  if (long >= 3800) return '4K';
  for (const [edge, name] of [[2500, 1440], [1900, 1080], [1270, 720]]) if (long >= edge || short >= name) return `${name}p`;
  return `${short}p`;
}

/** 正在别的设备上放着的同一首歌。 */
export interface Far {
  name: string;
  /** 停下来，确认停了才算成 */
  stop(): Promise<void>;
  /** 现在怎样：held 还停在这首；playing 又响了；gone 已经不在了；other 换了别的歌 */
  state(): 'held' | 'playing' | 'gone' | 'other';
  resume(): Promise<void>;
  next(): Promise<void>;
}
export interface Player {
  /** 本机队列里眼前这首；没有是 null */
  song(): { key: string; track?: number; on: boolean; count: number } | null;
  toggle(): void;
  next(): void;
}

export interface Leave {
  far: Far | null;
  /** 请别处的歌停下，确认停稳了才有结果；失败了可以再叫一次。本机的歌当场就停了，不用等。 */
  hush(): Promise<void>;
  /** 中途关掉：回到原来的歌和秒数 */
  back(): void;
  /** 完整看完：眼前就是这首的放下一首，从别处点进来的回到原来的歌 */
  done(): void;
  /** 什么都不接：歌已经在别处响了，或睡眠定时到了 */
  drop(): void;
  readonly over: boolean;
}

/** 让正在放的歌停下，给 MV 让出声音，并记住怎么回去。必须在点击当中调用。 */
export function leave(track: number, player: Player, far: Far | null, tell: (text: string) => void): Leave {
  const song = player.song();
  const was = !!song?.on, mine = !!song && song.track === track;
  if (was) player.toggle();
  let quiet: Promise<void> | null = null; // 没请它停过，就不用管它
  let over = false;
  const once = (f: () => void) => () => { if (!over) { over = true; f(); } };
  /** 停的时候是哪首，现在还是哪首、还停着，才动它。 */
  const same = () => { const now = player.song(); return !!now && !!song && now.key === song.key && !now.on; };
  const resume = () => { if (was && same()) player.toggle(); };
  const farGoes = (f: Far, how: 'resume' | 'next') => void quiet?.then(async () => {
    const state = f.state();
    if (state === 'gone') tell(`${f.name}上的歌已经停了，要听就重新点一次`);
    if (state === 'gone' || state === 'other') return;
    await f[how]().catch((e: Error) => tell(`${f.name}没能接着放：${e.message}`));
  }, () => {});
  return {
    far,
    hush: () => quiet ??= (far ? far.stop() : Promise.resolve()).catch((e) => { quiet = null; throw e; }),
    back: once(() => { resume(); if (far) farGoes(far, 'resume'); }),
    done: once(() => {
      if (far && quiet) { farGoes(far, 'next'); if (!mine) resume(); return; }
      if (!mine) resume();
      else if (same() && song!.count > 1) player.next(); // 只有这一首时没有下一首，就停在这里
    }),
    drop: once(() => {}),
    get over() { return over; },
  };
}
