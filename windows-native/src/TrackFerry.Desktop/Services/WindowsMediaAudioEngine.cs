using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Native;
using Windows.Devices.Enumeration;
using Windows.Media.Core;
using Windows.Media.Devices;
using Windows.Media.Playback;
using Windows.Storage.Streams;

namespace TrackFerry.Desktop.Services;

/// <summary>
/// Windows 11 原生 Media Foundation 真实音频播放引擎：
/// - 真实解码并出声播放 FLAC / ALAC / MP3 / AAC / WAV / OGG；
/// - 自动携带 Device Bearer Token / 管理员 Cookie 拉取 TrackFerry HTTP/HTTPS 音频流并支持毫秒级 Seek；
/// - 沙盒虚拟流（sandbox://）自动回退至 SynthFallbackAudioEngine，零报错；
/// - 额外提供 PlayOneShotBytesAsync 供 AI 语音本机试听直接出声。
/// </summary>
public sealed class WindowsMediaAudioEngine : IAudioEngine, IWmaAudioEngine
{
    private readonly Func<string, string, string?, CancellationToken, Task<string?>> _streamDownloader;
    private readonly PlaybackCache _cache;
    private readonly SynthFallbackAudioEngine _sandboxFallback = new();
    private readonly MediaPlayer _player;
    private MediaPlayer? _wmaPlayer;
    private MediaPlayer ActivePlayer => _wmaPlayer ?? _player;
    private readonly MediaPlayer _previewPlayer;
    private readonly Func<string> _cacheDirectory;
    private string CacheDirectory => _cacheDirectory();
    private readonly object _sync = new();

    private MediaSource? _currentMediaSource;
    private MediaSource? _previewMediaSource;
    private IReadOnlyList<AudioDeviceInfo> _cachedDevices =
    [
        new("default", "系统默认输出设备（跟随 Windows 混音器）", true, false, 192000, 24)
    ];
    private int _deviceRefreshRunning;

    private bool _usingSandbox;
    private bool _disposed;
    private ulong _seekGeneration;
    private float _userVolume = 0.85f;
    private double _durationSeconds;
    private uint _sampleRateHz = 48000;
    private uint _bitDepth = 24;
    private volatile bool _completeSource;
    public bool HasCompleteSource => _completeSource && !_usingSandbox;
    private CancellationTokenSource? _loadCts;
    private readonly float[] _eqGains = new float[EqPresets.BandCount];
    private bool _eqEnabled = true;

    public bool IsNativeBackend => !_usingSandbox;
    public bool IsExclusiveModeActive => false;
    public WasapiOutputMode OutputMode { get; private set; } = WasapiOutputMode.Shared;
    public bool AutoSampleRateSwitch { get; private set; } = true;
    public string? SelectedDeviceId { get; private set; }
    public ReplayGainMode ReplayGainMode { get; set; } = ReplayGainMode.Track;

    private int _crossfadeMs;
    public int CrossfadeMs
    {
        get => _crossfadeMs;
        set
        {
            _crossfadeMs = Math.Clamp(value, 0, 12000);
            _sandboxFallback.CrossfadeMs = _crossfadeMs;
        }
    }

    public event EventHandler? TrackEnded;
    public event EventHandler? DevicesRefreshed;

    public WindowsMediaAudioEngine(
        Func<string, string, string?, CancellationToken, Task<string?>> streamDownloader,
        PlaybackCache cache,
        Func<string> cacheDirectory)
    {
        _streamDownloader = streamDownloader;
        _cache = cache;
        _cacheDirectory = cacheDirectory;
        Directory.CreateDirectory(CacheDirectory);

        _player = new MediaPlayer
        {
            AutoPlay = false,
            AudioCategory = MediaPlayerAudioCategory.Media,
            Volume = _userVolume
        };
        _player.MediaEnded += OnMediaEnded;
        _player.MediaFailed += (_, e) =>
            TrackFerry.CoreBridge.Diagnostics.DiagLog.E("播放器", $"系统播放器报错 {e.Error}：{e.ErrorMessage}");

        _previewPlayer = new MediaPlayer
        {
            AutoPlay = true,
            AudioCategory = MediaPlayerAudioCategory.Communications,
            Volume = 0.9
        };

        _sandboxFallback.TrackEnded += (_, e) =>
        {
            if (_usingSandbox) TrackEnded?.Invoke(this, e);
        };

        TriggerDeviceRefreshAsync();
        CleanupOldPreviewFiles();
    }

