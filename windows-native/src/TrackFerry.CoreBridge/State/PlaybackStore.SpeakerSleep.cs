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
        public long SampleAt;
        public TimeSpan RemainingAtSample;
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
        view.Reply?.Timer is { Phase: SpeakerSleepPhase.Active } ? Remaining(view) : null;

    private TimeSpan Remaining(SpeakerSleepView view)
    {
        if (view.CheckedAtDeadline) return TimeSpan.Zero;
        var remaining = view.RemainingAtSample - SpeakerSleepClock.GetElapsedTime(view.SampleAt);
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
        var ended = !view.CheckedAtDeadline && view.Reply?.Timer is { Phase: SpeakerSleepPhase.Active } &&
            Remaining(view) == TimeSpan.Zero;
        if (!force && view.Reply is { } reply && (reply.Result == SpeakerSleepResult.Unsupported ||
            !ended && SpeakerSleepClock.GetElapsedTime(view.ReadAt) < SpeakerSleepRefresh)) return;
        view.CheckedAtDeadline |= ended;
        view.Busy = true;
        var sent = SpeakerSleepClock.GetTimestamp();
        var result = await view.Api.GetSpeakerSleepAsync(view.DeviceId, ct).ConfigureAwait(false);
        var received = SpeakerSleepClock.GetTimestamp();
        await RunOnUiAsync(() =>
        {
            if (!ct.IsCancellationRequested && ReferenceEquals(view.Api, _apiClient))
                ObserveSpeakerSleepSupport(view.Api, result);
            if (!IsCurrent(view) || ct.IsCancellationRequested) return;
            AcceptSpeakerSleepRead(view, result, sent, received);
            view.Busy = false;
        }).ConfigureAwait(false);
    }

    private void ObserveSpeakerSleepSupport(ITrackFerryApiClient api, SpeakerSleepReply reply)
    {
        if (reply.Result is SpeakerSleepResult.Ok or SpeakerSleepResult.DeviceOff or SpeakerSleepResult.NoDevice or SpeakerSleepResult.Conflict)
        {
            _speakerSleepSupportedBy = api;
            if (_speakerSleepView is { Reply.Result: SpeakerSleepResult.Unsupported } legacy) legacy.Reply = null;
            if (_sleepTarget?.Kind == OutputTargetKind.XiaoAiSpeaker) CancelSleep();
        }
    }

    private void AcceptSpeakerSleepRead(SpeakerSleepView view, SpeakerSleepReply reply, long sent, long received)
    {
        if (reply.Result == SpeakerSleepResult.Unsupported && ReferenceEquals(view.Api, _speakerSleepSupportedBy))
            reply = new(SpeakerSleepResult.Unconfirmed);
        view.ReadAt = received;
        view.SampleAt = sent + (received - sent) / 2;
        var timer = reply.Timer;
        view.RemainingAtSample = timer is { Phase: SpeakerSleepPhase.Active }
            ? TimeSpan.FromMilliseconds(Math.Max(0, timer.DeadlineMs - timer.ServerNowMs)) : TimeSpan.Zero;

        // 菜单固定首次可操作的快照。同一计划只校时，换设备、换计划或状态变化都换快照。
        if (view.Reply is { } previous && previous.Result == reply.Result &&
            previous.Timer?.Revision == timer?.Revision && previous.Timer?.Phase == timer?.Phase &&
            previous.Timer?.DeadlineMs == timer?.DeadlineMs && previous.Timer?.Message == timer?.Message) return;
        view.Reply = reply with { };
        view.CheckedAtDeadline = false;
    }

    public bool CanChangeSpeakerSleep(OutputTarget target, int minutes, SpeakerSleepReply expected)
    {
        if (_speakerSleepView is not { Busy: false } view || !IsCurrent(view) || target.Kind != OutputTargetKind.XiaoAiSpeaker ||
            target.Id != view.DeviceId || !ReferenceEquals(view.Reply, expected) || minutes is < 0 or > 1440) return false;
        if (expected.Result == SpeakerSleepResult.Unsupported)
            return target.CanTakeOverSpeaker && (minutes != 0 || MatchesClientSleep(target));
        return expected.Timer?.Phase switch
        {
            SpeakerSleepPhase.Idle => minutes != 0,
            SpeakerSleepPhase.Active => Remaining(view) > TimeSpan.Zero,
            SpeakerSleepPhase.Failed => true,
            _ => false
        };
    }

    // 只有当前设备的显式操作才写服务端。切换视图只丢弃显示状态。
    public async Task<SpeakerSleepResult?> ChangeSpeakerSleepAsync(OutputTarget target, int minutes, SpeakerSleepReply expected)
    {
        var ct = _remoteOperations.Token;
        if (_speakerSleepView is not { } view || ct.IsCancellationRequested || !CanChangeSpeakerSleep(target, minutes, expected)) return null;
        if (expected.Result == SpeakerSleepResult.Unsupported)
        {
            if (minutes == 0) return CancelClientSleepFor(target) ? SpeakerSleepResult.Ok : null;
            return ScheduleSleep(target, _utcNowProvider().AddMinutes(minutes)) ? SpeakerSleepResult.Ok : SpeakerSleepResult.DeviceOff;
        }
        var revision = expected.Timer!.Revision;
        view.Busy = true;
        var sent = SpeakerSleepClock.GetTimestamp();
        var result = await view.Api.SetSpeakerSleepAsync(view.DeviceId, minutes, revision, ct).ConfigureAwait(false);
        var received = SpeakerSleepClock.GetTimestamp();
        SpeakerSleepResult? outcome = null;
        await RunOnUiAsync(() =>
        {
            if (!IsCurrent(view) || ct.IsCancellationRequested) return;
            var reply = result.CheckWrite(minutes, revision);
            AcceptSpeakerSleepRead(view, reply, sent, received);
            view.Busy = false;
            outcome = reply.Result;
            if (outcome != SpeakerSleepResult.Ok) view.RefreshPending = true;
        }).ConfigureAwait(false);
        return outcome;
    }
}
