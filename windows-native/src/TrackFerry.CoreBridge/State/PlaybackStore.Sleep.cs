using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

public sealed partial class PlaybackStore
{
    private OutputTarget? _sleepTarget;
    private long _sleepRevision;
    public bool PauseAtEnd { get; private set; }
    public string? SleepTargetName => _sleepTarget?.Name;
    public bool SleepOnLocal => _sleepTarget?.Kind == OutputTargetKind.LocalDesktop;

    public void CancelSleep()
    {
        Interlocked.Increment(ref _sleepRevision);
        _sleepUntil = null;
        _sleepTarget = null;
        PauseAtEnd = false;
    }

    public bool PauseAfterCurrent()
    {
        if (!ViewingLocal || CurrentTrack == null) return false;
        CancelSleep();
        _sleepTarget = ActiveOutputTarget;
        PauseAtEnd = true;
        DiscardPrediction();
        return true;
    }

    public void ScheduleSleep(OutputTarget target, DateTimeOffset until)
    {
        if (target.Kind != OutputTargetKind.LocalDesktop && !_homeAllowed) return;
        CancelSleep();
        _sleepTarget = target;
        _sleepUntil = until;
        if (SleepOnLocal && (until - _utcNowProvider()).TotalSeconds <= DurationSeconds - PositionSeconds)
            DiscardPrediction();
    }

    // 到点只向当初选中的输出发暂停。先读该设备此刻的播放标识，读不到就不操作。
    public async Task CheckSleepAsync(Action? sleepLocalVideo = null)
    {
        if (_sleepUntil is not { } until || until > _utcNowProvider() || _sleepTarget is not { } target) return;
        var revision = Volatile.Read(ref _sleepRevision);
        _sleepUntil = null;
        _sleepTarget = null;
        try
        {
            if (target.Kind == OutputTargetKind.LocalDesktop)
            {
                sleepLocalVideo?.Invoke();
                await PauseLocalForSleepAsync(false);
                return;
            }
            if (!_homeAllowed || _apiClient is not { } api) return;
            var ct = _remoteOperations.Token;
            var snap = await api.GetRemotePlaybackSnapshotAsync(target.Kind, target.Id, ct: ct);
            if (!_homeAllowed || api != _apiClient || revision != Volatile.Read(ref _sleepRevision) || ct.IsCancellationRequested) return;
            if (snap == null) throw new IOException();
            if (!snap.IsPlaying) return;
            if (!(await api.PauseSourceAsync(target, snap, ct)).Ok) throw new IOException();
            if (target.Id == ActiveOutputTarget.Id && target.Kind == ActiveOutputTarget.Kind)
                await RefreshActiveRemoteSnapshotAsync(ct);
        }
        catch (OperationCanceledException) { }
        catch (Exception)
        {
            if (revision == Volatile.Read(ref _sleepRevision))
                RunOnUi(() => StatusBanner = $"「{target.Name}」没有确认定时暂停");
        }
    }

    private async Task PauseLocalForSleepAsync(bool ended)
    {
        _mvDeck?.CancelResume();
        DiscardPrediction();
        var generation = Volatile.Read(ref _playRequestGeneration);
        Task? pause = null;
        await RunOnUiAsync(() =>
        {
            if (_disposed || generation != Volatile.Read(ref _playRequestGeneration)) return;
            if (ViewingLocal)
            {
                if (ended)
                {
                    _engineStopped = true;
                    PositionSeconds = 0;
                    CancelSeek();
                    UpdateLyricTracking(TimeSpan.Zero);
                }
                IsPlaying = false;
                PlaybackStateChanged?.Invoke(this, false);
            }
            else
            {
                _savedLocalPlaying = false;
                if (ended) { _savedEngineStopped = true; _savedPosition = 0; }
            }
            pause = _audioEngine.PauseAsync();
        }).ConfigureAwait(false);
        if (pause != null) await pause.ConfigureAwait(false);
    }
}
