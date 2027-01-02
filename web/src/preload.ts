import type { MediaRange } from './media-clock';

export interface PreloadPrefs {
  network: 'off' | 'unmetered' | 'all';
  profile: 'normal' | 'weak';
  mb: 32 | 64 | 128;
}
export const MB = 1024 * 1024;
export const preloadKey = 'trackferry.preload';

export function readPrefs(raw: string | null): PreloadPrefs {
  let x: Partial<PreloadPrefs> = {};
  try { x = JSON.parse(raw ?? '{}') ?? {}; } catch { /* 忽略损坏的偏好 */ }
  return {
    network: x.network === 'off' || x.network === 'all' ? x.network : 'unmetered',
    profile: x.profile === 'weak' ? 'weak' : 'normal',
    mb: x.mb === 32 || x.mb === 128 ? x.mb : 64,
  };
}

export interface Connection { type?: string; metered?: boolean; saveData?: boolean; effectiveType?: string }

/** effectiveType 是测速结果，不能据此把移动数据当成免费网络。 */
export function networkState(network: PreloadPrefs['network'], online: boolean, c?: Connection): 'off' | 'offline' | 'saving' | 'allowed' | 'metered' | 'unknown' {
  if (network === 'off') return 'off';
  if (!online || c?.type === 'none') return 'offline';
  if (c?.saveData) return 'saving';
  if (network === 'all') return 'allowed';
  if (c?.metered || c?.type === 'cellular') return 'metered';
  return c?.metered === false || c?.type === 'wifi' || c?.type === 'ethernet' ? 'allowed' : 'unknown';
}

/** 只认播放点所在的连续缓冲。很慢时要等本首全部缓完。时间单位都是毫秒。 */
export function hasRoom(profile: PreloadPrefs['profile'], at: number, total: number, buffered: MediaRange[], connection?: Connection) {
  const left = total - at;
  if (!(left > 0 && left <= (profile === 'weak' ? 120_000 : 60_000))) return false;
  const range = buffered.find((r) => r.from <= at && at < r.to);
  if (!range || !Number.isFinite(range.to)) return false;
  if (range.to >= total - 250) return true;
  if (connection?.effectiveType === 'slow-2g' || connection?.effectiveType === '2g') return false;
  return range.to - at >= (profile === 'weak' ? 24_000 : 12_000);
}

export interface Prediction { key: string; path: string; owner: string }

/** 只接受一次取全的音频。即使上游不理 Range 或谎报长度，也逐块核对。 */
async function readAudio(response: Response, limit: number, signal: AbortSignal, playable: (type: string) => boolean, progress: (size: number) => void) {
  const body = response.body;
  if (!body) return;
  const reader = body.getReader();
  const cancel = () => { void reader.cancel().catch(() => {}); };
  signal.addEventListener('abort', cancel, { once: true });
  try {
    const h = response.headers, size = Number(h.get('Content-Length')), type = h.get('Content-Type')?.split(';')[0].trim().toLowerCase();
    if (signal.aborted || response.redirected || h.get('X-TrackFerry-Preload') !== '1' ||
        !Number.isSafeInteger(size) || size <= 0 || size > limit || !type?.startsWith('audio/') || !playable(type) ||
        (h.has('Content-Encoding') && h.get('Content-Encoding') !== 'identity')) return;
    if (response.status === 206) {
      if (h.get('Content-Range') !== `bytes 0-${size - 1}/${size}`) return;
    } else if (response.status !== 200 || h.has('Content-Range')) return;
    // 小块先合并，避免慢速来源把大量只有几个字节的视图一直留到结尾。
    const parts: Blob[] = [];
    let part = new Uint8Array(Math.min(MB, size)), used = 0;
    let bytes = 0;
    while (!signal.aborted) {
      const { done, value } = await reader.read();
      if (signal.aborted) return;
      if (done) return bytes === size ? new Blob(parts, { type }) : undefined;
      if (bytes + value.byteLength > size) return;
      for (let offset = 0; offset < value.byteLength;) {
        const length = Math.min(part.length - used, value.byteLength - offset);
        part.set(value.subarray(offset, offset + length), used);
        used += length;
        offset += length;
        bytes += length;
        if (used === part.length) {
          parts.push(new Blob([part]));
          part = new Uint8Array(Math.min(MB, size - bytes));
          used = 0;
        }
      }
      progress(bytes);
    }
  } finally {
    signal.removeEventListener('abort', cancel);
    cancel();
    reader.releaseLock();
  }
}

/** 每个标签页一份。候选仅在内存里，真正切歌才交给原来的 audio，换源后释放。 */
export class NextAudio {
  private key = '';
  private attempts = 0;
  private fetching?: AbortController;
  private ready?: { blob: Blob; expires: number };
  private timer?: ReturnType<typeof setTimeout>;
  private active?: { url: string; size: number; type: string };
  private bytes = 0;
  private notify: () => void;