    private void OnMediaEnded(MediaPlayer sender, object args)
    {
        if (!_usingSandbox && _wmaPlayer is null)
        {
            TrackEnded?.Invoke(this, EventArgs.Empty);
        }
    }

    public async Task<bool> CanPlayWmaAsync(CancellationToken ct)
    {
        if (_disposed) return false;
        try
        {
            // MFAudioFormat_WMAudioV8。系统组件可能被裁掉，查询失败时保留 MP3 路径。
            var decoders = await new CodecQuery().FindAllAsync(CodecKind.Audio, CodecCategory.Decoder,
                "{00000161-0000-0010-8000-00AA00389B71}").AsTask(ct).ConfigureAwait(false);
            return decoders.Count > 0;
        }
        catch (Exception) when (!ct.IsCancellationRequested) { return false; }
    }

    public async Task LoadWmaFileAsync(TrackItem track, string path, Action<WmaFailure> failed, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        if (_disposed || !File.Exists(path)) throw new FileNotFoundException();
        var original = path.EndsWith(".wma", StringComparison.OrdinalIgnoreCase);
        var previous = Interlocked.Exchange(ref _loadCts, null);
        previous?.Cancel();
        previous?.Dispose();
        _usingSandbox = false;
        _completeSource = false;
        _durationSeconds = track.Duration.TotalSeconds;
        _sampleRateHz = (uint)Math.Max(track.SampleRateHz, 0);
        _bitDepth = (uint)Math.Max(track.BitDepth, 0);
        // 每次打开单独绑定回调，旧文件晚到的解码错误不能让新歌换流。
        var opened = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var broken = 0;
        var player = new MediaPlayer
        {
            AutoPlay = false, AudioCategory = MediaPlayerAudioCategory.Media,
            AudioDevice = _player.AudioDevice, Volume = _userVolume
        };
        CloseWmaPlayer();
        _wmaPlayer = player;
        player.MediaEnded += (_, _) =>
        {
            if (_wmaPlayer == player && !ct.IsCancellationRequested && Volatile.Read(ref broken) == 0)
                TrackEnded?.Invoke(this, EventArgs.Empty);
        };
        player.MediaOpened += (_, _) => opened.TrySetResult();
        player.MediaFailed += (_, args) =>
        {
            if (_wmaPlayer != player || _disposed || ct.IsCancellationRequested || Interlocked.Exchange(ref broken, 1) != 0) return;
            var decode = original && args.Error is MediaPlayerError.DecodingError or MediaPlayerError.SourceNotSupported;
            if (opened.TrySetException(decode ? new WmaDecodeException() : new IOException("播放器无法打开这首歌。"))) return;
            var position = TimeSpan.Zero;
            try { position = player.PlaybackSession.Position; } catch { }
            failed(new(decode, position));
        };
        try
        {
            player.Source = MediaSource.CreateFromUri(new Uri(path, UriKind.Absolute));
            await opened.Task.WaitAsync(ct).ConfigureAwait(false);
            ct.ThrowIfCancellationRequested();
            if (_wmaPlayer != player) throw new OperationCanceledException();
            _completeSource = true;
        }
        catch
        {
            CloseWmaPlayer(player);
            throw;
        }
    }

