using System.Text.Json;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    private const long MinCache = PlaybackCacheLimit.Minimum;

    // 只改变隔离目录内的文件长度，用稀疏文件跨越实际的最小额度。
    private static string CacheFile(string dir, int number, long bytes = 4096, string ext = ".flac")
    {
        Directory.CreateDirectory(dir);
        var path = Path.Combine(dir, number.ToString("x24") + ext);
        using (var stream = File.Create(path)) stream.SetLength(bytes);
        File.SetLastWriteTimeUtc(path, DateTime.UnixEpoch.AddDays(20000 + number));
        return path;
    }

    [Fact]
    public void CustomLimitsUseBinaryGigabytesAndRoundTripOldBytePreferences()
    {
        foreach (var text in new[] { "0.25", "0.5", "1", "2", "4", "8", "16", "1.25", "3.1", "10.001" })
        {
            Assert.True(PlaybackCacheLimit.TryParse(" " + text + " ", out var size));
            Assert.Equal(text, PlaybackCacheLimit.Format(size));
        }
        Assert.True(PlaybackCacheLimit.TryParse("0.5", out var half));
        Assert.Equal(512L * 1024 * 1024, half);
        foreach (var size in new[] { MinCache, MinCache + 1, 4102030405L, long.MaxValue })
        {
            Assert.True(PlaybackCacheLimit.TryParse(PlaybackCacheLimit.Format(size), out var roundTrip));
            Assert.Equal(size, roundTrip);
        }
        foreach (var invalid in new[] { null, "", " ", ".", "1.", "0", "0.2499999999", "-4", "NaN", "Infinity",
                 "1e2", "2.5.6", "4 GB", "8589934592", "79228162514264337593543950335", new string('9', 500) })
            Assert.False(PlaybackCacheLimit.TryParse(invalid, out _));
    }

    [Fact]
    public async Task EditingLimitLeavesPreloadAndConcurrentNetworkAndDownloadChoicesIntactAfterRestart()
    {
        using var s = new Scene();
        Assert.Equal(4L << 30, (await s.Repo.GetCachePoolStatusAsync()).LimitBytes);
        await s.Ready();
        var ready = Directory.GetFiles(s.Repo.StreamCacheDirectory, "next-*").Single();
        var preload = s.Cache.Options;
        await s.Repo.UpdateCachePolicyAsync(MinCache, null);
        Assert.Equal(preload, s.Cache.Options);
        Assert.Equal(Bytes(), File.ReadAllBytes(ready));
        Assert.Equal((4096L, 0L), s.Cache.Usage);
        var limit = (1L << 30) + 321;
        await Task.WhenAll(s.Repo.UpdateCachePolicyAsync(limit, null), s.Repo.UpdateCachePolicyAsync(null, false),
            s.Repo.EnqueueDownloadAsync(Third, AudioQuality.Original));
        var status = await s.Repo.GetCachePoolStatusAsync();
        Assert.False(status.WifiOnlyLossless);
        Assert.Equal(limit, status.LimitBytes);
        Assert.Equal((4096L, 1), (status.UsedBytes, status.CachedTrackCount));
        Assert.Equal((4096L, 1), (status.DownloadedBytes, status.DownloadedTrackCount));
        await Assert.ThrowsAsync<ArgumentOutOfRangeException>(() => s.Repo.UpdateCachePolicyAsync(MinCache - 1, true));
        using var restored = new CoreMusicRepository(s.Repo.MediaRoot, "demo", new NetworkRouteManager(), null, s.Http);
        restored.ConfigureServer(s.Config, new(NetworkRouteKind.LanDirect, Root, 0, 1, ""));
        restored.PlaybackCache.Bind("demo:7");
        Assert.Equal(status, await restored.GetCachePoolStatusAsync());
        Assert.Equal(Third.Id, Assert.Single(await restored.GetDownloadTasksAsync()).TrackId);
    }

    [Fact]
    public async Task LimitUsesBytesAcrossFormatsAndKeepsMoreThanTwentyFourSmallSongs()
    {
        using var s = new Scene();
        var dir = s.Repo.StreamCacheDirectory;
        var oldest = CacheFile(dir, 1, 2048, ".audio");
        var second = CacheFile(dir, 2, 4096, ".wma");
        for (var i = 3; i < 30; i++) CacheFile(dir, i, 4096, i % 2 == 0 ? ".flac" : ".mp3");
        var big = CacheFile(dir, 30, MinCache - 27 * 4096, ".wav");
        await s.Repo.UpdateCachePolicyAsync(PlaybackCacheLimit.Gb, null);
        Assert.Equal(30, (await s.Repo.GetCachePoolStatusAsync()).CachedTrackCount);
        await s.Repo.UpdateCachePolicyAsync(MinCache, null);
        var status = await s.Repo.GetCachePoolStatusAsync();
        Assert.Equal((MinCache, 28), (status.UsedBytes, status.CachedTrackCount));
        Assert.False(File.Exists(oldest));
        Assert.False(File.Exists(second));
        Assert.True(File.Exists(big));
    }

    [Fact]
    public async Task StartupReconcilesPublishedFilesOnlyAndEditsKeepHistoricalManifestFieldsAndPins()
    {
        string[] keep = [];
        string old = "", manifest = "";
        using var s = new Scene(beforeStart: dir =>
        {
            var root = Path.GetDirectoryName(dir)!;
            var pinned = CacheFile(dir, 1, 4096, ".mp3");
            old = CacheFile(dir, 2);
            keep = [pinned, CacheFile(dir, 3, MinCache, ".audio"), CacheFile(dir, 4, 4096, ".audio.part"),
                CacheFile(dir, 5, 4096, ".mp3.tmp"), CacheFile(dir, 6, 4096, ".txt"),
                CacheFile(dir, 7, 0), CacheFile(dir, 8, 512), CacheFile(root, 9),
                CacheFile(Path.Combine(dir, "nested"), 10)];
            manifest = Path.Combine(root, "downloads-manifest.json");
            File.WriteAllText(manifest, JsonSerializer.Serialize(new
            {
                limit_bytes = MinCache, wifi_only_lossless = false, future = 17,
                items = new[] { new { track_id = "888", file_path = pinned, unknown = true } }
            }));
            File.WriteAllText(manifest + ".abandoned.tmp", "{");
        });
        var status = await s.Repo.GetCachePoolStatusAsync();
        Assert.False(File.Exists(old));
        Assert.Equal((MinCache, 1), (status.UsedBytes, status.CachedTrackCount));
        Assert.Equal((4096L, 1), (status.DownloadedBytes, status.DownloadedTrackCount));
        Assert.All(keep, path => Assert.True(File.Exists(path)));
        await s.Repo.UpdateCachePolicyAsync(2L << 30, null);
        using var saved = JsonDocument.Parse(File.ReadAllText(manifest));
        Assert.Equal(17, saved.RootElement.GetProperty("future").GetInt32());
        Assert.True(saved.RootElement.GetProperty("items")[0].GetProperty("unknown").GetBoolean());
        Assert.False(saved.RootElement.GetProperty("wifi_only_lossless").GetBoolean());
        await s.Repo.ClearCachePoolAsync();
        Assert.False(File.Exists(keep[1]));
        Assert.All(keep.Where((_, i) => i != 1), path => Assert.True(File.Exists(path)));
    }

    [Fact]
    public async Task FailureToSaveDoesNotApplyNewLimitOrReplaceAnUnreadableManifest()
    {
        using var s = new Scene();
        var manifest = Path.Combine(s.Repo.MediaRoot, "downloads-manifest.json");
        await s.Repo.UpdateCachePolicyAsync(1L << 30, false);
        var file = CacheFile(s.Repo.StreamCacheDirectory, 42, MinCache + 1);
        const string truncated = "{\"items\":[";
        File.WriteAllText(manifest, truncated);
        await Assert.ThrowsAnyAsync<JsonException>(() => s.Repo.UpdateCachePolicyAsync(MinCache, true));
        Assert.Equal(truncated, File.ReadAllText(manifest));
        var status = await s.Repo.GetCachePoolStatusAsync();
        Assert.Equal(1L << 30, status.LimitBytes);
        Assert.False(status.WifiOnlyLossless);
        Assert.True(File.Exists(file));
    }

    [Fact]
    public async Task DelayedRangeCommitTriggersReclaimWithoutAnotherPlaybackOrStatusPoll()
    {
        using var s = new Scene();
        var dir = s.Repo.StreamCacheDirectory;
        var old = CacheFile(dir, 1, MinCache);
        var temp = CacheFile(dir, 2, 4096, ".part");
        await s.Repo.UpdateCachePolicyAsync(MinCache, null);
        var published = Path.ChangeExtension(temp, ".audio");
        var trimmed = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Repo.StreamUsageChanged += () =>
        {
            if (File.Exists(published) && !File.Exists(old)) trimmed.TrySetResult();
        };
        File.Move(temp, published);
        await trimmed.Task.WaitAsync(TimeSpan.FromSeconds(10));
        Assert.Equal(4096, (await s.Repo.GetCachePoolStatusAsync()).UsedBytes);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task ActiveWmaAndCompatibilityFileWaitForStopWhileDownloadsSurviveFolderChange(bool original)
    {
        using var s = new Scene();
        s.Audio.WmaSupported = original;
        await s.Repo.EnqueueDownloadAsync(Third, AudioQuality.Original);
        var download = await s.Repo.ResolveStreamUriAsync(Third, AudioQuality.Original);
        s.Repo.SetMediaFolder(Path.Combine(s.Repo.MediaRoot, "second"));
        await s.Store.PlayQueueAsync([Wma]);
        var playing = Assert.Single(s.Audio.Opened);
        Assert.EndsWith(original ? ".wma" : ".mp3", playing);
        using (var file = File.OpenWrite(playing)) file.SetLength(MinCache + 1);
        await s.Repo.UpdateCachePolicyAsync(MinCache, null);
        Assert.True(File.Exists(playing));
        Assert.Equal(MinCache + 1, (await s.Repo.GetCachePoolStatusAsync()).UsedBytes);
        await s.Store.StopAsync();
        var status = await s.Repo.GetCachePoolStatusAsync();
        Assert.Equal(0, status.UsedBytes);
        Assert.Equal((4096L, 1), (status.DownloadedBytes, status.DownloadedTrackCount));
        Assert.False(File.Exists(playing));
        Assert.Equal(Bytes(), File.ReadAllBytes(download));
    }

    [Fact]
    public async Task SupersededOpensProtectTheirFilesUntilEachEngineCallReturns()
    {
        using var s = new Scene();
        var first = await s.Repo.ResolveStreamUriAsync(First, AudioQuality.Original);
        var next = await s.Repo.ResolveStreamUriAsync(Next, AudioQuality.Original);
        var path = Path.Combine(s.Repo.StreamCacheDirectory, s.Cache.StreamKey(First, first) + ".flac");
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var finish = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Audio.OpeningStream = () => { entered.TrySetResult(); return finish.Task; };
        Task Open() => s.Cache.LoadAsync(s.Audio, First, first, false, s.Now, () => true, CancellationToken.None);
        var opening = Open();
        try
        {
            await entered.Task.WaitAsync(TimeSpan.FromSeconds(5));
            using (var file = File.OpenWrite(path)) file.SetLength(MinCache + 1);
            s.Audio.OpeningStream = null;
            await s.Cache.LoadAsync(s.Audio, Next, next, false, s.Now, () => true, CancellationToken.None);
            await s.Repo.UpdateCachePolicyAsync(MinCache, null);
            await s.Repo.ClearCachePoolAsync();
            Assert.True(File.Exists(path));
            Assert.Equal(2, (await s.Repo.GetCachePoolStatusAsync()).CachedTrackCount);
        }
        finally { finish.TrySetResult(); await opening; }
        Assert.Equal(4096, (await s.Repo.GetCachePoolStatusAsync()).UsedBytes);
        Assert.False(File.Exists(path));
    }

    [Fact]
    public async Task FailedDeletionDoesNotReduceUsageAndCanBeRetried()
    {
        using var s = new Scene();
        var file = CacheFile(s.Repo.StreamCacheDirectory, 1, MinCache + 1);
        File.SetAttributes(file, FileAttributes.ReadOnly);
        try
        {
            await s.Repo.UpdateCachePolicyAsync(MinCache, null);
            var status = await s.Repo.GetCachePoolStatusAsync();
            Assert.True(status.CleanupFailed);
            Assert.Equal(MinCache + 1, status.UsedBytes);
        }
        finally { File.SetAttributes(file, FileAttributes.Normal); }
        await s.Repo.UpdateCachePolicyAsync(MinCache, null);
        Assert.False(File.Exists(file));
        Assert.False((await s.Repo.GetCachePoolStatusAsync()).CleanupFailed);
    }

    [Fact]
    public async Task LinksAndLinkedCacheRootsDoNotExposeExternalFilesToCleanup()
    {
        using var s = new Scene();
        var dir = Directory.CreateDirectory(s.Repo.StreamCacheDirectory);
        var external = Directory.CreateDirectory(Path.Combine(s.Repo.MediaRoot, "external"));
        var file = CacheFile(external.FullName, 1, MinCache + 1);
        var link = Path.Combine(dir.FullName, Path.GetFileName(file));
        File.CreateSymbolicLink(link, file);
        await s.Repo.UpdateCachePolicyAsync(MinCache, null);
        await s.Repo.ClearCachePoolAsync();
        Assert.Equal(0, (await s.Repo.GetCachePoolStatusAsync()).UsedBytes);
        Assert.True(File.Exists(link));
        var parent = Path.Combine(s.Repo.MediaRoot, "other");
        var root = Directory.CreateDirectory(Path.Combine(parent, "TrackFerry"));
        Directory.CreateSymbolicLink(Path.Combine(root.FullName, "stream-cache"), external.FullName);
        Assert.Throws<IOException>(() => s.Repo.SetMediaFolder(parent));
        // 已保存的目录也可能在退出期间被替换为联接点。
        using var reopened = new CoreMusicRepository(root.FullName, "demo", new NetworkRouteManager(), null, s.Http);
        await reopened.UpdateCachePolicyAsync(MinCache, null);
        await reopened.ClearCachePoolAsync();
        Assert.True(File.Exists(file));
    }

    [Fact]
    public async Task PartialResponseCannotBecomeAReclaimableOrPlayableFile()
    {
        using var s = new Scene();
        var source = await s.Repo.ResolveStreamUriAsync(First, AudioQuality.Original);
        var path = Path.Combine(s.Repo.StreamCacheDirectory, s.Cache.StreamKey(First, source));
        s.Http.StreamReply = () =>
        {
            var response = Audio();
            response.Content.Headers.ContentRange = new(0, 4095, 8192);
            return response;
        };
        Assert.Null(await s.Repo.DownloadAuthenticatedAudioToFileAsync(source, path, ".flac"));
        Assert.False(File.Exists(path + ".flac"));
        Assert.Equal(0, (await s.Repo.GetCachePoolStatusAsync()).UsedBytes);
    }
}