  constructor(notify: () => void) { this.notify = notify; }

  get playing() { return this.active?.url; }
  get playingType() { return this.active?.type; }
  get usage() {
    return { current: this.active?.size ?? 0, bytes: this.bytes, pending: !!this.fetching, ready: !!this.ready };
  }

  /** 让出网络。已经取全的、仍然是下一首的音频，断网也能用。 */
  interrupt(reason?: 'transfer') {
    const job = this.fetching;
    if (!job) return;
    // 用户主动交接不消耗卡顿重试次数，已结束或过期的请求也不会被重新启用。
    if (reason === 'transfer') this.attempts--;
    this.fetching = undefined;
    clearTimeout(this.timer);
    job.abort();
    this.bytes = 0;
    this.notify();
  }

  /** 调低上限时，旧请求的范围可能过大。已取全的按实际大小算，当前文件留到换歌。 */
  trim(limit: number) {
    this.interrupt();
    if (this.ready && this.ready.blob.size + (this.active?.size ?? 0) > limit) this.expire();
  }

  /** 窗口平移时，只要下一条没变就不重取。 */
  reconcile(key = '') {
    if (this.key === key) return;
    this.interrupt();
    this.key = key;
    this.attempts = 0;
    this.expire();
  }

  private expire() {
    if (!this.ready) return;
    clearTimeout(this.timer);
    this.ready = undefined;
    this.bytes = 0;
    this.notify();
  }

  async prepare(next: Prediction, limit: number, playable: (type: string) => boolean) {
    this.reconcile(next.key);
    limit -= this.active?.size ?? 0;
    // 被卡顿打断后至多重试一次。超限、不支持、网络错误都等到正式播放。
    if (this.ready || this.fetching || this.attempts >= 2 || limit <= 0) return;
    this.attempts++;
    const job = this.fetching = new AbortController();
    this.timer = setTimeout(() => {
      if (this.fetching !== job) return;
      this.attempts = 2;
      this.interrupt();
    }, 90_000);
    this.notify();
    try {
      const options: RequestInit & { priority: 'low' } = {
        credentials: 'same-origin', mode: 'same-origin', cache: 'no-store', redirect: 'error', priority: 'low', signal: job.signal,
        headers: { Range: `bytes=0-${limit - 1}`, 'X-TrackFerry-Preload': next.owner },
      };
      const response = await fetch(next.path, options);
      const blob = await readAudio(response, limit, job.signal, playable, (size) => {
        const last = this.bytes;
        this.bytes = size;
        if (!last || Math.floor(last / (MB / 4)) !== Math.floor(size / (MB / 4))) this.notify();
      });
      if (this.fetching !== job || !blob) return;
      const ready = this.ready = { blob, expires: Date.now() + 150_000 };
      clearTimeout(this.timer);
      this.timer = setTimeout(() => { if (this.ready === ready) this.expire(); }, 150_000);
    } catch { /* 预取失败不诊断、不跳歌。 */ }
    finally {
      if (this.fetching === job) {
        this.fetching = undefined;
        this.attempts = 2;
        if (!this.ready) { clearTimeout(this.timer); this.bytes = 0; }
        this.notify();
      }
    }
  }

  /** 借用同一个 Blob 给淡化的第二个解码器。确认接棒前，正常切歌仍能用这份缓存。 */
  stage(key: string) {
    const ready = this.ready;
    if (!ready || this.key !== key || Date.now() >= ready.expires) return;
    const url = URL.createObjectURL(ready.blob);
    let held = true;
    const valid = () => held && this.ready === ready && key === this.key && Date.now() < ready.expires;
    return {
      url, valid,
      cancel: () => { if (held) URL.revokeObjectURL(url); held = false; },
      take: () => {
        if (!valid()) return false;
        held = false;
        this.release();
        this.reconcile();
        this.active = { url, size: ready.blob.size, type: ready.blob.type };
        this.notify();
        return true;
      },
    };
  }

  /** 同步切换，保留点击当下的播放授权。旧地址要等 audio 离开它再撤销。 */
  replace(a: Pick<HTMLAudioElement, 'src'>, fallback: string, key?: string) {
    const hit = this.key === key && this.ready && Date.now() < this.ready.expires ? this.ready.blob : undefined;
    let url: string | undefined;
    if (hit) {
      try { url = URL.createObjectURL(hit); } catch { /* 沿用服务端取流 */ }
    }
    a.src = url ?? fallback;
    this.release();
    this.reconcile();
    if (url && hit) {
      this.active = { url, size: hit.size, type: hit.type };
      this.notify();
    }
  }

  release() {
    if (!this.active) return;
    URL.revokeObjectURL(this.active.url);
    this.active = undefined;
    this.notify();
  }
}
