using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

public sealed partial class PlaybackStore
{
    public sealed record QueueHit(int Revision, int Index, TrackItem Song, bool Playing)
    {
        public string Label => $"{Index + 1}  {(Playing ? "▶ " : "")}{Song.Title} · {Song.ArtistName} · {Song.AlbumTitle}";
    }

    public async Task<IReadOnlyList<QueueHit>> SearchQueueAsync(string text, CancellationToken ct)
    {
        var query = text.Trim();
        var revision = QueueRevision;
        var view = _view;
        var library = _libraryQueue;
        var current = library == null ? CurrentQueueIndex : _libraryIndex;
        var rows = library == null ? _queue.ToArray() : [];
        return await Task.Run(() =>
        {
            var matches = new List<QueueHit>();
            IEnumerable<(int Index, TrackItem? Track)> source = library?.Entries(ct) ??
                rows.Select((row, index) => (index, (TrackItem?)row));
            foreach (var (index, item) in source)
            {
                if (revision != QueueRevision || view != _view) throw new InvalidDataException("队列已变化，请重试");
                ct.ThrowIfCancellationRequested();
                var track = item ?? UnavailableTrack;
                if (query.Length == 0 || track.Title.Contains(query, StringComparison.OrdinalIgnoreCase) ||
                    track.ArtistName.Contains(query, StringComparison.OrdinalIgnoreCase) ||
                    track.AlbumTitle.Contains(query, StringComparison.OrdinalIgnoreCase))
                    matches.Add(new(revision, index, track, current == index));
            }
            return (IReadOnlyList<QueueHit>)matches;
        }, ct).ConfigureAwait(false);
    }

    public IReadOnlyList<TrackItem> RelatedPicks(IEnumerable<TrackItem> songs)
    {
        if (!ViewingLocal || CurrentTrack == null) return [];
        var index = _libraryQueue == null ? CurrentQueueIndex : _libraryIndex;
        IEnumerable<TrackItem?> Window(int offset, int count) => _libraryQueue != null
            ? _libraryQueue.Read(offset, count).Rows : _queue.Skip(offset).Take(count).Cast<TrackItem?>();
        var recent = Window(Math.Max(0, index - 10), 21).Concat(Window(Math.Max(0, QueueTotalCount - 10), 10));
        var ids = new HashSet<string>();
        var titles = new HashSet<(string, string)>();
        bool Take(TrackItem t) => ids.Add(t.Id) && titles.Add((t.Title.Trim().ToUpperInvariant(), t.ArtistName.Trim().ToUpperInvariant()));
        Take(CurrentTrack);
        foreach (var track in recent.OfType<TrackItem>()) Take(track);
        return songs.Where(t => t.CanPlay && t.Id.Length > 0 && Take(t)).ToArray();
    }

    public int AppendRelated(IReadOnlyList<TrackItem> songs, Func<bool> current)
    {
        if (!current() || !ViewingLocal || songs.Count == 0 || QueueTotalCount + songs.Count > ListRules.MaxQueue) return 0;
        var picks = RelatedPicks(songs);
        if (picks.Count != songs.Count) return 0;
        var before = QueueTotalCount;
        foreach (var song in picks) EnqueueEnd(song);
        return QueueTotalCount - before;
    }

    public Func<bool> CaptureQueue()
    {
        var view = _view;
        var revision = QueueRevision;
        var request = _queueRequest;
        var current = CurrentTrack?.Id;
        var index = _libraryQueue == null ? CurrentQueueIndex : _libraryIndex;
        return () => !_disposed && view == _view && revision == QueueRevision && request == _queueRequest &&
            current == CurrentTrack?.Id && index == (_libraryQueue == null ? CurrentQueueIndex : _libraryIndex);
    }

    public async Task<IReadOnlyList<TrackItem>> PlaylistQueueAsync(CancellationToken ct)
    {
        var current = CaptureQueue();
        IReadOnlyList<TrackItem> rows;
        if (_libraryQueue is { } library)
            rows = await Task.Run(() => library.Entries(ct).Select(row => row.Track ?? UnavailableTrack).ToArray(), ct);
        else if (ViewingLocal) rows = _queue.ToArray();
        else if (_homeAllowed && ActiveRemoteSnapshot is { } snap)
        {
            if (snap.Whole) rows = FullRemote(snap).Rows;
            else if (_repository is CoreMusicRepository core)
                rows = (await core.ReceiveQueueAsync(ActiveOutputTarget, snap, ct)).Tracks;
            else throw new InvalidDataException("当前设备没有提供完整列表");
        }
        else throw new InvalidDataException("请先打开一个列表");
        ct.ThrowIfCancellationRequested();
        if (!current()) throw new InvalidDataException("队列已变化，请重试");
        if (rows.Count == 0) throw new InvalidDataException("列表为空");
        return rows;
    }

