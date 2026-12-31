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

    private void YieldPreload()
    {
        _stableFrom = double.NaN;
        LocalCache?.Interrupt();
    }

    private void DiscardPrediction()
    {
        _stableFrom = double.NaN;
        LocalCache?.Reset();
    }

    partial void OnPlaybackModeChanged(PlaybackMode value) => DiscardPrediction();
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
            if (current()) await _audioEngine.LoadTrackAsync(track, uri, gaplessPreload: false, ct).ConfigureAwait(false);
            return;
        }
        var source = await core.ResolvePlaybackSourceAsync(track, quality, ct).ConfigureAwait(false);
        if (!current()) return;
        if (source.Track.IsLibraryWma())
            await LoadLocalWmaAsync(source.Track, source.Uri, current, ct).ConfigureAwait(false);
        else
            await core.PlaybackCache.LoadAsync(_audioEngine, track, source.Uri,
                _routeManager.CurrentRoute == NetworkRouteKind.Disconnected, _utcNowProvider(), current, ct).ConfigureAwait(false);
    }

    private Task StopLocalAudioAsync(CancellationToken ct) =>
        LocalCache is { } cache ? cache.StopAsync(_audioEngine, ct) : _audioEngine.StopAsync(ct);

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
            CurrentTrack is not { CanPlay: true } current || PlaybackMode == PlaybackMode.RepeatOne ||
            _routeManager.CurrentRoute is not (NetworkRouteKind.LanDirect or NetworkRouteKind.WanHttps) ||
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
        if (count < 2 || index < 0 || PlaybackMode == PlaybackMode.Shuffle && index == count - 1 && count > 2) return;
        var next = QueueRules.Next(count, index, PlaybackMode, false, _shuffleSeed);
        if (next < 0 || next >= count || next == index) return;
        var row = library is null ? _queue[next] : null;
        var wrap = PlaybackMode is PlaybackMode.RepeatAll or PlaybackMode.Shuffle;
        TrackItem? Predict()
        {
            // 整库 Select 只读快照。和正式切歌一样跨页跳过已移出的歌，只带回一行。
            var candidate = library is null ? row : library.Select(next, 1, 1, wrap, null)?.Track;
            return candidate?.Id == current.Id ? null : candidate;
        }
        cache.Start(Predict, _routeManager.ResolveEffectiveQuality(), () => _audioEngine.HasCompleteSource, _utcNowProvider);
    }
}
