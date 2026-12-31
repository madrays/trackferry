using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.ViewModels;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class FolderVideoReturnTests
{
    private static readonly FolderVideoItem Original = new(9007199254740993, "夜潮", "mp4", "", "", 0, 0, 0, 0);

    [Fact]
    public void WaitsForFolderAndVirtualRowThenReturnsOnceByOriginalId()
    {
        var pending = new FolderVideoReturn("a", Original.Id, "夜");
        var focus = new object();
        pending.Begin(3, focus);
        var other = Original with { Id = 2 };
        var refreshed = Original with { Name = "夜潮 现场" };
        var attempts = new List<FolderVideoItem?>();
        bool TryFocus(FolderVideoItem? video)
        {
            attempts.Add(video);
            return attempts.Count > 1;
        }
        pending.Restore(3, "a", "夜", focus, null, TryFocus);
        Assert.Empty(attempts);
        pending.Restore(3, "a", "夜", focus, [Original, other], TryFocus);
        Assert.True(pending.Waiting);
        pending.Restore(3, "a", "夜", focus, [other, refreshed], TryFocus);
        pending.Restore(3, "a", "夜", focus, [other], TryFocus);
        Assert.Equal([Original, refreshed], attempts);
        Assert.False(pending.Waiting);
    }

    [Theory]
    [InlineData("focus")]
    [InlineData("filter")]
    [InlineData("folder")]
    [InlineData("reopen")]
    public void UserChangesCancelTheDelayedReturn(string change)
    {
        var pending = new FolderVideoReturn("a", Original.Id, "夜");
        var focus = new object();
        pending.Begin(3, focus);
        var moved = false;
        pending.Restore(change == "reopen" ? 4 : 3, change == "folder" ? "b" : "a", change == "filter" ? "" : "夜",
            change == "focus" ? new object() : focus, [Original], _ => moved = true);
        pending.Restore(3, "a", "夜", focus, [Original], _ => moved = true);
        Assert.False(moved);
        Assert.False(pending.Waiting);
    }
}

public sealed class FolderVideoTests : IDisposable
{
    private readonly HttpListener _server = new();
    private readonly string _url;
    private readonly HttpTrackFerryApiClient _api;
    private readonly CoreMusicRepository _repo;

    public FolderVideoTests()
    {
        using var probe = new TcpListener(IPAddress.Loopback, 0);
        probe.Start();
        _url = $"http://127.0.0.1:{((IPEndPoint)probe.LocalEndpoint).Port}";
        probe.Stop();
        _server.Prefixes.Add(_url + "/");
        _server.Start();
        _api = new HttpTrackFerryApiClient(_url) { HomeControlAllowed = false };
        _repo = new CoreMusicRepository(AppContext.BaseDirectory, "示例设备", new NetworkRouteManager());
        _repo.AttachApiClient(_api);
    }

    public void Dispose()
    {
        _server.Close();
        _repo.Dispose();
        _api.Dispose();
    }

    private async Task<HttpListenerContext> Request(string path, string? only = null)
    {
        var http = await _server.GetContextAsync().WaitAsync(TimeSpan.FromSeconds(5));
        Assert.Equal("GET", http.Request.HttpMethod);
        Assert.Equal("/api/client/v1/" + path, Uri.UnescapeDataString(http.Request.Url!.AbsolutePath));
        Assert.Equal(only, http.Request.QueryString["only"]);
        return http;
    }

    private async Task<FolderDetailPayload> Detail(string id, string json, bool? recursive = null)
    {
        var loading = _repo.GetFolderDetailAsync(id, recursive: recursive);
        var http = await Request("folders/" + id, recursive switch { true => "recursive", false => "direct", null => null });
        http.Response.Close(Encoding.UTF8.GetBytes(json), false);
        return Assert.IsType<FolderDetailPayload>(await loading);
    }

    [Fact]
    public async Task OldFoldersStillPlayAndMissingVideoCountsAreZero()
    {
        var detail = await Detail("old", """
            {"folder":{"id":"old","direct_tracks":1,"total_tracks":1},"tracks":[{"id":17,"title":"星光"}]}
            """);
        Assert.Equal((0, 0), (detail.Folder.DirectMvs, detail.Folder.TotalMvs));
        Assert.True(detail.Folder.HasSongs);
        Assert.Empty(detail.Videos);
        Assert.Equal("17", detail.Tracks[detail.IndexFor(null)].Id);
    }

    [Fact]
    public async Task VideoOnlyBranchesUseReturnedIdsAndHaveNoSongToResume()
    {
        var loading = _repo.GetFoldersTreeAsync();
        (await Request("folders/tree")).Response.Close(Encoding.UTF8.GetBytes("""
            {"available":true,"root_id":"all","multi_source":true,"nodes":[
              {"id":"all","child_count":1,"total_mvs":1},
              {"id":"source:7","parent_id":"all","name":"MV 文件夹","source":"mv","total_mvs":1,"child_count":1},
              {"id":"leaf:2","parent_id":"source:7","name":"海岸","direct_mvs":1,"total_mvs":1}]}
            """), false);
        var tree = new FolderTreeIndex(await loading);
        var path = tree.Rows("海岸", [], out var hits);
        Assert.Equal(1, hits);
        Assert.True(tree.IsSourceList(path[0].Node.Id));
        Assert.False(tree.IsSourceList(path[1].Node.Id));
        Assert.Equal((0, 1), (path[1].Node.DirectMvs, path[1].Node.TotalMvs));
        Assert.All(path, r => Assert.False(r.Node.HasSongs));
        var detail = await Detail(path[^1].Node.Id, """
            {"folder":{"id":"leaf:2","direct_mvs":1,"total_mvs":1},"videos":[{"id":99,"name":"夜潮"}],"tracks":[]}
            """);
        var video = Assert.Single(detail.Videos);
        Assert.Null(video.TrackId);
        Assert.Null(video.CoverUri);
        Assert.Empty(video.Video);
        Assert.Empty(video.Audio);
        Assert.Empty(detail.Tracks);
        Assert.Equal(-1, detail.IndexFor(null));
    }

