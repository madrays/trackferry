import { createContext, useEffect, useLayoutEffect, useState } from 'react';
import { createPortal } from 'react-dom';

export interface ToastRow {
  cover: React.ReactNode;
  tone: 'ok' | 'waiting' | 'bad';
  title: string;
  detail: string;
  act: { label: string; run: () => void };
}

// 结果要留得比触发写入的歌曲行更久。换页、歌单刷新和退出多选都会卸载那一行。
export const PlaylistToast = createContext<(s: Said | null) => void>(() => {});

export type Said = { rows: ToastRow[] } | { tone: 'busy' | 'ok' | 'bad'; text: string; /** 能顺手做的一件事 */ act?: { label: string; run: () => void } };

/** Says how something went; a tap takes it away. */
export function useToast(className = ''): [React.ReactNode, (s: Said | null) => void] {
  const [state, setState] = useState<Said | null>(null);
  const [reading, setReading] = useState(false);
  useEffect(() => {
    if (!state) return;
    const rows = 'rows' in state;
    if (rows ? reading || state.rows.some((r) => r.tone === 'bad') : state.tone === 'busy') return;
    const t = setTimeout(() => setState(null), rows || state.tone === 'bad' || state.act ? 12000 : 3500);
    return () => clearTimeout(t);
  }, [state, reading]);
  if (state && 'rows' in state) return [<ToastRows rows={state.rows} dismiss={() => { setState(null); setReading(false); }} read={setReading} />, setState];
  if (state?.act) return [createPortal(<div className={`play-state ${state.tone}`}><span role="status">{state.text}</span><button type="button" className="play-act" onClick={() => { const { run } = state.act!; setState(null); run(); }}>{state.act.label}</button></div>, document.body), setState];
  return [state && createPortal(<button type="button" className={`play-state ${state.tone}${className ? ` ${className}` : ''}`} title="点一下关闭" onClick={() => { if (state.tone !== 'busy') setState(null); }}><span role={state.tone === 'bad' ? 'alert' : 'status'}>{state.text}</span></button>, document.body), setState];
}

function ToastRows({ rows, dismiss, read }: { rows: ToastRow[]; dismiss: () => void; read: (reading: boolean) => void }) {
  // 等加入面板关闭，再把提示放到仍然打开的外层菜单里，避免被原生 dialog 挡住。
  const [host, setHost] = useState<Element>();
  useLayoutEffect(() => {
    const dialog = Array.from(document.querySelectorAll('dialog[open]')).at(-1);
    setHost(dialog ?? document.body);
    const closed = () => setHost(document.body);
    dialog?.addEventListener('close', closed);
    return () => dialog?.removeEventListener('close', closed);
  }, [rows]);
  return host && createPortal(
    <div className="play-state playlist-result" role="status"
      onPointerEnter={(e) => { if (e.pointerType === 'mouse') read(true); }} onPointerLeave={() => read(false)}
      onFocus={() => read(true)} onBlur={() => read(false)}>
      {rows.map(({ cover, title, detail, tone, act }, i) => (
        <div className={`playlist-line ${tone}`} key={i}>
          <button type="button" className="playlist-copy" title="点一下关闭" onClick={dismiss}>
            <span className="playlist-art">{cover}
              <svg viewBox="0 0 20 20" aria-hidden="true">
                <path d={tone === 'ok' ? 'M4.2 10.6l3.8 3.8 7.8-8.2' : tone === 'waiting' ? 'M10 4v6l4 2' : 'M10 4v7m0 4v.1'} />
              </svg>
            </span>
            <span><b>{title}</b><small>{detail}</small></span>
          </button>
          <button type="button" className="play-act" onClick={() => { dismiss(); act.run(); }}>{act.label}</button>
        </div>
      ))}
    </div>, host,
  );
}
