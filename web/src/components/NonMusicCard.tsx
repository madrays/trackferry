import { useEffect, useState, type FormEvent } from 'react';
import { api, ApiError, type NonMusicWords, type Reading } from '../api';
import { Setting } from './Setting';

const QUICK_SUGGESTIONS = ['米小圈', '小猪佩奇', '凯叔', '汪汪队', '宝宝巴士', '喜马拉雅'];

function splitWords(raw: string): string[] {
  return raw
    .split(/[\n,，、;；]+/)
    .map((s) => s.trim())
    .filter(Boolean);
}

/** 非音乐放行关键词白名单：命中后不接管，直接放行给小爱原生处理（#84）。 */
export function NonMusicCard() {
  const [data, setData] = useState<NonMusicWords | null>(null);
  const [draft, setDraft] = useState('');
  const [saving, setSaving] = useState(false);
  const [err, setErr] = useState('');
  const [okTip, setOkTip] = useState('');
  const [sample, setSample] = useState<{ text: string } | null>(null);
  const [tryText, setTryText] = useState('');
  const [tryRes, setTryRes] = useState<Reading | null>(null);
  const [trying, setTrying] = useState(false);

  useEffect(() => {
    let alive = true;
    api.nonMusicWords().then((d) => {
      if (!alive) return;
      setData(d);
    }).catch(() => { if (alive) setErr('读取放行词失败，请刷新后重试'); });
    return () => { alive = false; };
  }, []);

  // 保存后用服务端确认的词表重试，丢弃改词或改句子之前的迟到结果。
  useEffect(() => {
    setTryRes(null);
    if (!sample || saving) return;
    let alive = true;
    setTrying(true);
    api.explain(sample.text).then((r) => {
      if (alive) setTryRes(r);
    }).catch(() => {
      if (alive) setErr('暂时无法试说，请重试');
    }).finally(() => { if (alive) setTrying(false); });
    return () => { alive = false; };
  }, [sample, saving]);

  const persist = async (words: string[], off: string[] | undefined, tip: string, clearDraft = false, warning = '') => {
    if (!data || saving) return;
    setSaving(true);
    setErr(warning);
    setOkTip('');
    try {
      const saved = await api.saveNonMusicWords(words, off);
      setData(saved);
      if (clearDraft) setDraft('');
      setOkTip(tip);
    } catch (e) {
      setErr(e instanceof ApiError ? e.message : '保存失败');
    } finally {
      setSaving(false);
    }
  };

  const addRaw = (raw: string) => {
    if (!data) return;
    const incoming = splitWords(raw);
    if (!incoming.length) return;
    const valid = incoming.filter((w) => [...w].length <= 32);
    if (!valid.length) {
      setErr('单个关键词不能超过 32 个字');
      return;
    }
    const warning = valid.length < incoming.length ? `已忽略超过 32 字的词条（${incoming.length - valid.length} 个）` : '';
    const merged = [...data.custom];
    const off = data.off?.filter((w) => !valid.includes(w));
    for (const w of valid) {
      if (!data.builtin.includes(w) && !merged.some((v) => v.toLowerCase() === w.toLowerCase())) merged.push(w);
    }
    const added = merged.length - data.custom.length + (data.off?.length ?? 0) - (off?.length ?? 0);
    if (!added) {
      setErr(warning);
      setOkTip('已在放行列表中');
      return;
    }
    void persist(merged, off, `已加入 ${added} 个放行词`, true, warning);
  };

  const onSubmit = (e: FormEvent) => {
    e.preventDefault();
    addRaw(draft);
  };

  const chips = (list: NonMusicWords, builtin: boolean) => (
    <ul className="nm-chips">
      {(builtin ? list.builtin : list.custom).map((word) => {
        const off = list.off ?? [];
        const muted = builtin && off.includes(word);
        const readOnly = builtin && !list.off;
        const action = muted ? '加回' : '移除';
        return (
          <li key={word}>
            <button
              type="button"
              className={`nm-chip${muted ? ' is-off' : ''}`}
              aria-label={readOnly ? word : `${action} ${word}`}
              aria-pressed={builtin && !readOnly ? !muted : undefined}
              disabled={saving || readOnly}
              onClick={() => {
                const tip = `已${action}「${word}」`;
                if (builtin) void persist(list.custom, muted ? off.filter((w) => w !== word) : [...off, word], tip);
                else void persist(list.custom.filter((w) => w !== word), list.off, tip);
              }}
            >
              <span>{word}</span>
              {!readOnly && <span className="nm-del" aria-hidden="true">{muted ? '+' : '×'}</span>}
            </button>
          </li>
        );
      })}
    </ul>
  );

  const changed = !!(data?.off?.length || data?.custom.length);
  const stateText = data && `生效 ${data.builtin.length - (data.off?.length ?? 0) + data.custom.length} 个`;

  return (
    <Setting
      id="non-music"
      icon={
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
          <path d="M4 6h16M7 12h10M10 18h4" />
        </svg>
      }
      title="非音乐放行词"
      light={changed ? 'ok' : 'off'}
      state={stateText}
      says="点歌时，只要含有一个生效的词，就交给小爱。点掉后由 TrackFerry 找歌，曲库没有就查已开启的线上音源。都没找到就交回小爱，这时小爱可能已说完。明确说歌单、文件夹或专辑时，优先找对应列表。"
    >
      <form className="nm-add" onSubmit={onSubmit}>
        <input
          type="text"
          value={draft}
          onChange={(e) => setDraft(e.target.value)}
          placeholder="关键词，用逗号或顿号分隔"
          disabled={saving || !data}
          aria-label="新增非音乐放行关键词"
        />
        <button className="btn btn-primary" type="submit" disabled={saving || !draft.trim() || !data}>
          {saving ? '保存中…' : '添加'}
        </button>
      </form>

      <div className="nm-suggest" aria-label="常用儿童与非音乐 IP 快捷添加">
        <span className="nm-label">常用快捷：</span>
        {QUICK_SUGGESTIONS.map((w) => {
          const exists = data?.custom.includes(w) || (data?.builtin.includes(w) && !data.off?.includes(w));
          return (
            <button
              key={w}
              type="button"
              className={`nm-chip nm-chip-add${exists ? ' is-added' : ''}`}
              disabled={saving || exists || !data}
              onClick={() => addRaw(w)}
            >
              {exists ? `✓ ${w}` : `+ ${w}`}
            </button>
          );
        })}
      </div>

      {data && (
        <>
          <div className="nm-list-wrap">
            <div className="nm-head">
              <span>预设放行词{data.off?.length ? `（已关 ${data.off.length} 个）` : ''}</span>
              {data.off && (
                <button type="button" className="link" disabled={saving || !data.off.length}
                  onClick={() => void persist(data.custom, [], '已恢复全部预设')}>恢复预设</button>
              )}
            </div>
            {chips(data, true)}
            {!data.off && <p className="hint nm-empty">升级服务端后可关闭预设词。</p>}
          </div>
          <div className="nm-list-wrap">
            <div className="nm-head">
              <span>自定义放行词（{data.custom.length} / {data.max}）</span>
              {!!data.custom.length && (
                <button type="button" className="link" disabled={saving}
                  onClick={() => void persist([], data.off, '已清空自定义放行词')}>清空自定义</button>
              )}
            </div>
            {data.custom.length ? chips(data, false) : <p className="hint nm-empty">还没有自定义词。想让小爱播放「米小圈上学记」，可以加上「米小圈」。</p>}
          </div>
        </>
      )}

      {err && <p className="field-error" role="alert">{err}</p>}
      {okTip && <p className="hint nm-ok">{okTip}</p>}

      <form className="nm-try" onSubmit={(e) => {
        e.preventDefault();
        if (tryText.trim() && !saving) setSample({ text: tryText.trim() });
      }}>
        <input
          type="text"
          value={tryText}
          onChange={(e) => { setTryText(e.target.value); setSample(null); setTrying(false); }}
          placeholder="例如，播放睡前故事" maxLength={100}
          aria-label="测试放行词效果"
        />
        <button className="btn btn-quiet" type="submit" disabled={saving || trying || !tryText.trim()}>
          {trying ? '验证中…' : '试一句'}
        </button>
      </form>
      {tryRes && (
        <p role="status" className={`nm-verdict${tryRes.why === 'not_music' ? ' is-pass' : ''}`}>
          {tryRes.why === 'not_music'
            ? tryRes.word ? `含有「${tryRes.word}」，交给小爱` : '交给小爱'
            : tryRes.why === 'no_verb' || tryRes.why === 'empty'
              ? '没有听到点歌的开头，交给小爱'
              : tryRes.why === 'control' ? '这是播放控制口令' : '没有放行，TrackFerry 会按点歌口令处理'}
        </p>
      )}
    </Setting>
  );
}
