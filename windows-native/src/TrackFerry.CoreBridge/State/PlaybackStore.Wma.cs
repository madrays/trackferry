using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

public sealed partial class PlaybackStore
{
    // 同一队列项内换表示，沿用原来的歌词、进度和听歌记录。打开时和出声后共用一次机会。
    private async Task LoadLocalWmaAsync(TrackItem track, string address, Func<bool> current, CancellationToken ct)
    {
        var repository = (CoreMusicRepository)_repository;
        var cache = repository.PlaybackCache;
        var scope = cache.WmaScope;
        var generation = Volatile.Read(ref _playRequestGeneration);
        var retried = WmaAudio.Original(address) ? 0 : 1;
        bool SameSession() => !_disposed && generation == Volatile.Read(ref _playRequestGeneration) &&
            ReferenceEquals(repository, _repository) && scope == cache.WmaScope;
        bool Loading() => current() && SameSession();
        bool StillSelected() => SameSession() && (ViewingLocal ? CurrentTrack : _savedLocalTrack)?.Id == track.Id;

        async Task Open(string uri, Func<bool> valid, CancellationToken token)
        {
            // 系统可以紧接着“已打开”就发来失败。缓存交接完成前仍按本次打开失败处理。
            var gate = new object();
            var ready = false;
            WmaFailure? reported = null;
            await cache.LoadAsync(_audioEngine, track, uri, _routeManager.CurrentRoute == NetworkRouteKind.Disconnected,
                _utcNowProvider(), valid, token, failure =>
                {
                    lock (gate)
                    {
                        if (reported is not null) return;
                        reported = failure;
                        if (!ready) return;
                    }
                    RunOnUi(() => _ = RecoverAsync(failure));
                }).ConfigureAwait(false);
            lock (gate)
            {
                ready = true;
                if (reported is { DecodeError: true }) throw new WmaDecodeException();
                if (reported is not null) throw new IOException("播放器无法打开这首歌。");
            }
        }

        string Compatibility()
        {
            var uri = repository.WmaCompatibilityStream(track);
            if (string.IsNullOrEmpty(uri)) throw new IOException("未连接服务器。");
            return uri;
        }

        async Task RecoverAsync(WmaFailure failure)
        {
            if (!StillSelected()) return;
            try
            {
                if (!failure.DecodeError || Interlocked.Exchange(ref retried, 1) != 0)
                    throw new IOException("无法播放这首歌。");
                var position = failure.Position > TimeSpan.Zero ? failure.Position :
                    TimeSpan.FromSeconds(Math.Max(0, ViewingLocal ? DisplayedPositionSeconds : _savedPosition));
                await Open(Compatibility(), StillSelected, CancellationToken.None);
                if (!StillSelected()) return;
                if (position > TimeSpan.Zero) await _audioEngine.SeekAsync(position);
                if (!StillSelected()) return;
                if (!_mvHolds && (ViewingLocal ? IsPlaying : _savedLocalPlaying))
                    await _audioEngine.PlayAsync();
                else await _audioEngine.PauseAsync();
            }
            catch (Exception)
            {
                if (!StillSelected()) return;
                await StopLocalAudioAsync(CancellationToken.None);
                if (!StillSelected()) return;
                if (ViewingLocal)
                {
                    IsPlaying = IsSwitchingTrack = IsBuffering = false;
                    _engineStopped = true;
                    PlaybackStateChanged?.Invoke(this, false);
                    StatusBanner = "播放失败，请重试";
                }
                else
                {
                    _savedLocalPlaying = false;
                    _savedEngineStopped = true;
                }
            }
        }

        try
        {
            try { await Open(address, Loading, ct).ConfigureAwait(false); }
            catch (WmaDecodeException) when (Loading() && !ct.IsCancellationRequested &&
                Interlocked.Exchange(ref retried, 1) == 0)
            {
                await Open(Compatibility(), Loading, ct).ConfigureAwait(false);
            }
            ct.ThrowIfCancellationRequested();
            if (!SameSession()) throw new OperationCanceledException();
        }
        catch
        {
            if (Loading() && !ViewingLocal && _savedLocalTrack?.Id == track.Id)
            {
                _savedLocalPlaying = false;
                _savedEngineStopped = true;
            }
            throw;
        }
    }
}
