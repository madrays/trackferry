import type { NextAudio } from './preload';

export function fadeSeconds(value: number) {
  return Number.isFinite(value) ? Math.round(Math.max(0, Math.min(8, value)) * 2) / 2 : 0;
}

export function overlap(seconds: number, left: number, next: number) {
  return left > .1 && left <= Math.min(seconds, next / 2) && Number.isFinite(next);
}

/** 两路各自做响度和淡化，之后共用现有均衡器、音量与分析节点。 */
export function connectVoice(ctx: AudioContext, element: HTMLAudioElement, pre: GainNode) {
  const input = ctx.createGain(), mix = ctx.createGain();
  const source = ctx.createMediaElementSource(element);
  source.connect(input).connect(mix).connect(pre);
  return { element, input, mix, dispose() {
    source.disconnect();
    input.disconnect();
    mix.disconnect();
    element.pause();
    element.removeAttribute('src');
    element.load();
    element.remove();
  } };
}

type Voice = ReturnType<typeof connectVoice>;
type Staged = NonNullable<ReturnType<NextAudio['stage']>>;

export function prepareBlend(ctx: AudioContext, pre: GainNode, current: Voice, staged: Staged,
  key: string, valid: () => boolean, stopped: (failed: boolean) => void) {
  const element = new Audio();
  element.preload = 'auto';
  element.setAttribute('playsinline', '');
  element.hidden = true;
  const next = connectVoice(ctx, element, pre);
  next.mix.gain.value = 0;
  const life = new AbortController();
  let started = false, mixing = false;
  const cancel = (failed = false) => {
    if (life.signal.aborted) return;
    life.abort();
    current.mix.gain.cancelScheduledValues(ctx.currentTime);
    current.mix.gain.setValueAtTime(1, ctx.currentTime);
    next.dispose();
    staged.cancel();
    stopped(failed);
  };
  const remaining = () => current.element.duration - current.element.currentTime;
  const ready = () => staged.valid() && valid() && ctx.state === 'running' && !life.signal.aborted;
  const run = (seconds: number) => {
    if (!ready()) return cancel();
    if (started || element.readyState < HTMLMediaElement.HAVE_FUTURE_DATA || !overlap(seconds, remaining(), element.duration)) return;
    started = true;
    // 只有第二路已经出声才衰减第一路。解码失败或被系统拦下时原曲照常放完。
    element.play().then(() => {
      if (!ready() || current.element.paused || element.paused || !overlap(seconds, remaining(), element.duration)) return cancel();
      mixing = true;
      const now = ctx.currentTime, end = now + remaining();
      current.mix.gain.setValueAtTime(1, now).linearRampToValueAtTime(0, end);
      next.mix.gain.setValueAtTime(0, now).linearRampToValueAtTime(1, end);
    }).catch(() => cancel(true));
  };
  for (const event of ['error', 'ended', 'pause']) element.addEventListener(event, () => cancel(true), { signal: life.signal });
  element.addEventListener('waiting', () => { if (mixing) cancel(true); }, { signal: life.signal });
  element.src = staged.url;
  return {
    key, next, signal: life.signal, run, cancel,
    take() {
      if (!mixing || !ready() || element.paused || element.ended || element.error || !staged.take()) return;
      life.abort();
      next.mix.gain.cancelScheduledValues(ctx.currentTime);
      next.mix.gain.setValueAtTime(1, ctx.currentTime);
      return next;
    },
  };
}
