using System.Runtime.InteropServices;

namespace TrackFerry.CoreBridge.Native;

/// <summary>
/// Rust `tf-audio-desktop` 桌面发烧级音频引擎 P/Invoke C-ABI 绑定。
/// 支持 WASAPI 共享/独占输出、自动采样率切换、10 段参量 EQ、ReplayGain、交叉淡化以及无锁时钟/频谱快照。
/// </summary>
public static class TfAudioNative
{
    private const string LibraryName = "tf_audio_desktop";
    private static readonly Lazy<bool> s_isAvailable = new(ProbeLibrary, isThreadSafe: true);

    /// <summary>
    /// 指示本机是否成功加载 `tf_audio_desktop.dll`。
    /// </summary>
    public static bool IsAvailable => s_isAvailable.Value;

    private static bool ProbeLibrary()
    {
        if (!OperatingSystem.IsWindows())
        {
            return false;
        }

        if (NativeLibrary.TryLoad(LibraryName, typeof(TfAudioNative).Assembly, null, out var handle))
        {
            var compatible = NativeLibrary.TryGetExport(handle, "tf_audio_desktop_queue_next", out _) &&
                NativeLibrary.TryGetExport(handle, "tf_audio_desktop_set_replay_gain", out _);
            NativeLibrary.Free(handle);
            return compatible;
        }
        return false;
    }

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern IntPtr tf_audio_desktop_create();

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern void tf_audio_desktop_destroy(IntPtr audioHandle);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_load_uri(
        SafeTfAudioHandle audioHandle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string uriOrPathUtf8,
        double replayGainDb,
        byte gaplessPreload);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern byte tf_audio_desktop_has_decoder();

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern IntPtr tf_audio_desktop_prepare_stream_ex(
        SafeTfAudioHandle audioHandle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string uri,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? bearerToken,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? cachePath, out byte decodeError, out IntPtr reason);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern void tf_audio_free_string(IntPtr text);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern IntPtr tf_audio_desktop_prepare_stream(
        SafeTfAudioHandle audioHandle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string uri,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? bearerToken,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? cachePath,
        out byte decodeError);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern IntPtr tf_audio_desktop_prepare_http(
        SafeTfAudioHandle audioHandle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string uri,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? bearerToken,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? cachePath);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern TfNativeStatus tf_audio_desktop_load_prepared(
        SafeTfAudioHandle audioHandle,
        SafeTfAudioSourceHandle source,
        double replayGainDb,
        byte gaplessPreload);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern IntPtr tf_audio_desktop_prepare_next(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string path);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern byte tf_audio_desktop_queue_next(SafeTfAudioHandle handle, SafeTfAudioSourceHandle source, ulong token);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern byte tf_audio_desktop_transitioned(SafeTfAudioHandle handle, ulong token, byte cancel);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern TfNativeStatus tf_audio_desktop_set_replay_gain(SafeTfAudioHandle handle, byte mode);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    internal static extern void tf_audio_desktop_destroy_prepared(IntPtr source);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_play_synth(
        SafeTfAudioHandle audioHandle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string styleUtf8,
        uint sampleRate,
        ulong durationMs,
        byte gaplessPreload);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_play(SafeTfAudioHandle audioHandle);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_pause(SafeTfAudioHandle audioHandle);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_stop(SafeTfAudioHandle audioHandle);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_seek(
        SafeTfAudioHandle audioHandle,
        double positionSeconds,
        out ulong outSeekGeneration);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_set_volume(
        SafeTfAudioHandle audioHandle,
        float linearVolume);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_set_output_device(
        SafeTfAudioHandle audioHandle,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string? deviceIdUtf8,
        byte exclusiveMode,
        byte autoSampleRateSwitch);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_enumerate_devices(
        SafeTfAudioHandle audioHandle,
        [Out] TfDeviceDescriptor[] buffer,
        uint capacity,
        out uint outCount);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_set_dsp(
        SafeTfAudioHandle audioHandle,
        in TfDspSettingsNative settings);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_set_crossfade_ms(
        SafeTfAudioHandle audioHandle,
        uint crossfadeMs);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_read_clock_snapshot(
        SafeTfAudioHandle audioHandle,
        out TfAudioClockSnapshot outSnapshot);

    [DllImport(LibraryName, CallingConvention = CallingConvention.Cdecl, ExactSpelling = true)]
    public static extern TfNativeStatus tf_audio_desktop_read_spectrum_snapshot(
        SafeTfAudioHandle audioHandle,
        out TfSpectrumSnapshot outSnapshot);
}
