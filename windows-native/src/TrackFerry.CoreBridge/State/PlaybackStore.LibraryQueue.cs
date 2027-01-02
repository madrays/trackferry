using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

public sealed partial class PlaybackStore
{
    private const int QueuePageSize = ListRules.Page;
    private static readonly TrackItem UnavailableTrack = new(
        "", "曲目已移出曲库", "", "", "", "", TimeSpan.Zero, "", 0, 0, 0,
        null, 0, 0, false, false, false, "曲库", "", IsMissing: true);

    private LibraryPlaybackQueue? _libraryQueue;
    private LibraryPlaybackQueue? _savedLibraryQueue;
    private int _libraryCount;
    private int _libraryOffset;
    private int _libraryIndex = -1;
    private int _savedLibraryCount;
    private int _savedLibraryOffset;
    private int _savedLibraryIndex;
    private long _queueRequest;
    private int _queueRevision;
    private long _choosingLibrary = -1;
    private ulong _shuffleSeed = NewShuffleSeed();
    private ulong _savedShuffleSeed;

    public int QueueTotalCount => _libraryQueue is not null ? _libraryCount
        : ActiveOutputTarget.Kind != OutputTargetKind.LocalDesktop && ActiveRemoteSnapshot is { Total: >= 0 } remote ? remote.Total : _queue.Count;

    /// <summary>遥控音箱时「接下来」想看多少首：先一页，滑到底再加一页，和网页、手机一样。</summary>
    public int RemoteQueueWanted { get; private set; } = ListRules.Page;

    /// <summary>音箱「接下来」还有没读回来的。</summary>
    public bool HasMoreRemoteQueue => ActiveOutputTarget.Kind != OutputTargetKind.LocalDesktop && ActiveRemoteSnapshot is { Left: > 0 };

    /// <summary>再读一页音箱的「接下来」。</summary>
    public Task ShowMoreRemoteQueueAsync(CancellationToken ct = default)
    {
        RemoteQueueWanted += ListRules.Page;
        return RefreshActiveRemoteSnapshotAsync(ct);
    }
    public int QueuePageOffset => _libraryQueue is null ? 0 : _libraryOffset;
    public bool HasPreviousQueuePage => _libraryQueue is not null && _libraryOffset > 0;
    public bool HasNextQueuePage => _libraryQueue is not null && _libraryOffset + _queue.Count < _libraryCount;
    public int QueueRevision => _queueRevision;

    public sealed record UpcomingEntry(int Revision, int Index, TrackItem Track);

    public IReadOnlyList<UpcomingEntry> PeekUpcoming(int limit = 3)
    {
        var result = new List<UpcomingEntry>();
        if (limit <= 0 || CurrentTrack is null || ActiveOutputTarget.Kind != OutputTargetKind.LocalDesktop) return result;
        var current = _libraryQueue is null ? CurrentQueueIndex : _libraryIndex;
        foreach (var index in ListRules.Upcoming(QueueTotalCount, current, PlaybackModeWire))
        {
            var track = _libraryQueue is null ? _queue[index] : _libraryQueue.Read(index, 1).Rows.FirstOrDefault();
            if (track is null || !track.CanPlay || string.IsNullOrWhiteSpace(track.Id)) continue;
            result.Add(new(QueueRevision, index, track));
            if (result.Count >= limit) break;
        }
        return result;
    }

    public Task PlayUpcomingAsync(UpcomingEntry entry)
    {
        if (entry.Revision != QueueRevision || ActiveOutputTarget.Kind != OutputTargetKind.LocalDesktop) return Task.CompletedTask;
        return _libraryQueue is null ? PlayQueueIndexAsync(entry.Index)
            : PlayLibraryIndexAsync(entry.Index, null, CancellationToken.None);
    }

    private static ulong NewShuffleSeed() => unchecked((ulong)Random.Shared.NextInt64());

    private Task RunOnUiAsync(Action action)
    {
        var completed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        RunOnUi(() =>
        {
            try { action(); completed.SetResult(); }
            catch (Exception error) { completed.SetException(error); }
        });
        return completed.Task;
    }

