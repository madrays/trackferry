import { useRef, useState, useSyncExternalStore } from 'react';
import { avatarKey, readAvatar, saveAvatar } from '../avatar';
import { BRAND_PRESETS } from '../brand';
import { useSession } from '../session';
import { ImageCrop } from './ImageCrop';
import { Sheet } from './Sheet';

function subscribe(notify: () => void) {
  addEventListener('storage', notify);
  addEventListener('trackferry:avatar', notify);
  return () => {
    removeEventListener('storage', notify);
    removeEventListener('trackferry:avatar', notify);
  };
}

export function Avatar({ compact = false }: { compact?: boolean }) {
  const { session, user } = useSession();
  const key = avatarKey(session);
  const value = useSyncExternalStore(subscribe, () => readAvatar(key));
  const [open, setOpen] = useState(false);
  const [file, setFile] = useState<File>();
  const [error, setError] = useState('');
  const picker = useRef<HTMLInputElement>(null);
  const src = /^data:image\/(png|webp);base64,/.test(value) ? value : BRAND_PRESETS.find((p) => p.id === value)?.mark;
  const initial = Array.from(user?.name || user?.username || '我')[0];
  if (!key) return compact ? <span aria-hidden="true">{initial}</span> : null;
  const choose = (next: string) => {
    if (!saveAvatar(key, next)) { setError('浏览器无法保存头像，请检查本机存储空间'); return; }
    setOpen(false);
  };
  return <>
    <button type="button" className="local-avatar" aria-label="更换本机头像" aria-haspopup="dialog"
      onClick={() => { setError(''); setOpen(true); }}>
      <span>{src ? <img alt="" src={src} /> : initial}</span>
      {!compact && <b>本机头像</b>}
    </button>
    {open && <Sheet title="本机头像" onClose={() => setOpen(false)}>
      <div className="avatar-options">
        {BRAND_PRESETS.map((p) => <button type="button" key={p.id} aria-label={p.name} aria-pressed={p.id === value} onClick={() => choose(p.id)}>
          <img src={p.mark} alt="" />
        </button>)}
      </div>
      <input hidden type="file" ref={picker} accept="image/*" onChange={(e) => {
        const next = e.currentTarget.files?.[0];
        e.currentTarget.value = '';
        if (!next) return;
        if (next.size > 10 << 20) { setError('请选择 10 MB 以内的图片'); return; }
        setError('');
        setFile(next);
      }} />
      {error && <p className="field-error" role="alert">{error}</p>}
      <div className="new-list-actions avatar-actions">
        {value && <button type="button" className="btn btn-small btn-quiet" onClick={() => choose('')}>恢复默认</button>}
        <button type="button" className="btn btn-small btn-primary" onClick={() => picker.current?.click()}>选择照片</button>
      </div>
      {file && <ImageCrop avatar cropFile={file} close={() => setFile(undefined)} save={(canvas) => choose(canvas.toDataURL('image/webp', .88))} />}
    </Sheet>}
  </>;
}
