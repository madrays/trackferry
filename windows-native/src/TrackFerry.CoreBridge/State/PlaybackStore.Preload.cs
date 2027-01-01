using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Native;

namespace TrackFerry.CoreBridge.State;

public sealed partial class PlaybackStore
{
    private PlaybackCache? LocalCache => (_repository as CoreMusicRepository)?.PlaybackCache;
    private double _stableFrom = double.NaN;
    private double _lastSample;
    private DateTimeOffset _sampleTime;
    private DateTimeOffset? _sleepUntil;
    private bool _barScrubbing;
    private int _handingOff;
    private long _adoptedGeneration = -1;

    // 主窗口的进度预览由底栏自己显示，不能改动歌词跟随的时钟。
    public void SetBarScrubbing(bool active)
    {
        _barScrubbing = active;
        if (active) YieldPreload();
    }

    public DateTimeOffset? SleepUntil
    {
        get => _sleepUntil;
        set
        {
            if (value is { } end) ScheduleSleep(ActiveOutputTarget, end);
            else CancelSleep();
        }
    }

    public void OutputChanging() => DiscardPrediction();

    private void YieldPreload()
    {
        _stableFrom = double.NaN;
        LocalCache?.Interrupt();
        AcceptTransition();
    }

    private void DiscardPrediction()
    {
        _stableFrom = double.NaN;
        LocalCache?.Reset();
        AcceptTransition();
    }

    partial void OnPlaybackModeChanging(PlaybackMode value) => DiscardPrediction();
    partial void OnActiveOutputTargetChanged(OutputTarget value)
    {
        ForgetSpeakerSleepView();
        DiscardPrediction();
    }
    partial void OnIsPlayingChanged(bool value)
    {
        if (!value) YieldPreload();
    }

    private async Task LoadLocalAudioAsync(TrackItem track, AudioQuality quality, Func<bool> current, CancellationToken ct)
    {
        if (_repository is not CoreMusicRepository core)
        {
            var uri = await _repository.ResolveStreamUriAsync(track, quality, ct).ConfigureAwait(false);
            if (current()) await _audioEngine.LoadPausedAsync(track, uri, ct).ConfigureAwait(false);
            return;
        }
        try
        {
            var source = await core.ResolvePlaybackSourceAsync(track, quality, ct).ConfigureAwait(false);
            if (!current()) return;
            if (source.Track.IsLibraryWma() && !core.HasLocalDecoder)
                await LoadLocalWmaAsync(source.Track, source.Uri, current, ct).ConfigureAwait(false);
            else
                await LoadSourceAsync(core, source.Track, source.Uri, current, ct).ConfigureAwait(false);
        }
        catch (Exception error) when (error is not OperationCanceledException && current())
        {
            await StopLocalAudioAsync(CancellationToken.None).ConfigureAwait(false);
            throw;
        }
    }

    private Task StopLocalAudioAsync(CancellationToken ct) =>
        LocalCache is { } cache ? cache.StopAsync(_audioEngine, ct) : _audioEngine.StopAsync(ct);

    // 引擎已经接手，只发布新位置。重开文件会丢掉已播放的部分，Navigate 还可能重洗随机列表。
    private bool AcceptTransition()
    {
        if (LocalCache?.ReadTransition(consume: true) is not { } next || _disposed ||
            !ViewingLocal || next.Generation != Volatile.Read(ref _playRequestGeneration)) return false;
        var (_, index, _, selection) = next;
        TrackItem track;
        if (selection != null)
        {
            _libraryIndex = selection.Index;
            ApplyLibraryPage(selection.Page, keepPrediction: true);
            track = selection.Track;
        }
        else
        {
            CurrentQueueIndex = _clientQueue?.Select(index) ?? index;
            track = _queue[CurrentQueueIndex];
            NotifyQueueChanged(keepPrediction: true);
        }
        _stableFrom = double.NaN;
        _adoptedGeneration = Interlocked.Increment(ref _playRequestGeneration);
        Volatile.Write(ref _history, new LocalHistory(_adoptedGeneration));
        _searchChoice = null;
        CancelSeek();
        var clock = _audioEngine.ReadClockSnapshot();
        CurrentTrack = track;
        ObserveCodec(clock.PlayedCodec);
        PositionSeconds = clock.PositionSeconds;
        DurationSeconds = clock.DurationSeconds > 0 ? clock.DurationSeconds : track.Duration.TotalSeconds;
        BufferedSeconds = clock.BufferedSeconds;
        IsBuffering = IsSwitchingTrack = false;
        OnPropertyChanged(nameof(DisplayedPositionSeconds));
        ReloadLyricsFor(track);
        CurrentTrackChanged?.Invoke(this, track);
        if (!HandleSourceFailure(clock)) ObserveLocalStart(track, clock);
        _ = ReportProgressAsync(force: true);
        return true;
    }

