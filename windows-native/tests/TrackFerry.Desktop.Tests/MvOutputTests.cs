using System.Reflection;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Mv;
using TrackFerry.CoreBridge.Native;
using TrackFerry.CoreBridge.State;
using Xunit;
using static TrackFerry.CoreBridge.Models.WasapiOutputMode;

namespace TrackFerry.Desktop.Tests;

public sealed class MvOutputTests
{
    // 原声卡设置只在确认成功时改变，和实际引擎一样。测试决定哪次切换何时完成。
    private sealed class DelayedAudio : IAudioEngine
    {
        private readonly SynthFallbackAudioEngine _audio = new();
        private readonly Queue<Task<bool>> _answers = new();
        public List<WasapiOutputMode> Requests { get; } = [];
        public TaskCompletionSource<bool> DelayNext()
        {
            var answer = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            _answers.Enqueue(answer.Task);
            return answer;
        }

        public async Task<bool> ConfigureOutputAsync(string? deviceId, WasapiOutputMode mode, bool autoSampleRateSwitch,
            CancellationToken ct = default)
        {
            Requests.Add(mode);
            if (_answers.TryDequeue(out var answer) && !await answer.ConfigureAwait(false)) return false;
            return await _audio.ConfigureOutputAsync(deviceId, mode, autoSampleRateSwitch, ct);
        }

        public bool IsNativeBackend => false;
        public bool IsExclusiveModeActive => _audio.IsExclusiveModeActive;
        public WasapiOutputMode OutputMode => _audio.OutputMode;
        public bool AutoSampleRateSwitch => _audio.AutoSampleRateSwitch;
        public string? SelectedDeviceId => _audio.SelectedDeviceId;
        public ReplayGainMode ReplayGainMode { get; set; }
        public int CrossfadeMs { get; set; }
        public Task LoadTrackAsync(TrackItem track, string streamUri, bool gaplessPreload = false, CancellationToken ct = default)
            => _audio.LoadTrackAsync(track, streamUri, gaplessPreload, ct);
        public Task PlayAsync(CancellationToken ct = default) => _audio.PlayAsync(ct);
        public Task? PauseConfirmation { get; set; }
        public async Task PauseAsync(CancellationToken ct = default)
        {
            await _audio.PauseAsync(ct);
            if (PauseConfirmation is { } confirmation) await confirmation;
        }
        public Task StopAsync(CancellationToken ct = default) => _audio.StopAsync(ct);
        public Task<ulong> SeekAsync(TimeSpan position, CancellationToken ct = default) => _audio.SeekAsync(position, ct);
        public void SetVolume(float linearVolume) => _audio.SetVolume(linearVolume);
        public IReadOnlyList<AudioDeviceInfo> EnumerateDevices() => _audio.EnumerateDevices();
        public void ApplyDsp(EqSettings settings) => _audio.ApplyDsp(settings);
        public TfAudioClockSnapshot ReadClockSnapshot() => _audio.ReadClockSnapshot();
        public bool TryCopySpectrum(Span<float> buffer, out float left, out float right)
            => _audio.TryCopySpectrum(buffer, out left, out right);
        public event EventHandler? TrackEnded { add => _audio.TrackEnded += value; remove => _audio.TrackEnded -= value; }
        public void Dispose() => _audio.Dispose();
    }

    // 声卡归还和界面续播是两步。把后一步交给用例执行，断言前确保旧回调真的跑过。
    private sealed class ResumeQueue : SynchronizationContext
    {
        private readonly TaskCompletionSource<Action> _posted = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public override void Post(SendOrPostCallback d, object? state) => _posted.SetResult(() => d(state));

        public void Close(MvLeave leave)
        {
            var previous = Current;
            SetSynchronizationContext(this);
            try { leave.Back(); }
            finally { SetSynchronizationContext(previous); }
        }

        public async Task RunAsync()
        {
            var resume = await _posted.Task.WaitAsync(TimeSpan.FromSeconds(5));
            resume();
        }
    }

    [Theory]
    [InlineData("resume")]
    [InlineData("pause")]
    [InlineData("reopen")]
    [InlineData("replace")]
    public async Task WaitingForOutputOnlyResumesTheOriginalUninterruptedSong(string action)
    {
        using var audio = new DelayedAudio();
        var repo = new SandboxMusicRepository();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager());
        var tracks = (await repo.GetLibraryTracksAsync()).Take(2).ToArray();
        await store.PlayQueueAsync(tracks);
        await audio.ConfigureOutputAsync("dac", ExclusiveBitPerfect, false);
        var first = new MvLeave(null, store.Mv, null, _ => { });
        await store.BorrowOutputForMvAsync();
        var release = audio.DelayNext();
        var ui = new ResumeQueue();
        ui.Close(first);
        Assert.False(store.IsPlaying);
        Assert.True(store.Mv.Song()!.On);