    private void CloseWmaPlayer(MediaPlayer? expected = null)
    {
        var player = expected ?? _wmaPlayer;
        if (player is null || Interlocked.CompareExchange(ref _wmaPlayer, null, player) != player) return;
        _completeSource = false;
        try
        {
            var source = player.Source as MediaSource;
            player.Source = null;
            source?.Dispose();
        }
        catch (Exception) { }
        player.Dispose();
    }

    /// <summary>
    /// 供 NativeAudioEngine 与自身共用：把 HTTP/HTTPS 音频流（或历史 .audio 离线文件）
    /// 通过长超时流式下载缓存为带真实扩展名的本地文件，按哈希通配复用缓存。
    /// </summary>
    public Task<string?> PrepareLocalPlayableFileAsync(TrackItem track, string streamUri, CancellationToken ct = default)
        => ResolvePlayableLocalPathAsync(track, streamUri, ct);

    public (string? CachedPath, string CachePath) GetRangeCachePaths(TrackItem track, string streamUri)
    {
        var hash = _cache.StreamKey(track, streamUri);
        var directory = CacheDirectory;
        var existing = FindCachedAudioByPrefix(directory, hash);
        if (existing is null) TrimStreamCache();
        return (existing, Path.Combine(directory, hash + ".audio"));
    }

    public async Task LoadTrackAsync(TrackItem track, string streamUri, bool gaplessPreload = false, CancellationToken ct = default)
    {
        // 额外预取由播放队列统一管理，不能在这里另开无取消、无上限的下载。
        if (gaplessPreload) return;
        CloseWmaPlayer();
        _completeSource = false;
        if (NativeAudioEngine.IsSandboxUri(streamUri))
        {
            _usingSandbox = true;
            SafePauseMediaPlayer();
            await _sandboxFallback.LoadTrackAsync(track, streamUri, false, ct).ConfigureAwait(false);
            return;
        }

        var loading = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var loadToken = loading.Token;
        var prior = Interlocked.Exchange(ref _loadCts, loading);
        prior?.Cancel();
        prior?.Dispose();

        _usingSandbox = false;
        _ = _sandboxFallback.PauseAsync();
        _durationSeconds = Math.Max(1.0, track.Duration.TotalSeconds);
        _sampleRateHz = (uint)Math.Clamp(track.SampleRateHz > 0 ? track.SampleRateHz : 48000, 8000, 384000);
        _bitDepth = (uint)Math.Clamp(track.BitDepth > 0 ? track.BitDepth : 24, 16, 32);

        var localPath = await ResolvePlayableLocalPathAsync(track, streamUri, loadToken).ConfigureAwait(false);
        if (loadToken.IsCancellationRequested) return;

        if (!string.IsNullOrWhiteSpace(localPath) && File.Exists(localPath))
        {
            try
            {
                var source = MediaSource.CreateFromUri(new Uri(localPath, UriKind.Absolute));
                try
                {
                    if (PlaybackCache.IsTemporary(localPath))
                    {
                        await source.OpenAsync().AsTask(loadToken).ConfigureAwait(false);
                        loadToken.ThrowIfCancellationRequested();
                        if (source.State != MediaSourceState.Opened) throw new InvalidDataException();
                    }
                    SetPlayerSource(source);
                    _completeSource = true;
                }
                catch { source.Dispose(); throw; }
                ApplyEffectiveVolume();
                return;
            }
            catch (Exception ex)
            {
                if (PlaybackCache.IsTemporary(localPath)) throw;
                TrackFerry.CoreBridge.Diagnostics.DiagLog.W("播放器", "本地缓存文件打不开", ex);
                // 解码器异常时退回沙盒时钟避免崩溃
            }
        }
        else if (PlaybackCache.IsTemporary(streamUri)) throw new FileNotFoundException();
        else if (Uri.TryCreate(streamUri, UriKind.Absolute, out var directUri) &&
                 !streamUri.Contains("/api/client/v1/", StringComparison.OrdinalIgnoreCase))
        {
            try
            {
                SetPlayerSource(MediaSource.CreateFromUri(directUri));
                ApplyEffectiveVolume();
                return;
            }
            catch { }
        }

        // 若完全拉取失败，退回计时器并维持界面不崩溃
        _usingSandbox = true;
        await _sandboxFallback.LoadTrackAsync(track, streamUri, false, ct).ConfigureAwait(false);
    }