    public async Task PlayLargeFolderAsync(CoreMusicRepository repository, string folderId, bool recursive, string sort,
        string? trackId, FolderResumeInfo? resume, bool restart, CancellationToken ct = default)
    {
        var target = ActiveOutputTarget;
        var view = _view;
        var account = repository.AccountGeneration;
        var mode = PlaybackMode;
        var request = Interlocked.Increment(ref _queueRequest);
        bool Current() => !_disposed && !ct.IsCancellationRequested && view == _view && account == repository.AccountGeneration &&
            ReferenceEquals(repository, _repository);
        if (target.Kind == OutputTargetKind.AndroidTv)
        {
            var resumeMs = !restart && trackId == null && resume?.Recursive == recursive ? resume.PositionMs : 0;
            await PushRemoteAsync(target, "", 0, TimeSpan.FromMilliseconds(resumeMs), (token, _) =>
                repository.SendTvSourceAsync(target.Id, "folder", sort, MapModeToApi(mode), trackId,
                    folderId, recursive, restart, resume, token), ct).ConfigureAwait(false);
            return;
        }
        var state = await Task.Run(() => repository.ReadLargeFolderQueueAsync(folderId, recursive, sort, trackId, resume,
            restart, MapModeToApi(mode), ct), ct).ConfigureAwait(false);
        if (!Current() || request != Volatile.Read(ref _queueRequest) || mode != PlaybackMode) return;
        if (!state.Tracks[state.Index].CanPlay) throw new InvalidDataException("这首歌暂时无法播放");
        var position = TimeSpan.FromSeconds(state.Position);
        if (target.Kind != OutputTargetKind.LocalDesktop)
        {
            var start = trackId == null && (restart || resume == null) && state.Position == 0 && state.Index == 0 ? -1 : state.Index;
            await PushQueueToTargetAsync(target, state.Tracks, start, playlistId: state.PlaylistId,
                startPosition: position, ct: ct, ordered: state.Mode == PlaybackMode.Sequential).ConfigureAwait(false);
            return;
        }
        var queue = new SelectionPlaybackQueue(state.Tracks, () => account == repository.AccountGeneration, state.OriginalRanks);
        var installed = false;
        try
        {
            var at = state.Mode == PlaybackMode.Shuffle && state.OriginalRanks == null
                ? queue.Arrange(state.Index, true) : state.Index;
            var selection = queue.Select(at, QueuePageSize, 0, false, null)
                ?? throw new InvalidDataException("曲目已移走，请刷新文件夹");
            await RunOnUiAsync(() =>
            {
                if (!Current() || request != Volatile.Read(ref _queueRequest) || mode != PlaybackMode) return;
                PlaybackMode = state.Mode;
                InstallLibraryQueue(queue, selection, state.PlaylistId);
                installed = true;
            }).ConfigureAwait(false);
            if (installed) await PlayLibrarySelectionAsync(queue, selection, request, position, ct).ConfigureAwait(false);
        }
        finally { if (!installed) queue.Dispose(); }
    }

    private void InstallLibraryQueue(LibraryPlaybackQueue queue, LibraryPlaybackQueue.Selection selection, string? playlistId)
    {
        DiscardPrediction();
        if (PauseAtEnd) CancelSleep();
        CloseLibraryQueue();
        _libraryQueue = queue;
        _libraryIndex = selection.Index;
        ActivePlaylistId = playlistId;
        if (playlistId != null) _playlistSessionMs = Math.Max(_lastProgressMs + 1, _utcNowProvider().ToUnixTimeMilliseconds());
        ApplyLibraryPage(selection.Page);
    }

