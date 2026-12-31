using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

public sealed partial class PlaybackStore
{
    private sealed class SpeakerSleepView(ITrackFerryApiClient api, string deviceId, long epoch)
    {
        public readonly ITrackFerryApiClient Api = api;
        public readonly string BaseUrl = api.BaseUrl;
        public readonly string DeviceId = deviceId;
        public readonly long Epoch = epoch;
        public SpeakerSleepReply? Reply;
        public long ReadAt;
        public bool Busy;
        public bool CheckedAtDeadline;
        public bool RefreshPending;
    }

    private static readonly TimeSpan SpeakerSleepRefresh = TimeSpan.FromSeconds(12);
    private SpeakerSleepView? _speakerSleepView;
    private long _speakerSleepEpoch;
    private ITrackFerryApiClient? _speakerSleepSupportedBy;
    internal TimeProvider SpeakerSleepClock { get; set; } = TimeProvider.System;

    public bool CanReadSpeakerSleep => !_disposed && _homeAllowed && _apiClient is { IsSandbox: false } &&
        ActiveOutputTarget is { Kind: OutputTargetKind.XiaoAiSpeaker, Id.Length: > 0 };
    public SpeakerSleepReply? SpeakerSleep => _speakerSleepView is { } view && IsCurrent(view) ? view.Reply : null;
    public bool SpeakerSleepBusy => _speakerSleepView is { Busy: true } view && IsCurrent(view);
    public TimeSpan? SpeakerSleepRemaining => _speakerSleepView is { } view && IsCurrent(view) &&
        view.Reply?.Timer is { Phase: SpeakerSleepPhase.Active } timer ? Remaining(view, timer) : null;

    private TimeSpan Remaining(SpeakerSleepView view, SpeakerSleepTimer timer)
    {
        var milliseconds = Math.Clamp(timer.DeadlineMs - timer.ServerNowMs, 0, 86_400_000);
        var remaining = TimeSpan.FromMilliseconds(milliseconds) - SpeakerSleepClock.GetElapsedTime(view.ReadAt);
        return remaining > TimeSpan.Zero ? remaining : TimeSpan.Zero;
    }

    private bool IsCurrent(SpeakerSleepView view) => CanReadSpeakerSleep && ReferenceEquals(view, _speakerSleepView) &&
        ReferenceEquals(view.Api, _apiClient) && view.BaseUrl == view.Api.BaseUrl &&
        view.DeviceId == ActiveOutputTarget.Id && view.Epoch == Volatile.Read(ref _speakerSleepEpoch);

    // 权限回收可以来自 SSE，先使旧视图失效，回包仍由 UI 线程处理。
    private void ForgetSpeakerSleepView() => Interlocked.Increment(ref _speakerSleepEpoch);

    public async Task RefreshSpeakerSleepAsync(bool force = false)
    {
        if (!CanReadSpeakerSleep || _apiClient is not { } api) return;
        var ct = _remoteOperations.Token;
        if (_speakerSleepView is not { } view || !IsCurrent(view))
            _speakerSleepView = view = new(api, ActiveOutputTarget.Id, Volatile.Read(ref _speakerSleepEpoch));
        if (!IsCurrent(view) || ct.IsCancellationRequested) return;
        if (view.Busy)
        {
            view.RefreshPending |= force;
            return;
        }
        force |= view.RefreshPending;
        view.RefreshPending = false;
        var ended = !view.CheckedAtDeadline && view.Reply?.Timer is { Phase: SpeakerSleepPhase.Active } timer &&
            Remaining(view, timer) == TimeSpan.Zero;
        if (!force && view.Reply is { } reply && (reply.Result == SpeakerSleepResult.Unsupported ||
            !ended && SpeakerSleepClock.GetElapsedTime(view.ReadAt) < SpeakerSleepRefresh)) return;
        view.CheckedAtDeadline |= ended;
        view.Busy = true;
        var result = await view.Api.GetSpeakerSleepAsync(view.DeviceId, ct).ConfigureAwait(false);
        await RunOnUiAsync(() =>
        {
            if (!IsCurrent(view) || ct.IsCancellationRequested) return;
            AcceptSpeakerSleepRead(view, result);
            view.Busy = false;
        }).ConfigureAwait(false);
    }

    private void AcceptSpeakerSleepRead(SpeakerSleepView view, SpeakerSleepReply reply)
    {
        if (reply.Result is SpeakerSleepResult.Ok or SpeakerSleepResult.DeviceOff or SpeakerSleepResult.NoDevice or SpeakerSleepResult.Conflict)
        {
            _speakerSleepSupportedBy = view.Api;
            if (_sleepTarget?.Kind == OutputTargetKind.XiaoAiSpeaker) CancelSleep();
        }
        if (reply.Result == SpeakerSleepResult.Unsupported && ReferenceEquals(view.Api, _speakerSleepSupportedBy))
            reply = new(SpeakerSleepResult.Unconfirmed);
        var revision = view.Reply?.Timer?.Revision;
        view.Reply = reply;
        view.ReadAt = SpeakerSleepClock.GetTimestamp();
        if (reply.Timer?.Revision != revision) view.CheckedAtDeadline = false;
    }

    // 只有当前设备的显式操作才写服务端。切换视图只丢弃显示状态。
    public async Task<SpeakerSleepResult?> ChangeSpeakerSleepAsync(OutputTarget target, int minutes, SpeakerSleepReply expected)
    {
        var ct = _remoteOperations.Token;
        if (_speakerSleepView is not { Busy: false } view || !IsCurrent(view) || ct.IsCancellationRequested || target.Kind != OutputTargetKind.XiaoAiSpeaker ||
            target.Id != view.DeviceId || !ReferenceEquals(view.Reply, expected) || minutes is < 0 or > 1440) return null;
        if (expected.Result == SpeakerSleepResult.Unsupported)
        {
            if (minutes == 0) return CancelClientSleepFor(target) ? SpeakerSleepResult.Ok : null;
            return ScheduleSleep(target, _utcNowProvider().AddMinutes(minutes)) ? SpeakerSleepResult.Ok : SpeakerSleepResult.DeviceOff;
        }
        if (expected.Timer is not { } timer || timer.Phase == SpeakerSleepPhase.Stopping ||
            (minutes == 0 && timer.Phase == SpeakerSleepPhase.Idle)) return null;

        view.Busy = true;
        var result = await view.Api.SetSpeakerSleepAsync(view.DeviceId, minutes, timer.Revision, ct).ConfigureAwait(false);
        SpeakerSleepResult? outcome = null;
        await RunOnUiAsync(() =>
        {
            if (!IsCurrent(view) || ct.IsCancellationRequested) return;
            var confirmed = result.Result == SpeakerSleepResult.Ok && result.Timer is { } written &&
                (minutes == 0 ? written.Phase == SpeakerSleepPhase.Idle :
                    written.Phase == SpeakerSleepPhase.Active && written.Revision != timer.Revision);
            var reply = (result.Result is SpeakerSleepResult.Ok or SpeakerSleepResult.Unsupported) && !confirmed
                ? new SpeakerSleepReply(SpeakerSleepResult.Unconfirmed) : result;
            AcceptSpeakerSleepRead(view, reply);
            view.Busy = false;
            outcome = reply.Result;
            if (outcome is SpeakerSleepResult.Conflict or SpeakerSleepResult.Unconfirmed) view.RefreshPending = true;
        }).ConfigureAwait(false);
        return outcome;
    }
}