    private void SetPlayerSource(MediaSource nextSource)
    {
        var old = Interlocked.Exchange(ref _currentMediaSource, nextSource);
        _player.Source = nextSource;
        try { old?.Dispose(); } catch { }
    }

    private async Task<string?> ResolvePlayableLocalPathAsync(TrackItem track, string streamUri, CancellationToken ct)
    {
        if (File.Exists(streamUri))
        {
            return EnsurePlayableFileExtension(streamUri);
        }
        if (Uri.TryCreate(streamUri, UriKind.Absolute, out var fileUri) && fileUri.IsFile && File.Exists(fileUri.LocalPath))
        {
            return EnsurePlayableFileExtension(fileUri.LocalPath);
        }

        if (!streamUri.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
            !streamUri.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            return null;
        }

        var hash = _cache.StreamKey(track, streamUri);
        // 通配匹配任意已知音频扩展名（.flac / .mp3 / .m4a / .wav / .ogg），彻底解决 FLAC 缓存未命中重复下载
        var directory = CacheDirectory;
        var existing = FindCachedAudioByPrefix(directory, hash);
        if (!string.IsNullOrWhiteSpace(existing))
        {
            return existing;
        }

        var fallbackExt = GuessAudioExtension(track.Format, streamUri);
        var destinationWithoutExt = Path.Combine(directory, hash);
        var savedPath = await _streamDownloader(streamUri, destinationWithoutExt, fallbackExt, ct).ConfigureAwait(false);
        if (string.IsNullOrWhiteSpace(savedPath) || !File.Exists(savedPath) || ct.IsCancellationRequested)
        {
            return null;
        }

        TrimStreamCache();
        return savedPath;
    }

    private static string? FindCachedAudioByPrefix(string dir, string prefix)
    {
        try
        {
            if (!Directory.Exists(dir)) return null;
            foreach (var f in Directory.EnumerateFiles(dir, $"{prefix}.*"))
            {
                if (!CoreMusicRepository.IsStreamCacheFile(Path.GetFileName(f))) continue;
                if (new FileInfo(f).Length > 1024)
                {
                    return EnsurePlayableFileExtension(f);
                }
            }
        }
        catch { }
        return null;
    }

    private static string EnsurePlayableFileExtension(string path)
    {
        if (!path.EndsWith(".audio", StringComparison.OrdinalIgnoreCase)) return path;
        try
        {
            var head = new byte[16];
            int read;
            using (var fs = File.OpenRead(path))
            {
                read = fs.Read(head, 0, head.Length);
            }
            var ext = DetectExtensionByMagic(head.AsSpan(0, read)) ?? ".mp3";
            var target = Path.ChangeExtension(path, ext);
            if (!File.Exists(target))
            {
                File.Move(path, target, overwrite: true);
            }
            return File.Exists(target) ? target : path;
        }
        catch
        {
            return path;
        }
    }

    private static string GuessAudioExtension(string? formatHint, string uri)
    {
        var f = (formatHint ?? string.Empty).ToLowerInvariant();
        if (f.Contains("flac")) return ".flac";
        if (f.Contains("wav")) return ".wav";
        if (f.Contains("alac") || f.Contains("m4a") || f.Contains("aac")) return ".m4a";
        if (f.Contains("ogg") || f.Contains("opus")) return ".ogg";
        if (uri.Contains("quality=128", StringComparison.OrdinalIgnoreCase) ||
            uri.Contains("quality=192", StringComparison.OrdinalIgnoreCase) ||
            uri.Contains("quality=320", StringComparison.OrdinalIgnoreCase))
        {
            return ".mp3";
        }
        return ".mp3";
    }

