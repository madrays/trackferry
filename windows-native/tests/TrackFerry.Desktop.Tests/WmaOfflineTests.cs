using System.Net;
using System.Text.Json;
using System.Text.Json.Nodes;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task PlaylistAndMirrorFlacDownloadsShareMediaVersionAndRejectChangedFileOffline(bool fromPlaylist)
    {
        using var s = new Scene();
        s.Http.JsonReplies["/api/client/v1/playlists/demo"] = """
            {"entries":[{"track":{"id":202,"title":"帆","artist":"林渡","path":"虚构/帆.flac","format":"flac","added_ms":1700000000123,"size":4096,"media_version":"4096:1700000004567"}}]}
            """;
        var playlist = Assert.Single(await s.Repo.GetPlaylistTracksAsync("demo"));
        var mirrored = s.Repo.ParseMirrorTrack(JsonSerializer.SerializeToElement(new
        {
            id = "202", title = "帆", artist = "林渡", codec = "flac", source_kind = "files",
            folder_rel = "虚构/帆.flac", added_ms = 1700000000123L, size = 4096L, media_version = "4096:1700000004567"
        }));
        Assert.Equal("4096:1700000004567", playlist.MediaRevision);
        Assert.Equal(playlist.MediaRevision, mirrored.MediaRevision);

        var source = fromPlaylist ? playlist : mirrored;
        var target = fromPlaylist ? mirrored : playlist;
        await s.Repo.DownloadSelectionAsync([source]);
        var downloaded = Assert.Single(await s.Repo.GetDownloadTasksAsync());
        Assert.Equal("Completed", downloaded.Status);
        Assert.Equal("202", downloaded.TrackId);
        Assert.Equal(4096L, downloaded.TotalBytes);
        Assert.Equal(1, s.Http.Downloads);

        await s.Routes.EvaluateRouteAsync();
        Assert.Equal(NetworkRouteKind.Disconnected, s.Routes.CurrentRoute);
        var file = await s.Repo.ResolveStreamUriAsync(source, AudioQuality.Original);
        Assert.True(File.Exists(file));
        Assert.Equal(Bytes(), File.ReadAllBytes(file));
        Assert.Equal(file, await s.Repo.ResolveStreamUriAsync(target, AudioQuality.Original));
        await s.Store.PlayQueueAsync([target]);
        Assert.True(s.Store.IsPlaying);
        Assert.Equal(file, Assert.Single(s.Audio.Opened));

        var changed = target with { MediaRevision = "4096:1700000008901" };
        // 版本不符时既不能打开旧文件，也不能让演示音替它出声。
        Assert.Empty(await s.Repo.ResolveStreamUriAsync(changed, AudioQuality.Original));
        await s.Store.PlayQueueAsync([changed]);
        Assert.Equal(file, Assert.Single(s.Audio.Opened));
        Assert.False(s.Audio.Running);
        Assert.False(s.Store.IsPlaying);
        Assert.True(s.Store.ShowingOfflineHint);
        Assert.Equal(1, s.Http.Downloads);
        Assert.Equal(0, s.Http.Streams);
    }

    [Theory]
    [InlineData("feiniu", "fn:demo", "", true, "original", ".wma")]
    [InlineData("feiniu", "fn:demo", "", false, "mp3", ".mp3")]
    [InlineData("files", "虚构/帆.WMA", "虚构/帆.WMA", false, "mp3", ".mp3")]
    public async Task PlaylistAndMirrorUseTheSameOfflineFile(string origin, string path, string relative,
        bool capable, string mode, string extension)
    {
        using var s = new Scene();
        s.Audio.WmaSupported = capable;
        s.Http.JsonReplies["/api/client/v1/library/sync"] = JsonSerializer.Serialize(new
        {
            version = 1, full_sync = true, has_more = false,
            tracks = new[] { new { id = 202, format = "wma", added_ms = 12, size = 4096,
                source_kind = origin, folder_rel = relative, media_version = "first" } }
        });
        s.Http.JsonReplies["/api/client/v1/playlists/demo"] = JsonSerializer.Serialize(new
        {
            entries = new[] { new { track = new { id = 202, format = "WMA", added_ms = 12, size = 4096, path } } }
        });
        Assert.True(await s.Repo.SyncLibraryNowAsync());
        IMusicRepository library = s.Repo;
        var playlist = await library.GetPlaylistTracksAsync("demo");
        var mirrored = s.Repo.ParseMirrorTrack(JsonSerializer.SerializeToElement(new
        {
            id = "202", codec = "wma", added_ms = 12, size = 4096,
            source_kind = origin, folder_rel = relative, media_version = "first"
        }));
        await library.DownloadSelectionAsync(playlist);
        await library.DownloadSelectionAsync([mirrored]);
        var request = Assert.Single(s.Http.WmaRequests);
        Assert.Equal("/api/client/v1/download/202", request.AbsolutePath);
        Assert.Equal($"?quality=original&wma={mode}", request.Query);
        Assert.Equal("Completed", Assert.Single(await library.GetDownloadTasksAsync()).Status);
        await s.Routes.EvaluateRouteAsync();
        await s.Store.PlayQueueAsync([mirrored]);
        Assert.True(s.Store.IsPlaying);
        var file = Assert.Single(s.Audio.Opened);
        Assert.EndsWith(extension, file);
        Assert.Equal(file, await library.ResolveStreamUriAsync(Assert.Single(playlist), AudioQuality.Original));
        Assert.Equal("", await library.ResolveStreamUriAsync(mirrored with { MediaRevision = "next" }, AudioQuality.Original));
        Assert.Single(s.Http.WmaRequests);
    }

    [Fact]
    public async Task OnlyMirrorCodecIsAPublishedFormatAndItDoesNotOverrideExclusions()
    {
        using var s = new Scene();
        s.Http.JsonReplies["/api/client/v1/playlists/demo"] = """
            {"tracks":[{"id":202,"codec":"wma","source_kind":"feiniu","media_version":"first"}]}
            """;
        var track = Assert.Single(await s.Repo.GetPlaylistTracksAsync("demo"));
        Assert.False(track.IsLibraryWma());
        foreach (var row in JsonSerializer.Deserialize<JsonElement[]>("""
            [
              {"id":"202","codec":"wma","format":"mp3"},
              {"id":"202","codec":"wma","dts":true},
              {"id":"202","codec":"wma","cue":{"index":2}},
              {"id":"202","codec":"wma","source_kind":"files","folder_rel":"帆.wma.STRM"},
              {"id":"202","codec":"wma","source_kind":"server"},
              {"id":"202","codec":"wma","online":"demo:202"},
              {"id":"0","codec":"wma"}
            ]
            """)!)
            Assert.False(s.Repo.ParseMirrorTrack(row).IsLibraryWma());
    }

    [Theory]
    [InlineData("favorites")]
    [InlineData("local:7")]
    public async Task FollowingAddsNewSongsAndRespectsExplicitRemoval(string list)
    {
        using var s = new Scene();
        var follow = new DownloadFollow("demo:7", list, "通勤");
        var path = "/api/client/v1/playlists/" + Uri.EscapeDataString(list);
        s.Http.JsonReplies[path] = """{"entries":[{"track":{"id":101,"format":"flac"}},{"track":{"id":102,"format":"flac"}}]}""";
        s.Network = PreloadConnection.Metered;
        await s.Repo.FillDownloadsAsync(follow, default);
        Assert.Equal(0, s.Http.Downloads);
        s.Network = PreloadConnection.Unmetered;
        await s.Repo.FillDownloadsAsync(follow, default);
        var first = Assert.Single(await s.Repo.GetDownloadTasksAsync(), x => x.TrackId == "101");
        await s.Repo.RemoveDownloadAsync(first);
        follow.Skip(first);
        s.Http.JsonReplies[path] = """{"entries":[{"track":{"id":101,"format":"flac"}},{"track":{"id":103,"format":"flac"}}]}""";
        await s.Repo.FillDownloadsAsync(JsonSerializer.Deserialize<DownloadFollow>(JsonSerializer.Serialize(follow))!, default);
        await s.Repo.FillDownloadsAsync(follow, default);
        Assert.Equal(3, s.Http.Downloads);
        Assert.Equal(["102", "103"], (await s.Repo.GetDownloadTasksAsync()).Select(x => x.TrackId).Order());
        s.Cache.Bind("demo:8");
        await s.Repo.FillDownloadsAsync(follow, default);
        Assert.Empty(await s.Repo.GetDownloadTasksAsync());
        Assert.Equal(3, s.Http.Downloads);
    }

    [Fact]
    public async Task AutomaticDownloadsWaitForUnmeteredAndKeepRemovedSongs()
    {
        using var s = new Scene();
        var task = await s.Repo.EnqueueDownloadAsync(Wma, AudioQuality.Original);
        var count = s.Http.WmaRequests.Count;
        var pending = await s.Repo.PlanDownloadsAsync([Wma with { Id = "999" }]);
        foreach (var connection in new[] { PreloadConnection.Unknown, PreloadConnection.Metered, PreloadConnection.Restricted, PreloadConnection.Offline })
        {
            s.Network = connection;
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() => s.Repo.DownloadAsync(pending, default, automatic: true));
        }
        Assert.Equal(count, s.Http.WmaRequests.Count);
        s.Network = PreloadConnection.Unmetered;
        await s.Repo.DownloadAsync(pending, default, automatic: true);
        Assert.Contains(task, await s.Repo.GetDownloadTasksAsync());
        Assert.Empty((await s.Repo.PlanDownloadsAsync(pending.Pending)).Pending);
        s.Cache.Bind("demo:9");
        Assert.Single((await s.Repo.PlanDownloadsAsync(pending.Pending)).Pending);
    }

    [Fact]
    public async Task DownloadPlanOnlyTakesEligibleSongsFromFilteredChart()
    {
        using var s = new Scene();
        TrackItem[] songs = [First, Next with { Id = "demo:1" }, Next with { Id = "name:next" },
            Third with { IsMissing = true }, Wma with { Restricted = true }];
        var missing = songs.Where(t => SongFilter.Missing.Includes(t)).ToArray();
        var plan = await s.Repo.PlanDownloadsAsync(missing);
        Assert.Equal("demo:1", Assert.Single(plan.Pending).Id);
        Assert.Equal(2, plan.Skipped);
    }

    [Fact]
    public async Task RemovePinnedVariantAfterPlaybackAcrossFolderChanges()
    {
        using var s = new Scene();
        await s.Repo.EnqueueDownloadAsync(Wma, AudioQuality.Original);
        s.Audio.WmaSupported = false;
        await s.Repo.DownloadSelectionAsync([Wma]);
        var item = Assert.Single(await s.Repo.GetDownloadTasksAsync(), d => d.WmaMp3);
        var path = await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original);
        var folder = Directory.CreateTempSubdirectory();
        try
        {
            s.Repo.SetMediaFolder(folder.FullName);
            s.Cache.Bind("other");
            await Assert.ThrowsAsync<InvalidOperationException>(() => s.Repo.RemoveDownloadAsync(item));
            s.Cache.Bind("demo:7");
            await s.Store.PlayQueueAsync([Wma]);
            var remove = s.Repo.RemoveDownloadAsync(item);
            Assert.False(remove.IsCompleted);
            Assert.True(File.Exists(path));
            await s.Cache.StopAsync(s.Audio, default);
            await remove.WaitAsync(TimeSpan.FromSeconds(4));
            Assert.False(File.Exists(path));
            Assert.False(Assert.Single(await s.Repo.GetDownloadTasksAsync()).WmaMp3);
        }
        finally { folder.Delete(true); }
    }

    [Fact]
    public async Task QueueDownloadSkipsUnavailableAndSavedAndRejectsStaleOwner()
    {
        using var s = new Scene();
        await s.Repo.DownloadSelectionAsync([Wma]);
        var plan = await s.Repo.PlanDownloadsAsync([Wma, Next, First with { IsMissing = true }, Next]);
        Assert.Equal(1, plan.Saved);
        Assert.Equal(2, plan.Skipped);
        Assert.Equal(Next, Assert.Single(plan.Pending));
        s.Cache.Bind("other");
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => s.Repo.DownloadAsync(plan));
    }

    [Fact]
    public async Task SavingForOfflinePlaybackPreservesTheExplicitOriginalAndCanRecoverWithoutNetwork()
    {
        using var s = new Scene();
        await s.Repo.EnqueueDownloadAsync(Wma, AudioQuality.Original);
        s.Audio.WmaSupported = true;
        var original = await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original);
        var bytes = File.ReadAllBytes(original);
        s.Audio.WmaSupported = false;
        await s.Repo.DownloadSelectionAsync([Wma]);
        var copy = await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original);
        Assert.EndsWith(".mp3", copy);
        Assert.Equal(2, (await s.Repo.GetDownloadTasksAsync()).Count);
        Assert.Equal(bytes, File.ReadAllBytes(original));
        await s.Repo.ClearCachePoolAsync();
        await s.Routes.EvaluateRouteAsync();
        Assert.Empty(await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.High320));
        await s.Store.PlayQueueAsync([Wma]);
        Assert.Equal(copy, Assert.Single(s.Audio.Opened));
        s.Audio.WmaSupported = true;
        s.Audio.OpenWma = path => { if (path == original) throw new WmaDecodeException(); };
        await s.Store.PlayQueueIndexAsync(0);
        Assert.Equal(new[] { copy, original, copy }, s.Audio.Opened);
        Assert.True(s.Store.IsPlaying);
        Assert.Equal("MP3", s.Store.QualityFor(Wma));
        Assert.Equal(2, s.Http.WmaRequests.Count);
        Assert.All(s.Http.WmaRequests, uri => Assert.Equal("/api/client/v1/download/202", uri.AbsolutePath));
    }

    [Theory]
    [InlineData(false, AudioQuality.Original, ".mp3")]
    [InlineData(true, AudioQuality.Original, ".wma")]
    [InlineData(true, AudioQuality.Standard192, ".mp3")]
    public async Task CompletedPlaybackCacheCanReopenOfflineAndStaysProtectedWhilePlaying(
        bool capable, AudioQuality quality, string extension)
    {
        using var s = new Scene();
        s.Audio.WmaSupported = capable;
        s.Repo.ConfigureServer(s.Config with { LanQuality = quality });
        await s.Store.PlayQueueAsync([Wma]);
        var file = Assert.Single(s.Audio.Opened);
        Assert.EndsWith(extension, file);
        await s.Store.StopAsync();
        await s.Routes.EvaluateRouteAsync();
        await s.Store.PlayQueueAsync([Wma]);
        Assert.True(s.Store.IsPlaying);
        Assert.Equal(file, s.Audio.Opened[1]);
        Assert.Single(s.Http.WmaRequests);
        Assert.Empty(await s.Repo.GetDownloadTasksAsync());
        await s.Repo.ClearCachePoolAsync();
        Assert.True(File.Exists(file));
        await s.Store.StopAsync();
        await s.Repo.ClearCachePoolAsync();
        Assert.False(File.Exists(file));
    }

    [Fact]
    public async Task OfflineCopiesAreIsolatedByOwnerSourceRevisionAndRateAndOtherFormatsKeepOriginals()
    {
        using var s = new Scene();
        s.Audio.WmaSupported = true;
        var config = s.Config with { LanQuality = AudioQuality.Standard192 };
        s.Repo.ConfigureServer(config);
        await s.Repo.DownloadSelectionAsync([First, Wma, Wma with { Restricted = true }]);
        Assert.Equal("?quality=192&wma=mp3", Assert.Single(s.Http.WmaRequests).Query);
        Assert.EndsWith(".flac", await s.Repo.ResolveStreamUriAsync(First, AudioQuality.Original));
        var copy = await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Standard192);
        Assert.EndsWith(".mp3", copy);
        await s.Routes.EvaluateRouteAsync();
        await s.Store.PlayQueueAsync([Wma]);
        Assert.Equal(copy, Assert.Single(s.Audio.Opened));
        foreach (var other in new[] { Wma with { MediaRevision = "new" }, Wma with { Origin = "files" },
                     Wma with { SourceKey = "feiniu" } })
            Assert.Empty(await s.Repo.ResolveStreamUriAsync(other, AudioQuality.Standard192));
        s.Repo.ConfigureServer(config with { ManualQualityOverride = AudioQuality.Low128 });
        Assert.Empty(await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Low128));
        s.Cache.Bind("demo:8");
        Assert.Empty(await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Standard192));
        Assert.Single(s.Http.WmaRequests);
    }

    [Theory]
    [InlineData("truncated")]
    [InlineData("asf")]
    [InlineData("range")]
    [InlineData("switched")]
    public async Task IncompleteOrMismatchedOfflineDownloadsAreNeverPublished(string reason)
    {
        using var s = new Scene();
        s.Http.WmaReply = uri =>
        {
            if (reason == "switched") s.Cache.Bind("demo:8");
            var response = WmaResponse(reason == "asf" ? new Uri(Root + "?wma=original") : uri);
            response.Content.Headers.ContentType = new("audio/mpeg");
            if (reason == "truncated") response.Content.Headers.ContentLength = 8192;
            if (reason == "range")
            {
                response.StatusCode = HttpStatusCode.PartialContent;
                response.Content.Headers.ContentRange = new(0, 4095, 8192);
            }
            return response;
        };
        await s.Repo.DownloadSelectionAsync(reason == "switched" ? [Wma, Wma with { Id = "303" }] : [Wma]);
        Assert.Single(s.Http.WmaRequests);
        Assert.Empty(await s.Repo.GetDownloadTasksAsync());
        s.Cache.Bind("demo:7");
        await s.Routes.EvaluateRouteAsync();
        Assert.Empty(await s.Repo.ResolveStreamUriAsync(Wma, AudioQuality.Original));
        Assert.Empty(Directory.EnumerateFiles(Path.Combine(s.Repo.MediaRoot, "downloads")));
    }

    [Theory]
    [InlineData("compatible", true)]
    [InlineData("legacy", true)]
    [InlineData("only-id", false)]
    [InlineData("wrong-owner", false)]
    [InlineData("truncated", false)]
    [InlineData("asf", false)]
    [InlineData("unlisted", false)]
    public async Task RestartOnlyReopensCompletePinnedMp3ForTheSameAccount(string kind, bool playable)
    {
        using var s = new Scene();
        if (kind == "compatible") await s.Repo.DownloadSelectionAsync([Wma]);
        else await s.Repo.EnqueueDownloadAsync(Wma, AudioQuality.Original);
        var root = s.Repo.MediaRoot;
        var manifest = Path.Combine(root, "downloads-manifest.json");
        var saved = JsonNode.Parse(File.ReadAllText(manifest))!;
        var entry = saved["items"]![0]!;
        var file = entry["file_path"]!.GetValue<string>();
        if (kind != "compatible")
        {
            // 旧清单沿用原件的键。构造同一位置的兼容副本，并保留清单记录的完整字节数。
            var copy = Path.ChangeExtension(file, ".mp3");
            File.Move(file, copy);
            if (kind != "asf")
            {
                using var response = WmaResponse(new Uri(Root + "?wma=mp3"));
                var bytes = await response.Content.ReadAsByteArrayAsync();
                File.WriteAllBytes(copy, kind == "truncated" ? bytes[..2048] : bytes);
            }
            entry["file_path"] = file = copy;
            if (kind == "only-id") entry.AsObject().Remove("wma_key");
            if (kind == "unlisted") saved["items"]!.AsArray().Clear();
            File.WriteAllText(manifest, saved.ToJsonString());
        }
        var routes = new NetworkRouteManager((_, _, _) => Task.FromResult(new PingProbeResult(false, null, null, 0)));
        using var reopened = new CoreMusicRepository(root, "demo", routes, null, s.Http) { WmaEngine = s.Audio };
        reopened.ConfigureServer(s.Config, new(NetworkRouteKind.Disconnected, "", 0, 1, ""));
        reopened.PlaybackCache.Bind(kind == "wrong-owner" ? "demo:8" : "demo:7");
        var address = await reopened.ResolveStreamUriAsync(Wma, AudioQuality.Original);
        Assert.Equal(playable ? file : "", address);
        Assert.Single(s.Http.WmaRequests);
    }
}
