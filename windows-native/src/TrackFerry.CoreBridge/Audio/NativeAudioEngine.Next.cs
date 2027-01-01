using TrackFerry.CoreBridge.Native;

namespace TrackFerry.CoreBridge.Audio;

internal interface IGaplessEngine
{
    IPreparedNext? PrepareNext(string path);
}

internal interface IPreparedNext : IDisposable
{
    bool Arm();
    bool Selected(bool cancel);
}

public sealed partial class NativeAudioEngine : IGaplessEngine
{
    private long _nextToken;
    private long _outputRevision;

    IPreparedNext? IGaplessEngine.PrepareNext(string path)
    {
        if (!IsNativeActiveForCurrentTrack) return null;
        var generation = Volatile.Read(ref _loadGeneration);
        var output = Volatile.Read(ref _outputRevision);
        var prepared = new SafeTfAudioSourceHandle(TfAudioNative.tf_audio_desktop_prepare_next(path));
        if (prepared.IsInvalid)
        {
            prepared.Dispose();
            return null;
        }
        return new PreparedNext(this, prepared, generation, output, (ulong)Interlocked.Increment(ref _nextToken));
    }

    private sealed class PreparedNext(NativeAudioEngine owner, SafeTfAudioSourceHandle source,
        long generation, long output, ulong token) : IPreparedNext
    {
        public bool Arm()
        {
            if (!owner.IsNativeActiveForCurrentTrack || generation != Volatile.Read(ref owner._loadGeneration) ||
                output != Volatile.Read(ref owner._outputRevision)) return false;
            return TfAudioNative.tf_audio_desktop_queue_next(owner._nativeHandle!, source, token) != 0;
        }

        public bool Selected(bool cancel)
        {
            if (!owner.IsNativeActiveForCurrentTrack ||
                TfAudioNative.tf_audio_desktop_transitioned(owner._nativeHandle!, token, cancel ? (byte)1 : (byte)0) == 0)
                return false;
            owner._localSource = true;
            owner._rangeDestination = null;
            return true;
        }

        public void Dispose() => source.Dispose();
    }
}