    // 选中的歌曲和实际送出的音频是两件事。前后台都从同一播放时钟确认一次历史。
    private void ObserveLocalStart(TrackItem song, in TfAudioClockSnapshot clock)
    {
        var generation = Volatile.Read(ref _playRequestGeneration);
        if (Volatile.Read(ref _history) is not { } history || history.Generation != generation) return;
        // 切去看音箱时本机可能仍在出声。只取引擎时钟，不用界面上预览的拖动位置。
        if (history.Recorded)
        {
            if (clock.IsPlaying != 0 && !clock.SourceFlags.HasFlag(AudioSourceFlags.AwaitingOutput) &&
                !(_hasPendingSeek || _isUserScrubbing || _barScrubbing) && song.Id.Contains(':') &&
                _repository is CoreMusicRepository repo && history.NextReport <= _utcNowProvider() &&
                history.OnlineReport is not ({ IsCompleted: false } or { IsCompletedSuccessfully: true, Result: true }))
            {
                history.NextReport = _utcNowProvider().AddSeconds(5);
                history.OnlineReport = repo.ReportOnlineProgressAsync(song.Id, generation, clock.PositionSeconds);
            }
            return;
        }
        if (clock.SourceFlags.HasFlag(AudioSourceFlags.AwaitingOutput) || clock.PositionSeconds <= 0)
        {
            if (clock.IsPlaying == 0 && LocalPlaying && generation == _adoptedGeneration)
            {
                if (ViewingLocal)
                {
                    IsPlaying = false;
                    PlaybackStateChanged?.Invoke(this, false);
                }
                else _savedLocalPlaying = false;
            }
            return;
        }
        // 极短的歌可能第一次读到进度时就已播完。引擎在曲终把总长校正为实际播放位置。
        if (clock.IsPlaying == 0 && (!LocalPlaying || clock.PositionSeconds != clock.DurationSeconds)) return;
        if (!ReferenceEquals(Interlocked.CompareExchange(ref _history, history with { Recorded = true }, history), history)) return;
        ConfirmSearch(song, generation);
        LocalPlaybackStarted?.Invoke(song);
    }

    private void ConsiderPreload(in TfAudioClockSnapshot snap)
    {
        if (LocalCache is not { } cache) return;
        var now = _utcNowProvider();
        cache.Expire(now);
        var options = cache.Options;
        var at = snap.PositionSeconds;
        var left = snap.DurationSeconds - at;
        if (options.Network == PreloadNetwork.Off || _disposed || !ViewingLocal || _engineStopped || _mvHolds ||
            _barScrubbing || Volatile.Read(ref _handingOff) > 0 ||
            Volatile.Read(ref _choosingLibrary) == Volatile.Read(ref _queueRequest) ||
            !IsPlaying || snap.IsPlaying == 0 || IsBuffering || IsSwitchingTrack || _hasPendingSeek || _isUserScrubbing ||
            CurrentTrack is not { CanPlay: true } current ||
            _routeManager.CurrentRoute is not (NetworkRouteKind.LanDirect or NetworkRouteKind.WanHttps or NetworkRouteKind.Disconnected) ||
            !double.IsFinite(left) || left <= 0 || at < 0 || PauseAtEnd || SleepOnLocal && _sleepUntil is { } end && (end - now).TotalSeconds <= left)
        {
            if (!double.IsNaN(_stableFrom)) YieldPreload();
            return;
        }

        // 真正走过的播放时间。暂停、倒退、长时间没走或跳过一段，都要重新观察。
        var elapsed = (now - _sampleTime).TotalSeconds;
        if (double.IsNaN(_stableFrom) || elapsed < 0 || elapsed > 3 || at < _lastSample ||
            at - _lastSample > elapsed + 1 || elapsed >= 0.8 && at - _lastSample < elapsed * 0.65)
        {
            if (!double.IsNaN(_stableFrom)) cache.Interrupt();
            _stableFrom = _lastSample = at;
            _sampleTime = now;
            return;
        }
        if (elapsed < 0.8) return;
        _lastSample = at;
        _sampleTime = now;
        if (at - _stableFrom < 4 || left > (options.Weak ? 120 : 60)) return;

        var library = _libraryQueue;
        var index = library is null ? CurrentQueueIndex : _libraryIndex;
        var count = QueueTotalCount;
        // 随机队列已排好。到尾重新洗牌前没有确定的下一项，不能用普通队列的 Navigate 试走。
        if (count < 1 || index < 0 || PlaybackMode == PlaybackMode.Shuffle && index == count - 1 && count > 2) return;
        var next = QueueRules.Next(count, index, PlaybackMode, false, _shuffleSeed);
        if (next < 0 || next >= count) return;
        var row = library is null ? _queue[next] : null;
        var wrap = PlaybackMode is PlaybackMode.RepeatAll or PlaybackMode.Shuffle;
        var generation = Volatile.Read(ref _playRequestGeneration);
        PlaybackCache.Transition? Predict()
        {
            // 与正常切歌一样跳过已移出的歌。后台取回目标页，接管时不用再做一次磁盘读取。
            if (row != null) return new(generation, next, row, null);
            var selection = library?.Select(next, QueuePageSize, 1, wrap, null);
            return selection == null ? null : new(generation, selection.Index, selection.Track, selection);
        }
        var localOnly = next == index || row?.Id == current.Id || _routeManager.CurrentRoute == NetworkRouteKind.Disconnected;
        cache.Start(Predict, _routeManager.ResolveEffectiveQuality(), () => _audioEngine.HasCompleteSource, _utcNowProvider,
            _audioEngine as IGaplessEngine, localOnly);
    }
}
