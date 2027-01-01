import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { api, nativeAppFileURL, type NativeAppPackage, type NativeAppTarget } from '../api';
import { fetchPackage, saveBlob } from '../nativeDownload';
import { flat } from '../flat';
import { useSession } from '../session';

const foldKey = 'trackferry.apps-dl.open';
export const betaPage = 'https://github.com/madrays/trackferry/releases/tag/apple-beta';
const phoneRequirements = 'Android 8.0 起 · ARM 32/64 位同包';
export const betaRequirements = 'iOS 18+、iPadOS 18+、macOS 15+（仅 Apple 芯片）';
export const fnosRequirements = 'fnOS 1.2.0401 起 · x86-64（Intel / AMD）或 ARM64';
const androidVersion = /Android\s+(\d+)/i.exec(navigator.userAgent);
const supportedAndroid = !androidVersion || Number(androidVersion[1]) >= 8;

function NativeAppButton({ platform, children, onOpenProxy, className = 'btn btn-small' }: {
  platform: NativeAppTarget;
  children: ReactNode;
  onOpenProxy?: () => void;
  className?: string;
}) {
  const [busy, setBusy] = useState(false);
  const [ready, setReady] = useState<NativeAppPackage | null>(null);
  const [saved, setSaved] = useState<{ url: string; name: string } | null>(null);
  const [direct, setDirect] = useState(false);
  const savedRef = useRef<string>('');
  useEffect(() => () => { if (savedRef.current) URL.revokeObjectURL(savedRef.current); }, []);
  const [status, setStatus] = useState('');
  const [releaseUnavailable, setReleaseUnavailable] = useState(false);
  const { canSettings } = useSession();
  useEffect(() => {
    if (!busy) return;
    const abort = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    const finish = () => setBusy(false);
    const poll = async () => {
      try {
        const { app } = await api.nativeAppPackage(platform, abort.signal);
        if (app.phase === 'ready') { setReady(app); setStatus('正在下载 0%'); finish(); }
        else if (app.phase === 'failed') {
          setReleaseUnavailable(app.error_code === 'release_unreachable');
          setStatus(app.error || '安装包准备失败，请重试');
          finish();
        }
        else if (app.phase === 'download') {
          setStatus(app.total ? `服务器正在准备 ${Math.min(100, Math.round((app.done ?? 0) * 100 / app.total))}%` : '服务器正在准备安装包…');
          timer = setTimeout(poll, 2000);
        } else { setStatus('安装包尚未就绪，请重试'); finish(); }
      } catch {
        if (!abort.signal.aborted) { setStatus('暂时无法获取安装包，请重试'); finish(); }
      }
    };
    api.prepareNativeApp(platform, abort.signal).then(poll).catch(() => {
      if (!abort.signal.aborted) { setStatus('暂时无法准备安装包，请重试'); finish(); }
    });
    return () => { abort.abort(); clearTimeout(timer); };
  }, [busy, platform]);
  // 服务端准备好后，在页面里取回并校验，再交给浏览器保存（原因见 nativeDownload.ts）
  useEffect(() => {
    if (!ready) return;
    const abort = new AbortController();
    const kind = platform === 'android' ? 'apk' : 'exe';
    fetchPackage(nativeAppFileURL(platform), kind, { size: ready.size, sha256: ready.sha256 },
      (r) => setStatus(`正在下载 ${Math.round(r * 100)}%`), abort.signal)
      .then(({ blob, name }) => {
        const url = URL.createObjectURL(blob);
        savedRef.current = url;
        setSaved({ url, name });
        setStatus('已下载，没弹出保存就再点一次');
        saveBlob(url, name);
      })
      .catch((e: unknown) => {
        if (abort.signal.aborted) return;
        setReady(null);
        setDirect(true);
        setStatus(e instanceof Error && e.message ? e.message : '下载失败，请重试');
      });
    return () => abort.abort();
  }, [ready, platform]);
  return (
    <>
      {saved ? <a className={className} href={saved.url} download={saved.name}>{children}</a> :
        <button type="button" className={className} disabled={busy || !!ready} onClick={() => { setReleaseUnavailable(false); setDirect(false); setStatus('正在准备安装包…'); setBusy(true); }}>{children}</button>}
      {status && <small role="status">{status}</small>}
      {direct && <a className="link" href={nativeAppFileURL(platform)} download>换个方式直接下载</a>}
      {releaseUnavailable && (canSettings
        ? <button type="button" className="link" onClick={onOpenProxy ?? (() => location.hash = '/account/update-proxy')}>去设置代理</button>
        : <small>请管理员处理</small>)}
    </>
  );
}

export function LegacyNativeAppNotice({ onOpenProxy }: { onOpenProxy: () => void }) {
  const [supported, setSupported] = useState(false);
  useEffect(() => {
    if (!flat || !supportedAndroid) return;
    const abort = new AbortController();
    api.nativeAppPackage('android', abort.signal).then(() => setSupported(true)).catch(() => {});
    return () => abort.abort();
  }, []);
  if (!supported) return null;
  return (
    <section className="notice">
      <strong>有原生版 App 了</strong>
      <p>{phoneRequirements}。覆盖安装后会保留服务端地址，请重新登录一次。如果此处无法保存 APK，请在手机浏览器打开同一服务端，到「设置 → 关于 → 下载客户端」下载。</p>
      <NativeAppButton platform="android" onOpenProxy={onOpenProxy}>下载安卓原生版</NativeAppButton>
    </section>
  );
}

