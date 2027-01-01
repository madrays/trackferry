using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Native;

namespace TrackFerry.CoreBridge.State;

public sealed partial class PlaybackStore
{
    private long _compatibleGeneration = -1;
    private long _openingSource = -1;
    private bool UsingCompatibility => _compatibleGeneration == Volatile.Read(ref _playRequestGeneration);

    // Reopen within the same queue occurrence. Both startup and late errors consume this one retry.
    private async Task LoadSourceAsync(CoreMusicRepository core, TrackItem track, string uri,
        Func<bool> current, CancellationToken ct)
    {
        var generation = Volatile.Read(ref _playRequestGeneration);
        var scope = core.PlaybackCache.WmaScope;
        bool Valid() => current() && !ct.IsCancellationRequested && generation == Volatile.Read(ref _playRequestGeneration)
            && ReferenceEquals(core, _repository) && core.PlaybackCache.WmaScope == scope;
        if (UsingCompatibility) uri = core.CompatibilityStream(track);
        var original = track.IsOriginal(uri) && core.HasLocalDecoder;
        Volatile.Write(ref _openingSource, generation);
        try
        {
            await core.PlaybackCache.LoadAsync(_audioEngine, track, uri,
                _routeManager.CurrentRoute == NetworkRouteKind.Disconnected, _utcNowProvider(), Valid, ct, compatibleOnly: UsingCompatibility).ConfigureAwait(false);
        }
        catch (OriginalDecodeException) when (original && Valid() && !UsingCompatibility)
        {
            await OpenCompatibilityAsync(core, track, generation, Valid, ct).ConfigureAwait(false);
        }
        finally { Interlocked.CompareExchange(ref _openingSource, -1, generation); }
    }

    private async Task OpenCompatibilityAsync(CoreMusicRepository core, TrackItem track, long generation,
        Func<bool> valid, CancellationToken ct)
    {
        if (!valid() || Interlocked.Exchange(ref _compatibleGeneration, generation) == generation) return;
        var uri = core.CompatibilityStream(track);
        await core.PlaybackCache.LoadAsync(_audioEngine, track, uri, _routeManager.CurrentRoute == NetworkRouteKind.Disconnected,
            _utcNowProvider(), valid, ct, compatibleOnly: true).ConfigureAwait(false);
        if (valid()) RunOnUi(() => { if (valid()) CurrentQualityChanged?.Invoke(this, CurrentQuality); });
    }

    private bool HandleSourceFailure(in TfAudioClockSnapshot clock)
    {
        if ((clock.SourceFlags & (AudioSourceFlags.ReadFailed | AudioSourceFlags.OriginalDecodeFailed)) == 0) return false;
        var generation = Volatile.Read(ref _playRequestGeneration);
        if (Volatile.Read(ref _openingSource) == generation || PendingLocalLoad != null) return true;
        if (clock.SourceFlags.HasFlag(AudioSourceFlags.ReadFailed))
        {
            // The decoder has no more input. Keep the local bookmark and let the
            // normal play command reopen this occurrence on the current route.
            DiscardPrediction();
            if (ViewingLocal)
            {
                CancelSeek();
                PositionSeconds = clock.PositionSeconds;
                OnPropertyChanged(nameof(DisplayedPositionSeconds));
                UpdateLyricTracking(TimeSpan.FromSeconds(PositionSeconds));
            }
            else _savedPosition = clock.PositionSeconds;
            ReportPlaybackFailure(new IOException("音频读取中断"));
            return true;
        }
        if (UsingCompatibility) return true;
        if (_repository is not CoreMusicRepository core ||
            (ViewingLocal ? CurrentTrack : _savedLocalTrack) is not { } track || track.ExtendedFormat() is null) return false;
        var scope = core.PlaybackCache.WmaScope;
        var at = _hasPendingSeek && ViewingLocal ? _pendingSeekTargetSeconds : clock.PositionSeconds;
        bool Valid() => !_disposed && ReferenceEquals(core, _repository) && core.PlaybackCache.WmaScope == scope &&
            generation == Volatile.Read(ref _playRequestGeneration) &&
            (ViewingLocal ? CurrentTrack : _savedLocalTrack)?.Id == track.Id;
        _ = ResumeAsync();
        return true;

        async Task ResumeAsync()
        {
            var load = new LocalLoad(generation) { Seek = at > 0 ? TimeSpan.FromSeconds(at) : null };
            Volatile.Write(ref _localLoad, load);
            try
            {
                DiscardPrediction();
                await OpenCompatibilityAsync(core, track, generation, Valid, CancellationToken.None);
                await FinishLocalLoadAsync(load, Valid, CancellationToken.None);
            }
            catch (Exception error)
            {
                if (!Valid()) return;
                await StopLocalAudioAsync(CancellationToken.None);
                if (Valid()) ReportPlaybackFailure(error);
            }
            finally { Interlocked.CompareExchange(ref _localLoad, null, load); }
        }
    }
}