    public Task JumpAsync(QueueHit row, CancellationToken ct)
    {
        if (ViewingLocal) YieldPreload();
        if (row.Revision != QueueRevision || !row.Song.CanPlay || row.Song.Id.Length == 0)
            throw new InvalidDataException("这首歌已不可用，请重新查询");
        if (!ViewingLocal && (ActiveRemoteSnapshot == null || !_homeAllowed ||
            (IsTvOrCast(ActiveOutputTarget.Kind) ? string.IsNullOrEmpty(ActiveRemoteSnapshot.Revision)
                : _remotePicks == null || row.Index >= _remotePicks.Count || _remotePicks[row.Index] == null)))
            throw new InvalidDataException("设备未提供跳转位置，请刷新后重试");
        return _libraryQueue == null ? PlayQueueIndexAsync(row.Index, ct: ct) : PlayLibraryIndexAsync(row.Index, null, ct);
    }

    public async Task<ApiActionResult> RemoveSelectedAsync(IReadOnlyList<QueueHit> hits, CancellationToken ct = default)
    {
        if (_libraryQueue is not { } library || hits.Count < 2) return RemoveSelected(hits);
        if (!ViewingLocal || hits.Any(hit => hit.Revision != QueueRevision || hit.Index < 0 ||
            hit.Index >= _libraryCount || hit.Index == _libraryIndex)) return new(false, "请重新选择，保留当前歌曲");
        var revision = QueueRevision;
        var request = Volatile.Read(ref _queueRequest);
        var remove = hits.Select(hit => hit.Index).ToHashSet();
        var index = _libraryIndex - remove.Count(at => at < _libraryIndex);
        // 原生单项删除会依次挪动后面的每一行。多选只在后台扫一次，完成之前保留原队列。
        var candidate = await Task.Run(() => new SelectionPlaybackQueue(library.Entries(ct)
            .Where(item => !remove.Contains(item.Index)).Select(item => item.Track ?? UnavailableTrack)), ct);
        YieldPreload();
        if (ct.IsCancellationRequested || !ViewingLocal || revision != QueueRevision || !ReferenceEquals(_libraryQueue, library) ||
            request != Volatile.Read(ref _queueRequest))
        {
            candidate.Dispose();
            return new(false, "队列已变化，请重新选择");
        }
        var offset = Math.Min(_libraryOffset, Math.Max(0, (_libraryCount - remove.Count - 1) / QueuePageSize * QueuePageSize));
        var next = candidate.Read(offset, QueuePageSize);
        if (next.Count != _libraryCount - remove.Count) { candidate.Dispose(); return new(false, "队列已变化，请重新选择"); }
        Interlocked.Increment(ref _queueRequest);
        _libraryQueue = candidate;
        _libraryIndex = index;
        ApplyLibraryPage(next);
        library.Dispose();
        return new(true, $"已移出 {remove.Count} 首");
    }

    private ApiActionResult RemoveSelected(IReadOnlyList<QueueHit> hits)
    {
        YieldPreload();
        if (!ViewingLocal) return new(false, "设备只支持逐首移出，请使用行尾按钮");
        var current = _libraryQueue == null ? CurrentQueueIndex : _libraryIndex;
        if (hits.Count == 0 || hits.Any(r => r.Revision != QueueRevision || r.Index < 0 || r.Index >= QueueTotalCount))
            return new(false, "队列已变化，请重新选择");
        if (hits.Any(r => r.Index == current)) return new(false, "请取消选择正在播放的歌");
        var indices = hits.Select(r => r.Index).Distinct().OrderDescending().ToArray();
        Interlocked.Increment(ref _queueRequest);
        if (_libraryQueue is { } library)
        {
            try
            {
                var count = _libraryCount;
                foreach (int index in indices)
                {
                    count = library.Remove(index);
                    if (index < _libraryIndex) _libraryIndex--;
                }
                int offset = Math.Min(_libraryOffset, Math.Max(0, (count - 1) / QueuePageSize * QueuePageSize));
                ApplyLibraryPage(library.Read(offset, QueuePageSize));
            }
            catch (Exception e) when (e is IOException or InvalidDataException or ObjectDisposedException)
            {
                NotifyQueueChanged();
                return new(false, "队列更新中断，请重新检查列表");
            }
        }
        else
        {
            foreach (int index in indices)
            {
                CurrentQueueIndex = _clientQueue?.Remove(index).Current ?? QueueRules.Remove(_queue.Count, CurrentQueueIndex, index);
                _queue.RemoveAt(index);
            }
            NotifyQueueChanged();
        }
        return new(true, $"已移出 {indices.Length} 首");
    }
}
