using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using System.Text;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class WindowsPlaybackRegressionTests : IAsyncLifetime
{
    private readonly DirectoryInfo _root = Directory.CreateTempSubdirectory("tf-playback-");
    private readonly HttpListener _listener = new();
    private readonly ConcurrentQueue<string> _calls = new();
    private readonly ConcurrentQueue<string> _bodies = new();
    private readonly NetworkRouteManager _route = new((_, _, _) => Task.FromResult(new PingProbeResult(true, "mock", null, 1)));
    private CoreMusicRepository _repository = null!;
    private int _handoffStart;
    private Task _server = null!;
    private Func<string, (int Status, string Body)> _reply = _ => (503, "{}");

    public async Task InitializeAsync()
    {
        using var probe = new TcpListener(IPAddress.Loopback, 0);
        probe.Start();
        var url = $"http://127.0.0.1:{((IPEndPoint)probe.LocalEndpoint).Port}";
        probe.Stop();
        _listener.Prefixes.Add(url + "/");
        _listener.Start();
        _server = ServeAsync();
        _repository = new CoreMusicRepository(_root.FullName, "test", _route);
        _repository.ConfigureServer(new ServerEndpointConfig("mock", "Mock", url, "", ""));
        await _route.EvaluateRouteAsync();
    }

    private async Task ServeAsync()
    {
        while (_listener.IsListening)
        {
            HttpListenerContext context;
            try { context = await _listener.GetContextAsync(); }
            catch (Exception) when (!_listener.IsListening) { return; }
            var path = context.Request.Url!.AbsolutePath;
            _calls.Enqueue(context.Request.HttpMethod + " " + path);
            var requestBody = "";
            if (context.Request.HasEntityBody)
                using (var reader = new StreamReader(context.Request.InputStream, context.Request.ContentEncoding))
                    requestBody = await reader.ReadToEndAsync();
            if (path.EndsWith("/handoff") && context.Request.HttpMethod=="POST")
            {
                using var msg=System.Text.Json.JsonDocument.Parse(requestBody);
                _handoffStart=msg.RootElement.TryGetProperty("index",out var index) ? index.GetInt32() : 0;
            }
            _bodies.Enqueue(requestBody);
            var (status, body) = _reply(path);
            context.Response.StatusCode = status;
            context.Response.Close(Encoding.UTF8.GetBytes(body), false);
        }
    }

    public async Task DisposeAsync()
    {
        _listener.Close();
        await _server;
        _repository.Dispose();
        _root.Delete(true);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task SessionWindowsMustBelongToSameRevision(bool changed)
    {
        int read = 0;
        _reply = path =>
        {
            int offset = path.EndsWith("/restore") ? -1 : read++ * 500;
            var rows = Enumerable.Range(Math.Max(offset, 0), offset < 0 ? 0 : Math.Min(500, 503 - offset))
                .Select(i => new { slot = 1000 + i, index = i, round = 0, id = i + 1, title = $"虚构{i}", playable = true });
            return (200, System.Text.Json.JsonSerializer.Serialize(new
            {
                id = "saved", rev = 5, total = 503, index = 501, mode = "order", position_ms = 8400,
                check = changed && offset == 500 ? "new" : "old", window = rows
            }));
        };
        if (changed)
            await Assert.ThrowsAsync<InvalidDataException>(() => _repository.ReadSavedQueueAsync("saved", default));
        else
        {
            var state = await _repository.ReadSavedQueueAsync("saved", default);
            Assert.Equal(503, state.Tracks.Count);
            Assert.Equal("502", state.TrackId);
            Assert.Equal(8.4, state.Position);
        }
    }

    [Fact]
    public async Task VersionIdentityComesFromTrackOrOnlineAndOnlyPlayableChoicesAreShown()
    {
        _reply = path => path == "/api/versions" ? (200, """
            {"versions":[{"track_id":11,"title":"甲","artist":"乙","source":"library"},
            {"online":"demo:2","source":"demo","title":"甲","artist":"乙"},
            {"online":"demo:3","source":"demo","error":"paid"},
            {"online":"demo:4","source":"demo","restricted":true}]}
            """) : (404, "{}");
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "12" };
        var choices = await _repository.VersionsAsync(song, default);
        Assert.Equal(new[] { "11", "demo:2" }, choices.Select(x => x.Track.Id));
    }

    [Fact]
    public async Task FolderAndRowSendDifferentStartingPositions()
    {
        _reply = path => path.EndsWith("/ping") ? (200, """{"capabilities":{"play_sessions":true}}""") :
            path.EndsWith("/handoff") ? (200, """{"confirmed":true}""") :
            (200, """{"id":"q","index":0,"total":2,"mode":"order","window":[{"index":0,"slot":0,"id":11,"playable":true},{"index":1,"slot":1,"id":12,"playable":true}]}""");
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.SelectOutputTargetAsync(new OutputTarget("desk", "测试音箱", OutputTargetKind.XiaoAiSpeaker, "", true, false));
        await store.PlayLargeFolderAsync(_repository, "demo", true, "", null, null, false);
        Assert.Contains("POST /api/client/v1/handoff", _calls);
        Assert.Equal(-1, _handoffStart);
        await store.PlayLargeFolderAsync(_repository, "demo", true, "", "11", null, false);
        Assert.Equal(0, _handoffStart);
        var tracks = (await new SandboxMusicRepository().GetLibraryTracksAsync()).Take(3).ToArray();
        await store.PlayQueueAsync(tracks);
        Assert.Equal(-1, _handoffStart);
        await store.PlayQueueAsync(tracks, 0);
        Assert.Equal(0, _handoffStart);
        await store.PlayQueueAsync(tracks, 1, startPosition: TimeSpan.FromSeconds(3));
        Assert.Equal(1, _handoffStart);
    }

    [Fact]
    public async Task LongRelayNeverSendsPartialListToTvOrClaimsAnUnconfirmedSpeaker()
    {
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync()).First();
        var rows = Enumerable.Range(1, ListRules.MaxQueue + 1).Select(id => song with { Id = id.ToString() }).ToList();
        _reply = path => path switch
        {
            "/api/client/v1/ping" => (200, """{"capabilities":{"play_sessions":true}}"""),
            "/api/client/v1/play-sessions" => (201, """{"id":"full","total":20001,"index":20000}"""),
            "/api/client/v1/outputs/tv/commands" => (200, """{"confirmed":true}"""),
            "/api/devices/desk/handoff" => (200, """{"confirmed":false}"""),
            _ => (500, "{}")
        };
        // 电视从本机按位置截取，允许同一首歌出现两次，不创建存档。
        rows[20000] = rows[10];
        Assert.True(await _repository.HandoffToRemoteAsync(OutputTargetKind.AndroidTv, "tv", rows, 20000, TimeSpan.FromSeconds(7)));
        Assert.Equal("POST /api/client/v1/outputs/tv/commands", _calls.Last());
        using (var tv = System.Text.Json.JsonDocument.Parse(_bodies.Last()))
        {
            Assert.DoesNotContain(_calls, path => path.Contains("play-sessions"));
            Assert.Equal(19999, tv.RootElement.GetProperty("index").GetInt32());
            var items = tv.RootElement.GetProperty("items");
            Assert.Equal(20000, items.GetArrayLength());
            Assert.Equal(11, items[9].GetProperty("id").GetInt32());
            Assert.Equal(11, items[19999].GetProperty("id").GetInt32());
            Assert.Equal(7000, tv.RootElement.GetProperty("position_ms").GetInt32());
            Assert.True(tv.RootElement.GetProperty("wait_for_confirmation").GetBoolean());
            Assert.False(tv.RootElement.TryGetProperty("from", out _));
        }
        rows[20000] = song with { Id = "20001" };
        Assert.False(await _repository.HandoffToRemoteAsync(OutputTargetKind.XiaoAiSpeaker, "desk", rows, 20000, TimeSpan.Zero));
        Assert.Contains("POST /api/devices/desk/handoff", _calls);
        using var body = System.Text.Json.JsonDocument.Parse(_bodies.Last());
        Assert.Equal("full", body.RootElement.GetProperty("from").GetProperty("session").GetString());
        Assert.False(body.RootElement.TryGetProperty("items", out _));
    }

    [Fact]
    public void SpeakerQueueRelayRejectsSessionThatMergedDuplicateEntries()
    {
        var tracks = Enumerable.Range(1, 20_001).Select(id => new TrackItem(
            id == 20_001 ? "1" : id.ToString(), "曲目", "artist", "歌手", "album", "专辑",
            TimeSpan.FromMinutes(3), "flac", 0, 0, 0, null, 0, 0, false, false, false, "曲库", "")).ToArray();
        var snapshot = new RemotePlaybackSnapshotModel(true, "曲目", "歌手", true, 20_000, 180_000, 30,
            [tracks[^1]], 0, RunId: 1, Total: 20_000, HandoffQueue: tracks, HandoffIndex: 20_000);
        using var state = System.Text.Json.JsonDocument.Parse("{\"total\":20000,\"index\":0}");

        var error = Assert.Throws<InvalidDataException>(() => CoreMusicRepository.ValidateReceivedOutputQueue(
            OutputTargetKind.XiaoAiSpeaker, snapshot, state.RootElement));
        Assert.Contains("数量或当前位置", error.Message);

        using var compatible = System.Text.Json.JsonDocument.Parse("{\"total\":20001,\"index\":20000}");
        CoreMusicRepository.ValidateReceivedOutputQueue(OutputTargetKind.XiaoAiSpeaker, snapshot, compatible.RootElement);
        CoreMusicRepository.ValidateReceivedOutputQueue(OutputTargetKind.AndroidTv, snapshot, state.RootElement);
    }

    [Fact]
    public async Task ListFiltersKeepMissingAndLockedEntriesWithoutPlayingThem()
    {
        _reply = _ => (200, """
            {"entries":[{"state":"library","track":{"id":7}},{"state":"missing","title":"空"},
              {"state":"online","key":"demo:1","restricted":true},{"state":"online","key":"demo:2"}]}
            """);
        using var client = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        var fixedList = await _repository.GetFixedListAsync("album:demo:1");
        foreach (var rows in new[] { fixedList!.Entries.Select(e => e.Track).ToArray(),
            (await client.GetChartTracksAsync("demo", "hot")).ToArray(), (await _repository.GetPlaylistTracksAsync("mirror")).ToArray() })
        {
            Assert.Equal(3, rows.Count(t => SongFilter.Missing.Includes(t)));
            Assert.Equal(["7", "demo:2"], rows.Where(t => SongFilter.Playable.Includes(t)).Select(t => t.Id));
            Assert.False(rows[1].CanPlay);
            Assert.True(SongFilter.Missing.Includes(rows[1], "空"));
        }
    }

    [Fact]
    public async Task FixedListKeepsFailedSongsVisibleButOutOfPlayback()
    {
        _reply = _ => (200, """
            {"entries":[{"state":"missing","key":"demo:1","why":"expired"},{"state":"online","key":"demo:2"}]}
            """);
        var detail = await _repository.GetFixedListAsync("album:demo:1");
        Assert.NotNull(detail);
        Assert.Equal("expired", detail.Entries[0].Track.Dead);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), _route);
        await store.PrepareQueueAsync(detail.Entries.Select(e => e.Track).ToList());
        Assert.Equal("demo:2", Assert.Single(store.Queue).Id);
    }

    [Theory]
    [InlineData(false, true)]
    [InlineData(true, true)]
    [InlineData(false, false)]
    [InlineData(true, false)]
    public async Task RestorePositionBelongsOnlyToSavedSong(bool playing, bool expired)
    {
        var repository = new SandboxMusicRepository();
        var songs = await repository.GetLibraryTracksAsync();
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, repository, _route);
        TrackItem[] tracks = expired ? [songs[0] with { Dead = "expired" }, songs[1]] : [songs[1]];
        await store.RestoreAfterUpdateAsync(new(tracks, 0, null, false, songs[0].Id, playing, 35, PlaybackMode.Sequential, 0));
        Assert.Equal(songs[1].Id, store.CurrentTrack?.Id);
        Assert.Equal(0, store.PositionSeconds);
        await store.RestoreAfterUpdateAsync(new([songs[1]], 0, null, false, songs[1].Id, playing, 35, PlaybackMode.Sequential, 0));
        Assert.Equal(35, store.PositionSeconds);
    }

    [Theory]
    [InlineData("{}")]
    [InlineData("""{"custom":null}""")]
    [InlineData("""{"custom":{}}""")]
    public async Task InvalidCustomWordsFailBothReadAndSave(string json)
    {
        _reply = _ => (200, json);
        var read = await _repository.GetNonMusicWordsAsync();
        var saved = await _repository.SaveNonMusicWordsAsync(["word"]);
        Assert.Null(read);
        Assert.False(saved.Ok);
        Assert.Null(saved.State);
        Assert.NotEmpty(saved.Error);
        _reply = _ => (200, """{"custom":[]}""");
        Assert.Empty((await _repository.GetNonMusicWordsAsync())!.Custom);
        Assert.True((await _repository.SaveNonMusicWordsAsync([])).Ok);
    }

    [Fact]
    public async Task NonMusicPresetsRoundTripAndLegacySavesOmitOff()
    {
        _reply = _ => (200, """{"builtin":["故事","睡前"],"custom":["小鹿"],"off":["故事"],"max":200}""");
        var state = (await _repository.GetNonMusicWordsAsync())!;
        Assert.Equal(["故事"], state.Off);
        var saved = await _repository.SaveNonMusicWordsAsync(state.Custom, state.Off);
        Assert.Equal(["故事"], saved.State!.Off);
        using var body = System.Text.Json.JsonDocument.Parse(_bodies.Last());
        Assert.Equal("故事", body.RootElement.GetProperty("off")[0].GetString());
        Assert.Equal("小鹿", body.RootElement.GetProperty("words")[0].GetString());
        await _repository.SaveNonMusicWordsAsync(state.Custom, []);
        using var restore = System.Text.Json.JsonDocument.Parse(_bodies.Last());
        Assert.Equal(0, restore.RootElement.GetProperty("off").GetArrayLength());
        _reply = _ => (200, """{"custom":[]}""");
        var legacy = (await _repository.GetNonMusicWordsAsync())!;
        Assert.Null(legacy.Off);
        await _repository.SaveNonMusicWordsAsync(legacy.Custom, legacy.Off);
        using var old = System.Text.Json.JsonDocument.Parse(_bodies.Last());
        Assert.False(old.RootElement.TryGetProperty("off", out _));
    }

    [Fact]
    public async Task LibraryOffsetFailureIsReported()
    {
        await Assert.ThrowsAsync<InvalidOperationException>(() => _repository.SaveLyricOffsetAsync("42", 500));
        Assert.Equal("PUT /api/client/v1/tracks/42/lyrics/offset", Assert.Single(_calls));
    }

    [Fact]
    public async Task OffsetSaveFailureKeepsCurrentAdjustmentAndNextWriteCanSucceed()
    {
        _reply = path => path.EndsWith("/lyrics") ? (200, """{"lyrics":"[00:00.00]A"}""") : (503, "{}");
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "42" };
        await store.PrepareQueueAsync([song]);
        Assert.False((await store.AdjustLyricOffsetAsync(-500)).Ok);
        Assert.Equal(-500, store.CurrentLyrics?.OffsetMs);
        _reply = _ => (200, """{"offset_ms":0}""");
        Assert.True((await store.AdjustLyricOffsetAsync(500)).Ok);
        Assert.Equal(0, store.CurrentLyrics?.OffsetMs);
    }

    [Fact]
    public async Task OffsetSaveStoresOnlyUserAdjustment()
    {
        _reply = path => path.EndsWith("/lyrics")
            ? (200, """{"lyrics":"[offset:+500]\n[00:02.000]第一句\n[00:05.000]第二句","offset_ms":0}""")
            : (200, """{"offset_ms":500}""");
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "42" };
        await store.PrepareQueueAsync([song]);
        Assert.Equal(0, store.CurrentLyrics?.OffsetMs);
        Assert.Equal(1500, store.CurrentLyrics?.Lines[0].StartTime.TotalMilliseconds);
        Assert.True((await store.AdjustLyricOffsetAsync(500)).Ok);
        Assert.Equal(500, store.CurrentLyrics?.OffsetMs);
        Assert.Contains(_bodies, body => body.Contains("\"offset_ms\":500"));
    }

    [Fact]
    public async Task OnlineOffsetIsLocalToSongSourceAndAccount()
    {
        _reply = _ => (200, """{"lyrics":"[00:00.00]A"}""");
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "demo:1" };
        await store.PrepareQueueAsync([song]);
        await store.AdjustLyricOffsetAsync(500);
        Assert.Equal(500, store.CurrentLyrics?.OffsetMs);
        await store.PrepareQueueAsync([song]);
        Assert.Equal(500, store.CurrentLyrics?.OffsetMs);
        await store.PrepareQueueAsync([song with { Origin = "other" }]);
        Assert.Equal(0, store.CurrentLyrics?.OffsetMs);
        _repository.PlaybackCache.Bind("demo:other");
        await store.PrepareQueueAsync([song]);
        Assert.Equal(0, store.CurrentLyrics?.OffsetMs);
        Assert.DoesNotContain(_calls, call => call.StartsWith("PUT "));
    }

    [Fact]
    public async Task FailedShelfSearchCanBeRetriedAndReturnAnEmptyPage()
    {
        await Assert.ThrowsAsync<InvalidOperationException>(() => _repository.SearchOnlineShelvesAsync("artist", "A"));
        _reply = _ => (200, """{"items":[],"total":0}""");
        Assert.Empty((await _repository.SearchOnlineShelvesAsync("artist", "A")).Items);
    }

    [Fact]
    public async Task OnlineQueueSkipsLockedRowsAndKeepsTheRequestedSong()
    {
        const string rows = """[{"key":"demo:1","restricted":true},{"key":"demo:2"},{"key":"demo:3","dead":"expired"},{"key":"demo:4"}]""";
        _reply = path => path == "/api/library/online" ? (200, "{\"songs\":" + rows + "}") : (200, "{\"tracks\":[],\"online\":" + rows + "}");
        var tracks = (await _repository.SearchServerAsync("A")).OnlineTracks;
        Assert.True(tracks[0].Restricted);
        Assert.Equal("expired", tracks[2].Dead);
        Assert.NotNull(await _repository.SetFavoriteAsync(tracks[0], true));
        Assert.NotNull(await _repository.SetFavoriteAsync(tracks[2], true));
        Assert.DoesNotContain(_calls, call => call.StartsWith("POST "));
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), _route);
        await store.PlayQueueAsync(tracks, 3);
        Assert.Equal(new[] { "demo:2", "demo:4" }, store.Queue.Select(t => t.Id));
        Assert.Equal("demo:4", store.CurrentTrack?.Id);
        Assert.False((await store.InsertAsync(tracks[0], true)).Ok);
        Assert.False((await store.InsertAsync(tracks[2], false)).Ok);
        Assert.False(await store.PushQueueToTargetAsync(store.ActiveOutputTarget, [tracks[0], tracks[2]]));
        Assert.Equal("demo:4", store.CurrentTrack?.Id);
    }

    [Fact]
    public async Task SearchFailurePreservesLibraryAndIsDistinctFromNoHits()
    {
        var online = (503, """{"message":"error-71"}""");
        _reply = path => path == "/api/library/online" ? online : (200, """{"tracks":[{"id":42,"title":"A"}]}""");
        var failed = await _repository.SearchAsync("A");
        Assert.Equal("42", Assert.Single(failed.LocalTracks).Id);
        Assert.Contains("error-71", failed.OnlineError);
        online = (200, """{"songs":[],"sources":[{"state":"open","detail":"error-72"},{"state":"disabled"}]}""");
        Assert.Contains("error-72", (await _repository.SearchAsync("A")).OnlineError);
        online = (200, """{"songs":[{"key":"demo:2"}],"sources":[{"state":"hit"},{"state":"error","detail":"error-73"}]}""");
        var partial = await _repository.SearchAsync("A");
        Assert.Contains("error-73", partial.OnlineError);
        Assert.Equal("demo:2", Assert.Single(partial.OnlineTracks).Id);
        online = (200, """{"songs":[],"sources":[{"state":"miss"}]}""");
        var empty = await _repository.SearchAsync("A");
        Assert.Empty(empty.OnlineTracks);
        Assert.Null(empty.OnlineError);
    }

    [Fact]
    public async Task PlaylistFailurePreservesServerReasonAndRetryCanLoadAnEmptyList()
    {
        _reply = _ => (404, """{"message":"error-91"}""");
        var error = await Assert.ThrowsAsync<InvalidOperationException>(() => _repository.GetPlaylistDetailAsync("a"));
        Assert.Contains("error-91", error.Message);
        _reply = _ => (200, """{"entries":[]}""");
        Assert.Empty((await _repository.GetPlaylistDetailAsync("a")).Tracks);
    }

    [Fact]
    public async Task InvalidatingPlaylistCacheMakesRetryReadNewMembership()
    {
        _reply = _ => (200, """{"playlists":[]}""");
        Assert.Null(await _repository.GetPlaylistAsync("local:1"));
        _reply = _ => (200, """{"playlists":[{"id":"local:1","track_count":2}]}""");
        _repository.NotifyPlaylistsChanged();
        Assert.Equal(2, (await _repository.GetPlaylistAsync("local:1"))?.TrackCount);
    }

    [Fact]
    public async Task PlaylistWriteDoesNotSubmitWhenAutoAcquireWasTurnedOff()
    {
        using var client = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "demo:1" };
        var server = new PlaylistItem("server~1", "A", "", null, 0, [], SourceKind: "server", CanManage: false);
        _reply = _ => (200, """{"status":{"ready":true},"settings":{"auto_playlist":true}}""");
        var enabled = await PlaylistTargets.ForAsync(_repository, [song]);
        Assert.True(enabled.CanAdd(server));
        _reply = _ => (200, """{"status":{"ready":true},"settings":{"auto_playlist":false}}""");
        var current = await PlaylistTargets.ForAsync(_repository, [song]);
        Assert.False((await current.AddAsync(client, song, server)).Ok);
        Assert.False((await current.AddAsync(client, song, server with { IsReadOnly = true })).Ok);
        Assert.DoesNotContain(_calls, call => call.StartsWith("POST "));
        client.HomeControlAllowed = false;
        _reply = _ => (200, """{"changed":true}""");
        Assert.True((await current.AddAsync(client, song, server with { SourceKind = "local", Id = "local:1" })).Ok);
        Assert.Equal("POST /api/library/playlists/local%3A1/tracks", Assert.Single(_calls, call => call.StartsWith("POST ")));
    }

    [Theory]
    [InlineData("queued")]
    [InlineData("changed")]
    [InlineData("unchanged")]
    public async Task OnlineServerWriteSubmitsOnlyPlayableTracksWhenReady(string status)
    {
        using var client = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "demo:1" };
        var server = new PlaylistItem("server~1", "A", "", null, 0, [], SourceKind: "server", CanManage: false);
        _reply = path => path == "/api/acquire" ? (200, """{"status":{"ready":true},"settings":{"auto_playlist":true}}""") :
            (200, $$"""{"targets":[{"id":"server~1","status":"{{status}}"}]}""");
        var targets = await PlaylistTargets.ForAsync(_repository, [song]);
        Assert.False((await targets.AddAsync(client, song with { Dead = "expired" }, server)).Ok);
        Assert.False((await targets.AddAsync(client, song with { Restricted = true }, server)).Ok);
        Assert.False((await targets.AddAsync(client, song, server with { IsReadOnly = true })).Ok);
        var result = await targets.AddAsync(client, song, server);
        Assert.Equal("POST /api/lists/playlist-writes", Assert.Single(_calls, call => call.StartsWith("POST ")));
        Assert.Equal(TrackFerry.CoreBridge.Native.TfCoreNative.IsAvailable, result.Ok);
        if (result.Ok) Assert.Equal(status == "queued", result.Message.Contains("转存"));

        client.HomeControlAllowed = false;
        _reply = _ => status switch
        {
            "queued" => (202, """{"changed":false,"queued":true}"""),
            "changed" => (200, """{"changed":true}"""),
            _ => (200, """{"changed":false}""")
        };
        var single = await targets.AddAsync(client, song, server);
        Assert.True(single.Ok);
        Assert.Equal(status == "queued", single.Message.Contains("转存"));
        Assert.Equal(status == "unchanged", single.Message.Contains("已有"));
    }

    [Theory]
    [InlineData(true, true, 200, true)]
    [InlineData(true, false, 200, false)]
    [InlineData(false, true, 200, false)]
    [InlineData(true, true, 403, false)]
    public async Task PlaylistTargetsRespectAutoAcquireAndReadOnlyButDoNotRequireManagement(bool ready, bool auto, int status, bool server)
    {
        _reply = _ => (status, System.Text.Json.JsonSerializer.Serialize(new { status = new { ready }, settings = new { auto_playlist = auto } }));
        var library = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "42", SourceTag = "曲库" };
        var online = library with { Id = "demo:1", IsCachedOffline = true };
        var local = new PlaylistItem("local:1", "A", "", null, 0, [], CanManage: false);
        var remote = local with { Id = "server~1", SourceKind = "server" };
        var targets = await PlaylistTargets.ForAsync(_repository, [library, online]);
        Assert.True(targets.CanAdd(local));
        Assert.False(targets.CanAdd(local with { IsReadOnly = true }));
        Assert.Equal(server, targets.CanAdd(remote));
        Assert.Equal(server, targets.CanCreateAt("server"));
        Assert.True(targets.CanCreateAt("local"));
        Assert.True((await PlaylistTargets.ForAsync(_repository, [library])).CanAdd(remote));
        _repository.HomeControlAllowed = false;
        Assert.False((await PlaylistTargets.ForAsync(_repository, [online])).CanAdd(remote));
        Assert.False((await PlaylistTargets.ForAsync(_repository, [online with { Restricted = true }])).CanAdd(local));
        Assert.Equal("GET /api/acquire", Assert.Single(_calls));
    }
}
