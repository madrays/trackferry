import { createContext, useContext, useLayoutEffect, useRef, useSyncExternalStore } from 'react';
import { coverFrame, coverPose } from '../stage/coverMotion';
import type { Picture } from '../stage/water';

const phone = matchMedia('(max-width: 760px)');
const watch = (f: () => void) => {
  phone.addEventListener('change', f);
  return () => phone.removeEventListener('change', f);
};
const calm = () => matchMedia('(prefers-reduced-motion: reduce)').matches;

/** 舞台与播放条共用一个前景。只有换位置时才把它移到页面外，避开玻璃和父级裁切。 */
export class PlayingArt {
  private layer = document.createElement('div');
  private flight?: Animation;
  private last?: ReturnType<typeof coverFrame>;
  private source = '';
  private song = '';

  constructor() { this.layer.className = 'playing-art'; }

  show(pic: Picture, preview: boolean) {
    // 收起后沿用大图，避免用缩略图或占位图换掉它。
    const song = pic.cover || pic.fallback;
    if (this.source === pic.src || (preview && this.song === song)) return;
    this.song = song;
    this.source = pic.src;
    const image = new Image();
    image.alt = '';
    image.onerror = () => { image.onerror = null; image.src = pic.fallback; };
    image.onload = () => {
      if (this.source !== pic.src) return;
      const old = this.layer.lastElementChild;
      this.layer.append(image);
      if (old && !calm() && image.animate) {
        image.animate([{ opacity: 0 }, { opacity: 1 }], 240).onfinish = () => old.remove();
      } else old?.remove();
    };
    image.src = pic.src;
  }

  attach(slot: HTMLElement) {
    const node = this.layer;
    const from = this.last, to = coverFrame(slot);
    const land = () => {
      node.removeAttribute('style');
      slot.append(node);
      this.flight = undefined;
    };
    if (from && node.childElementCount && node.animate && !calm() && from.width && to.width) {
      const origin = { ...to, left: 0, top: 0, width: Math.max(from.width, to.width) };
      document.body.append(node);
      node.style.width = origin.width + 'px';
      this.flight = node.animate([coverPose(from, origin), coverPose(to, origin)], { duration: 400, easing: 'cubic-bezier(.24,.72,.22,1)' });
      this.flight.onfinish = land;
    } else land();

    return () => {
      // 连点或歌词到达改变了目标位置，下一段从屏幕上这一帧接着走。
      if (this.flight) {
        this.last = coverFrame(node);
        this.flight.cancel();
        this.flight = undefined;
      } else this.last = slot.closest('.nowbar') ? coverFrame(slot) : to;
      node.remove();
      // 同次渲染没有新位置接手（如退出登录），清掉上一首。
      queueMicrotask(() => {
        if (node.isConnected) return;
        this.last = undefined;
        this.source = this.song = '';
        node.replaceChildren();
      });
    };
  }
}

export const ArtContext = createContext<PlayingArt | null>(null);

export function ArtSlot({ picture, layout }: { picture: Picture; layout: 'phone' | 'desktop' | 'large' | 'lyrics' | 'wide' }) {
  const art = useContext(ArtContext);
  const ref = useRef<HTMLSpanElement>(null);
  const narrow = useSyncExternalStore(watch, () => phone.matches);
  const preview = layout === 'phone' || layout === 'desktop';
  const visible = layout !== (narrow ? 'desktop' : 'phone');
  useLayoutEffect(() => {
    if (visible) return art?.attach(ref.current!);
  }, [art, visible, layout]);
  useLayoutEffect(() => {
    if (visible) art?.show(picture, preview);
  }, [art, visible, preview, picture.src]);
  return <span className="cover art-slot" ref={ref} aria-hidden="true" />;
}