    private static string? DetectExtensionByMagic(ReadOnlySpan<byte> b)
    {
        if (b.Length < 12) return null;
        if (b[0] == (byte)'f' && b[1] == (byte)'L' && b[2] == (byte)'a' && b[3] == (byte)'C') return ".flac";
        if (b[0] == (byte)'R' && b[1] == (byte)'I' && b[2] == (byte)'F' && b[3] == (byte)'F') return ".wav";
        if (b[0] == (byte)'O' && b[1] == (byte)'g' && b[2] == (byte)'g' && b[3] == (byte)'S') return ".ogg";
        if (b[4] == (byte)'f' && b[5] == (byte)'t' && b[6] == (byte)'y' && b[7] == (byte)'p') return ".m4a";
        if ((b[0] == (byte)'I' && b[1] == (byte)'D' && b[2] == (byte)'3') || (b[0] == 0xFF && (b[1] & 0xE0) == 0xE0)) return ".mp3";
        return null;
    }

    private void CleanupOldPreviewFiles()
    {
        try
        {
            var cutoff = DateTime.UtcNow.AddMinutes(-3);
            foreach (var f in new DirectoryInfo(CacheDirectory).GetFiles("ai-preview-*"))
            {
                if (f.LastWriteTimeUtc < cutoff)
                {
                    try { f.Delete(); } catch { }
                }
            }
        }
        catch { }
    }

    private void TrimStreamCache()
    {
        CleanupOldPreviewFiles();
        _cache.TrimStreams();
    }

    /// <summary>
    /// 播放一次性短音频字节（专用于 AI 语音本机试听，返回是否成功出声）。
    /// </summary>
    public async Task<bool> PlayOneShotBytesAsync(byte[] audioBytes, string? contentType = null)
    {
        if (audioBytes is null || audioBytes.Length == 0) return false;
        try
        {
            CleanupOldPreviewFiles();
            var ext = DetectExtensionByMagic(audioBytes)
                ?? (contentType?.Contains("wav", StringComparison.OrdinalIgnoreCase) == true ? ".wav" : ".mp3");
            var path = Path.Combine(CacheDirectory, $"ai-preview-{DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}{ext}");
            await File.WriteAllBytesAsync(path, audioBytes).ConfigureAwait(false);
            var next = MediaSource.CreateFromUri(new Uri(path, UriKind.Absolute));
            var old = Interlocked.Exchange(ref _previewMediaSource, next);
            _previewPlayer.Source = next;
            try { old?.Dispose(); } catch { }
            _previewPlayer.Play();
            return true;
        }
        catch
        {
            return false;
        }
    }

    public Task PlayAsync(CancellationToken ct = default)
    {
        if (_usingSandbox) return _sandboxFallback.PlayAsync(ct);
        if (_wmaPlayer is { } player)
        {
            player.Play();
            return Task.CompletedTask;
        }
        try { _player.Play(); } catch { }
        return Task.CompletedTask;
    }

    public Task PauseAsync(CancellationToken ct = default)
    {
        if (_usingSandbox) return _sandboxFallback.PauseAsync(ct);
        SafePauseMediaPlayer();
        return Task.CompletedTask;
    }

    public Task StopAsync(CancellationToken ct = default)
    {
        CloseWmaPlayer();
        if (_usingSandbox) return _sandboxFallback.StopAsync(ct);
        try
        {
            _player.Pause();
            if (_currentMediaSource?.Uri is { IsFile: true } uri && PlaybackCache.IsTemporary(uri.LocalPath))
            {
                _player.Source = null;
                Interlocked.Exchange(ref _currentMediaSource, null)?.Dispose();
                _completeSource = false;
            }
            else _player.PlaybackSession.Position = TimeSpan.Zero;
        }
        catch { }
        return Task.CompletedTask;
    }

