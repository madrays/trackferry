import { useCallback, useEffect, useMemo, useState } from 'react';
import { createPortal } from 'react-dom';
import { api, ApiError, type SongRef } from '../api';
import { MAX_BATCH_SONGS, orderedSelectedIds, pruneSelection, toggleAllSelection, toggleSelection } from '../batchSelection';
import { AddToSheet } from './AddTo';
import { useToast } from './Toast';
import './batch-tracks.css';

export interface TrackSelection {
  active: boolean;
  selected: ReadonlySet<number>;
  onToggle: (id: number) => void;
}

export interface BatchTrackController {
  active: boolean;
  selected: ReadonlySet<number>;
  selectedCount: number;
  totalCount: number;
  allSelected: boolean;
  selectedSongs: SongRef[];
  enter: () => void;
  exit: () => void;
  toggle: (id: number) => void;
  toggleAll: () => void;
  selection: TrackSelection;
}

const selectGlyph = (
  <svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    <rect x="3" y="3.5" width="14" height="13" rx="3" />
    <path d="m7 10 2.2 2.2L13.5 8" />
  </svg>
);

const listAddGlyph = (
  <svg viewBox="0 0 20 20" width="16" height="16" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" aria-hidden="true">
    <path d="M2.5 5h10.5M2.5 10h10.5M2.5 15h6.5M15.5 11v7M12 14.5h7" />
  </svg>
);

export function useTrackSelection(tracks: readonly { id: number }[], resetKey = ''): BatchTrackController {
  const [active, setActive] = useState(false);
  const [selected, setSelected] = useState<Set<number>>(() => new Set());

  const trackIds = useMemo(() => tracks.map((t) => t.id), [tracks]);

  useEffect(() => {
    setActive(false);
    setSelected(new Set());
  }, [resetKey]);

  useEffect(() => {
    setSelected((cur) => {
      if (cur.size === 0) return cur;
      const next = pruneSelection(cur, trackIds);
      return next.size === cur.size ? cur : next;
    });
  }, [trackIds]);

  const enter = useCallback(() => {
    setActive(true);
  }, []);

  const exit = useCallback(() => {
    setActive(false);
    setSelected(new Set());
  }, []);

  const toggle = useCallback((id: number) => {
    setSelected((cur) => toggleSelection(cur, id));
  }, []);

  const toggleAll = useCallback(() => {
    setSelected((cur) => toggleAllSelection(cur, trackIds));
  }, [trackIds]);

  const orderedIds = useMemo(() => orderedSelectedIds(tracks, selected), [tracks, selected]);
  const selectedSongs = useMemo<SongRef[]>(() => orderedIds.map((track_id) => ({ track_id })), [orderedIds]);
  const allSelected = trackIds.length > 0 && trackIds.every((id) => selected.has(id));
  const selection = useMemo<TrackSelection>(() => ({ active, selected, onToggle: toggle }), [active, selected, toggle]);

  return {
    active,
    selected,
    selectedCount: orderedIds.length,
    totalCount: trackIds.length,
    allSelected,
    selectedSongs,
    enter,
    exit,
    toggle,
    toggleAll,
    selection,
  };
}

export function BatchSelectButton({ batch, className = '' }: { batch: BatchTrackController; className?: string }) {
  if (batch.totalCount === 0) return null;
  return (
    <button
      type="button"
      className={`batch-toggle-btn ${batch.active ? 'on' : ''} ${className}`.trim()}
      aria-pressed={batch.active}
      onClick={batch.active ? batch.exit : batch.enter}
    >
      {selectGlyph}
      <span>{batch.active ? '完成' : '多选'}</span>
    </button>
  );
}

export function BatchActionBar({ batch }: { batch: BatchTrackController }) {
  const [adding, setAdding] = useState(false);
  const [toast, say] = useToast();

  useEffect(() => {
    if (!batch.active) {
      setAdding(false);
      return;
    }
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !adding) batch.exit();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [batch, adding]);

  const openAdd = () => {
    if (batch.selectedCount === 0) return;
    if (batch.selectedCount > MAX_BATCH_SONGS) {
      say({ tone: 'bad', text: `单次最多选择 ${MAX_BATCH_SONGS} 首歌曲` });
      return;
    }
    setAdding(true);
  };

  return (
    <>
      {batch.active && createPortal(
        <div className="batch-bar glass" role="region" aria-label="批量操作">
          <div className="batch-bar-info">
            <strong className="num">已选 {batch.selectedCount.toLocaleString('zh-CN')} 首</strong>
            <button type="button" className="batch-bar-link" onClick={batch.toggleAll}>
              {batch.allSelected ? '取消全选' : `全选 (${batch.totalCount.toLocaleString('zh-CN')})`}
            </button>
          </div>
          <div className="batch-bar-acts">
            <button type="button" className="btn btn-small btn-quiet" onClick={batch.exit}>取消</button>
            <button
              type="button"
              className="btn btn-small btn-primary"
              disabled={batch.selectedCount === 0}
              onClick={openAdd}
            >
              {listAddGlyph}
              <span>加入歌单</span>
            </button>
          </div>
        </div>,
        document.body,
      )}
      {adding && batch.selectedSongs.length > 0 && (
        <AddToSheet
          songs={batch.selectedSongs}
          title={`已选的 ${batch.selectedSongs.length} 首歌`}
          onClose={() => setAdding(false)}
          onDone={batch.exit}
          say={say}
        />
      )}
      {toast}
    </>
  );
}

/** One-click button in folder hero to add all songs in the folder (including subfolders when needed) to a playlist. */
export function FolderAddAllButton({
  folderID,
  folderName,
  directTracks,
  totalTracks,
  directList,
}: {
  folderID: string;
  folderName: string;
  directTracks: number;
  totalTracks: number;
  directList: readonly { id: number }[];
}) {
  const [busy, setBusy] = useState(false);
  const [songs, setSongs] = useState<SongRef[] | null>(null);
  const [toast, say] = useToast();
  if (totalTracks <= 0) return null;

  const open = async () => {
    if (busy) return;
    if (totalTracks > MAX_BATCH_SONGS) {
      say({ tone: 'bad', text: `单次最多加入 ${MAX_BATCH_SONGS} 首，请进入子目录操作` });
      return;
    }
    if (totalTracks === directTracks && directList.length === directTracks) {
      setSongs(directList.map((t) => ({ track_id: t.id })));
      return;
    }
    setBusy(true);
    try {
      const detail = await api.folderDetail(folderID, { only: 'recursive' });
      const list = (detail.tracks ?? []).map((t) => ({ track_id: t.id }));
      if (list.length === 0) {
        say({ tone: 'bad', text: '当前目录下没有可加入的歌曲' });
      } else {
        setSongs(list);
      }
    } catch (e) {
      say({ tone: 'bad', text: (e as ApiError).message });
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <button
        type="button"
        className="btn btn-small btn-quiet folder-add-all-btn"
        disabled={busy}
        onClick={() => void open()}
      >
        {busy ? <span className="spinner spinner-tiny" aria-hidden="true" /> : listAddGlyph}
        <span>加入歌单</span>
      </button>
      {songs && (
        <AddToSheet
          songs={songs}
          title={`「${folderName}」的 ${songs.length} 首歌`}
          onClose={() => setSongs(null)}
          say={say}
        />
      )}
      {toast}
    </>
  );
}
