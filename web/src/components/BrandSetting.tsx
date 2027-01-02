import { useEffect, useRef, useState, type ChangeEvent } from 'react';
import { api, type ApiError } from '../api';
import { applyBrandConfig, BRAND_PRESETS, refreshBrand, useBrand } from '../brand';
import { Setting } from './Setting';
import { Fish } from './Fish';
import { ImageCrop } from './ImageCrop';
import './brand-setting.css';

/** 管理员统一配置全站及各客户端的界面形象（8 套预设 + 512×512 自定义透明图裁切）。 */
export function BrandSetting() {
  const brand = useBrand();
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const fileRef = useRef<HTMLInputElement>(null);

  // 裁切弹层状态
  const [cropFile, setCropFile] = useState<File | null>(null);
  useEffect(() => { void refreshBrand(); }, []);

  const pickPreset = async (id: string) => {
    if (busy || id === brand.preset) return;
    setBusy(true);
    setMsg(null);
    try {
      const cfg = await api.setBrandPreset(id);
      applyBrandConfig(cfg);
      setMsg({ ok: true, text: `已切换为「${id === 'custom' ? '自定义图片' : (BRAND_PRESETS.find((p) => p.id === id)?.name ?? id)}」，各端将自动同步` });
    } catch (e) {
      setMsg({ ok: false, text: (e as ApiError).message || '切换失败' });
    } finally {
      setBusy(false);
    }
  };

  const onFile = (e: ChangeEvent<HTMLInputElement>) => {
    const f = e.target.files?.[0];
    if (!f) return;
    if (f.size > 10 << 20) {
      setMsg({ ok: false, text: '原图超过 10 MB，请先压缩一下再选' });
      e.target.value = '';
      return;
    }
    setMsg(null);
    e.target.value = '';
    setCropFile(f);
  };

  const saveCrop = async (out: HTMLCanvasElement) => {
    const blob = await new Promise<Blob | null>((resolve) => out.toBlob(resolve, 'image/png'));
    if (!blob) throw new Error('没能导出 PNG 图片');
    const cfg = await api.uploadBrandImage(blob);
    applyBrandConfig(cfg);
    setMsg({ ok: true, text: '已保存自定义图标，全家各端将同步更新' });
  };

  const removeCustom = async () => {
    if (busy || !brand.custom) return;
    setBusy(true);
    setMsg(null);
    try {
      const cfg = await api.deleteBrandImage();
      applyBrandConfig(cfg);
      setMsg({ ok: true, text: '已删除自定义图片' });
    } catch (e) {
      setMsg({ ok: false, text: (e as ApiError).message || '删除失败' });
    } finally {
      setBusy(false);
    }
  };

  return (
    <Setting id="brand" title="界面形象" state={brand.label} light="ok"
      says="全家共用，播放时跟着进度条动">
      <div className="brand-grid" role="radiogroup" aria-label="界面形象预设">
        {BRAND_PRESETS.map((p) => {
          const on = brand.preset === p.id;
          return (
            <button key={p.id} type="button" role="radio" aria-checked={on} disabled={busy}
              className={`brand-card${on ? ' on' : ''}`} onClick={() => void pickPreset(p.id)}>
              <span className="brand-thumb">{on ? <Fish /> : <img src={p.image} alt="" loading="lazy" />}</span>
              <b>{p.name}</b>
              <small>{p.note}</small>
            </button>
          );
        })}
        {brand.custom && (
          <button type="button" role="radio" aria-checked={brand.preset === 'custom'} disabled={busy}
            className={`brand-card brand-custom${brand.preset === 'custom' ? ' on' : ''}`} onClick={() => void pickPreset('custom')}>
            <span className="brand-thumb"><img src={brand.customImageUrl} alt="" /></span>
            <b>自定义图片</b>
            <small>512×512 透明画布</small>
          </button>
        )}
      </div>

      <div className="st-row brand-upload-row">
        <span>
          <b>自定义图片</b>
          <small>建议用透明底 PNG 或 WebP，可拖动、缩放后再保存。</small>
        </span>
        <div className="brand-actions">
          <input ref={fileRef} type="file" accept="image/png,image/webp,image/*" hidden onChange={onFile} />
          <button type="button" className="btn btn-small" disabled={busy} onClick={() => fileRef.current?.click()}>
            {brand.custom ? '更换图片' : '上传图片'}
          </button>
          {brand.custom && (
            <button type="button" className="btn btn-small btn-quiet" disabled={busy} onClick={() => void removeCustom()}>
              删除
            </button>
          )}
        </div>
      </div>
      {msg && !cropFile && <p role="status" className={msg.ok ? 'ok-text' : 'field-error'}>{msg.text}</p>}

      {cropFile && <ImageCrop cropFile={cropFile} close={() => setCropFile(null)} save={saveCrop} />}
    </Setting>
  );
}