    public async Task<bool> PlayLibraryAsync(CoreMusicRepository repository, CancellationToken ct = default,
        TrackItem? start = null, int hint = -1, OutputTarget? output = null, string filter = "",
        Func<IReadOnlyList<TrackItem>, IReadOnlyList<TrackItem>>? sort = null,
        bool catalogByName = false, bool onlineCatalog = false)
    {
        var target = output ?? ActiveOutputTarget;
        if (start is { CanPlay: false } || !ReferenceEquals(repository, _repository)) return false;
        var local = target.Kind == OutputTargetKind.LocalDesktop;
        if (!local && !_homeAllowed) return false;
        if (local && !ViewingLocal) await SelectOutputTargetAsync(target, ct);
        var scope = repository.LibraryScope;
        var account = repository.AccountGeneration;
        var view = _view;
        var request = Interlocked.Increment(ref _queueRequest);
        bool Current() => !_disposed && view == _view && !ct.IsCancellationRequested &&
            request == Volatile.Read(ref _queueRequest) && scope == repository.LibraryScope && account == repository.AccountGeneration;
        Volatile.Write(ref _choosingLibrary, request);
        LibraryPlaybackQueue? queue = null;
        try
        {
            if (target.Kind == OutputTargetKind.AndroidTv && onlineCatalog && start != null && filter.Length == 0 && sort == null)
                return await PushRemoteAsync(target, start.Title, 0, TimeSpan.Zero, (token, _) =>
                    repository.SendTvSourceAsync(target.Id, "library", catalogByName ? "name" : "added",
                        MapModeToApi(PlaybackMode), start.Id, null, false, false, null, token), ct).ConfigureAwait(false);
            if (catalogByName && start != null)
                queue = await Task.Run(() => repository.OpenByNameAsync(scope, start, onlineCatalog, ct), ct).ConfigureAwait(false);
            else if (filter.Length == 0 && sort is null)
                queue = await repository.OpenLibraryPlaybackQueueAsync(ct).ConfigureAwait(false);
            queue ??= await Task.Run(() => repository.OpenSelectionAsync(scope, filter, sort, ct), ct).ConfigureAwait(false);
            if (!Current()) return false;
            var candidate = queue;
            var shuffle = PlaybackMode == PlaybackMode.Shuffle && local;
            var selection = await Task.Run(() =>
            {
                int at = start is null ? -1 : candidate.Locate(start.Id, hint, ct);
                if (start != null && at < 0) return null;
                if (shuffle) candidate.Arrange(at, true);
                return candidate.Select(shuffle ? 0 : Math.Max(at, 0), QueuePageSize, start == null ? 1 : 0, shuffle, null);
            }, ct).ConfigureAwait(false);
            if (!Current()) return false;
            if (selection is null || !selection.Track.CanPlay || start != null && selection.Track.Id != start.Id)
                throw new InvalidDataException("这首歌已不可用，请刷新曲库");
            if (!local)
            {
                var rows = await Task.Run(() => candidate.Complete(ct), ct).ConfigureAwait(false);
                return Current() && await PushQueueToTargetAsync(target, rows, start == null ? -1 : selection.Index, "全部歌曲", ct: ct).ConfigureAwait(false);
            }
            await RunOnUiAsync(() =>
            {
                if (!Current()) return;
                InstallLibraryQueue(candidate, selection, null);
                queue = null;
            }).ConfigureAwait(false);
            if (!Current() || !ReferenceEquals(candidate, _libraryQueue)) return false;
            await PlayLibrarySelectionAsync(candidate, selection, request, null, ct).ConfigureAwait(false);
            return Current() && IsPlaying;
        }
        catch (OperationCanceledException) { return false; }
        catch (Exception error) when (error is IOException or InvalidDataException or InvalidOperationException or System.Text.Json.JsonException or KeyNotFoundException)
        {
            if (Current()) await RunOnUiAsync(() => StatusBanner = error is InvalidDataException
                ? error.Message : "读取曲库播放队列失败，请重试").ConfigureAwait(false);
            return false;
        }
        finally
        {
            Interlocked.CompareExchange(ref _choosingLibrary, -1, request);
            queue?.Dispose();
        }
    }

    public async Task BrowseQueuePageAsync(int direction, CancellationToken ct = default)
    {
        var library = _libraryQueue;
        if (library is null || direction == 0) return;
        var offset = Math.Clamp(_libraryOffset + direction * QueuePageSize, 0, (_libraryCount - 1) / QueuePageSize * QueuePageSize);
        var revision = QueueRevision;
        try
        {
            var page = await Task.Run(() => library.Read(offset, QueuePageSize), ct).ConfigureAwait(false);
            await RunOnUiAsync(() =>
            {
                if (ReferenceEquals(library, _libraryQueue) && revision == QueueRevision) ApplyLibraryPage(page, keepPrediction: true);
            }).ConfigureAwait(false);
        }
        catch (ObjectDisposedException) { }
        catch (Exception e) when (e is IOException or InvalidDataException) { }
    }

    private void ApplyLibraryPage(LibraryPlaybackQueue.Page page, bool keepPrediction = false)
    {
        _libraryCount = page.Count;
        _libraryOffset = page.Offset;
        _queue.Clear();
        foreach (var track in page.Rows) _queue.Add(track is null ? UnavailableTrack : SyncFavorite(track));
        UpdateVisibleQueuePosition();
        NotifyQueueChanged(keepPrediction);
    }

    private void UpdateVisibleQueuePosition()
    {
        var relative = _libraryIndex - _libraryOffset;
        CurrentQueueIndex = relative >= 0 && relative < _queue.Count ? relative : -1;
    }

    private void ApplyExplicitQueue(IReadOnlyList<TrackItem> tracks, int current)
    {
        _remotePicks = null; // 换了列表，旧的音箱格子对不上了；读远端状态时再按新列表配
        var normalized = tracks.Select(SyncFavorite).ToArray();
        var selected = _clientQueue?.Reset(normalized, current, _shuffleSeed) ?? current;
        _queue.Clear();
        foreach (var track in normalized) _queue.Add(track);
        CurrentQueueIndex = selected;
    }

