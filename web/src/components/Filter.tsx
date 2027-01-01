import type { ComponentProps } from 'react';

type Props = { q: string; setQ: (q: string) => void; label: string } & Pick<ComponentProps<'input'>, 'maxLength' | 'onKeyDown' | 'enterKeyHint' | 'ref'>;

export function Filter({ q, setQ, label, ...input }: Props) {
  return <label className="filter">
    <svg viewBox="0 0 20 20" width="17" height="17" aria-hidden="true"><circle cx="8.5" cy="8.5" r="6" fill="none" stroke="currentColor" strokeWidth="1.8" /><path d="M13 13l5 5" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" /></svg>
    <input type="search" value={q} onChange={(e) => setQ(e.target.value)} placeholder={label} aria-label={label} autoComplete="off" {...input} />
  </label>;
}
