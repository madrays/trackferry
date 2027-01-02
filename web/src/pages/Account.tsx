import { DiagnosisLink } from '../components/Diagnosis';
import { href, type Place } from '../nav';
import { Fragment, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { api, ApiError, type Account as AccountT, type Device, type LinkResult, type UpdateStatus } from '../api';
import { useSession } from '../session';
import { findSetting, settingTargets, visibleSettingGroups, type SettingItem, type SettingTarget } from '../settings';
import { useSettingSearch } from '../components/SettingSearch';
import { TimerButton } from '../local-player/PlayerTools';
import { HERE } from '../ear';
import { useStage } from '../outputs';
import { here, hereNow, useHere } from '../here';
import { eqPreset } from '../eq';
import { EQPicker } from '../components/Speaker';
import { SpeakerSleepButton } from '../components/SpeakerSleepButton';
import { AnnounceSheet } from '../components/Announce';
import { LibrarySync } from '../components/LibrarySync';
import { useSearchMembers } from '../useSearchMembers';
import { Notice } from '../components/Notice';
import { FeiniuCard } from '../components/Feiniu';
import { FolderCard } from '../components/Folder';
import { FoldersSettingCard } from '../components/FoldersSettingCard';
import { MVFoldersCard } from '../components/MVFoldersCard';
import { LibraryOrderCard } from '../components/LibraryOrder';
import { ListsSettings } from '../components/ListsSettings';
import { LibraryServerCard } from '../components/LibraryServer';
import { HomeAssistant } from '../components/HomeAssistant';
import { HooksCard } from '../components/Hooks';
import { PushAudioCard } from '../components/PushAudio';
import { BackupCard, LogsCard } from '../components/OpsCards';
import { MyAccountCard } from '../components/MyAccount';
import { FamilyMembersCard } from '../components/FamilyMembers';
import { OPEN_SETTING, openSetting, Setting, SettingDeck, SettingGroup, SettingLink, SettingReports, type SettingReport, useSlidingPill, type Light } from '../components/Setting';
import { ModeSheet, type ModeActions } from './Experience';
import { useInstall } from '../pwa';
import { Signature } from '../components/Signature';
import { Playing } from '../components/Playing';
import { NonMusicCard } from '../components/NonMusicCard';
import { VoiceFormat } from '../components/VoiceFormat';
import { Listening } from '../components/Listening';
import { AddressCard } from '../components/AddressCard';
import { ConnectionCard } from '../components/ConnectionCard';
import { Appearance, ThisDevice } from '../components/ThisDevice';
import { BrandSetting } from '../components/BrandSetting';
import { Sources } from '../components/Sources';
import { QualityCard } from '../components/QualityCard';
import { PreloadCard } from '../components/PreloadCard';
import { ServersCard } from '../components/Servers';
import { AcquireCard } from '../components/AcquireCard';
import { StorageCard } from '../components/Storage';
import { CommentsCard, useBubbles, setBubbles } from '../components/Comments';
import { useBackdrop } from '../stage/Stage';
import { LinkAccount } from '../components/LinkAccount';
import { AppsDownload, fnosRequirements, useAppsDownload } from '../components/AppsDownload';
import { explainSync, qqGroup, timeAgo } from '../copy';
import { useBrand } from '../brand';
import word from '../assets/brand/wordmark.svg';
import { Funding } from '../components/Funding';
import laozuArt from '../assets/brand/laozu.webp';
import qrQQ from '../assets/brand/qr-qq.webp';
import qrWX from '../assets/brand/qr-wx.webp';
import './settings.css';

const LIBS_SEEN = 'tf-settings-libs';
const seenLibs = (): Record<string, Light> => { try { return JSON.parse(localStorage.getItem(LIBS_SEEN) || '{}') ?? {}; } catch { return {}; } };

function Equalizer() {
  const { eq } = useHere();
  return <Setting id="eq" title="均衡器" state={eqPreset(eq).label} says="只调整这台设备的音效">
    <EQPicker value={eq} onPick={here.eq} />
  </Setting>;
}

export function MembersSetting() {
  const [on, onToggle] = useSearchMembers();
  return <Setting id="members" title="显示会员歌曲" state={on ? '显示' : '隐藏'} says="只影响搜索结果"
    toggle={{ on, onToggle, label: '显示会员歌曲' }} />;
}

export function BubbleSwitch() {
  const on = useBubbles();
  return <div className="kept">
    <div><b>热评气泡</b><small>在这台设备的播放页和 MV 上飘出热评</small></div>
    <label className="switch"><input type="checkbox" role="switch" aria-label="热评气泡" checked={on} onChange={(e) => setBubbles(e.target.checked)} /><span /></label>
  </div>;
}

function LyricsSetting() {
  const on = useBubbles();
  return <Setting id="lyrics" title="歌词与画面" state={on ? '已开启' : '已关闭'} says="热评气泡" light={on ? 'ok' : 'off'}>
    <BubbleSwitch />
  </Setting>;
}

export function Account({ place, navigate, account, devices = [], build, startScanning, onChanged, onLogout, modeActions }: {
  place: Place;
  navigate: (p: Place) => void;
  modeActions: ModeActions;
  account: AccountT;
  devices?: Device[];
  build: { version: string; commit: string };
  startScanning: boolean;
  onChanged: () => Promise<void>;
  onLogout: () => void;
}) {
  useBackdrop();
  const { canSettings, canManageAnyAlarm, session } = useSession();
  const [modeOpen, setModeOpen] = useState(false);
  const [scanning, setScanning] = useState(startScanning);
  const [linkedNow, setLinkedNow] = useState<LinkResult | null>(null);
  const [confirmUnlink, setConfirmUnlink] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const onLinked = async (qr: LinkResult) => {
    setLinkedNow(qr);
    setScanning(false);
    await onChanged();
  };

  const unlink = async () => {
    setBusy(true);
    setError(null);
    try {
      await api.unlink();
      setConfirmUnlink(false);
      setLinkedNow(null);
      await onChanged();
    } catch (e) {
      setError((e as ApiError).message);
    } finally {
      setBusy(false);
    }
  };

  const [reports, setReports] = useState<Record<string, SettingReport>>({});
  const report = useCallback((r: SettingReport) => setReports((prev) => {
    const old = prev[r.id];
    return old && old.light === r.light && old.stateText === r.stateText && old.urgent === r.urgent
      ? prev : { ...prev, [r.id]: r };
  }), []);
  const [library, setLibrary] = useState<Awaited<ReturnType<typeof api.library>>>();
  const [editAddress, setEditAddress] = useState(false);
  const [announce, setAnnounce] = useState(false);
  const [update, setUpdate] = useState<Light | null>(null);
  const [group, setGroup] = useState('');
  const [focus, setFocus] = useState<SettingTarget>();
  const { shown } = useStage(devices);
  const timer = devices.find((d) => d.device_id === shown && d.in_account && d.mode === 'takeover' && d.takeover_allowed);
  const order = (library?.use?.order.length ?? 0) > 1;
  const mode = session?.experience?.can_change_mode;
  const groups = useMemo(() => visibleSettingGroups({
    admin: canSettings, alarms: canManageAnyAlarm, mode, order, eq: hereNow().canEQ, timer: shown === HERE || !!timer, editAddress,
  }), [canSettings, canManageAnyAlarm, mode, order, timer, shown, editAddress]);
  const targets = useMemo(() => settingTargets(groups), [groups]);
  const summaries: Record<string, string> = {
    experience: '全功能模式', about: build.version, logs: '服务端', backup: '导入与导出',
    speakers: `${devices.filter((d) => d.in_account).length} 台`, alarms: canSettings ? '全部音箱' : '已授权音箱',
  };
  const search = useSettingSearch(place, targets, (t) => reports[t.entry]?.stateText || summaries[t.entry], group);
  const visible = groups.filter((g) => g.title);
  const active = visible.some((g) => g.title === group) ? group : '';
  const list = useRef<HTMLDivElement>(null);
  const [current, setCurrent] = useState('');
  const bar = useRef<HTMLDivElement>(null);
  const pill = useSlidingPill(bar, active);
  const alert = (items: SettingItem[]) => {
    const lights = items.flatMap((i) => (i.tabs ?? [i]).map((t) => reports[t.id]?.light));
    return lights.includes('bad') ? 'bad' : lights.includes('warn') ? 'warn' : undefined;
  };
  const dot = (items: SettingItem[]) => {
    const light = alert(items);
    return light && <i className={light} aria-label={light === 'bad' ? '需要处理' : '有提醒'} />;
  };

  // 来源状态有时分批返回。沿用上次完整结果选默认页签，不动实际播放顺序。
  const [seen] = useState(seenLibs);
  const sources = groups.flatMap((g) => g.items).find((item) => item.id === 'library-sources')?.tabs ?? [];
  const enabled = sources.filter(({ id }) => (reports[id]?.light ?? seen[id] ?? 'off') !== 'off');
  useEffect(() => {
    if (sources.length && sources.every(({ id }) => reports[id]?.light)) {
      try { localStorage.setItem(LIBS_SEEN, JSON.stringify(Object.fromEntries(sources.map(({ id }) => [id, reports[id].light])))); } catch { /* 下次再读 */ }
    }
  }, [groups, reports]);

  useLayoutEffect(() => {
    const open = (e: Event) => {
      const id = (e as CustomEvent<string>).detail;
      const t = findSetting(targets, id);
      if (!t) return;
      if (t.place.page !== 'account') { location.replace(href(t.place)); return; }
      if (id !== t.entry) openSetting(t.entry);
      setFocus({ ...t });
      if (t.group) setGroup(t.group);
      if (t.id === 'experience') setModeOpen(true);
      if (t.id === 'announce') setAnnounce(true);
    };
    addEventListener(OPEN_SETTING, open);
    return () => removeEventListener(OPEN_SETTING, open);
  }, [targets]);
  const destination = place.id && findSetting(targets, place.id)?.id;
  useLayoutEffect(() => {
    setFocus(undefined);
    setModeOpen(false);
    setAnnounce(false);
    setGroup(search.restore?.group ?? '');
    if (!search.restore && destination) openSetting(destination);
  }, [place, destination]);
  useLayoutEffect(() => {
    if (!focus || search.searching) return;
    const row = document.getElementById(`set-${focus.row}`);
    if (!row) return;
    row.classList.add('st-located');
    const field = document.getElementById(`set-${focus.id}`);
    const target = field && field.offsetHeight && focus.id !== focus.entry ? field : row;
    target.classList.add('st-located');
    target.scrollIntoView({ block: 'start' });
    const timer = setTimeout(() => {
      row.classList.remove('st-located');
      target.classList.remove('st-located');
    }, 2400);
    return () => {
      clearTimeout(timer);
      row.classList.remove('st-located');
      target.classList.remove('st-located');
    };
  }, [focus, search.searching]);
  // 顶部可见的行决定侧栏选中项。短页无法滚到指定行时，保留主动定位，直到再次滚动。
  useLayoutEffect(() => {
    const root = list.current;
    if (!root || search.searching) return;
    const rows = [...root.querySelectorAll<HTMLElement>('.st-group:not([hidden]) > .st-group-box > .st, .st-about-wrap > .st')];
    let selected = focus && document.getElementById(`set-${focus.row}`);
    const start = scrollY;
    const top = parseFloat(getComputedStyle(rows[0]).scrollMarginTop);
    const follow = () => {
      if (scrollY !== start) selected = null;
      const row = selected ?? rows.find((el) => el.getBoundingClientRect().bottom > top);
      setCurrent(row?.dataset.current ?? row?.id.slice(4) ?? '');
    };
    follow();
    const resize = new ResizeObserver(follow);
    const tabs = new MutationObserver(follow);
    rows.forEach((el) => {
      resize.observe(el);
      if (el.dataset.current) tabs.observe(el, { attributeFilter: ['data-current'] });
    });
    window.addEventListener('scroll', follow, { passive: true });
    return () => { window.removeEventListener('scroll', follow); resize.disconnect(); tabs.disconnect(); };
  }, [active, groups, focus, search.searching]);
  const select = (title: string) => {
    search.clear();
    setGroup(title);
    setFocus(undefined);
    scrollTo(0, 0);
  };

  const mine: Light = !account.linked ? 'warn' : account.relink_required ? 'bad' : 'ok';
  const explanation = linkedNow?.sync ? explainSync(linkedNow.sync) : null;
  const cards: Record<string, ReactNode> = {
    feiniu: <FeiniuCard />,
    navidrome: <LibraryServerCard kind="navidrome" />,
    jellyfin: <LibraryServerCard kind="jellyfin" />,
    emby: <LibraryServerCard kind="emby" />,
    folder: <FolderCard onLibrary={setLibrary} />,
    sync: <LibrarySync data={library} />,
    order: library?.use && <LibraryOrderCard use={library.use} lib={library.library} saved={(use) => setLibrary({ ...library, use })} />,
    lists: <ListsSettings />,
    'folders-view': <FoldersSettingCard />,
    mv: <MVFoldersCard />,
    quality: <QualityCard />,
    eq: <Equalizer />,
    preload: <PreloadCard />,
    playing: <Playing />,
    timer: shown === HERE ? <TimerButton row /> : timer && <SpeakerSleepButton key={timer.device_id} device={timer} row />,
    lyrics: <LyricsSetting />,
    xiaomi: <Setting id="xiaomi" force={scanning} title="小米账号" light={mine} state={account.linked ? (account.relink_required ? '登录已失效' : '已关联') : '未关联'}
      says={account.last_sync && account.linked ? explainSync(account.last_sync).title : '读取口令，控制播放'}
      actions={scanning ? undefined : <><button className={`btn ${account.linked && !account.relink_required ? '' : 'btn-primary'}`} onClick={() => setScanning(true)}>{account.linked ? '重新登录' : '关联小米账号'}</button>{account.linked && !confirmUnlink && <button className="btn btn-quiet" onClick={() => setConfirmUnlink(true)}>解除关联</button>}</>}>
        {account.relink_required && <DiagnosisLink report={account.diagnosis} />}
        {account.linked && <dl className="kv">
          {account.user_id && <div><dt>小米 ID</dt><dd className="mono">{account.user_id}</dd></div>}
          {account.linked_at && <div><dt>关联</dt><dd>{timeAgo(account.linked_at)}</dd></div>}
          {account.token_obtained_at && <div><dt>访问令牌</dt><dd>{timeAgo(account.token_obtained_at)}更新，到期前自动续期</dd></div>}
          {account.last_sync && <div><dt>读取音箱</dt><dd>{timeAgo(account.last_sync.at)}</dd></div>}
        </dl>}
        {confirmUnlink && (
          <div className="confirm">
            <p>解除后会删除 NAS 上的小米登录凭据，不再读取口令。音箱设置会保留，下次关联后恢复。</p>
            <div className="card-actions">
              <button className="btn btn-danger" onClick={unlink} disabled={busy}>{busy ? '正在解除…' : '确认解除'}</button>
              <button className="btn btn-quiet" onClick={() => setConfirmUnlink(false)}>取消</button>
            </div>
          </div>
        )}
        {error && <p className="field-error" role="alert">{error}</p>}
        {scanning && (
          <div className="linking">
            {account.linked && <p className="hint">登录成功后替换现在的登录。<button className="link" onClick={() => { api.cancelQR().catch(() => {}); api.cancelPassword().catch(() => {}); setScanning(false); }}>取消</button></p>}
            <LinkAccount onLinked={onLinked} />
          </div>
        )}
    </Setting>,
    address: <AddressCard />,
    listen: <Listening />,
    'voice-format': <VoiceFormat />,
    'non-music': <NonMusicCard />,
    sources: <Sources />,
    members: <MembersSetting />,
    servers: <ServersCard />,
    acquire: <AcquireCard />,
    comments: <CommentsCard />,
    connection: <ConnectionCard onEdit={setEditAddress} />,
    me: <ThisDevice />,
    appearance: <Appearance />,
    password: <MyAccountCard onLogout={onLogout} />,
    family: <FamilyMembersCard devices={devices} />,
    brand: <BrandSetting />,
    home: <HomeAssistant />,
    hooks: <HooksCard />,
    push: <PushAudioCard />,
    storage: <StorageCard />,
    logs: <LogsCard />,
    backup: <BackupCard onChanged={onChanged} />,
    about: <Setting id="about" title="关于" light={update ?? 'off'} state={update ? '有新版本' : build.version} says="更新、下载与交流">
      <About build={build} onLight={setUpdate} target={focus?.id} />
    </Setting>,
  };
  const renderItem = ({ id, title, tabs, note }: SettingItem) => {
    if (tabs) {
      const lib = id === 'library-sources';
      return <SettingDeck key={id} id={id} title={title} says={note ?? tabs.map((t) => t.title).join('、')}
        defaultTab={lib ? enabled[0]?.id : undefined}
        summarize={lib ? () => ({ light: alert(tabs) ?? (enabled.length ? 'ok' : 'off'), state: enabled.length ? `已启用 ${enabled.length} 个` : '未启用' }) : undefined}
        tabs={tabs.map((t) => ({ id: t.id, label: t.title, content: cards[t.id] }))}
        extra={lib && <button className="link" onClick={() => openSetting('folder')}>管理音乐文件夹 ›</button>} />;
    }
    if (id in cards) return <Fragment key={id}>{cards[id]}</Fragment>;
    const target = findSetting(targets, id)!;
    return <SettingLink key={id} id={id} title={title} says={note} state={summaries[id]} dialog={target.place.page === 'account'}
      action={() => target.place.page === 'account' ? openSetting(id) : navigate(target.place)} />;
  };
  return (
    <SettingReports.Provider value={{ reports, report }}>
    <div className="settings">
      <header className="page-head"><h1>设置</h1>{search.box}</header>
      <div className="st-group-bar-wrap" hidden={search.searching}>
        <div className="st-group-dock glass dock-glass">
          <div ref={bar} className="st-group-bar" role="tablist" aria-label="设置分组">
            <span className={`st-group-indicator${pill.ready ? ' is-ready' : ''}`} aria-hidden="true" style={{ transform: `translateX(${pill.left}px)`, width: pill.width }} />
            <button type="button" role="tab" aria-selected={!active} className={`st-gtab${!active ? ' on' : ''}`} onClick={() => select('')}>全部</button>
            {visible.map(({ title, items }) => <button key={title} type="button" role="tab" aria-label={title} aria-selected={active === title}
              className={`st-gtab${active === title ? ' on' : ''}`} onClick={() => select(title)}>{title}{dot(items)}</button>)}
          </div>
        </div>
      </div>
      <div className="st-cols">
        <nav className="st-nav" aria-label="设置分类">
          <button aria-current={!active && current !== 'about' || undefined} onClick={() => select('')}>全部</button>
          {groups.map(({ title, items }) => <div key={title} className="st-nav-group">
            {title && <button className="st-nav-heading" aria-label={title} aria-expanded={title === active} onClick={() => select(title)}>{title}{dot(items)}</button>}
            {(!title || title === active) && items.flatMap((i) => i.id === 'library-sources' ? [i] : i.tabs ?? [i]).map((t) =>
              <button key={t.id} aria-current={!search.searching && current === t.id || undefined}
                onClick={() => { search.clear(); if (t.page) navigate(findSetting(targets, t.id)!.place); else openSetting(t.id); }}>{t.title}{dot([t])}</button>)}
          </div>)}
        </nav>
        {search.results}
        <div className="st-list" ref={list} hidden={search.searching}>
          {explanation && <Notice tone={explanation.tone} title={`已关联新的登录，${explanation.title}`}>{explanation.body && <p>{explanation.body}</p>}</Notice>}
          {groups.map(({ title, items }) => title
            ? <SettingGroup key={title} title={title} hidden={!!active && title !== active}>{items.map(renderItem)}</SettingGroup>
            : <div className="st-about-wrap" key="about">{items.map(renderItem)}</div>)}
        </div>
      </div>
      {modeOpen && mode && session && <ModeSheet session={session} {...modeActions} close={() => setModeOpen(false)} />}
      {announce && <AnnounceSheet onClose={() => setAnnounce(false)} />}
    </div>
    </SettingReports.Provider>
  );
}

export function About({ build, onLight, target }: { target?: string; build: { version: string; commit: string }; onLight?: (l: Light | null) => void }) {
  const install = useInstall();
  const downloads = useAppsDownload(target === 'downloads');
  const { canSettings } = useSession(); // 检查和安装更新只有管理员能做，成员不发这个请求
  const [up, setUp] = useState<UpdateStatus | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => { if (canSettings) api.update().then(setUp).catch(() => {}); }, [canSettings]);
  useEffect(() => { onLight?.(up?.newer ? 'warn' : null); }, [up?.newer, onLight]);
  const check = async () => {
    setBusy(true);
    setError(null);
    try { setUp(await api.checkUpdate()); } catch (e) { setError((e as ApiError).message); } finally { setBusy(false); }
  };
  const brand = useBrand();
  return (
    <section className="st-about-content">
      <div className="st-about" id="set-update">
        <img src={brand.markUrl} alt="" width={96} height={96} />
        <div>
          <img src={word} alt="TrackFerry" width={150} />
          <p>小爱点歌，曲库优先</p>
          <small className="num">版本 {build.version}{build.commit && build.commit !== 'unknown' && `（${build.commit}）`}{up && !up.newer && up.checked_ms ? up.error ? `，${up.error}` : '，已是最新' : ''}</small>
          {up?.failed && !up.newer && <small className="field-error">{up.failed} 没能启动，已退回</small>}
        </div>
        {install && <button className="btn" onClick={install}>装到桌面</button>}
        {canSettings && <button className="btn" onClick={check} disabled={busy}>{busy ? <><span className="spinner spinner-tiny" />正在检查</> : '检查更新'}</button>}
      </div>
      {error && <p className="field-error st-body">{error}</p>}
      {up && canSettings && <div id="set-update-proxy"><UpdateProxy requested={target === 'update-proxy'} saved={up.proxy ?? ''} onStatus={setUp} /></div>}
      {up?.newer && (
        <div className="st-body st-update">
          <h3><b className="num">{up.latest}</b>{up.published && <small>{new Date(up.published).toLocaleDateString('zh-CN')}发布</small>}{up.url && <a href={up.url} target="_blank" rel="noreferrer">更新说明</a>}</h3>
          {up.notes && <pre className="st-notes">{up.notes.replace(/^#+ +/gm, '').replace(/^[-*] +/gm, '· ')}</pre>}
          {up.packaged && !up.installable && <PackagedWays latest={up.latest ?? ''} />}
          <Install up={up} running={build.version} onStatus={setUp} />
          {up.packaged ? up.installable && <p className="hint">应用中心里的版本号会暂时显示旧的，属正常。等应用中心更新到同一版或更新的版本，会自动换回应用中心的版本。</p>
            : up.image === 'ffmpeg'
            ? <div><p>你用的是带 ffmpeg 的镜像，不提供页面内更新，只能拉新镜像：在 compose.yaml 所在目录执行下面的命令，数据不受影响。镜像写了固定版本号的，先改成 ffmpeg 或 <span className="num">{up.latest}-ffmpeg</span>：</p><pre>docker compose pull &amp;&amp; docker compose up -d</pre></div>
            : <div><p>{up.installable && '也可以用命令更新：'}在 compose.yaml 所在目录执行下面的命令，数据不受影响。镜像写了固定版本号的，先改成 latest 或 <span className="num">{up.latest}</span>：</p><pre>docker compose pull &amp;&amp; docker compose up -d</pre></div>}
        </div>
      )}
      {up?.packaged && <EarlySwitch up={up} onStatus={setUp} />}
      <div id="set-downloads"><AppsDownload className="st-body apps-dl-in" {...downloads} /></div>
      <Funding crew={<Crew />} showBetaLink={!downloads.open} />
      <div className="st-sig"><Signature /></div>
    </section>
  );
}

/** The QQ group, WeChat Laozu group teaser and the tip jar, drawn as part of the about card. */
function Crew() {
  return (
    <div className="crew">
      <div className="crew-invite">
        <div className="crew-master">
          <svg className="crew-echo" aria-hidden="true" viewBox="0 0 280 70" fill="none" strokeWidth="0.9" stroke="currentColor">
            <path d="M1 45 Q50 0 112 38 T243 28 Q260 20 280 27" />
            <path d="M1 53Q56 7 110 39T228 41Q253 25 278 31" opacity=".5" />
            <path d="M5 60Q52 19 110 45T248 35" opacity=".3" />
          </svg>
          <img src={laozuArt} alt="戴着发髻、踩着黑胶唱片的老祖鱼" width={384} height={256} loading="lazy" decoding="async" />
        </div>
        <div className="crew-copy">
          <div className="crew-kicker">道友，来摸鱼啊！</div>
          <div className="crew-name">
            <h3>老祖群</h3>
            <span className="crew-where">
              <svg viewBox="0 0 24 20" fill="currentColor" aria-hidden="true"><path fillRule="evenodd" d="M9 1C4.1 1 .5 4.1.5 8c0 2.2 1.3 4.1 3.4 5.5L3 16.4l3.3-1.8a12 12 0 003.1.4c-2.4-4.5 2.1-9.3 8.1-9.1C16.4 3 13 1 9 1ZM5 6.2a1.2 1.2 0 102.4 0 1.2 1.2 0 10-2.4 0ZM11 6.2a1.2 1.2 0 102.4 0 1.2 1.2 0 10-2.4 0Z" /><path fillRule="evenodd" d="M16.9 7c3.8 0 6.8 2.4 6.8 5.4 0 1.8-1 3.3-2.8 4.4l.8 2.3-2.6-1.5c-.7.2-1.5.3-2.2.3-3.7 0-6.8-2.5-6.8-5.5S13.2 7 16.9 7Zm-3.7 4.2a1 1 0 102 0 1 1 0 10-2 0Zm5 0a1 1 0 102 0 1 1 0 10-2 0Z" /></svg>
              微信交流群
            </span>
          </div>
          <p className="crew-perks">和同好深聊音箱玩法，群友需求优先考虑。</p>
          <p className="crew-gate">微信赞赏<strong>满 <b className="num">20</b> 元</strong>，即可凭单号自助入群</p>
        </div>
      </div>
      <div className="crew-codes">
        <figure className="crew-code crew-qq">
          <img src={qrQQ} alt="QQ 交流群二维码" width={333} height={333} loading="lazy" />
          <figcaption>
            <b>QQ 交流群</b>
            <small>群号 <span className="num" style={{ userSelect: 'all' }}>126231567</span></small>
            <a className="crew-join" href={qqGroup} target="_blank" rel="noreferrer" aria-label="一键加入 QQ 交流群">
              <span className="crew-join-ico">
                <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M21.395 15.035a39.548 39.548 0 0 0-.803-2.264l-1.079-2.695c.001-.032.014-.562.014-.836C19.526 4.632 17.351 0 12 0S4.474 4.632 4.474 9.241c0 .274.013.804.014.836l-1.08 2.695a38.97 38.97 0 0 0-.802 2.264c-1.021 3.283-.69 4.643-.438 4.673.54.065 2.103-2.472 2.103-2.472 0 1.469.756 3.387 2.394 4.771-.612.188-1.363.479-1.845.835-.434.32-.379.646-.301.778.343.578 5.883.369 7.482.189 1.6.18 7.14.389 7.483-.189.078-.132.132-.458-.3-.778-.483-.356-1.234-.646-1.846-.836 1.637-1.384 2.393-3.302 2.393-4.771 0 0 1.563 2.537 2.103 2.472.251-.03.581-1.39-.438-4.673z" /></svg>
                QQ 群
              </span>
              <span className="crew-join-go">
                一键加群
                <svg className="crew-join-arr" viewBox="0 0 16 16" aria-hidden="true"><path d="M6 3.5 10.5 8 6 12.5" /></svg>
              </span>
            </a>
          </figcaption>
        </figure>
        <figure className="crew-code crew-wx">
          <img src={qrWX} alt="微信赞赏二维码" width={333} height={333} loading="lazy" />
          <figcaption>
            <b>微信赞赏码</b>
            <small>V50 随缘 · 满 ¥20 领群码</small>
            <a className="crew-join crew-join-wx" href="https://tfapi.iuio.de/claim" target="_blank" rel="noreferrer" aria-label="凭单号自助领取老祖群二维码或修改登船证">
              <span className="crew-join-ico">老祖群</span>
              <span className="crew-join-go">
                自助入群
                <svg className="crew-join-arr" viewBox="0 0 16 16" aria-hidden="true"><path d="M6 3.5 10.5 8 6 12.5" /></svg>
              </span>
            </a>
          </figcaption>
        </figure>
      </div>
    </div>
  );
}

/** Installs the new version and waits until it answers. */
function Install({ up, running, onStatus }: { up: UpdateStatus; running: string; onStatus: (u: UpdateStatus) => void }) {
  const [asking, setAsking] = useState(false);
  const [waiting, setWaiting] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const on = up.install && !up.install.error ? up.install : null;
  const active = waiting || !!on;
  useEffect(() => {
    if (!active) return;
    let gone = false, down = false;
    const began = Date.now();
    const tick = async () => {
      try {
        const s = await api.session();
        if (gone) return;
        if (s.build.version !== running) return location.reload();
        const u = await api.update();
        if (gone) return;
        if (u.install?.error) { setWaiting(false); onStatus(u); return; }
        if (!u.install) { // it restarted, and this is still the old version
          if (u.failed) { setWaiting(false); setError(`${u.failed} 启动不了，已退回 ${running}，数据也已还原`); onStatus({ ...up, install: undefined, failed: u.failed }); return; }
        } else if (!down) onStatus(u);
      } catch { down = true; }
      if (gone) return;
      if (Date.now() - began > 35 * 60e3) { setWaiting(false); setError('等了很久没有结果，请看容器日志'); return; }
      timer = setTimeout(tick, 1000);
    };
    let timer = setTimeout(tick, 600);
    return () => { gone = true; clearTimeout(timer); };
  }, [active]);

  // 应用中心装的版本（飞牛 fpk）没打开抢先更新时，怎么更新由 PackagedWays 说。
  if (!up.installable) return null;
  const start = async () => {
    setAsking(false);
    setError(null);
    try { onStatus(await api.installUpdate()); setWaiting(true); } catch (e) { setError((e as ApiError).message); }
  };
  const percent = on?.total && on.total > 0 && on.done ? Math.min(99, Math.round(on.done / on.total * 100)) : 0;
  const says = !on || on.phase === 'restart' ? '正在重启' : on.phase === 'check' ? '正在校验' : `正在下载${percent ? ` ${percent}%` : ''}`;
  const problem = error ?? up.install?.error ?? (up.failed === up.latest ? `${up.failed} 上次没能启动，已退回 ${running}` : null);
  return (
    <div>
      {active ? <p className="st-progress" role="status"><span className="spinner spinner-tiny" /><span className="num">{says}</span></p>
        : asking ? <div className="confirm">
          <p>会先备份数据库，再换上 {up.latest} 并重启，正在放的歌会停。新版本起不来时自动退回。</p>
          <div className="card-actions"><button className="btn btn-primary" onClick={start}>确认更新</button><button className="btn btn-quiet" onClick={() => setAsking(false)}>取消</button></div>
        </div>
        : <button className="btn btn-primary" onClick={() => setAsking(true)}>更新到 <span className="num">{up.latest}</span></button>}
      {problem && !active && <p className="field-error" role="alert">{problem}</p>}
    </div>
  );
}

/**
 * 应用中心装的版本有新版时的几条路。应用中心要审核，通常比发布晚一天左右：
 * 等它、自己下载安装包手动装、或者打开抢先更新在这页装。
 */
function PackagedWays({ latest }: { latest: string }) {
  const ok = /^\d+\.\d+\.\d+$/.test(latest);
  const base = `https://github.com/madrays/trackferry/releases/download/v${latest}`;
  return (
    <div className="up-ways">
      <p>应用中心要先审核新版本，通常比这里晚一天左右上架。到时在应用中心找到 TrackFerry 点「更新」就行，数据不会动。</p>
      <p className="up-ways-lead">等不及的话，有两个办法：</p>
      <ol>
        <li>
          <b>下载安装包，在应用中心手动安装</b>
          <small>{fnosRequirements}。下载后到应用中心用「手动安装」选这个文件。和应用中心更新一样，版本号也会对上。</small>
          {ok && <span className="app-get">
            <a href={`${base}/trackferry-${latest}-fnos-x86.fpk`} target="_blank" rel="noreferrer" title="Intel / AMD 的 64 位处理器">x86-64</a>
            <a href={`${base}/trackferry-${latest}-fnos-arm.fpk`} target="_blank" rel="noreferrer" title="ARM64 处理器的飞牛">ARM64</a>
          </span>}
        </li>
        <li>
          <b>打开下面的「抢先更新」，在这页一键装</b>
          <small>不用下载文件。适合想每次都第一时间用上新版本的人。</small>
        </li>
      </ol>
    </div>
  );
}

/** 应用中心装的版本可以打开抢先更新：新版本一发布就在这页装，不等应用中心审核。 */
function EarlySwitch({ up, onStatus }: { up: UpdateStatus; onStatus: (u: UpdateStatus) => void }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const on = !!up.early;
  const set = async (next: boolean) => {
    setBusy(true);
    setError(null);
    try { onStatus(await api.earlyUpdate(next)); } catch (e) { setError((e as ApiError).message); } finally { setBusy(false); }
  };
  return (
    <div className="st-body st-early">
      <div className="kept">
        <div>
          <b>抢先更新</b>
          <small>{on
            ? '已打开：有新版本时这里会出现「更新到」按钮。'
            : '新版本一发布就能在这里装，装前自动备份，起不来会自动退回。'}</small>
          {on && <small>个别版本改的是安装包本身（比如端口、权限），那部分仍要等应用中心更新才生效，更新说明里会写明。</small>}
        </div>
        <label className="switch"><input type="checkbox" role="switch" checked={on} disabled={busy || !!up.install} onChange={(e) => void set(e.target.checked)} aria-label="抢先更新" /><span /></label>
      </div>
      {error && <p className="field-error">{error}</p>}
    </div>
  );
}

/** Where update checks and downloads go through; nothing else uses it. */
function UpdateProxy({ requested, saved, onStatus }: { requested: boolean; saved: string; onStatus: (u: UpdateStatus) => void }) {
  const [open, setOpen] = useState(false);
  useEffect(() => { if (requested) setOpen(true); }, [requested]);
  const [value, setValue] = useState(saved);
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<{ ok: boolean; text: string } | null>(null);
  const save = async (next: string) => {
    setBusy(true);
    setMsg(null);
    try {
      const u = await api.updateProxy(next.trim());
      onStatus(u);
      setOpen(false);
      setMsg(u.error ? { ok: false, text: `已保存，但${u.error}` } : { ok: true, text: next.trim() ? '已保存，经代理连得上 GitHub' : '已改为直接连接' });
    } catch (e) {
      setMsg({ ok: false, text: (e as ApiError).message });
    } finally {
      setBusy(false);
    }
  };
  return (
    <div className="st-body st-proxy">
      {!open && <p className="hint">{saved ? <>更新代理 <span className="num">{saved}</span></> : '连不上 GitHub 时可以设置代理，只用于检查和下载更新'}<button className="link" onClick={() => { setValue(saved); setMsg(null); setOpen(true); }}>{saved ? '修改' : '设置代理'}</button></p>}
      {open && (
        <form className="form form-inline" onSubmit={(e) => { e.preventDefault(); void save(value); }}>
          <label className="field"><span>更新代理（http、https 或 socks5）</span><input type="text" value={value} onChange={(e) => setValue(e.target.value)} placeholder="http://192.168.1.2:7890" autoComplete="off" spellCheck={false} autoCapitalize="none" /></label>
          <div className="card-actions">
            <button className="btn btn-primary" disabled={busy}>{busy ? '正在测试…' : '保存并测试'}</button>
            {saved && <button type="button" className="btn btn-quiet" disabled={busy} onClick={() => void save('')}>不用代理</button>}
            <button type="button" className="btn btn-quiet" disabled={busy} onClick={() => setOpen(false)}>取消</button>
          </div>
        </form>
      )}
      {msg && <p className={msg.ok ? 'ok-text' : 'field-error'} role="status">{msg.text}</p>}
    </div>
  );
}
