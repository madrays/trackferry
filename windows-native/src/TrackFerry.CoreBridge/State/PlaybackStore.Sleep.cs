using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

public sealed partial class PlaybackStore
{
    private OutputTarget? _sleepTarget;
    private long _sleepRevision;
    private long? _checkingSleepRevision;
    public bool PauseAtEnd { get; private set; }
    public string? SleepTargetName => _sleepTarget?.Name;
    public OutputTarget? NonSpeakerClientSleepTarget => _sleepTarget is { Kind: not OutputTargetKind.XiaoAiSpeaker } target ? target : null;
    public bool SleepOnLocal => _sleepTarget?.Kind == OutputTargetKind.LocalDesktop;

    private bool MatchesClientSleep(OutputTarget target) => _sleepTarget is { } client && client.Kind == target.Kind &&
        (target.Kind == OutputTargetKind.LocalDesktop || client.Id == target.Id);

    public TimeSpan? ClientSleepRemainingFor(OutputTarget target) => MatchesClientSleep(target) && _sleepUntil is { } until
        ? until - _utcNowProvider() : null;

    public bool ClientPauseAtEndFor(OutputTarget target) => MatchesClientSleep(target) && PauseAtEnd;

    public bool CancelClientSleepFor(OutputTarget target)
    {
        if (!MatchesClientSleep(target)) return false;
        CancelSleep();
        return true;
    }

    // Clears the client clock only. Account, queue and output maintenance must never write to the server.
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

    public bool ScheduleSleep(OutputTarget target, DateTimeOffset until)
    {
        if (target.Kind != OutputTargetKind.LocalDesktop && !_homeAllowed) return false;
        if (target.Kind == OutputTargetKind.XiaoAiSpeaker &&
            (!target.CanTakeOverSpeaker || ActiveOutputTarget.Kind != target.Kind || ActiveOutputTarget.Id != target.Id ||
             SpeakerSleep?.Result != SpeakerSleepResult.Unsupported || SpeakerSleepBusy)) return false;
        CancelSleep();
        _sleepTarget = target;
        _sleepUntil = until;
        if (SleepOnLocal && (until - _utcNowProvider()).TotalSeconds <= DurationSeconds - PositionSeconds)
            DiscardPrediction();
        return true;
    }

    // 到点只向当初选中的输出发暂停。先读该设备此刻的播放标识，读不到就不操作。
    public async Task CheckSleepAsync(Action? sleepLocalVideo = null)
    {
        if (_sleepUntil is not { } until || until > _utcNowProvider() || _sleepTarget is not { } target) return;
        var revision = Volatile.Read(ref _sleepRevision);
        bool legacySpeaker = target.Kind == OutputTargetKind.XiaoAiSpeaker;
        if (legacySpeaker)
        {
            if (_checkingSleepRevision == revision) return;
            _checkingSleepRevision = revision;
        }
        else
        {
            _sleepUntil = null;
            _sleepTarget = null;
        }
        try
        {
            if (target.Kind == OutputTargetKind.LocalDesktop)
            {
                sleepLocalVideo?.Invoke();
                await PauseLocalForSleepAsync(false);
                return;
            }
            var ct = _remoteOperations.Token;
            if (!_homeAllowed || _apiClient is not { } api || legacySpeaker && api.IsSandbox) return;
            var baseUrl = legacySpeaker ? api.BaseUrl : null;
            bool StillAllowed() => !_disposed && _homeAllowed && api == _apiClient &&
                revision == Volatile.Read(ref _sleepRevision) && !ct.IsCancellationRequested && (!legacySpeaker || baseUrl == api.BaseUrl);
            if (legacySpeaker)
            {
                if (ReferenceEquals(api, _speakerSleepSupportedBy)) return;
                // 旧服升级或设备退出接管后，旧客户端的倒计时不能再发暂停。
                var capability = await api.GetSpeakerSleepAsync(target.Id, ct);
                if (!StillAllowed()) return;
                ObserveSpeakerSleepSupport(api, capability);
                if (capability.Result != SpeakerSleepResult.Unsupported)
                {
                    if (capability.Result is SpeakerSleepResult.Ok or SpeakerSleepResult.DeviceOff or SpeakerSleepResult.NoDevice) return;
                    throw new IOException();
                }
                var outputs = await _repository.GetOutputTargetsAsync(ct);
                if (!StillAllowed() || !outputs.Any(output => output.Kind == target.Kind && output.Id == target.Id && output.CanTakeOverSpeaker)) return;
            }
            var snap = await api.GetRemotePlaybackSnapshotAsync(target.Kind, target.Id, ct: ct);
            if (!StillAllowed()) return;
            if (snap == null) throw new IOException();
            if (!snap.IsPlaying) return;
            if (!(await api.PauseSourceAsync(target, snap, ct)).Ok) throw new IOException();
            if (target.Id == ActiveOutputTarget.Id && target.Kind == ActiveOutputTarget.Kind)
                await RefreshActiveRemoteSnapshotAsync(ct);
        }
        catch (OperationCanceledException) { }
        catch (Exception)
        {
            RunOnUi(() =>
            {
                if (revision == Volatile.Read(ref _sleepRevision)) StatusBanner = $"「{target.Name}」没有确认定时暂停";
            });
        }
        finally
        {
            if (legacySpeaker)
                await RunOnUiAsync(() =>
                {
                    if (revision == Volatile.Read(ref _sleepRevision)) CancelSleep();
                });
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
