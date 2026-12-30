using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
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
        public Task PauseAsync(CancellationToken ct = default) => _audio.PauseAsync(ct);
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
