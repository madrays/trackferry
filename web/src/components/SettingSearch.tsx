import { useLayoutEffect, useRef, useState } from 'react';
import { href, type Place } from '../nav';
import { searchSettings, type SettingTarget } from '../settings';
import { useSession } from '../session';

/** 搜索词和滚动位置只随这一条历史记录返回，不放进网址或设置索引。 */
export function useSettingSearch(place: Place, targets: SettingTarget[], value: (t: SettingTarget) => string | undefined, group = '') {
  const { session } = useSession();
  const owner = JSON.stringify([session?.server_id, session?.user?.id, session?.experience?.mode, session?.can]);
  const saved = history.state?.settings;
  const restore = saved?.owner === owner ? saved : undefined;
  const [query, setQuery] = useState('');
  const input = useRef<HTMLInputElement>(null);
  const hits = searchSettings(targets, query);
  const searching = !!query.trim();
  useLayoutEffect(() => {
    setQuery(restore?.query ?? '');
    if (!restore) return;
    const frame = requestAnimationFrame(() => scrollTo(0, restore.top));
    return () => cancelAnimationFrame(frame);
  }, [place, owner]);
  const change = (s: string) => {
    if (saved) history.replaceState(null, '');
    setQuery(s);
  };
  const visit = (t: SettingTarget) => {
    history.replaceState({ settings: { owner, query, group, top: scrollY } }, '');
    const url = href(t.place);
    if (url === location.hash) {
      history.pushState(null, '', url);
      dispatchEvent(new PopStateEvent('popstate'));
    } else location.hash = url;
  };
  return {
    restore, searching, clear: () => change(''),
    box: <form className="filter st-search" role="search" onSubmit={(e) => { e.preventDefault(); if (hits[0]) visit(hits[0]); }}>
      <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="1.8" aria-hidden="true"><circle cx="10" cy="10" r="7" /><path d="m15 15 6 6" /></svg>
      <input type="search" ref={input} aria-label="搜索设置" placeholder="搜索设置" value={query} onChange={(e) => change(e.target.value)}
        onKeyDown={(e) => { if (e.key === 'Escape') change(''); }} />
      {query && <button type="button" aria-label="清空搜索" onClick={() => { change(''); input.current?.focus(); }}>×</button>}
    </form>,
    results: searching && <section className="st-results" aria-label="设置搜索结果">
      {hits.length ? hits.map((t) => <button type="button" key={t.id} onClick={() => visit(t)}>
        <span><b>{t.title}</b><small>设置 › {t.path}</small></span><em>{value(t)}</em><span aria-hidden="true">›</span>
      </button>) : <p role="status">没有找到相关设置</p>}
    </section>,
  };
}
