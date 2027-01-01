import { clearPreload, setPreload, usePreload } from '../here';
import { MB, type PreloadPrefs } from '../preload';
import { Row, Seg } from './QualityCard';
import { Setting, WavesIcon } from './Setting';

const networks = [
  { value: 'off', label: '关闭' },
  { value: 'unmetered', label: '仅非计费网络' },
  { value: 'all', label: '允许移动数据' },
] as const;

function size(bytes: number) {
  if (bytes === 0) return '0 MB';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < MB) return `${Math.ceil(bytes / 1024)} KB`;
  return `${(bytes / MB).toFixed(1)} MB`;
}

/** 纯听模式的播放设置和家庭模式的设置卡共用这几项。 */
export function PreloadOptions() {
  const { prefs, network, bytes, current, ready, pending } = usePreload();
  const hint = {
    unknown: '浏览器无法判断网络类型，暂不预加载。选「允许移动数据」可在所有网络下使用。',
    metered: '当前网络可能计费，暂不预加载。选「允许移动数据」可在所有网络下使用。',
    offline: '当前已离线。已经准备好的下一首仍可播放。',
    saving: '系统已开启省流量，暂不预加载。',
    off: '只关闭提前取歌，当前播放和正常缓冲照旧。',
    allowed: prefs.network === 'all' ? '所有网络都可用，包括移动数据。开启省流量时暂停。' : '无法判断网络类型或开启省流量时暂停。',
  }[network];
  return <section className="q-tile q-preload">
    <Row title="提前准备下一首" hint={hint}>
      <Seg<PreloadPrefs['network']> label="提前准备下一首" value={prefs.network} options={[...networks]} onPick={(network) => setPreload({ network })} />
    </Row>
    <Row id="preload-time" title="预加载时机" hint={prefs.profile === 'weak'
      ? '最多提前两分钟开始，等本首缓冲更充足再取。'
      : '在最后一分钟，等本首播放稳定、有缓冲余量再取。'}>
      <Seg<PreloadPrefs['profile']> label="预加载时机" value={prefs.profile} onPick={(profile) => setPreload({ profile })}
        options={[{ value: 'normal', label: '常规' }, { value: 'weak', label: '弱网' }]} />
    </Row>
    <Row title="临时缓存上限" hint="只存本页能放下的完整歌曲，超限时照常在线播放。">
      <Seg<PreloadPrefs['mb']> label="临时缓存上限" value={prefs.mb} onPick={(mb) => setPreload({ mb })}
        options={([32, 64, 128] as const).map((value) => ({ value, label: `${value} MB` }))} />
    </Row>
    <Row title={`已用 ${size(bytes + current)}`} hint={<>
      {pending ? '正在准备下一首。' : ready ? '下一首已备好。' : '没有待播缓存。'}
      {current > 0 && `本首占用 ${size(current)}，换歌后释放。`}
    </>}>
      <button type="button" className="link" disabled={!ready && !pending} onClick={clearPreload}>清理缓存</button>
    </Row>
    <p>只影响这个浏览器的本机播放。缓冲由浏览器控制，卡顿时先保本首。清理不会中断播放，也不会删除下载的歌曲。</p>
  </section>;
}

export function PreloadCard() {
  const { prefs, network } = usePreload();
  const label = networks.find((n) => n.value === prefs.network)!.label;
  const summary = [label, prefs.profile === 'weak' ? '弱网' : '常规', `${prefs.mb} MB`];
  if (network === 'unknown') summary.push('网络类型未知，暂不预加载');
  return <Setting id="preload" title="预加载与缓存" icon={<WavesIcon />} state={label} says={summary.slice(1).join(' · ')}>
    <PreloadOptions />
  </Setting>;
}
