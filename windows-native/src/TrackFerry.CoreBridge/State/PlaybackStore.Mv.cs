using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Mv;

namespace TrackFerry.CoreBridge.State;

// 看 MV 时本机的歌怎么停、怎么接。界面正看着音箱或电视时，本机可能还在后台放，一样要停。
public sealed partial class PlaybackStore
{
    private MvDeck? _mvDeck;
    private int _mvHandoff;
    private long _mvReleasing = -1;
    private volatile bool _mvHolds;  // 歌还在加载就打开了 MV：加载好以后也不出声
    private (string? Device, bool AutoRate)? _mvBorrowed; // 独占输出先让给 MV，记着原来怎么设的
    private bool _mvNeedsOutput;
    private Task _mvOutput = Task.CompletedTask;

    /// <summary>本机放歌的播放器，给 MV 用。</summary>
    public IMvDeck Mv => _mvDeck ??= new MvDeck(this);

    /// <summary>系统明确要求暂停时，声卡还没还回来也要撤回本机续播。</summary>
    public Task PauseSongAsync()
    {
        if (ViewingLocal) _mvDeck?.CancelResume();
        return IsPlaying ? TogglePlayPauseAsync() : Task.CompletedTask;
    }

    private bool ViewingLocal => ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop;

    /// <summary>本机音量；看着别的设备时，界面上的音量是那台设备的。</summary>
    public float LocalVolume
    {
        get => ViewingLocal ? Volume : _savedVolume;
        set
        {
            if (ViewingLocal)
            {
                SetVolume(value);
                return;
            }
            _savedVolume = Math.Clamp(value, 0f, 1f);
            _audioEngine.SetVolume(_savedVolume);
        }
    }

    /// <summary>独占输出不放开，MV 就没有声音。先借成共享的，看完由 <see cref="ReturnMvOutput"/> 还回去。</summary>
    public Task BorrowOutputForMvAsync()
    {
        if (_mvNeedsOutput && !_mvOutput.IsCompleted) return _mvOutput;
        _mvNeedsOutput = true;
        return _mvOutput = SetMvOutputAsync(_mvOutput, borrow: true);
    }

    public Task ReturnMvOutput()
    {
        if (!_mvNeedsOutput) return _mvOutput;
        _mvNeedsOutput = false;
        return _mvOutput = SetMvOutputAsync(_mvOutput, borrow: false);
    }

    private async Task SetMvOutputAsync(Task before, bool borrow)
    {
        // 先排完上一次归还及其重试，再看声卡。快速重开时眼前的共享可能只是暂时的。
        await before.ConfigureAwait(false);
        if (_disposed) return;
        if (borrow)
        {
            if (_audioEngine.OutputMode != WasapiOutputMode.ExclusiveBitPerfect) return;
            _mvBorrowed = (_audioEngine.SelectedDeviceId, _audioEngine.AutoSampleRateSwitch);
        }
        if (_mvBorrowed is not { } was) return;
        var mode = borrow ? WasapiOutputMode.Shared : WasapiOutputMode.ExclusiveBitPerfect;
        try
        {
            if (!await _audioEngine.ConfigureOutputAsync(was.Device, mode, was.AutoRate).ConfigureAwait(false))
            {
                await Task.Delay(500).ConfigureAwait(false); // MV 刚关，声卡可能还没放开
                if (_disposed) return;
                if (!await _audioEngine.ConfigureOutputAsync(was.Device, mode, was.AutoRate).ConfigureAwait(false))
                {
                    Diagnostics.DiagLog.W("MV", $"输出方式没能换成 {mode}");
                    return;
                }
            }
            if (!borrow) _mvBorrowed = null;
        }
        catch (Exception error) { Diagnostics.DiagLog.W("MV", "切换输出方式失败", error); }
    }

    private sealed class MvDeck(PlaybackStore store) : IMvDeck
    {
        private sealed record Pending(string Key);
        private Pending? _resuming;

        public void CancelResume() => Interlocked.Exchange(ref _resuming, null);

        public MvSong? Song()
        {
            store.AcceptTransition();
            var local = store.ViewingLocal;
            var track = local ? store.CurrentTrack : store._savedLocalTrack;
            if (track is null) return null;
            var count = local ? store.QueueTotalCount
                : store._savedLibraryQueue is not null ? store._savedLibraryCount : store._savedLocalQueue?.Count ?? 0;
            var generation = Volatile.Read(ref store._playRequestGeneration);
            var key = $"{generation}:{Volatile.Read(ref store._mvHandoff)}:{track.Id}";
            // 对方已接手、界面还没切过去时，旧视角的播放标志已经不能用来决定续播。
            var on = generation != Volatile.Read(ref store._mvReleasing) &&
                (Volatile.Read(ref _resuming)?.Key == key || (local ? store.IsPlaying : store._savedLocalPlaying));
            return new(key, track.Id, on, count);
        }

        public void Pause()
        {
            CancelResume();
            store._mvHolds = true;
            if (store.ViewingLocal)
            {
                if (store.IsPlaying) _ = store.TogglePlayPauseAsync();
                return;
            }
            store._savedLocalPlaying = false;
            _ = store._audioEngine.PauseAsync();
        }

        public void Resume() => _ = AfterOutputAsync(async () =>
        {
            store._mvHolds = false;
            if (store.ViewingLocal)
            {
                if (!store.IsPlaying) await store.TogglePlayPauseAsync();
                return;
            }
            store._savedLocalPlaying = true;
            await store._audioEngine.PlayAsync();
        });

        public void Next() => _ = AfterOutputAsync(() =>
        {
            store._mvHolds = false;
            if (store.ViewingLocal) return store.NextAsync();
            store._savedLocalPlaying = true;
            return store.AdvanceLocalAsync(CancellationToken.None, true, store._playRequestGeneration);
        });

        /// <summary>独占输出还回来以后再出声；这之前也算在放，免得又被别处当成停着。</summary>
        private async Task AfterOutputAsync(Func<Task> act)
        {
            if (Song() is not { } song) return;
            var pending = new Pending(song.Key);
            Interlocked.Exchange(ref _resuming, pending);
            Task? done = null;
            try
            {
                await store.ReturnMvOutput();
                if (!ReferenceEquals(Volatile.Read(ref _resuming), pending) || Song()?.Key != pending.Key) return;
                done = act();
            }
            catch (Exception error) { Diagnostics.DiagLog.W("MV", "接着放歌失败", error); }
            finally { Interlocked.CompareExchange(ref _resuming, null, pending); }
            try { if (done is not null) await done; }
            catch (Exception error) { Diagnostics.DiagLog.W("MV", "接着放歌失败", error); }
        }
    }
}
