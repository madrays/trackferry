using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

public sealed record PlaybackUpdateState(
    IReadOnlyList<TrackItem> Tracks,
    int Index,
    string? PlaylistId,
    bool AllLibrary,
    string? TrackId,
    bool Playing,
    double Position,
    PlaybackMode Mode,
    ulong ShuffleSeed)
{
    public IReadOnlyList<int>? OriginalRanks { get; init; }
}

public sealed partial class PlaybackStore
{
    public Task<PlaybackUpdateState> CaptureForUpdateAsync(string orderPath) =>
        Task.Run(() => Capture(orderPath, forUpdate: true));

    // 镜像只落一份顺序表。显式列表保留全部条目和绝对位置，重复曲目不合并。
    public PlaybackUpdateState? CaptureSessionSnapshot(string? orderPath = null)
    {
        var state = Capture(orderPath, forUpdate: false);
        return state.AllLibrary || state.Tracks.Count > 0 ? state : null;
    }

    private PlaybackUpdateState Capture(string? orderPath, bool forUpdate)
    {
        var remote = !ViewingLocal && _savedLocalQueue != null;
        var library = remote ? _savedLibraryQueue : _libraryQueue;
        var current = remote ? _savedLocalTrack : CurrentTrack;
        var index = remote
            ? library == null ? _savedLocalQueueIndex : _savedLibraryIndex
            : library == null ? CurrentQueueIndex : _libraryIndex;
        var position = remote ? SavedLocalPosition : DisplayedPositionSeconds;
        if (!remote && LocalCache?.ReadTransition(consume: false) is { } next &&
            next.Generation == Volatile.Read(ref _playRequestGeneration))
        {
            current = next.Track;
            index = next.Index;
            position = _audioEngine.ReadClockSnapshot().PositionSeconds;
        }
        var mirror = library as MirrorPlaybackQueue;
        bool saveOrder = mirror != null && orderPath != null;
        var state = new PlaybackUpdateState([], index, remote ? _savedPlaylistId : ActivePlaylistId,
            saveOrder, current?.Id, forUpdate && (remote ? _savedLocalPlaying : IsPlaying),
            double.IsFinite(position) ? Math.Max(0, position) : 0,
            remote ? _savedMode : PlaybackMode, remote ? _savedShuffleSeed : _shuffleSeed);
        if (saveOrder)
        {
            Directory.CreateDirectory(Path.GetDirectoryName(orderPath!)!);
            var temp = orderPath + ".new";
            File.Delete(temp);
            try
            {
                mirror!.SaveOrder(temp);
                File.Move(temp, orderPath!, overwrite: true);
            }
            finally { File.Delete(temp); }
            return state;
        }
        var rows = library != null
            ? library.Entries(default).Select(row => row.Track ?? UnavailableTrack).ToList()
            : remote ? _savedLocalQueue!.ToList() : _queue.ToList();
        if (current != null && (index < 0 || index >= rows.Count || rows[index].Id != current.Id))
        {
            index = rows.FindIndex(t => t.Id == current.Id);
            if (index < 0) { rows.Insert(0, current); index = 0; }
        }
        return state with { Tracks = rows, Index = Math.Max(0, index),
            OriginalRanks = (library as SelectionPlaybackQueue)?.OriginalRanks() is { } ranks && ranks.Length == rows.Count ? ranks : null };
    }

    public async Task RestoreAfterUpdateAsync(PlaybackUpdateState state, string? savedOrder = null, CancellationToken ct = default)
    {
        if (!ViewingLocal || _disposed) return;
        var request = Interlocked.Increment(ref _queueRequest);
        var view = _view;
        bool Current() => !_disposed && !ct.IsCancellationRequested && view == _view &&
            request == Volatile.Read(ref _queueRequest);
        var position = TimeSpan.FromSeconds(double.IsFinite(state.Position) ? Math.Clamp(state.Position, 0, 604800) : 0);
        if (!state.AllLibrary && state.Tracks.Count <= QueuePageSize)
        {
            if (!state.Tracks.Any(t => t.CanPlay)) throw new InvalidDataException("存档没有可播放的歌曲");
            var requested = state.Tracks[QueueRules.Start(state.Tracks.Count, state.Index)];
            var sameTrack = requested.CanPlay && requested.Id == state.TrackId;
            if (!Current()) return;
            PlaybackMode = state.Mode;
            await PrepareQueueAsync(state.Tracks, state.Index, state.PlaylistId, ct).ConfigureAwait(false);
            if (view != _view || request + 1 != Volatile.Read(ref _queueRequest) || ct.IsCancellationRequested) return;
            await RunOnUiAsync(() =>
            {
                if (sameTrack && CurrentTrack?.Id == state.TrackId) PositionSeconds = Math.Min(position.TotalSeconds, DurationSeconds);
                UpdateLyricTracking(TimeSpan.FromSeconds(PositionSeconds));
            }).ConfigureAwait(false);
            if (state.Playing && view == _view && request + 1 == Volatile.Read(ref _queueRequest))
                await PlayQueueIndexAsync(CurrentQueueIndex, sameTrack ? position : null, ct).ConfigureAwait(false);
            return;
        }
        LibraryPlaybackQueue? library;
        if (state.AllLibrary)
        {
            if (_repository is not CoreMusicRepository repository || savedOrder == null || !File.Exists(savedOrder))
                throw new InvalidDataException("缺少存档的队列顺序");
            library = await repository.OpenLibraryPlaybackQueueAsync(ct, savedOrder).ConfigureAwait(false);
        }
        else library = await Task.Run(() => new SelectionPlaybackQueue(state.Tracks,
            ranks: state.OriginalRanks?.Count == state.Tracks.Count ? state.OriginalRanks : null), ct).ConfigureAwait(false);
        if (library is null) throw new InvalidDataException("暂时无法读取存档的曲库顺序");
        var applied = false;
        try
        {
            var selected = await Task.Run(() => library.Select(Math.Max(0, state.Index), QueuePageSize, 1, true, null), ct).ConfigureAwait(false);
            if (selected is null) throw new InvalidDataException("存档没有可播放的歌曲");
            if (state.TrackId != selected.Track.Id || state.Index != selected.Index) position = TimeSpan.Zero;
            await RunOnUiAsync(() =>
            {
                if (!Current()) return;
                Interlocked.Increment(ref _playRequestGeneration);
                CancelSeek();
                if (PauseAtEnd) CancelSleep();
                CloseLibraryQueue();
                PlaybackMode = state.Mode;
                _libraryQueue = library;
                _libraryIndex = selected.Index;
                _shuffleSeed = state.ShuffleSeed;
                ActivePlaylistId = state.PlaylistId;
                _playlistSessionMs = Math.Max(_lastProgressMs + 1, _utcNowProvider().ToUnixTimeMilliseconds());
                CurrentTrack = SyncFavorite(selected.Track);
                DurationSeconds = Math.Max(1, selected.Track.Duration.TotalSeconds);
                PositionSeconds = Math.Min(position.TotalSeconds, DurationSeconds);
                BufferedSeconds = 0;
                IsPlaying = IsBuffering = IsSwitchingTrack = false;
                _engineStopped = true;
                ApplyLibraryPage(selected.Page);
                CurrentTrackChanged?.Invoke(this, CurrentTrack);
                PlaybackStateChanged?.Invoke(this, false);
                ReloadLyricsFor(selected.Track);
                applied = true;
            }).ConfigureAwait(false);
            if (applied && state.Playing && Current())
                await PlayLibrarySelectionAsync(library, selected, request, position, ct).ConfigureAwait(false);
        }
        finally { if (!applied) library.Dispose(); }
    }
}
