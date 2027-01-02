using System.Security.Cryptography;
using System.Text;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

internal sealed class OfflinePlaybackException() : IOException(Hint)
{
    public const string Hint = "当前离线，这首歌没有可播放的缓存，请联网后重试。";
}

/// <summary>和普通播放共用文件索引。预取的文件单独持有，只在正式选中时移交，绝不加入离线清单。</summary>
public sealed class PlaybackCache(CoreMusicRepository repository, TimeProvider? timeProvider = null)
{
    private const int Mb = 1024 * 1024;
    private static readonly TimeSpan OrphanGrace = TimeSpan.FromMinutes(5);
    private sealed record Entry(string Key, string Path, long Bytes, string MediaOptions, DateTimeOffset Expires);
    private readonly TimeProvider _time = timeProvider ?? TimeProvider.System;
    private readonly object _gate = new();
    private string _owner = "";
    private string _unbound = Guid.NewGuid().ToString("N");
    private string _sourceVersion = "";
    private long _routeVersion;
    private long _playingRouteVersion;
    private string? _playingKey;
    internal string? Mp3TrackId { get; private set; }
    // 后来的播放请求会替换 _load，但较早的引擎调用可能还没有退出。
    private readonly Dictionary<long, string> _openingKeys = [];
    private long _load;
    private Entry? _ready;
    internal sealed record Transition(long Generation, int Index, TrackItem Track, LibraryPlaybackQueue.Selection? Selection);
    private sealed record Queued(IPreparedNext Audio, Entry? Temporary, string? StreamKey, Transition Commit);
    private Queued? _queued;
    private Transition? _committed;
    private string? _preparingKey;
    private Entry? _playing;
    // 连点同一首可能有几次打开尚未返回，每次都要等引擎用完文件。
    private readonly List<Entry> _opening = [];
    private CancellationTokenSource? _request;
    private CancellationTokenSource? _openingWma;
    internal bool OpeningWma => Volatile.Read(ref _openingWma) is not null;
    private string? _writing;
    private long _received;
    private ITimer? _orphanSweep;
    private long _orphanBytes;
    private bool _closed;
    private int _tries;
    private long _version;
    private bool _cleared;
    private Func<PreloadConnection> _connection = () => PreloadConnection.Unknown;
    private PreloadOptions _options = new();
    internal Task Pending { get; private set; } = Task.CompletedTask;
    internal PreloadConnection DownloadConnection => _connection();
    public PreloadOptions Options { get { lock (_gate) return _options; } }
    public event Action? Changed;

