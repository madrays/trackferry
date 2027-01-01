import { settingIcons } from '../settings';
import { Children, createContext, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from 'react';

export type Light = 'ok' | 'warn' | 'bad' | 'off';

/** A switch on the right of a card's head. The card's body follows it: shown when on. */
export interface CardSwitch {
  on: boolean;
  onToggle: (next: boolean) => void;
  /** Words for the switch when it can't be flipped; the card's `says` explains why. */
  disabled?: boolean;
  busy?: boolean;
  label: string;
  /** Show the body although the switch is off (a form that turns it on, for one). */
  expand?: boolean;
  /** Allow clicking the header to unfold even while off (e.g. linked server that can still be unlinked). */
  canExpand?: boolean;
}

/** Ask a card to open: the side navigation sends it before scrolling there. */
export const OPEN_SETTING = 'trackferry:open-setting';
export const openSetting = (id: string) => dispatchEvent(new CustomEvent(OPEN_SETTING, { detail: id }));

export const goToSetting = openSetting;

export interface SettingReport {
  id: string;
  light?: Light;
  stateText?: string;
  urgent?: boolean;
}
export const SettingReports = createContext<{
  reports: Record<string, SettingReport>;
  report: (r: SettingReport) => void;
} | null>(null);
const SettingEmbedContext = createContext(false);

const textOf = (node: ReactNode): string => {
  if (typeof node === 'string' || typeof node === 'number') return String(node);
  return '';
};

/**
 * 测量横向分段/分组栏中激活按钮的坐标与宽度，驱动弹簧滑块透镜无缝跟随。
 */
export function useSlidingPill(containerRef: React.RefObject<HTMLElement | null>, activeKey: string) {
  const [pill, setPill] = useState<{ left: number; width: number; ready: boolean }>({ left: 0, width: 0, ready: false });

  const measure = useCallback(() => {
    const el = containerRef.current;
    if (!el) return;
    const btn = el.querySelector<HTMLElement>('[aria-selected="true"]');
    if (!btn) {
      setPill((p) => (p.ready ? { ...p, ready: false } : p));
      return;
    }
    const left = btn.offsetLeft;
    const width = btn.offsetWidth;
    if (width > 0) {
      setPill((p) => (p.left === left && p.width === width && p.ready ? p : { left, width, ready: true }));
    }
  }, [containerRef]);

  useLayoutEffect(() => {
    measure();
    const el = containerRef.current;
    if (!el || typeof ResizeObserver === 'undefined') return;
    const ro = new ResizeObserver(measure);
    ro.observe(el);
    return () => ro.disconnect();
  }, [measure, activeKey, containerRef]);

  return pill;
}

type Heading = {
  id: string; title: string; says?: ReactNode; state?: ReactNode; light?: Light;
};

function SettingIcon({ id }: { id: string }) {
  return <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.65"
    strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d={settingIcons[id]} /></svg>;
}

/** 展开和跳转共用同一行，开关始终在整行按钮上方。 */
function SettingHead({ id, title, says, state, light, open, action, dialog, children }: Heading & {
  open?: boolean; action?: () => void; dialog?: boolean; children?: ReactNode;
}) {
  const link = open === undefined;
  return <header className="st-head">
    {action && <button type="button" className="st-toggle" aria-expanded={open} aria-haspopup={dialog ? 'dialog' : undefined}
      aria-label={link ? title : `${open ? '收起' : '展开'}${title}`} onClick={action} />}
    <span className="st-icon"><SettingIcon id={id} /></span>
    <div className="st-sum">
      <h2 className="st-title-text">{title}</h2>
      {says && <p>{says}</p>}
    </div>
    <div className="st-trail">
      {state && <em className={`st-state ${light ?? 'off'}`} title={textOf(state)}>{state}</em>}
      {children}
      {action && <span className={`st-chev${link ? ' st-next' : ''}`} aria-hidden="true">
        <svg viewBox="0 0 12 8" width="12" height="8"><path d="M1 1.5l5 5 5-5" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" /></svg>
      </span>}
    </div>
  </header>;
}

export function SettingLink(props: Heading & { action: () => void; dialog?: boolean }) {
  return <section className="st st-link" id={`set-${props.id}`}><SettingHead {...props} /></section>;
}

/**
 * One subject of the settings page. Folded it is one line: what it is, how it stands, the gist.
 * A tap on the head opens it. What needs an answer now is open already.
 *
 * 当嵌套在 SettingDeck 内时，自动渲染为无框通栏子页，彻底杜绝「卡片套卡片」与重复展开箭头。
 */
export function Setting({ id, icon, title, says, light, state, actions, force = false, toggle, aside, children }: Heading & {
  icon?: ReactNode; actions?: ReactNode; children?: ReactNode;
  /** Something in it needs an answer now. */
  force?: boolean;
  /** Makes it a switched card: a switch on the head; the body exists only while it is on. */
  toggle?: CardSwitch;
  /** Always shown, folded or not: what the reader must know even with the switch off. */
  aside?: ReactNode;
}) {
  const embed = useContext(SettingEmbedContext);
  const need = force || light === 'bad' || !!toggle?.expand;
  const [open, setOpen] = useState(need);
  useEffect(() => { if (need) setOpen(true); }, [need]);
  useLayoutEffect(() => {
    const f = (e: Event) => { if ((e as CustomEvent).detail === id) setOpen(true); };
    addEventListener(OPEN_SETTING, f);
    return () => removeEventListener(OPEN_SETTING, f);
  }, [id]);

  const report = useContext(SettingReports)?.report;
  const stateText = textOf(state);
  useEffect(() => {
    report?.({ id, light, stateText, urgent: need });
  }, [report, id, light, stateText, need]);

  // 嵌入式子页模式：无边框通栏排版（极简说明 + 状态/开关 + 发丝线 + 正文），零双层嵌套感。
  if (embed) {
    const showBody = !toggle || toggle.on || !!toggle.expand || !!toggle.canExpand;
    const hasHead = !!says || !!state || !!toggle;
    return (
      <div className={`st-pane${toggle?.disabled ? ' st-locked' : ''}`} id={`set-${id}`}>
        {hasHead && (
          <div className="st-pane-head">
            <div className="st-pane-meta">
              <div className="st-pane-title-row">
                <span className="st-pane-icon">{icon ?? <SettingIcon id={id} />}</span>
                <h4>{title}</h4>
                {state && <em className={`st-state ${light ?? 'off'}`}>{state}</em>}
              </div>
              {says && <p>{says}</p>}
            </div>
            {toggle && (
              <button
                type="button"
                className={`switch st-switch ${toggle.busy ? 'busy' : ''}`}
                role="switch"
                aria-checked={toggle.on}
                aria-label={toggle.label}
                title={toggle.label}
                disabled={toggle.disabled || toggle.busy}
                onClick={() => toggle.onToggle(!toggle.on)}
              >
                <span />
              </button>
            )}
          </div>
        )}
        {aside && <div className="st-pane-aside">{aside}</div>}
        {actions && showBody && <div className="st-pane-actions">{actions}</div>}
        {showBody && children && <div className="st-pane-body">{children}</div>}
      </div>
    );
  }

  // 独立折叠卡片模式：头部固定单行，右侧旋转箭头永不漂移/消失；展开体采用 CSS Grid 0fr->1fr 平滑折展。
  const hasChildren = Children.toArray(children).length > 0;
  const hasBody = hasChildren || !!actions;
  const foldable = hasBody && (!toggle || toggle.on || !!toggle.expand || !!toggle.canExpand);
  const shown = foldable && open;

  return (
    <section className={`st ${shown ? 'open' : ''} ${foldable ? 'st-foldable' : 'st-nofold'} ${toggle ? 'st-switched' : ''} ${toggle?.disabled ? 'st-locked' : ''}`} id={`set-${id}`}>
      <SettingHead id={id} title={title} state={state} light={light} says={says}
        open={shown} action={foldable ? () => setOpen(!open) : undefined}>
        {toggle && (
          <button
            type="button"
            className={`switch st-switch ${toggle.busy ? 'busy' : ''}`}
            role="switch"
            aria-checked={toggle.on}
            aria-label={toggle.label}
            title={toggle.label}
            disabled={toggle.disabled || toggle.busy}
            onClick={() => toggle.onToggle(!toggle.on)}
          >
            <span />
          </button>
        )}
      </SettingHead>
      {aside && <div className="st-aside">{aside}</div>}
      {foldable && (
        <div className={`st-collapse${shown ? ' is-open' : ''}`} inert={!shown} aria-hidden={!shown}>
          <div className="st-collapse-inner">
            {actions && <div className="st-body st-actions-row">{actions}</div>}
            {hasChildren && <div className="st-body">{children}</div>}
          </div>
        </div>
      )}
    </section>
  );
}

export interface DeckTab {
  id: string;
  label: string;
  content: ReactNode;
}

/**
 * 合并相似设置项的多页签主卡：外层保持舒展的液态玻璃卡与唯一旋转箭头，
 * 展开时平滑滑开，内部配弹性滑块透镜切签与无框通栏子页。
 */
export function SettingDeck({
  id,
  title,
  says,
  tabs,
  extra,
  defaultTab,
  summarize,
}: {
  id: string;
  title: string;
  says: string;
  tabs: DeckTab[];
  extra?: ReactNode;
  defaultTab?: string;
  summarize?: (reports: Record<string, SettingReport>) => { state?: string; light?: Light };
}) {

  const firstId = defaultTab && tabs.some((t) => t.id === defaultTab) ? defaultTab : (tabs[0]?.id ?? '');
  const [choice, setActive] = useState('');
  const active = choice || firstId;
  const [open, setOpen] = useState(false);
  const { reports } = useContext(SettingReports)!;
  const tabBarRef = useRef<HTMLDivElement>(null);
  const slider = useSlidingPill(tabBarRef, `${open ? '1' : '0'}:${active}:${tabs.length}`);

  useEffect(() => {
    if (!tabs.some((t) => t.id === active) && firstId) {
      setActive(firstId);
    }
  }, [active, firstId, tabs]);

  // 监听子项深链 openSetting(childId)：自动展开大卡并切到对应页签。
  const tabIdsKey = tabs.map((t) => t.id).join(',');
  useLayoutEffect(() => {
    const ids = new Set(tabs.map((t) => t.id));
    const onOpen = (e: Event) => {
      const target = (e as CustomEvent<string>).detail;
      if (target === id) {
        setOpen(true);
      } else if (ids.has(target)) {
        setActive(target);
        setOpen(true);
      }
    };
    addEventListener(OPEN_SETTING, onOpen);
    return () => removeEventListener(OPEN_SETTING, onOpen);
  }, [id, tabIdsKey]); // eslint-disable-line react-hooks/exhaustive-deps

  const urgentId = tabs.find((t) => reports[t.id]?.urgent)?.id ?? '';
  const lastUrgent = useRef('');
  useEffect(() => {
    if (!choice && urgentId && urgentId !== lastUrgent.current) {
      lastUrgent.current = urgentId;
      setActive(urgentId);
      setOpen(true);
    } else if (!urgentId) {
      lastUrgent.current = '';
    }
  }, [urgentId, choice]);

  const summary = useMemo(() => {
    if (summarize) return summarize(reports);
    let worst: Light | undefined;
    const states: string[] = [];
    for (const t of tabs) {
      const r = reports[t.id];
      if (!r) continue;
      if (r.light === 'bad') worst = 'bad';
      else if (r.light === 'warn' && worst !== 'bad') worst = 'warn';
      else if (r.light === 'ok' && !worst) worst = 'ok';
      if (r.stateText) states.push(r.stateText);
    }
    const label = states.length > 0 ? states.slice(0, 2).join(' · ') : `${tabs.length} 项`;
    return { state: label, light: worst };
  }, [reports, summarize, tabs]);

  useLayoutEffect(() => {
    const bar = tabBarRef.current;
    const tab = bar?.querySelector<HTMLElement>('[aria-selected="true"]');
    if (open && bar && tab) bar.scrollLeft = tab.offsetLeft - (bar.clientWidth - tab.offsetWidth) / 2;
  }, [open, active]);

  return (
    <section className={`st st-deck ${open ? 'open' : ''} st-foldable`} id={`set-${id}`} data-current={id === 'library-sources' ? id : active}>
      <SettingHead id={id} title={title} says={says} {...summary} open={open} action={() => setOpen((v) => !v)} />
      <SettingEmbedContext.Provider value>
        <div className={`st-collapse${open ? ' is-open' : ''}`} inert={!open} aria-hidden={!open}>
          <div className="st-collapse-inner">
            <div className="st-deck-shell">
              {tabs.length > 1 && (
                <div ref={tabBarRef} className="st-deck-tabs" role="tablist" aria-label={`${title}子项`}>
                  <span
                    className={`st-deck-slider${slider.ready ? ' is-ready' : ''}`}
                    aria-hidden="true"
                    style={{ transform: `translateX(${slider.left}px)`, width: `${slider.width}px` }}
                  />
                  {tabs.map((t) => {
                    const l = reports[t.id]?.light;
                    const on = active === t.id;
                    return (
                      <button
                        key={t.id}
                        type="button"
                        role="tab"
                        aria-selected={on}
                        className={`st-dtab${on ? ' on' : ''}`}
                        onClick={() => setActive(t.id)}
                      >
                        <span>{t.label}</span>
                        {l && l !== 'off' && <i className={l} />}
                      </button>
                    );
                  })}
                </div>
              )}
              <div className="st-deck-panes">
                {tabs.map((t) => {
                  const isActive = active === t.id;
                  return (
                    <div key={t.id} className={`st-deck-pane${isActive ? ' is-active' : ''}`} hidden={!isActive}>
                      {t.content}
                    </div>
                  );
                })}
              </div>
              {extra}
            </div>
          </div>
        </div>
      </SettingEmbedContext.Provider>
    </section>
  );
}

/** A heading over a few settings that belong together. */
export function SettingGroup({ title, hidden = false, children }: { title: string; hidden?: boolean; children: ReactNode }) {
  return (
    <div className="st-group" hidden={hidden}>
      <h3 className="st-group-title">{title}</h3>
      <div className="st-group-box">{children}</div>
    </div>
  );
}

const draw = (d: ReactNode) => <svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">{d}</svg>;
export const DiskIcon = () => draw(<><ellipse cx="12" cy="6.5" rx="7.5" ry="2.8" /><path d="M4.5 6.5v11c0 1.5 3.4 2.8 7.5 2.8s7.5-1.3 7.5-2.8v-11M4.5 12c0 1.5 3.4 2.8 7.5 2.8s7.5-1.3 7.5-2.8" /></>);
export const HouseIcon = () => draw(<path d="M4 11.5 12 4.5l8 7M6 10v9.5h12V10M12 19.5v-5M9 12.5l3 2 3-2" />);
export const NotesIcon = () => draw(<><path d="M9 18V6l10-2v12" /><circle cx="6.5" cy="18" r="2.5" /><circle cx="16.5" cy="16" r="2.5" /></>);
export const PushIcon = () => draw(<><path d="M4 12h10M10 7.5 14.5 12 10 16.5" /><path d="M18.5 5v14" /></>);
/** Sound let in from outside: a wave going into a speaker. */
export const SoundInIcon = () => draw(<><path d="M12.5 4.5h6a2 2 0 0 1 2 2v11a2 2 0 0 1-2 2h-6" /><path d="M3.5 10.5v3M6.8 8v8M10.1 10v4M13.4 11.2v1.6" /><path d="M17 8.2h.01" /></>);