    [Fact]
    public async Task MixedSearchPreservesFileOrderAndOnlyRequestsRemainAudioOnly()
    {
        const string mixed = """
            {"folder":{"id":"music","source":"files","direct_tracks":2,"total_tracks":2,"direct_mvs":3,"total_mvs":4},
             "children":[{"id":"child","direct_mvs":1,"total_mvs":1}],
             "videos":[{"id":9007199254740993,"name":"Live 2","container":"mp4","video":"h264","audio":"",
               "width":1920,"height":1080,"duration_ms":5000000001,"size":9000000000,"track_id":4000000001,"cover":"sky"},
               {"id":17,"name":"花絮"},{"id":13,"name":"Live 10"}],
             "tracks":[{"id":17,"title":"风"},{"id":4000000001,"title":"Live 2"}],
             "resume":{"track_id":4000000001,"position_ms":1234}}
            """;
        var detail = await Detail("music", mixed);
        Assert.Equal((2, 3, 4), (detail.Folder.DirectTracks, detail.Folder.DirectMvs, detail.Folder.TotalMvs));
        Assert.False(Assert.Single(detail.Children).HasSongs);
        var filtered = FolderMatches.Filter(detail, " live ");
        Assert.Equal("4000000001", Assert.Single(filtered.Tracks).Id);
        Assert.Equal(new long[] { 9007199254740993, 13 }, filtered.Videos.Select(v => v.Id));
        var first = filtered.Videos[0];
        Assert.Equal(4000000001L, first.TrackId);
        Assert.Equal((5000000001L, 9000000000L), (first.DurationMs, first.Size));
        Assert.Equal((1920, 1080, "mp4", "h264"), (first.Width, first.Height, first.Container, first.Video));
        Assert.StartsWith(_url + "/api/client/v1/cover/sky", first.CoverUri);
        Assert.Empty(FolderMatches.Filter(detail, "花絮").Tracks);
        Assert.Empty(FolderMatches.Filter(detail, "风").Videos);
        foreach (var recursive in new[] { false, true })
        {
            // 即使意外收到 videos，也只允许对歌曲做队列和续播操作。
            var queue = await Detail("music", mixed, recursive);
            Assert.Empty(queue.Videos);
            Assert.Equal(new[] { "17", "4000000001" }, queue.Tracks.Select(t => t.Id));
            Assert.Equal(1, queue.IndexFor(queue.Resume));
        }
    }

    [Fact]
    public async Task FirstBatchIncludesVideosButDoesNotCompleteTheQueue()
    {
        var first = new TaskCompletionSource<FolderDetailPayload>(TaskCreationOptions.RunContinuationsAsynchronously);
        var progress = new Progress<FolderReadProgress>(p => { if (p.Preview != null) first.TrySetResult(p.Preview); });
        var loading = _repo.GetFolderDetailAsync("big", progress: progress);
        using var response = (await Request("folders/big")).Response;
        response.SendChunked = true;
        var rows = Enumerable.Range(1, 257).Select(i => JsonSerializer.Serialize(new { id = i, title = $"曲目 {i} }},]" })).ToArray();
        const string head = """
            {"folder":{"id":"big","direct_tracks":257,"total_tracks":257,"direct_mvs":1,"total_mvs":1},
             "videos":[{"id":9,"name":"现场, ]}"}],"tracks":[
            """;
        await response.OutputStream.WriteAsync(Encoding.UTF8.GetBytes(head + string.Join(",", rows[..256]) + ","));
        await response.OutputStream.FlushAsync();
        var preview = await first.Task.WaitAsync(TimeSpan.FromSeconds(5));
        Assert.False(loading.IsCompleted);
        Assert.Equal("256", preview.Tracks[^1].Id);
        Assert.Equal(9, Assert.Single(preview.Videos).Id);
        await response.OutputStream.WriteAsync(Encoding.UTF8.GetBytes(rows[^1] + "]}"));
        response.Close();
        var complete = await loading;
        Assert.NotNull(complete);
        Assert.Equal(257, complete.Tracks.Count);
        Assert.Equal("257", complete.Tracks[^1].Id);
        Assert.Equal(preview.Videos, complete.Videos);
    }

    [Fact]
    public async Task StreamUsesCurrentRouteAndVideoIdWithoutASongQuery()
    {
        _api.UpdateBaseUrl(_url + "/old");
        using var file = _api.OpenFolderVideo(9007199254740993);
        _api.UpdateBaseUrl(_url);
        var opened = file.OpenAsync();
        var http = await Request("mv/video/9007199254740993/stream");
        Assert.Empty(http.Request.Url!.Query);
        Assert.Equal("bytes=0-", http.Request.Headers["Range"]);
        http.Response.StatusCode = 206;
        http.Response.AddHeader("Content-Range", "bytes 0-2/3");
        http.Response.Close([1, 2, 3], false);
        await opened;
        Assert.Equal(3, file.Size);
    }
}
