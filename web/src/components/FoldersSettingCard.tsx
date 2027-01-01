import { useCallback, useEffect, useRef, useState } from 'react';
import { api, ApiError, type FolderTreeResponse } from '../api';
import { SOURCES_CHANGED } from './LibrarySync';
import { Setting, type Light } from './Setting';

export function FoldersSettingCard() {
  const [tree, setTree] = useState<Pick<FolderTreeResponse, 'enabled' | 'available' | 'missing_sources'> | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  // 读和开关可能交错：只认最后发出的那次，晚到的旧结果不能盖掉新状态。
  const seq = useRef(0);
  const load = useCallback(async () => {
    const mine = ++seq.current;
    try {
      const data = await api.foldersSummary();
      if (mine !== seq.current) return;
      setTree(data);
      setError(null);
    } catch (e) {
      if (mine !== seq.current) return;
      setError((e as ApiError).message);
    }
  }, []);

  useEffect(() => { void load(); }, [load]);
  useEffect(() => {
    addEventListener(SOURCES_CHANGED, load);
    return () => removeEventListener(SOURCES_CHANGED, load);
  }, [load]);

  const toggle = async (next: boolean) => {
    setBusy(true);
    setError(null);
    const mine = ++seq.current;
    try {
      const res = await api.setFoldersEnabled(next);
      if (mine !== seq.current) return;
      setTree((cur) => cur ? { ...cur, enabled: res.folders_enabled, available: res.folders_available } : cur);
      dispatchEvent(new CustomEvent(SOURCES_CHANGED));
    } catch (e) {
      setError((e as ApiError).message);
    } finally {
      setBusy(false);
    }
  };

  const enabled = tree?.enabled ?? true;
  const available = !!tree?.available;
  const missing = tree?.missing_sources ?? [];
  const light: Light = !tree ? 'off' : !enabled ? 'off' : available ? 'ok' : 'warn';
  const state = !tree ? undefined : !enabled ? '已隐藏' : available ? '可用' : '暂无路径';

  return (
    <Setting
      id="folders-view"
      title="文件夹视图"
      light={light}
      state={state}
      says="按目录浏览歌曲和 MV"
      toggle={{ on: enabled, onToggle: toggle, busy, label: enabled ? '隐藏文件夹视图' : '显示文件夹视图' }}
    >
      <p className="hint">
        歌曲可以顺序播放、跨设备续播或排除随机。MV 单独播放，没有配到歌曲也能看。
      </p>
      {missing.length > 0 && (
        <p className="hint">
          当前以下曲库来源未返回文件路径，未出现在目录树中：<b>{missing.join('、')}</b>（如使用 Jellyfin / Emby 普通账号，部分版本会隐藏文件路径，可改用管理员账号或 API Key 重新连接，或在曲库中重新同步一次）。
        </p>
      )}
      {error && <p className="field-error" role="alert">{error}</p>}
    </Setting>
  );
}
