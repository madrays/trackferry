import { useEffect, useRef, useState, type PointerEvent } from 'react';
import { Sheet } from './Sheet';
import './brand-setting.css';

const CROP_VIEW = 220;

export function ImageCrop({ cropFile, close, save, avatar = false }: {
  cropFile: File; close: () => void; save: (canvas: HTMLCanvasElement) => void | Promise<void>; avatar?: boolean;
}) {
  const size = avatar ? 256 : 512;
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [cropImg, setCropImg] = useState<ImageBitmap | null>(null);
  const [zoom, setZoom] = useState(1);
  const [offset, setOffset] = useState({ x: 0, y: 0 });
  const drag = useRef<{ id: number; sx: number; sy: number; ox: number; oy: number } | null>(null);
  const canvasRef = useRef<HTMLCanvasElement>(null);

  useEffect(() => {
    if (!cropFile) return;
    // 直接解码本地文件，预览不依赖网页安全策略禁止的 blob: 图片地址。
    let live = true;
    let decoded: ImageBitmap | undefined;
    createImageBitmap(cropFile).then(img => {
      if (!live) { img.close(); return; }
      decoded = img;
      setCropImg(img);
      setZoom(1);
      setOffset({ x: 0, y: 0 });
    }, () => {
      if (!live) return;
      setError('读不到这张图片，请换一张 PNG 或 WebP 试试');
    });
    return () => { live = false; decoded?.close(); };
  }, [cropFile]);

  useEffect(() => {
    const cv = canvasRef.current;
    if (!cv || !cropImg) return;
    const g = cv.getContext('2d');
    if (!g) return;
    const dpr = Math.min(window.devicePixelRatio || 1, 2);
    const px = Math.round(CROP_VIEW * dpr);
    if (cv.width !== px) cv.width = cv.height = px;
    g.clearRect(0, 0, px, px);
    drawCropped(g, cropImg, px, zoom, offset.x * dpr, offset.y * dpr, avatar);
  }, [cropImg, zoom, offset, avatar]);

  const onDown = (e: PointerEvent<HTMLDivElement>) => {
    e.currentTarget.setPointerCapture(e.pointerId);
    drag.current = { id: e.pointerId, sx: e.clientX, sy: e.clientY, ox: offset.x, oy: offset.y };
  };

  const onMove = (e: PointerEvent<HTMLDivElement>) => {
    const d = drag.current;
    if (!d || d.id !== e.pointerId) return;
    const lim = avatar && cropImg ? CROP_VIEW * zoom * Math.max(cropImg.width, cropImg.height) / Math.min(cropImg.width, cropImg.height) : CROP_VIEW * 0.65;
    setOffset({
      x: Math.max(-lim, Math.min(lim, d.ox + e.clientX - d.sx)),
      y: Math.max(-lim, Math.min(lim, d.oy + e.clientY - d.sy)),
    });
  };

  const onUp = (e: PointerEvent<HTMLDivElement>) => {
    if (drag.current?.id === e.pointerId) drag.current = null;
  };

  const saveCrop = async () => {
    if (!cropImg || busy) return;
    setBusy(true);
    setError('');
    try {
      const out = document.createElement('canvas');
      out.width = out.height = size;
      const g = out.getContext('2d');
      if (!g) throw new Error('浏览器画布不可用');
      const scale = size / CROP_VIEW;
      drawCropped(g, cropImg, size, zoom, offset.x * scale, offset.y * scale, avatar);
      await save(out);
      close();
    } catch (e) {
      setError((e as Error).message || '保存失败');
      setBusy(false);
    }
  };

  return (
    <Sheet title={avatar ? '裁剪本机头像' : '调整图标位置与大小'} onClose={() => { if (!busy) close(); }}>
      <div className="brand-crop">
        {!avatar && <p className="muted">拖动图片调整位置，用滑块缩放。保存为 512 × 512 像素。</p>}
        <div className={`brand-crop-stage${avatar ? ' avatar-crop' : ''}`} style={{ width: CROP_VIEW, height: CROP_VIEW }}
          onPointerDown={onDown} onPointerMove={onMove} onPointerUp={onUp} onPointerCancel={onUp}>
          <canvas ref={canvasRef} />
          {!avatar && <i className="brand-crop-safe" aria-hidden="true" />}
        </div>
        <label className="brand-crop-zoom">
          <span>缩放</span>
          <input type="range" min={avatar ? 1 : 0.5} max={2.4} step={0.02} value={zoom} onChange={(e) => setZoom(Number(e.target.value))} />
          <em className="num">{Math.round(zoom * 100)}%</em>
        </label>
        {error && <p className="field-error" role="alert">{error}</p>}
        <div className="brand-crop-acts">
          <button type="button" className="btn btn-small btn-quiet" disabled={busy} onClick={() => { setZoom(1); setOffset({ x: 0, y: 0 }); }}>重置</button>
          <button type="button" className="btn btn-small btn-quiet" disabled={busy} onClick={close}>取消</button>
          <button type="button" className="btn btn-small btn-primary" disabled={busy || !cropImg} onClick={() => void saveCrop()}>
            {busy ? '保存中…' : '保存并应用'}
          </button>
        </div>
      </div>
    </Sheet>
  );
}

function drawCropped(g: CanvasRenderingContext2D, img: ImageBitmap, size: number, zoom: number, ox: number, oy: number, avatar: boolean) {
  const base = avatar ? size / Math.min(img.width, img.height) : (size * 0.86) / Math.max(img.width, img.height);
  const w = img.width * base * zoom;
  const h = img.height * base * zoom;
  if (avatar) {
    ox = Math.max((size - w) / 2, Math.min((w - size) / 2, ox));
    oy = Math.max((size - h) / 2, Math.min((h - size) / 2, oy));
  }
  g.imageSmoothingEnabled = true;
  g.imageSmoothingQuality = 'high';
  g.drawImage(img, (size - w) / 2 + ox, (size - h) / 2 + oy, w, h);
}
