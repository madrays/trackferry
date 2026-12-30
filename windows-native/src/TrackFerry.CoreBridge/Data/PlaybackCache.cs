using System.Security.Cryptography;
using System.Text;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

/// <summary>和普通播放共用文件索引。预取的文件单独持有，只在正式选中时移交，绝不加入离线清单。</summary>
public sealed class PlaybackCache(CoreMusicRepository repository)
{
    private const int Mb = 1024 * 1024;
    private sealed record Entry(string Key, string Path, long Bytes, string MediaOptions, DateTimeOffset Expires);
    private readonly object _gate = new();
    private string _owner = "";
    private string _unbound = Guid.NewGuid().ToString("N");
    private string _sourceVersion = "";
    private string? _playingKey;
    private string? _openingKey;
    private long _load;
    private Entry? _ready;
    private Entry? _playing;
    private CancellationTokenSource? _request;
    private long _received;
    private int _tries;
    private long _version;
    private bool _cleared;
    private Func<PreloadConnection> _connection = () => PreloadConnection.Unknown;
    private PreloadOptions _options = new();
    internal Task Pending { get; private set; } = Task.CompletedTask;
    public PreloadOptions Options { get { lock (_gate) return _options; } }
    public event Action? Changed;

    public (long PendingBytes, long PlayingBytes) Usage
    {
        get { lock (_gate) return (_ready?.Bytes ?? _received, _playing?.Bytes ?? 0); }
    }

    public void Configure(PreloadOptions options, Func<PreloadConnection> connection)
    {
        lock (_gate)
        {
            _options = options.Sanitized();
            _connection = connection;
            Reset();
            _cleared = false;
        }
    }

    public void Bind(string owner)
    {
        lock (_gate)
        {
            if (owner == _owner) return;
            Reset();
            _owner = owner;
            if (owner.Length == 0) _unbound = Guid.NewGuid().ToString("N");
        }
    }

    public void SourcesChanged()
    {
        lock (_gate)
        {
            _sourceVersion = Guid.NewGuid().ToString("N");
            Reset();
        }
    }

    public void Clear()
    {
        lock (_gate)
        {
            Reset();
            // 清理之后等下一次正式加载，不能下一帧又自动填回。
            _cleared = true;
        }
    }

    public void Interrupt()
    {
        lock (_gate)
        {
            if (_request is not null) _ = _request.CancelAsync();
        }
    }

    internal void Reset()
    {
        lock (_gate)
        {
            _version++;
            _tries = 0;
            Interrupt();
            if (_ready is null) return;
            Delete(_ready.Path);
            _ready = null;
            Changed?.Invoke();
        }
    }