    public Task<ulong> SeekAsync(TimeSpan position, CancellationToken ct = default)
    {
        if (_usingSandbox) return _sandboxFallback.SeekAsync(position, ct);
        ulong gen;
        lock (_sync)
        {
            gen = ++_seekGeneration;
        }
        try
        {
            var clamped = position < TimeSpan.Zero ? TimeSpan.Zero : position;
            ActivePlayer.PlaybackSession.Position = clamped;
        }
        catch { }
        return Task.FromResult(gen);
    }

    public void SetVolume(float linearVolume)
    {
        _userVolume = Math.Clamp(linearVolume, 0f, 1f);
        ApplyEffectiveVolume();
        _sandboxFallback.SetVolume(_userVolume);
    }

    private void ApplyEffectiveVolume()
    {
        try
        {
            _player.Volume = Math.Clamp(_userVolume, 0.0, 1.0);
            if (_wmaPlayer is { } player) player.Volume = _player.Volume;
        }
        catch { }
    }

    public async Task<bool> ConfigureOutputAsync(
        string? deviceId,
        WasapiOutputMode mode,
        bool autoSampleRateSwitch,
        CancellationToken ct = default)
    {
        if (_disposed || mode == WasapiOutputMode.ExclusiveBitPerfect) return false;
        try
        {
            DeviceInformation? device = null;
            if (!string.IsNullOrWhiteSpace(deviceId) && !string.Equals(deviceId, "default", StringComparison.OrdinalIgnoreCase))
            {
                device = await DeviceInformation.CreateFromIdAsync(deviceId).AsTask(ct).ConfigureAwait(false);
                if (device is null) return false;
            }
            if (_disposed || ct.IsCancellationRequested) return false;
            _player.AudioDevice = device;
            if (_wmaPlayer is { } player) player.AudioDevice = device;
        }
        catch (Exception) { return false; }

        SelectedDeviceId = deviceId;
        AutoSampleRateSwitch = autoSampleRateSwitch;
        OutputMode = WasapiOutputMode.Shared;
        return await _sandboxFallback.ConfigureOutputAsync(deviceId, WasapiOutputMode.Shared, autoSampleRateSwitch, ct).ConfigureAwait(false);
    }

    private void TriggerDeviceRefreshAsync()
    {
        if (_disposed || Interlocked.Exchange(ref _deviceRefreshRunning, 1) == 1) return;
        _ = Task.Run(async () =>
        {
            try
            {
                var selector = MediaDevice.GetAudioRenderSelector();
                var defaultId = MediaDevice.GetDefaultAudioRenderId(AudioDeviceRole.Default);
                var devices = await DeviceInformation.FindAllAsync(selector).AsTask().ConfigureAwait(false);
                var list = new List<AudioDeviceInfo>(devices.Count + 1)
                {
                    new("default", "系统默认输出设备（跟随 Windows 混音器）", true, false, 192000, 24)
                };
                foreach (var d in devices)
                {
                    list.Add(new AudioDeviceInfo(
                        d.Id,
                        d.Name,
                        string.Equals(d.Id, defaultId, StringComparison.OrdinalIgnoreCase),
                        false,
                        192000,
                        24));
                }
                if (_disposed || _cachedDevices.SequenceEqual(list)) return;
                _cachedDevices = list;
                DevicesRefreshed?.Invoke(this, EventArgs.Empty);
            }
            catch { }
            finally
            {
                Interlocked.Exchange(ref _deviceRefreshRunning, 0);
            }
        });
    }

    // 刷新通知只读取缓存，避免重新发起一轮枚举。
    internal IReadOnlyList<AudioDeviceInfo> CachedDevices => _cachedDevices;

    public IReadOnlyList<AudioDeviceInfo> EnumerateDevices()
    {
        TriggerDeviceRefreshAsync();
        return _cachedDevices;
    }

