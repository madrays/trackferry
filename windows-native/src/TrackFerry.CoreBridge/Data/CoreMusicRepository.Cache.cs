using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class CoreMusicRepository
{
    // 清理、改上限、切目录串行。扫描不占播放锁，清单另和下载任务共用一把锁。
    private readonly object _cacheIO = new();
    private HashSet<string>? _manifestFiles;
    private FileSystemWatcher? _streamWatcher;
    private bool _cleanupFailed;
    private Timer? _retryTrim;
    private int _trimQueued;
    public event Action? StreamUsageChanged;

    private JsonElement ReadDownloadsManifest()
    {
        JsonElement root;
        try
        {
            using var stream = File.OpenRead(DownloadsManifestPath);
            root = JsonSerializer.Deserialize<JsonElement>(stream);
        }
        catch (Exception e) when (e is FileNotFoundException or DirectoryNotFoundException)
        {
            return JsonSerializer.SerializeToElement(new { items = Array.Empty<object>() });
        }
        if (root.ValueKind != JsonValueKind.Object || root.TryGetProperty("items", out var items) &&
            (items.ValueKind != JsonValueKind.Array || items.EnumerateArray().Any(i => i.ValueKind != JsonValueKind.Object)))
            throw new InvalidDataException("下载清单不完整。");
        return root;
    }

    // 启动清理只读上限和受保护的路径，不触发旧下载的查找、迁移或重写。
    private void ReadCachePolicy(JsonElement root)
    {
        var files = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        if (root.TryGetProperty("items", out var items))
            foreach (var item in items.EnumerateArray())
                if (GetStr(item, "file_path") is { Length: > 0 } path)
                    files.Add(Path.GetFullPath(path));
        var bytes = GetLong(root, "limit_bytes");
        _cacheLimitBytes = bytes >= PlaybackCacheLimit.Minimum ? bytes : PlaybackCacheLimit.Default;
        _wifiOnlyLossless = !root.TryGetProperty("wifi_only_lossless", out var wifi) || wifi.ValueKind != JsonValueKind.False;
        _manifestFiles = files;
    }

    private void WriteDownloadsManifest(object payload)
    {
        Directory.CreateDirectory(_dataDirectory);
        var temp = DownloadsManifestPath + "." + Guid.NewGuid().ToString("N") + ".tmp";
        try
        {
            using (var file = new FileStream(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                JsonSerializer.Serialize(file, payload);
                file.Flush(flushToDisk: true);
            }
            File.Move(temp, DownloadsManifestPath, overwrite: true);
        }
        finally
        {
            try { File.Delete(temp); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
        }
    }

    public Task UpdateCachePolicyAsync(long? limitBytes, bool? wifiOnlyLossless, CancellationToken ct = default) =>
        Task.Run(() =>
        {
            if (limitBytes is < PlaybackCacheLimit.Minimum) throw new ArgumentOutOfRangeException(nameof(limitBytes));
            lock (_cacheIO)
            {
                ct.ThrowIfCancellationRequested();
                bool networkChanged;
                lock (_localDownloads)
                {
                    // 只替换用户提交的字段。保留旧版本的条目、未知字段和另一个控件刚保存的选择。
                    var root = ReadDownloadsManifest();
                    ReadCachePolicy(root);
                    var fields = root.EnumerateObject().ToDictionary(p => p.Name, p => p.Value);
                    if (limitBytes.HasValue) fields["limit_bytes"] = JsonSerializer.SerializeToElement(limitBytes.Value);
                    if (wifiOnlyLossless.HasValue) fields["wifi_only_lossless"] = JsonSerializer.SerializeToElement(wifiOnlyLossless.Value);
                    WriteDownloadsManifest(fields);
                    var previous = _wifiOnlyLossless;
                    ReadCachePolicy(ReadDownloadsManifest());
                    if (limitBytes is long bytes && bytes != _cacheLimitBytes ||
                        wifiOnlyLossless is bool wifi && wifi != _wifiOnlyLossless) throw new IOException("缓存设置未保存。");
                    networkChanged = previous != _wifiOnlyLossless;
                }
                if (networkChanged) PlaybackCache.Interrupt();
                if (limitBytes.HasValue) TrimStreams();
            }
        }, ct);

    internal static bool SafeCacheDirectory(DirectoryInfo dir)
    {
        // 除了文件本身，还要防止 stream-cache 或它的父目录被换成链接或联接点。
        for (DirectoryInfo? current = dir; current is not null; current = current.Parent)
        {
            // macOS 的隔离测试目录经系统 /var 进入。
            if (OperatingSystem.IsMacOS() && current.FullName is ("/var" or "/tmp")) break;
            if ((current.Attributes & FileAttributes.ReparsePoint) != 0) return false;
        }
        return true;
    }

    internal static bool CompleteFile(FileInfo file) =>
        (file.Attributes & (FileAttributes.Directory | FileAttributes.ReparsePoint)) == 0 && file.Length > 1024;

    private (long Limit, bool WifiOnly, HashSet<string> Pinned) CachePolicy()
    {
        lock (_localDownloads)
        {
            if (_manifestFiles is null) ReadCachePolicy(ReadDownloadsManifest());
            var pinned = new HashSet<string>(_manifestFiles!, StringComparer.OrdinalIgnoreCase);
            pinned.UnionWith(_offlinePaths.Values);
            return (_cacheLimitBytes, _wifiOnlyLossless, pinned);
        }
    }

    private (long Bytes, int Count) DownloadUsage(HashSet<string> paths)
    {
        // 已更改保存位置的历史下载仍计入下载。兼顾旧版按歌曲编号直接落盘的文件。
        var dir = new DirectoryInfo(DownloadsDir);
        if (dir.Exists && SafeCacheDirectory(dir))
        {
            foreach (var file in dir.EnumerateFiles())
            {
                var stem = Path.GetFileNameWithoutExtension(file.Name);
                if (stem.Length == 20 && stem.All(Uri.IsHexDigit) && AudioExtension(file.Name))
                    paths.Add(file.FullName);
            }
        }
        long bytes = 0;
        int count = 0;
        foreach (var path in paths)
        {
            var file = new FileInfo(path);
            if (!file.Exists || !AudioExtension(file.Name) || !CompleteFile(file)) continue;
            bytes += file.Length;
            count++;
        }
        return (bytes, count);
    }

    private List<FileInfo> StreamFiles(HashSet<string> pinned)
    {
        var dir = new DirectoryInfo(StreamCacheDirectory);
        if (!dir.Exists) return [];
        if (!SafeCacheDirectory(dir)) throw new IOException("无法确认缓存目录。");
        return dir.EnumerateFiles().Where(f => IsStreamCacheFile(f.Name) && !pinned.Contains(f.FullName) &&
            CompleteFile(f)).ToList();
    }

    public Task<CachePoolStatus> GetCachePoolStatusAsync(CancellationToken ct = default) => Task.Run(() =>
    {
        lock (_cacheIO)
        {
            ct.ThrowIfCancellationRequested();
            if (Volatile.Read(ref _trimQueued) != 0) TrimStreams();
            var policy = CachePolicy();
            var streams = StreamFiles(policy.Pinned);
            var downloads = DownloadUsage(policy.Pinned);
            return new CachePoolStatus(streams.Sum(f => f.Length), policy.Limit, streams.Count, policy.WifiOnly,
                downloads.Bytes, downloads.Count, _cleanupFailed);
        }
    }, ct);

    public Task ClearCachePoolAsync(CancellationToken ct = default) => Task.Run(() =>
    {
        lock (_cacheIO)
        {
            ct.ThrowIfCancellationRequested();
            PlaybackCache.Clear();
            TrimStreams(clear: true);
        }
    }, ct);

    // Rust 先写 .part，收齐后才发布 .audio。只监听成品的出现，兼容晚于 LoadAsync 返回的发布。
    private void WatchStreamCommits()
    {
        if (_streamWatcher is not null || !Directory.Exists(StreamCacheDirectory) ||
            !SafeCacheDirectory(new DirectoryInfo(StreamCacheDirectory))) return;
        var watcher = new FileSystemWatcher(StreamCacheDirectory, "*.audio") { NotifyFilter = NotifyFilters.FileName };
        watcher.Created += (_, _) => RequestStreamTrim();
        watcher.Renamed += (_, _) => RequestStreamTrim();
        watcher.Error += (_, _) => RequestStreamTrim();
        try { watcher.EnableRaisingEvents = true; _streamWatcher = watcher; }
        catch { watcher.Dispose(); throw; }
    }

    private void ResetStreamWatcher()
    {
        _streamWatcher?.Dispose();
        _streamWatcher = null;
        _retryTrim?.Dispose();
        _retryTrim = null;
    }

    private void CloseStreamMaintenance()
    {
        lock (_cacheIO) ResetStreamWatcher();
    }

    internal void RequestStreamTrim()
    {
        if (_disposed || Interlocked.Exchange(ref _trimQueued, 1) != 0) return;
        _ = Task.Run(() =>
        {
            lock (_cacheIO)
            {
                Interlocked.Exchange(ref _trimQueued, 0);
                if (_disposed) return;
                TrimStreams();
            }
            StreamUsageChanged?.Invoke();
        });
    }

    private void TrimStreams(bool clear = false)
    {
        _cleanupFailed = false;
        try
        {
            var policy = CachePolicy();
            try { WatchStreamCommits(); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException or PlatformNotSupportedException or ArgumentException)
            {
                // 某些磁盘不支持监听，仍在换歌、停止和启动时核对。
            }
            var files = StreamFiles(policy.Pinned);
            var excess = files.Sum(f => f.Length) - (clear ? 0 : policy.Limit);
            if (excess <= 0)
            {
                _retryTrim?.Dispose();
                _retryTrim = null;
                return;
            }
            foreach (var file in files.OrderBy(f => f.LastWriteTimeUtc).ThenBy(f => f.Name, StringComparer.Ordinal))
            {
                if (_disposed || excess <= 0) break;
                try
                {
                    if (PlaybackCache.TryEvict(file)) excess -= file.Length;
                }
                catch (Exception e) when (e is IOException or UnauthorizedAccessException)
                {
                    _cleanupFailed = true;
                    // 系统播放器可能稍后才放开文件句柄。只补试一次，之后等下一次播放事件。
                    if (!clear) _retryTrim ??= new Timer(_ => RequestStreamTrim(), null,
                        TimeSpan.FromSeconds(5), Timeout.InfiniteTimeSpan);
                }
            }
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or JsonException or InvalidDataException or ArgumentException)
        {
            _cleanupFailed = true;
        }
    }
}