    public (long PendingBytes, long PlayingBytes) Usage
    {
        get { lock (_gate) return (_orphanBytes + (_ready?.Bytes ?? _received), _playing?.Bytes ?? 0); }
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

    internal bool BoundTo(string scope)
    {
        lock (_gate) return scope.Length > 0 && scope == _owner;
    }

    public void Bind(string owner)
    {
        lock (_gate)
        {
            if (owner == _owner && owner.Length != 0) return;
            CancelWma();
            Reset();
            _owner = owner;
            if (owner.Length == 0) _unbound = Guid.NewGuid().ToString("N");
        }
    }

    public void SourcesChanged()
    {
        lock (_gate)
        {
            CancelWma();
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
            RemoveOrphans(manual: true);
        }
    }

    // 读取和撤销共用原子判定。即使清理或改队列先于下一帧，也不能删掉已经接管的文件。
    private void CheckTransition(bool cancel)
    {
        if (_queued is not { } queued) return;
        var selected = queued.Audio.Selected(cancel);
        if (!selected && !cancel) return;
        _queued = null;
        queued.Audio.Dispose();
        _tries = 0;
        if (!selected) return;
        _version++;
        _committed = queued.Commit;
        var previous = _playing;
        _playing = queued.Temporary;
        if (_playing == _ready) _ready = null;
        _playingKey = queued.StreamKey;
        _playingRouteVersion = _routeVersion;
        Mp3TrackId = queued.Commit.Track.ExtendedFormat() != null && queued.Temporary?.Path.EndsWith(".mp3") == true ? queued.Commit.Track.Id : null;
        if (previous is not null) DeleteIfUnused(previous);
        repository.RequestStreamTrim();
        Changed?.Invoke();
    }

    // 写盘线程只读取已确认的位置，不能替界面消费换歌事件。
    internal Transition? ReadTransition(bool consume)
    {
        lock (_gate)
        {
            CheckTransition(cancel: false);
            var commit = _committed;
            if (consume) _committed = null;
            return commit;
        }
    }

    public void Interrupt()
    {
        lock (_gate)
        {
            if (_request is not null) _ = _request.CancelAsync();
            CheckTransition(cancel: true);
        }
    }

    internal void Reset(bool routeChanged = false)
    {
        lock (_gate)
        {
            _version++;
            if (routeChanged) _routeVersion++;
            _tries = 0;
            Interrupt();
            if (_ready is not { } ready) return;
            _ready = null;
            DeleteIfUnused(ready);
            Changed?.Invoke();
        }
    }

    private static bool Delete(string path)
    {
        try { File.Delete(path); return true; }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
        return false;
    }

    internal async Task StopAsync(IAudioEngine engine, CancellationToken ct)
    {
        long load;
        lock (_gate)
        {
            load = _load;
            CancelWma();
        }
        await engine.StopAsync(ct).ConfigureAwait(false);
        ReleasePlaying(load);
    }

    private void CancelWma()
    {
        if (_openingWma is { } pending) _ = pending.CancelAsync();
        _openingWma = null;
    }

    private void DeleteIfUnused(Entry entry)
    {
        if (entry == _playing || _opening.Contains(entry)) return;
        if (!Delete(entry.Path)) RemoveOrphans();
    }

    internal void ReleasePlaying(long? expectedLoad = null)
    {
        lock (_gate)
        {
            if (expectedLoad is not null && _load != expectedLoad) return;
            _load++;
            if (_playingKey is not null)
            {
                _playingKey = null;
                repository.RequestStreamTrim();
            }
            Mp3TrackId = null;
            if (_playing is null) return;
            var previous = _playing;
            _playing = null;
            DeleteIfUnused(previous);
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
                             option.StartsWith("wma=", StringComparison.OrdinalIgnoreCase) ||
                             option.StartsWith("originals=", StringComparison.OrdinalIgnoreCase) ||
                             option.StartsWith("codec=", StringComparison.OrdinalIgnoreCase))
            .Select(option => option.ToLowerInvariant())
            .OrderBy(option => option, StringComparer.Ordinal));

    public string StreamKey(TrackItem track, string streamUri) => StreamKeyForOptions(track, MediaOptions(streamUri));

    internal string StreamKeyForOptions(TrackItem track, string options)
    {
        lock (_gate)
            return Key(OwnerFor(track), _sourceVersion, track, options);
    }

    private string OwnerFor(TrackItem track) => track.IsLibraryWma() ? WmaScope : _owner.Length == 0 ? _unbound : _owner;

    internal string WmaScope
    {
        get
        {
            lock (_gate)
            {
                var identity = repository.StreamCacheNamespace + "\n" + (_owner.Length == 0 ? _unbound : _owner);
                return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(identity)))[..24];
            }
        }
    }

    internal string WmaDownloadKey(TrackItem track, AudioQuality quality, bool original) =>
        DownloadKey(track, quality == AudioQuality.Original && !original
            ? CoreMusicRepository.WmaOptions(quality, false) : quality.ToString());

    internal string DownloadKey(TrackItem track, string options)
    {
        var scope = WmaScope;
        return scope + "/" + Key(scope, "", track, options);
    }

    // 下载文件用完整路径，临时播放缓存用缓存键。只有引擎放手后才允许移除。
    internal bool TryRemoveDownload(string path, Action remove)
    {
        lock (_gate)
        {
            if (_closed) throw new OperationCanceledException();
            if (InUseKey(path)) return false;
            remove();
            return true;
        }
    }

    private bool InUseKey(string key) =>
        string.Equals(key, _playingKey, StringComparison.OrdinalIgnoreCase) ||
        string.Equals(key, _preparingKey, StringComparison.OrdinalIgnoreCase) ||
        string.Equals(key, _queued?.StreamKey, StringComparison.OrdinalIgnoreCase) ||
        _openingKeys.Values.Contains(key, StringComparer.OrdinalIgnoreCase);

    // 枚举、排序都在后台做。只在最后核对并删除单个文件时和开始打开文件互斥。
    internal bool TryEvict(FileInfo file)
    {
        var key = Path.GetFileNameWithoutExtension(file.Name);
        lock (_gate)
        {
            if (_closed || InUseKey(key)) return false;
            if (!CoreMusicRepository.IsStreamCacheFile(file.Name) ||
                file.DirectoryName != Path.GetFullPath(repository.StreamCacheDirectory) ||
                !CoreMusicRepository.SafeCacheDirectory(file.Directory!)) throw new IOException();
            var current = new FileInfo(file.FullName);
            if (!CoreMusicRepository.CompleteFile(current) || current.IsReadOnly || current.Length != file.Length ||
                current.LastWriteTimeUtc != file.LastWriteTimeUtc) throw new IOException();
            current.Delete();
            return true;
        }
    }

    private bool IsCached(TrackItem track, string uri)
    {
        var key = StreamKey(track, uri);
        var dir = repository.StreamCacheDirectory;
        if (track.IsLibraryWma() && !repository.HasLocalDecoder)
        {
            var original = WmaAudio.Original(uri);
            return CoreMusicRepository.MatchesWmaFile(Path.Combine(dir, key + (original ? ".wma" : ".mp3")), original);
        }
        return FindStreamFile(key) is not null;
    }

    public string? FindStreamFile(string key)
    {
        var dir = new DirectoryInfo(repository.StreamCacheDirectory);
        try
        {
            if (!dir.Exists || !CoreMusicRepository.SafeCacheDirectory(dir)) return null;
            return dir.EnumerateFiles(key + ".*").FirstOrDefault(file =>
                CoreMusicRepository.IsStreamCacheFile(file.Name) && CoreMusicRepository.CompleteFile(file))?.FullName;
        }
        catch (IOException) { return null; }
        catch (UnauthorizedAccessException) { return null; }
    }

    private static bool Intact(Entry entry)
    {
        try { return new FileInfo(entry.Path).Length == entry.Bytes; }
        catch (IOException) { return false; }
        catch (UnauthorizedAccessException) { return false; }
    }

    // 手动切歌、系统播放器和未能衔接的自然曲终都从这里打开文件。
    internal async Task LoadAsync(IAudioEngine engine, TrackItem track, string uri,
        bool disconnected, DateTimeOffset now, Func<bool> current, CancellationToken ct,
        Action<WmaFailure>? wmaFailure = null, bool compatibleOnly = false)
    {
        Entry? opening;
        long load;
        long routeVersion;
        string? streamKey;
        var wma = track.IsLibraryWma() && !repository.HasLocalDecoder;
        CancellationTokenSource? openingWma = null;
        lock (_gate)
        {
            ct.ThrowIfCancellationRequested();
            if (!current()) return;
            load = ++_load;
            routeVersion = _routeVersion;
            var http = ServerAuthGuard.TryParseOrigin(uri) is not null;
            streamKey = http ? StreamKey(track, uri) : null;
            var openingKey = streamKey ?? uri;
            if (!http && Path.GetDirectoryName(uri) == repository.StreamCacheDirectory &&
                CoreMusicRepository.IsStreamCacheFile(Path.GetFileName(uri)))
                openingKey = Path.GetFileNameWithoutExtension(uri);
            // 断线时沿用已取完那一份的音质。期间若换过线路或改过音质，必须重新按实际地址核对。
            bool Matches(Entry entry)
            {
                var key = openingKey;
                if (disconnected && uri.Length == 0 &&
                    (!wma || repository.MatchesOfflineWmaOptions(entry.MediaOptions, WmaAudio.Original(entry.Path))) &&
                    (entry == _ready || _playingRouteVersion == routeVersion))
                    key = Key(OwnerFor(track), _sourceVersion, track, entry.MediaOptions);
                return track.CanPlay && entry.Key == key && Intact(entry) &&
                    (wma || !track.IsOriginal(entry.Path) || repository.HasLocalDecoder && !compatibleOnly);
            }

            // 过期时间只限制待播预测。连续同曲可能早已播过这段时间。
            if (_ready is { } ready && ready.Expires > now && Matches(ready))
            {
                opening = ready;
                _ready = null;
            }
            else opening = _playing is { } playing && Matches(playing) ? playing : null;
            if (opening is not null) _opening.Add(opening);
            if (openingKey is not null) _openingKeys.Add(load, openingKey);
            Reset();
            _cleared = false;
            CancelWma();
            if (wma)
            {
                openingWma = _openingWma = CancellationTokenSource.CreateLinkedTokenSource(ct);
                ct = openingWma.Token;
            }
        }

        var hit = opening;
        async Task OpenAsync(string address)
        {
            // 等预取文件也未命中或打不开后再报错，不能把空地址交给播放器。
            if (string.IsNullOrWhiteSpace(address) || NativeAudioEngine.IsSandboxUri(address))
            {
                throw new OfflinePlaybackException();
            }
            if (!wma)
            {
                await engine.LoadPausedAsync(track, address, ct).ConfigureAwait(false);
                return;
            }
            if (engine is not IWmaAudioEngine decoder || wmaFailure is null)
                throw new IOException("当前没有可用的音频。");
            var original = WmaAudio.Original(address);
            var path = streamKey is not null && address == uri
                ? await repository.PrepareWmaFileAsync(uri, streamKey, ct).ConfigureAwait(false)
                : address;
            if (!CoreMusicRepository.MatchesWmaFile(path, original)) throw new InvalidDataException();
            if (disconnected && original && !await decoder.CanPlayWmaAsync(ct).ConfigureAwait(false))
                throw new IOException("当前无法播放 WMA 原件。");
            ct.ThrowIfCancellationRequested();
            if (!current() || load != Volatile.Read(ref _load)) return;
            await decoder.LoadWmaFileAsync(track, path, failure =>
            {
                if (load == Volatile.Read(ref _load)) wmaFailure(failure);
            }, ct).ConfigureAwait(false);
        }

        try
        {
            ct.ThrowIfCancellationRequested();
            if (!current()) return;
            if (hit is not null)
            {
                try { await OpenAsync(hit.Path).ConfigureAwait(false); }
                catch (Exception error) when (!ct.IsCancellationRequested && (!wma || error is InvalidDataException or FileNotFoundException))
                {
                    hit = null;
                }
            }
            if (hit is null && current() && load == Volatile.Read(ref _load))
                await OpenAsync(uri).ConfigureAwait(false);
            ct.ThrowIfCancellationRequested();

            lock (_gate)
            {
                if (_load != load || !current() || ct.IsCancellationRequested) return;
                _playingKey = hit is null ? _openingKeys.GetValueOrDefault(load) : null;
                var played = hit?.Path ?? uri;
                Mp3TrackId = track.ExtendedFormat() != null &&
                    (played.EndsWith(".mp3", StringComparison.OrdinalIgnoreCase) ||
                     track.IsLibraryWma() && !WmaAudio.Original(played) && !played.EndsWith(".audio"))
                    ? track.Id : null;
                _playingRouteVersion = routeVersion;
                var previous = _playing;
                _playing = hit;
                if (previous is not null) DeleteIfUnused(previous);
                Changed?.Invoke();
            }
        }
        catch (Exception error)
        {
            if (wma || error is OfflinePlaybackException) ReleasePlaying(load);
            throw;
        }
        finally
        {
            lock (_gate)
            {
                // 失败、取消和被后一次点歌抢先完成的请求也必须释放保护。
                _openingKeys.Remove(load);
                repository.RequestStreamTrim();
                if (_openingWma == openingWma) _openingWma = null;
                openingWma?.Dispose();
                if (opening is not null)
                {
                    _opening.Remove(opening);
                    DeleteIfUnused(opening);
                }
            }
        }
    }

    public static bool IsTemporary(string path)
    {
        var name = Path.GetFileName(path);
        if (name.EndsWith(".tmp", StringComparison.Ordinal)) name = name[..^4];
        var stem = Path.GetFileNameWithoutExtension(name);
        return stem.StartsWith("next-", StringComparison.Ordinal) && Guid.TryParseExact(stem[5..], "N", out _) &&
            (OriginalAudio.IsExtension(Path.GetExtension(name)) ||
             Path.GetExtension(name) is ".mp3" or ".flac" or ".m4a" or ".aac" or ".ogg" or ".wav" or ".wma");
    }

    private bool InUse(string name) =>
        _writing is not null && name.StartsWith(_writing, StringComparison.Ordinal) ||
        name == Path.GetFileName(_ready?.Path) || name == Path.GetFileName(_playing?.Path) ||
        _opening.Any(entry => name == Path.GetFileName(entry.Path));

    internal void RemoveOrphans(bool manual = false)
    {
        lock (_gate)
        {
            if (_closed) return;
            var dir = new DirectoryInfo(repository.StreamCacheDirectory);
            var cutoff = _time.GetUtcNow().UtcDateTime - OrphanGrace;
            var deferred = false;
            long remaining = 0;
            try
            {
                if (dir.Exists && CoreMusicRepository.SafeCacheDirectory(dir))
                {
                    foreach (var file in dir.EnumerateFiles("next-*"))
                    {
                        if (!IsTemporary(file.Name) || InUse(file.Name) ||
                            (file.Attributes & FileAttributes.ReparsePoint) != 0) continue;
                        if ((manual || file.LastWriteTimeUtc <= cutoff) && Delete(file.FullName)) continue;
                        deferred = true;
                        remaining += file.Length;
                    }
                }
            }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }

            // 快速重启时仍在宽限期内的文件也占空间。补扫时再次检查归属，不能误删新打开的歌。
            _orphanSweep?.Dispose();
            _orphanSweep = deferred
                ? _time.CreateTimer(_ => RemoveOrphans(), null, OrphanGrace, Timeout.InfiniteTimeSpan)
                : null;
            if (_orphanBytes == remaining) return;
            _orphanBytes = remaining;
            Changed?.Invoke();
        }
    }

    internal void Close()
    {
        lock (_gate)
        {
            _closed = true;
            Bind("");
            ReleasePlaying();
            _orphanSweep?.Dispose();
            _orphanSweep = null;
        }
    }

    internal void Expire(DateTimeOffset now)
    {
        lock (_gate)
        {
            if (_ready is not null && _ready.Expires <= now) Reset();
        }
    }

    internal void Start(Func<Transition?> predict, AudioQuality quality, Func<bool> currentComplete, Func<DateTimeOffset> now,
        IGaplessEngine? engine, bool localOnly)
    {
        lock (_gate)
        {
            if (_owner.Length == 0 || _cleared || _request is not null || _queued is not null || _committed is not null ||
                engine is null && (_ready is not null || localOnly) || _opening.Count > 0 || _tries >= 2 ||
                _options.Network == PreloadNetwork.Off) return;
            var limit = _options.LimitMb * (long)Mb - (_playing?.Bytes ?? 0) - _orphanBytes;
            if (limit <= 1024 && engine is null) return;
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
                    if (engine is null && !options.Allows(network, false)) return;
                    var commit = predict();
                    if (commit?.Track is not { } track || !track.CanPlay || track.IsByName || track.IsCachedOffline && engine is null)
                    {
                        FinishPrediction();
                        return;
                    }
                    var source = await repository.ResolvePlaybackSourceAsync(track, quality, ct).ConfigureAwait(false);
                    track = source.Track;
                    var uri = source.Uri;
                    var online = ServerAuthGuard.TryParseOrigin(uri) is not null;
                    var key = online ? StreamKey(track, uri) : null;
                    Entry? temporary = null;
                    if (engine is not null && (!track.IsLibraryWma() || repository.HasLocalDecoder))
                    {
                        lock (_gate)
                        {
                            if (ct.IsCancellationRequested || version != _version) return;
                            bool Matches(Entry entry)
                            {
                                var expected = key;
                                if (uri.Length == 0 && (entry == _ready || _playingRouteVersion == _routeVersion))
                                    expected = Key(OwnerFor(track), _sourceVersion, track, entry.MediaOptions);
                                return entry.Key == expected && Intact(entry);
                            }
                            temporary = _ready is { } ready && Matches(ready) ? ready :
                                _playing is { } playing && Matches(playing) ? playing : null;
                            _preparingKey = temporary is not null ? null : online ? key :
                                Path.GetDirectoryName(uri) == repository.StreamCacheDirectory ? Path.GetFileNameWithoutExtension(uri) : uri;
                        }
                        var local = temporary?.Path ?? (key is null ? uri : FindStreamFile(key));
                        if (!string.IsNullOrEmpty(local))
                        {
                            FinishPrediction();
                            Prepare(local, temporary);
                            return;
                        }
                    }
                    if (!online || localOnly || track.IsCachedOffline || IsCached(track, uri))
                    {
                        FinishPrediction();
                        return;
                    }
                    if (limit <= 1024 || ct.IsCancellationRequested || !options.Allows(network, repository.RestrictLossless(track, quality))) return;

                    var name = "next-" + Guid.NewGuid().ToString("N");
                    lock (_gate)
                    {
                        if (_version != version || ct.IsCancellationRequested) return;
                        _writing = name;
                        _tries++;
                        attempted = true;
                    }
                    path = await repository.PreloadAudioAsync(track, uri, owner, name, limit,
                        network != PreloadConnection.Unmetered, Progress, ct).ConfigureAwait(false);
                    if (path is null || !options.Allows(connection(), repository.RestrictLossless(track, quality))) return;
                    lock (_gate)
                    {
                        if (ct.IsCancellationRequested || version != _version) return;
                        temporary = _ready = new(key!, path, _received, MediaOptions(uri), now().AddSeconds(150));
                        path = null;
                    }
                    if ((!track.IsLibraryWma() || repository.HasLocalDecoder)) Prepare(temporary.Path, temporary);

                    void Prepare(string file, Entry? entry)
                    {
                        if (engine is null || ct.IsCancellationRequested) return;
                        var audio = engine.PrepareNext(file);
                        if (audio is null) return;
                        lock (_gate)
                        {
                            if (!ct.IsCancellationRequested && version == _version && File.Exists(file) && audio.Arm())
                                _queued = new(audio, entry, _preparingKey, commit);
                            else audio.Dispose();
                        }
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
                        _preparingKey = null;
                        _writing = null;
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