    public void ApplyDsp(EqSettings settings)
    {
        lock (_sync)
        {
            _eqEnabled = settings.IsActive;
            var len = Math.Min(settings.GainsDb.Length, _eqGains.Length);
            for (var i = 0; i < len; i++)
            {
                _eqGains[i] = EqPresets.ClampGain(settings.GainsDb[i]);
            }
        }
        // 注：EQ 由原生引擎执行；这条系统播放器兜底路径不处理音效，只记下增益给频谱动画用
        _sandboxFallback.ApplyDsp(settings);
    }

    public TfAudioClockSnapshot ReadClockSnapshot()
    {
        if (_usingSandbox) return _sandboxFallback.ReadClockSnapshot();

        try
        {
            var session = ActivePlayer.PlaybackSession;
            var pos = session.Position.TotalSeconds;
            var dur = session.NaturalDuration.TotalSeconds;
            if (double.IsNaN(dur) || double.IsInfinity(dur) || dur <= 0.1) dur = _durationSeconds;
            else _durationSeconds = dur;

            var isPlaying = session.PlaybackState == MediaPlaybackState.Playing;
            ulong gen;
            lock (_sync) { gen = _seekGeneration; }

            return new TfAudioClockSnapshot
            {
                PositionSeconds = double.IsNaN(pos) ? 0 : Math.Clamp(pos, 0, Math.Max(dur, pos)),
                DurationSeconds = Math.Max(0.1, dur),
                BufferedSeconds = Math.Max(0.1, dur),
                OutputLatencySeconds = 0.025,
                SampleRateHz = _sampleRateHz,
                BitDepth = _bitDepth,
                IsPlaying = (byte)(isPlaying ? 1 : 0),
                IsExclusiveActive = 0,
                SeekGeneration = gen
            };
        }
        catch
        {
            return _sandboxFallback.ReadClockSnapshot();
        }
    }

    public bool TryCopySpectrum(Span<float> destination32, out float peakLeft, out float peakRight)
    {
        if (_usingSandbox) return _sandboxFallback.TryCopySpectrum(destination32, out peakLeft, out peakRight);

        var snap = ReadClockSnapshot();
        if (snap.IsPlaying == 0)
        {
            destination32[..Math.Min(32, destination32.Length)].Clear();
            peakLeft = 0f;
            peakRight = 0f;
            return true;
        }

        // MediaPlayer 不暴露原始 PCM，按播放时钟 + EQ 轮廓生成平滑频谱包络驱动舞台波形
        var t = snap.PositionSeconds;
        var maxL = 0f;
        var maxR = 0f;
        for (var i = 0; i < 32 && i < destination32.Length; i++)
        {
            var eqIdx = Math.Clamp(i * EqPresets.BandCount / 32, 0, EqPresets.BandCount - 1);
            var eqBoost = _eqEnabled ? (1f + _eqGains[eqIdx] * 0.04f) : 1f;
            var baseWave = 0.28 + 0.34 * Math.Sin(t * (2.6 + i * 0.21) + i * 0.45)
                                + 0.22 * Math.Cos(t * (5.1 + i * 0.13) - i * 0.31);
            var falloff = 1.0 - (i / 42.0);
            var v = (float)Math.Clamp(baseWave * falloff * eqBoost * Math.Max(0.25f, _userVolume), 0.02, 0.96);
            destination32[i] = v;
            if (i < 16) maxL = Math.Max(maxL, v);
            else maxR = Math.Max(maxR, v);
        }
        peakLeft = maxL;
        peakRight = maxR;
        return true;
    }

    private void SafePauseMediaPlayer()
    {
        try { ActivePlayer.Pause(); } catch { }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        CloseWmaPlayer();
        var loading = Interlocked.Exchange(ref _loadCts, null);
        loading?.Cancel();
        loading?.Dispose();
        _player.MediaEnded -= OnMediaEnded;
        try { _currentMediaSource?.Dispose(); } catch { }
        try { _previewMediaSource?.Dispose(); } catch { }
        _player.Dispose();
        _previewPlayer.Dispose();
        _sandboxFallback.Dispose();
    }
}