export function useAppsDownload(requested = false) {
  const [open, setOpen] = useState(() => localStorage.getItem(foldKey) === '1');
  useEffect(() => { if (requested) setOpen(true); }, [requested]);
  const toggle = () => setOpen((o) => {
    try { localStorage.setItem(foldKey, o ? '0' : '1'); } catch { /* 存不下就只在这次生效 */ }
    return !o;
  });
  return { open, toggle };
}

export function AppsDownload({ className = '', open, toggle }: { className?: string; open: boolean; toggle: () => void }) {
  const [version, setVersion] = useState('');
  const listId = useId();
  useEffect(() => {
    api.session().then((s) => setVersion(s.build?.version ?? '')).catch(() => {});
  }, []);

  const stable = /^\d+\.\d+\.\d+$/.test(version);
  const base = `https://github.com/madrays/trackferry/releases/download/v${version}`;
  const items: { title: string; note: string; icon: ReactNode; get: { label: string; file: string; tip: string }[] }[] = [
    {
      title: '电视盒子', note: 'Android 6.0 起 · 电视、盒子和可装 APK 的安卓车机，按系统位数选 ARM 包',
      icon: <><rect x="2.5" y="4" width="19" height="13" rx="2" /><path d="M8.5 20.5h7M12 17v3.5" /></>,
      get: [
        { label: '64 位', file: `trackferry-tv-${version}-android-arm64-v8a.apk`, tip: 'arm64-v8a' },
        { label: '32 位', file: `trackferry-tv-${version}-android-armeabi-v7a.apk`, tip: 'armeabi-v7a' },
      ],
    },
    {
      title: '飞牛 NAS', note: fnosRequirements,
      icon: <><rect x="4" y="3" width="16" height="7.5" rx="1.8" /><rect x="4" y="13.5" width="16" height="7.5" rx="1.8" /><path d="M8 6.75h.01M8 17.25h.01M12 6.75h4M12 17.25h4" /></>,
      get: [
        { label: 'x86-64', file: `trackferry-${version}-fnos-x86.fpk`, tip: 'Intel / AMD 的 64 位处理器' },
        { label: 'ARM64', file: `trackferry-${version}-fnos-arm.fpk`, tip: 'ARM64 处理器的飞牛' },
      ],
    },
  ];
  const arrow = <svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="M8 2.5v8M4.5 7.5 8 11l3.5-3.5M3 13.5h10" /></svg>;

  return (
    <section className={`apps-dl ${className}`}>
      <header>
        <button type="button" className="apps-dl-fold" aria-expanded={open} aria-controls={listId} onClick={toggle}>
          <h3>下载客户端</h3>
          <small className="apps-dl-summary">{stable && <span>安卓 · Windows · 电视 · 飞牛 · </span>}iOS 已开放内测</small>
          <svg className="apps-dl-chev" viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><path d="m4 6 4 4 4-4" /></svg>
        </button>
        {stable && <a className="apps-dl-all" href="https://github.com/madrays/trackferry/releases" target="_blank" rel="noreferrer"><b>v{version}</b>所有版本 ↗</a>}
      </header>
      {open && <div id={listId} className="apps-dl-body">
      <ul>
        {stable && supportedAndroid && <li>
<span className="app-glyph"><svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><rect x="6.5" y="2.5" width="11" height="19" rx="2.5" /><path d="M10.5 18.5h3" /></svg></span>
          <div className="app-name"><b>安卓手机</b><small>{phoneRequirements} · 可覆盖安装</small></div>
          <div className="app-get"><NativeAppButton platform="android" className="app-get-btn">{arrow}APK</NativeAppButton></div>
        </li>}
        {stable && <li>
<span className="app-glyph"><svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true"><rect x="4" y="4.5" width="16" height="11.5" rx="1.6" /><path d="M2 19.5h20" /></svg></span>
          <div className="app-name"><b>Windows</b><small>Windows 10 2004（内部版本 19041）起，含 Windows 11 · x64</small></div>
          <div className="app-get"><NativeAppButton platform="windows" className="app-get-btn">{arrow}安装包</NativeAppButton></div>
        </li>}
        <li className="app-beta">
          <span className="app-glyph"><svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" aria-hidden="true"><rect x="5" y="2" width="14" height="20" rx="3" /><path d="M10.5 5h3M10 19h4" /></svg></span>
          <div className="app-name"><b>iOS 内测</b>
            <div id={`${listId}-eligibility`}><span>{betaRequirements}</span><small>仅限老祖，凭满 ¥20 的微信赞赏单号激活</small></div>
          </div>
          <div className="app-get">
            <a className="app-beta-link" href={betaPage} target="_blank" rel="noopener noreferrer" aria-label="查看内测（iOS，在新窗口打开）" aria-describedby={`${listId}-eligibility`}>查看内测 <span aria-hidden="true">↗</span></a>
          </div>
        </li>
        {stable && items.map((it) => (
          <li key={it.title}>
            <span className="app-glyph"><svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">{it.icon}</svg></span>
            <div className="app-name"><b>{it.title}</b><small>{it.note}</small></div>
            <div className="app-get">
              {it.get.map((g) => (
                <a key={g.file} href={`${base}/${g.file}`} target="_blank" rel="noreferrer" title={`${g.file}（${g.tip}）`} aria-label={`${it.title} ${g.label}`}>{arrow}{g.label}</a>
              ))}
            </div>
          </li>
        ))}
      </ul>
      {stable && <p className="apps-dl-foot">升级服务端前建议先备份数据目录。Windows 首次安装若提示「已保护你的电脑」，核对来源后点「更多信息」→「仍要运行」。电视、盒子和车机即使用了 64 位处理器，只要装的是 32 位系统，就选 32 位包。</p>}
      </div>}
    </section>
  );
}