        MvLeave? second = null;
        if (action == "pause") await store.PauseSongAsync();
        if (action == "reopen") second = new MvLeave(null, store.Mv, null, _ => { });
        if (action == "replace") await store.PrepareQueueAsync(tracks); // 同一首，另一份队列
        Assert.Equal(action == "resume", store.Mv.Song()!.On);
        release.SetResult(true);
        await ui.RunAsync();
        Assert.Equal(action == "resume", audio.ReadClockSnapshot().IsPlaying != 0);
        if (second is not null)
        {
            second.Back();
            Assert.NotEqual(0, audio.ReadClockSnapshot().IsPlaying);
        }
    }

    [Theory]
    [InlineData("view", false)]
    [InlineData("rejected", false)]
    [InlineData("confirmed", false)]
    [InlineData("view", true)]
    [InlineData("rejected", true)]
    [InlineData("confirmed", true)]
    public async Task OnlyConfirmedHandoffTakesTheSongAwayFromFolderVideo(string action, bool waitingForDevice)
    {
        using var audio = new DelayedAudio();
        var repo = DispatchProxy.Create<IMusicRepository, PlaybackStoreTests.PlaybackStub>();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager());
        var speaker = new OutputTarget("speaker", "音箱", OutputTargetKind.XiaoAiSpeaker, "", true, false);
        var local = store.ActiveOutputTarget;
        var tracks = (await new SandboxMusicRepository().GetLibraryTracksAsync()).Take(2).ToArray();
        await store.PlayQueueAsync(tracks);
        await audio.ConfigureOutputAsync("dac", ExclusiveBitPerfect, false);
        var handoff = action == "view" ? null : store.HandoffCurrentToTargetAsync(speaker);
        if (handoff != null) Assert.False(handoff.IsCompleted);
        var leave = new MvLeave(null, store.Mv, null, _ => { });
        await store.BorrowOutputForMvAsync();
        var release = audio.DelayNext();
        var ui = new ResumeQueue();
        if (waitingForDevice) ui.Close(leave);

        if (handoff == null) await store.SelectOutputTargetAsync(speaker);
        else
        {
            ((PlaybackStoreTests.PlaybackStub)repo).Push.SetResult(action == "confirmed");
            Assert.Equal(action == "confirmed", await handoff);
        }
        if (!waitingForDevice) ui.Close(leave);
        Assert.Equal(action != "confirmed", store.Mv.Song()!.On);
        var returned = store.ReturnMvOutput();
        release.SetResult(true);
        await returned;
        if (waitingForDevice || action != "confirmed") await ui.RunAsync();
        await store.SelectOutputTargetAsync(local);
        Assert.Equal(tracks[0].Id, store.CurrentTrack?.Id);
        Assert.Equal(action != "confirmed", store.IsPlaying);
        Assert.Equal(action != "confirmed", audio.ReadClockSnapshot().IsPlaying != 0);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task OpeningWhileTheConfirmedHandoffIsPausingDoesNotReclaimTheSong(bool closeBeforePauseReturns)
    {
        using var audio = new DelayedAudio();
        var repo = DispatchProxy.Create<IMusicRepository, PlaybackStoreTests.PlaybackStub>();
        using var store = new PlaybackStore(audio, repo, new NetworkRouteManager());
        var tracks = await new SandboxMusicRepository().GetLibraryTracksAsync();
        await store.PlayQueueAsync(tracks.Take(2).ToArray());
        var paused = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        audio.PauseConfirmation = paused.Task;
        ((PlaybackStoreTests.PlaybackStub)repo).Push.SetResult(true);
        var handoff = store.HandoffCurrentToTargetAsync(new("speaker", "音箱", OutputTargetKind.XiaoAiSpeaker, "", true, false));
        Assert.False(handoff.IsCompleted);
        Assert.True(store.IsPlaying);
        Assert.Equal(0, audio.ReadClockSnapshot().IsPlaying);
        var leave = new MvLeave(null, store.Mv, null, _ => { });
        if (closeBeforePauseReturns) leave.Back();
        paused.SetResult();
        Assert.True(await handoff);
        if (!closeBeforePauseReturns) leave.Back();
        Assert.False(store.Mv.Song()!.On);
        Assert.Equal(0, audio.ReadClockSnapshot().IsPlaying);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task ReopeningBorrowsAgainAfterTheReturnIncludingItsRetry(bool firstAttempt)
    {
        using var audio = new DelayedAudio();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager());
        await audio.ConfigureOutputAsync("dac", ExclusiveBitPerfect, false);
        await store.BorrowOutputForMvAsync();
        var release = audio.DelayNext();
        var closing = store.ReturnMvOutput();
        var reopening = store.BorrowOutputForMvAsync();
        Assert.False(reopening.IsCompleted);
        Assert.Equal(Shared, audio.OutputMode);
        release.SetResult(firstAttempt);
        await closing;
        await reopening;
        Assert.Equal(Shared, audio.OutputMode);
        await store.ReturnMvOutput();
        Assert.Equal((ExclusiveBitPerfect, "dac", false), (audio.OutputMode, audio.SelectedDeviceId, audio.AutoSampleRateSwitch));
        Assert.Equal(firstAttempt ? 3 : 4, audio.Requests.Count(mode => mode == ExclusiveBitPerfect));
    }

    [Fact]
    public async Task ClosingAgainBeforeReopeningFinishesStillReturnsTheDeviceOnce()
    {
        using var audio = new DelayedAudio();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager());
        await store.BorrowOutputForMvAsync();
        await store.ReturnMvOutput();
        Assert.Empty(audio.Requests);
        await audio.ConfigureOutputAsync("dac", ExclusiveBitPerfect, false);
        await store.BorrowOutputForMvAsync();
        var release = audio.DelayNext();
        var closing = store.ReturnMvOutput();
        var reopening = store.BorrowOutputForMvAsync();
        var last = store.ReturnMvOutput();
        Assert.False(last.IsCompleted);
        release.SetResult(true);
        await Task.WhenAll(closing, reopening, last, store.ReturnMvOutput());
        Assert.Equal([ExclusiveBitPerfect, Shared, ExclusiveBitPerfect, Shared, ExclusiveBitPerfect], audio.Requests);
        Assert.Equal(ExclusiveBitPerfect, audio.OutputMode);
    }
}