    private void NotifyQueueChanged(bool keepPrediction = false)
    {
        if (!keepPrediction) DiscardPrediction();
        _queueRevision++;
        OnPropertyChanged(nameof(QueueRevision));
        OnPropertyChanged(nameof(QueueTotalCount));
        OnPropertyChanged(nameof(QueuePageOffset));
        OnPropertyChanged(nameof(HasNextQueuePage));
        OnPropertyChanged(nameof(HasPreviousQueuePage));
    }

    private void CloseLibraryQueue()
    {
        _libraryQueue?.Dispose();
        _libraryQueue = null;
        _libraryIndex = -1;
        _libraryOffset = 0;
        _libraryCount = 0;
        _shuffleSeed = NewShuffleSeed();
    }

    private async Task PlayLibraryIndexAsync(
        int index, TimeSpan? position, CancellationToken ct, int step = 0, bool wrap = false, ulong? shuffleSeed = null,
        long? endedGeneration = null, bool resume = false)
    {
        YieldPreload();
        var view = _view;
        var request = ViewingLocal ? Interlocked.Increment(ref _queueRequest) : Volatile.Read(ref _queueRequest);
        var library = LocalLibrary;
        if (library is null) return;
        bool Current() => ReferenceEquals(library, LocalLibrary) && QueueRequestCurrent(view, request, endedGeneration);
        Volatile.Write(ref _choosingLibrary, request);
        try
        {
            var selection = await Task.Run(() => library.Select(index, QueuePageSize, step, wrap, shuffleSeed), ct).ConfigureAwait(false);
            if (ct.IsCancellationRequested) return;
            if (selection is null)
            {
                Task? stop = null;
                await RunOnUiAsync(() =>
                {
                    if (!Current() || !CanPublish(view, endedGeneration)) return;
                    if (step == 0 && shuffleSeed is null) StatusBanner = "这首歌已移出曲库。";
                    else stop = FinishLocalQueueAsync(ct, isManual: endedGeneration == null);
                }).ConfigureAwait(false);
                if (stop != null) await stop.ConfigureAwait(false);
                return;
            }
            await PlaySelectionAsync(() =>
            {
                if (!Current()) return null;
                if (ViewingLocal)
                {
                    _libraryIndex = selection.Index;
                    ApplyLibraryPage(selection.Page, keepPrediction: true);
                }
                else
                {
                    _savedLocalQueue = selection.Page.Rows.Select(row => row ?? UnavailableTrack).ToList();
                    _savedLibraryOffset = selection.Page.Offset;
                    _savedLibraryIndex = selection.Index;
                    _savedLocalQueueIndex = selection.Index - selection.Page.Offset;
                }
                return selection.Track;
            }, null, position, ct, endedGeneration: endedGeneration, resume: resume).ConfigureAwait(false);
        }
        catch (ObjectDisposedException) { }
        catch (Exception e) when (e is IOException or InvalidDataException)
        {
            if (request == Volatile.Read(ref _queueRequest))
                await RunOnUiAsync(() => StatusBanner = "读取曲库播放队列失败。").ConfigureAwait(false);
        }
        finally { Interlocked.CompareExchange(ref _choosingLibrary, -1, request); }
    }

    private async Task PlayLibrarySelectionAsync(
        LibraryPlaybackQueue library, LibraryPlaybackQueue.Selection selection, long request, TimeSpan? position, CancellationToken ct)
    {
        if (ViewingLocal && ReferenceEquals(library, _libraryQueue) && request == Volatile.Read(ref _queueRequest))
            await PlayResolvedTrackAsync(selection.Track, position, ct).ConfigureAwait(false);
    }

    private void EditLibraryQueue(Func<LibraryPlaybackQueue, int> edit, int current)
    {
        if (_libraryQueue is not { } library) return;
        Interlocked.Increment(ref _queueRequest);
        try
        {
            var count = edit(library);
            _libraryIndex = current;
            var offset = Math.Min(_libraryOffset, Math.Max(0, (count - 1) / QueuePageSize * QueuePageSize));
            ApplyLibraryPage(library.Read(offset, QueuePageSize));
        }
        catch (Exception e) when (e is IOException or InvalidDataException) { StatusBanner = "曲库播放队列更新失败。"; }
    }

    public void RetainCurrentQueueTrack()
    {
        YieldPreload();
        if (CurrentTrack is not { } track) return;
        Interlocked.Increment(ref _queueRequest);
        CloseLibraryQueue();
        ApplyExplicitQueue([track], 0);
        NotifyQueueChanged();
    }
}
