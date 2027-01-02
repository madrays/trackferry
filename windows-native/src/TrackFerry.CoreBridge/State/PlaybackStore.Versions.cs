using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

public sealed partial class PlaybackStore
{
    private LyricDocument? LocalLyrics(TrackItem track, LyricDocument? lyrics) =>
        _repository is CoreMusicRepository core ? core.WithLocalOffset(track, lyrics) : lyrics;

    public async Task<ApiActionResult> ChangeVersionAsync(TrackItem original, TrackItem replacement, int revision,
        CancellationToken ct = default)
    {
        if (ViewingLocal) YieldPreload();
        if (!replacement.CanPlay || replacement.IsByName || replacement.Id.Length == 0 || CurrentTrack?.Id != original.Id ||
            revision != QueueRevision || IsSwitchingTrack || _disposed) return new(false, "歌曲已变化或当前版本不可用");
        var position = TimeSpan.FromSeconds(Math.Clamp(DisplayedPositionSeconds, 0,
            replacement.Duration.TotalSeconds > 0 ? replacement.Duration.TotalSeconds : Math.Max(0, DurationSeconds)));
        if (!ViewingLocal)
        {
            if (!_homeAllowed || _repository is not CoreMusicRepository repo || ActiveRemoteSnapshot is not { } snapshot ||
                ActiveOutputTarget.Kind == OutputTargetKind.AndroidTv && !snapshot.Whole)
                return new(false, "当前设备不支持完整换版");
            var target = ActiveOutputTarget;
            var view = _view;
            using var linked = CancellationTokenSource.CreateLinkedTokenSource(ct, _remoteOperations.Token);
            var from = CoreMusicRepository.OutputSource(target, snapshot);
            from["swap"] = long.TryParse(replacement.Id, out var id) ? (object)new { id } :
                new { online = replacement.Id, title = replacement.Title, artist = replacement.ArtistName };
            BeginRemoteCommand();
            var ok = await repo.SendRelayAsync(target.Kind, target.Id, from, position, snapshot.Mode ?? PlaybackModeWire,
                null, snapshot.PlaylistId, repo.AccountGeneration, linked.Token);
            if (ok && view == _view) await RefreshActiveRemoteSnapshotAsync(linked.Token);
            return new(ok, ok ? "设备已确认换版" : "设备未确认换版，请刷新后重试");
        }
        ct.ThrowIfCancellationRequested();
        var index = _libraryQueue == null ? CurrentQueueIndex : _libraryIndex;
        if (index < 0 || index >= QueueTotalCount) return new(false, "未取得当前播放位置");
        var playing = IsPlaying;
        var library = _libraryQueue;
        var viewBefore = _view;
        var request = Interlocked.Increment(ref _queueRequest);
        bool Current() => request == Volatile.Read(ref _queueRequest) && viewBefore == _view && !_disposed;
        void Replace(TrackItem song)
        {
            song = SyncFavorite(song);
            if (library == null) _queue[index] = song;
            else
            {
                library.Insert(index, song);
                try { library.Remove(index + 1); }
                catch { library.Remove(index); throw; }
                if (CurrentQueueIndex >= 0) _queue[CurrentQueueIndex] = song;
            }
            NotifyQueueChanged();
        }
        replacement = SyncFavorite(replacement);
        Replace(replacement);
        if (!playing)
        {
            Interlocked.Increment(ref _playRequestGeneration);
            CancelSeek();
            CurrentTrack = replacement;
            _engineStopped = true;
            BufferedSeconds = 0;
            PositionSeconds = position.TotalSeconds;
            if (replacement.Duration.TotalSeconds > 0) DurationSeconds = replacement.Duration.TotalSeconds;
            ReloadLyricsFor(replacement);
            CurrentTrackChanged?.Invoke(this, replacement);
            return new(true, "已换版本，播放时从原进度继续");
        }
        var wasEnding = PauseAtEnd;
        await PlayResolvedTrackAsync(replacement, position, ct);
        if (!Current() || CurrentTrack?.Id != replacement.Id) return new(false, "当前播放已变化");
        if (_engineStopped)
        {
            Replace(original);
            await PlayResolvedTrackAsync(original, position, CancellationToken.None);
            if (wasEnding && Current()) PauseAfterCurrent();
            return new(false, "这个版本暂不可用，已还原原版本");
        }
        if (wasEnding) PauseAfterCurrent();
        return new(true, "已换版本");
    }
}