    private static void Delete(string path)
    {
        try { File.Delete(path); }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    internal void ReleasePlaying()
    {
        lock (_gate)
        {
            _load++;
            _openingKey = _playingKey = null;
            if (_playing is null) return;
            Delete(_playing.Path);
            _playing = null;
            Changed?.Invoke();
        }
    }

    private static string Key(string owner, string sourceVersion, TrackItem track, string mediaOptions)
    {
        var identity = System.Text.Json.JsonSerializer.Serialize(new[] { owner, sourceVersion, track.Id, track.MediaRevision,
            track.EffectiveSourceKey, track.Origin, track.Format, mediaOptions });
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(identity))).ToLowerInvariant()[..24];
    }

    private static string MediaOptions(string streamUri) =>
        string.Join('&', new Uri(streamUri).Query.TrimStart('?').Split('&')
            .Where(option => option.StartsWith("quality=", StringComparison.OrdinalIgnoreCase) ||
                             option.StartsWith("codec=", StringComparison.OrdinalIgnoreCase))
            .Select(option => option.ToLowerInvariant())
            .OrderBy(option => option, StringComparer.Ordinal));

    public string StreamKey(TrackItem track, string streamUri)
    {
        lock (_gate)
            return Key(_owner.Length == 0 ? _unbound : _owner,
                _sourceVersion, track, MediaOptions(streamUri));
    }

    public void Evict(FileInfo file)
    {
        if (!CoreMusicRepository.IsStreamCacheFile(file.Name)) return;
        var key = Path.GetFileNameWithoutExtension(file.Name);
        lock (_gate)
        {
            if (key == _playingKey || key == _openingKey) return;
            Delete(file.FullName);
        }
    }

    private bool IsCached(TrackItem track, string uri)
    {
        var key = StreamKey(track, uri);
        var dir = repository.StreamCacheDirectory;
        return Directory.Exists(dir) && Directory.EnumerateFiles(dir, key + ".*")
            .Any(path => CoreMusicRepository.IsStreamCacheFile(Path.GetFileName(path)) && new FileInfo(path).Length > 1024);
    }

    private static bool Intact(Entry entry)
    {
        try { return new FileInfo(entry.Path).Length == entry.Bytes; }
        catch (IOException) { return false; }
        catch (UnauthorizedAccessException) { return false; }
    }

    // 只有正式切歌才调引擎。原生引擎和系统回退都认本地文件，沿用同一套曲终、歌词与历史事件。
    internal async Task LoadAsync(IAudioEngine engine, TrackItem track, string uri,
        bool disconnected, DateTimeOffset now, Func<bool> current, CancellationToken ct)
    {
        Entry? hit;
        long load;
        lock (_gate)
        {
            ct.ThrowIfCancellationRequested();
            if (!current()) return;
            load = ++_load;
            var http = ServerAuthGuard.TryParseOrigin(uri) is not null;
            _openingKey = http ? StreamKey(track, uri) : null;
            hit = _ready;
            // 断线时沿用已取完那一份的音质。换线路、来源或主动改音质都会先作废。
            if (hit is not null && track.CanPlay && hit.Expires > now && Intact(hit) &&
                (hit.Key == _openingKey || disconnected && NativeAudioEngine.IsSandboxUri(uri) &&
                    hit.Key == Key(_owner, _sourceVersion, track, hit.MediaOptions)))
            {
                _ready = null;
            }
            else hit = null;
            Reset();
            _cleared = false;
        }

        try
        {
            ct.ThrowIfCancellationRequested();
            if (!current()) return;
            if (hit is not null)
            {
                try { await engine.LoadTrackAsync(track, hit.Path, false, ct).ConfigureAwait(false); }
                catch (Exception) when (!ct.IsCancellationRequested)
                {
                    Delete(hit.Path);
                    hit = null;
                }
            }
            if (hit is null && current() && load == Volatile.Read(ref _load))
                await engine.LoadTrackAsync(track, uri, false, ct).ConfigureAwait(false);
            ct.ThrowIfCancellationRequested();

            lock (_gate)
            {
                if (_load != load || !current() || ct.IsCancellationRequested) return;
                _playingKey = _openingKey;
                if (_playing is not null) Delete(_playing.Path);
                _playing = hit;
                hit = null;
                Changed?.Invoke();
            }
        }
        finally
        {
            lock (_gate)
            {
                if (_load == load) _openingKey = null;
                if (hit is not null) Delete(hit.Path);
            }
        }
    }

    public static bool IsTemporary(string path)
    {
        var name = Path.GetFileName(path);
        if (name.EndsWith(".tmp", StringComparison.Ordinal)) name = name[..^4];
        var stem = Path.GetFileNameWithoutExtension(name);
        return stem.StartsWith("next-", StringComparison.Ordinal) && Guid.TryParseExact(stem[5..], "N", out _) &&
            Path.GetExtension(name) is ".mp3" or ".flac" or ".m4a" or ".aac" or ".ogg" or ".wav";
    }

    internal void RemoveOrphans()
    {
        try
        {
            var dir = repository.StreamCacheDirectory;
            if (!Directory.Exists(dir)) return;
            foreach (var file in Directory.EnumerateFiles(dir, "next-*"))
                if (IsTemporary(file) && File.GetLastWriteTimeUtc(file) < DateTime.UtcNow.AddMinutes(-5)) Delete(file);
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
    }

    internal void Expire(DateTimeOffset now)
    {
        lock (_gate)
        {
            if (_ready is not null && _ready.Expires <= now) Reset();
        }
    }

    internal void Start(Func<TrackItem?> predict, AudioQuality quality, Func<bool> currentComplete, Func<DateTimeOffset> now)
    {
        lock (_gate)
        {
            if (_owner.Length == 0 || _cleared || _request is not null || _ready is not null || _tries >= 2 ||
                _options.Network == PreloadNetwork.Off) return;
            var limit = _options.LimitMb * (long)Mb - (_playing?.Bytes ?? 0);
            if (limit <= 1024) return;
            var owner = _owner;
            var version = _version;
            var options = _options;
            var connection = _connection;
            var request = _request = new CancellationTokenSource(TimeSpan.FromSeconds(90));
            var ct = request.Token;
            // 直到旧请求真正退出才放行下一个，包括不理会取消的读流。
            Pending = Task.Run(async () =>
            {
                string? path = null;
                var attempted = false;
                try
                {
                    if (ct.IsCancellationRequested || !currentComplete()) return;
                    var network = connection();
                    if (!options.Allows(network, false)) return;
                    var track = predict();
                    if (track is null || !track.CanPlay || track.IsByName || track.IsCachedOffline)
                    {
                        FinishPrediction();
                        return;
                    }
                    var uri = await repository.ResolveStreamUriAsync(track, quality, ct).ConfigureAwait(false);
                    if (ct.IsCancellationRequested || !options.Allows(network, repository.RestrictLossless(track, quality))) return;
                    if (ServerAuthGuard.TryParseOrigin(uri) is null || IsCached(track, uri))
                    {
                        FinishPrediction();
                        return;
                    }

                    lock (_gate)
                    {
                        if (_version != version || ct.IsCancellationRequested) return;
                        _tries++;
                        attempted = true;
                    }
                    path = await repository.PreloadAudioAsync(track, uri, owner, limit,
                        network != PreloadConnection.Unmetered, Progress, ct).ConfigureAwait(false);
                    if (path is null || !options.Allows(connection(), repository.RestrictLossless(track, quality))) return;
                    lock (_gate)
                    {
                        if (ct.IsCancellationRequested || version != _version) return;
                        _ready = new(StreamKey(track, uri), path, _received, MediaOptions(uri), now().AddSeconds(150));
                        path = null;
                    }
                }
                catch (Exception) { /* 预取失败留给正式播放处理。 */ }
                finally
                {
                    if (path is not null) Delete(path);
                    lock (_gate)
                    {
                        if (attempted && version == _version && !ct.IsCancellationRequested) _tries = 2;
                        _request = null;
                        _received = 0;
                        request.Dispose();
                        if (attempted) Changed?.Invoke();
                    }
                }
            });

            void FinishPrediction()
            {
                lock (_gate)
                    if (version == _version && !ct.IsCancellationRequested) _tries = 2;
            }

            void Progress(long bytes)
            {
                lock (_gate)
                {
                    if (ct.IsCancellationRequested) return;
                    var notify = _received == 0 || _received / (Mb / 4) != bytes / (Mb / 4);
                    _received = bytes;
                    if (notify) Changed?.Invoke();
                }
            }
        }
    }
}
