using System.Diagnostics;
using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;
using Xunit;
using Xunit.Abstractions;

namespace TrackFerry.Desktop.Tests;

public sealed partial class WindowsPlaybackRegressionTests
{
    private readonly ITestOutputHelper _output;
    public WindowsPlaybackRegressionTests(ITestOutputHelper output) => _output = output;

    [Fact]
    public async Task OldServerAndMovedSongKeepThePreviousQueue()
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var first = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "7" };
        await store.PrepareQueueAsync([first]);
        _reply = _ => (200, "{}");
        await Assert.ThrowsAsync<FolderQueueLimitException>(() => store.PlayLargeFolderAsync(_repository, "demo", false, "", "8", null, false));
        _reply = path => path.EndsWith("/ping") ? (200, """{"capabilities":{"play_sessions":true}}""") : (409, """{"error":"track_moved"}""");
        await Assert.ThrowsAsync<InvalidDataException>(() => store.PlayLargeFolderAsync(_repository, "demo", false, "", "8", null, false));
        Assert.Equal("7", store.CurrentTrack?.Id);
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task RestartDiscardsTheExplicitResumeAndOrderedFolderOverridesShuffle(bool restart)
    {
        var resume = new FolderResumeInfo("", "29", "虚构", 9123, 8, true);
        _reply = path => path.EndsWith("/ping") ? (200, """{"capabilities":{"play_sessions":true}}""") :
            (200, JsonSerializer.Serialize(new { id = "test", index = restart ? 0 : 1, total = 2, mode = "order",
                position_ms = restart ? 0 : 9123, window = new[] {
                    new { index = 0, slot = 0, id = 11, playable = true }, new { index = 1, slot = 1, id = 29, playable = true } } }));
        var queue = await _repository.ReadLargeFolderQueueAsync("demo", true, "added", null, resume, restart, "shuffle", default);
        using var doc = JsonDocument.Parse(_bodies.Single(b => b.Contains("folder")));
        var request = doc.RootElement;
        Assert.Equal(restart, request.GetProperty("from_start").GetBoolean());
        Assert.Equal(!restart, request.TryGetProperty("position_ms", out var position));
        Assert.Equal(!restart, request.TryGetProperty("track_id", out var track));
        if (!restart) { Assert.Equal(29, track.GetInt32()); Assert.Equal(9123, position.GetInt32()); }
        Assert.Equal("libfolder:demo:recursive", queue.PlaylistId);
        Assert.Equal(PlaybackMode.Sequential, queue.Mode);
        Assert.Equal(restart ? "11" : "29", queue.TrackId);
        Assert.Equal(restart ? 0 : 9.123, queue.Position);
    }

    [Theory]
    [InlineData("folder")]
    [InlineData("library")]
    public async Task CancelledTvSourceWithdrawsOnlyItsOwnConfirmedLoad(string source)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.SelectOutputTargetAsync(new OutputTarget("paired", "电视", OutputTargetKind.AndroidTv, "", true, false));
        var sent = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        using var release = new ManualResetEventSlim();
        using var cancel = new CancellationTokenSource();
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "7" };
        _reply = path =>
        {
            if (!path.EndsWith("/commands")) return (404, "{}");
            if (sent.TrySetResult()) release.Wait(TimeSpan.FromSeconds(8));
            return (200, """{"confirmed":true,"command":{"id":"first"}}""");
        };
        Task push = source == "folder"
            ? store.PlayLargeFolderAsync(_repository, "demo", true, "title", null, null, false, cancel.Token)
            : store.PlayLibraryAsync(_repository, cancel.Token, start: song, onlineCatalog: true);
        try
        {
            await sent.Task.WaitAsync(TimeSpan.FromSeconds(5));
            cancel.Cancel();
            _repository.ConfigureServer(new ServerEndpointConfig("other", "Other", "http://127.0.0.1:1", "", ""));
        }
        finally { release.Set(); }
        await push;
        using var command = JsonDocument.Parse(_bodies.First());
        Assert.Equal(source, command.RootElement.GetProperty("source").GetString());
        using var undo = JsonDocument.Parse(Assert.Single(_bodies.Skip(1)));
        Assert.Equal("pause", undo.RootElement.GetProperty("action").GetString());
        Assert.Equal("first", undo.RootElement.GetProperty("load_id").GetString());
    }

    [Fact]
    public async Task TvTakesTheFolderSourceAndAnUnconfirmedTransferLeavesLocalPlaybackRunning()
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var tv = new OutputTarget("paired", "电视", OutputTargetKind.AndroidTv, "", true, false);
        var local = store.ActiveOutputTarget;
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0];
        var songs = Enumerable.Range(1, 170000).Select(id => song with { Id = id.ToString() }).ToList();
        bool confirm = false;
        _reply = path => path switch
        {
            "/api/client/v1/outputs/paired/commands" => (200, JsonSerializer.Serialize(new { confirmed = confirm })),
            _ => (200, "{}")
        };
        await store.PlayQueueAsync(songs, 84999, startPosition: TimeSpan.FromSeconds(7.2));
        Assert.True(store.IsPlaying);
        Assert.Null(store.HandoffRefusal(tv));
        Assert.False(await store.HandoffCurrentToTargetAsync(tv));
        Assert.Equal(local, store.ActiveOutputTarget);
        Assert.True(store.IsPlaying);
        Assert.Equal("85000", store.CurrentTrack?.Id);
        Assert.Contains("POST /api/client/v1/outputs/paired/commands", _calls);
        confirm = true;
        Assert.True(await store.HandoffCurrentToTargetAsync(tv));
        Assert.Equal(tv, store.ActiveOutputTarget);
        _bodies.Clear();
        await store.PlayLargeFolderAsync(_repository, "demo", true, "title", null, null, false);
        Assert.DoesNotContain(_calls, path => path.Contains("play-sessions"));
        using var command = JsonDocument.Parse(_bodies.Single(b => b.Contains("wait_for_confirmation")));
        Assert.Equal("folder", command.RootElement.GetProperty("source").GetString());
        Assert.Equal("demo", command.RootElement.GetProperty("source_id").GetString());
        Assert.Equal("recursive", command.RootElement.GetProperty("only").GetString());
        Assert.Equal("title", command.RootElement.GetProperty("order").GetString());
        Assert.False(command.RootElement.TryGetProperty("position_ms", out _));
    }

    [Fact]
    public async Task TvOnlineMetadataFitsTheBoundedRequestEvenForLongChineseTitles()
    {
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with {
            Id = "online:demo:9876543210123456789", Title = new string('山', 133), ArtistName = new string('水', 133) };
        _reply = _ => (200, """{"confirmed":true}""");
        Assert.True(await _repository.HandoffToRemoteAsync(OutputTargetKind.AndroidTv, "tv",
            Enumerable.Repeat(song, 20001).ToArray(), 12345, TimeSpan.Zero));
        var raw = _bodies.Single();
        Assert.InRange(System.Text.Encoding.UTF8.GetByteCount(raw), 1, (2 << 20) + ListRules.MaxQueue * 1536);
        using var command = JsonDocument.Parse(raw);
        Assert.Equal(song.Title, command.RootElement.GetProperty("items")[0].GetProperty("title").GetString());
    }

    [Fact]
    public async Task TvShuffleDrawsFromTheEntireQueueAndPreservesTheSelectedOnlineSong()
    {
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0];
        var rows = Enumerable.Range(1, 170000).Select(i => song with { Id = $"online:demo:{i}", Title = $"远山{i}" }).ToArray();
        _reply = path => path.EndsWith("/commands") ? (200, """{"confirmed":true}""") : (500, "{}");
        Assert.True(await _repository.HandoffToRemoteAsync(OutputTargetKind.AndroidTv, "tv", rows, 84999, TimeSpan.Zero, "shuffle"));
        using var command = JsonDocument.Parse(_bodies.Single());
        var root = command.RootElement;
        var items = root.GetProperty("items");
        Assert.Equal(0, root.GetProperty("index").GetInt32());
        Assert.Equal(20000, items.GetArrayLength());
        Assert.Equal("远山85000", items[0].GetProperty("title").GetString());
        var ids = items.EnumerateArray().Select(t => int.Parse(t.GetProperty("online").GetString()!.Split(':')[1])).ToHashSet();
        Assert.Equal(20000, ids.Count);
        Assert.True(ids.Min() < 1000 && ids.Max() > 169000);
    }

    [Theory]
    [InlineData("next")]
    [InlineData("pause")]
    [InlineData("account")]
    [InlineData("cancel")]
    [InlineData("failed")]
    [InlineData("ok")]
    public async Task LateTvConfirmationOnlyKeepsTheLatestPlayback(string action)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var tv = new OutputTarget("paired", "电视", OutputTargetKind.AndroidTv, "", true, false);
        var local = store.ActiveOutputTarget;
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0];
        var songs = Enumerable.Range(1, 20001).Select(id => song with { Id = id.ToString() }).ToList();
        var sent = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        using var gate = new ManualResetEventSlim();
        using var cancel = new CancellationTokenSource();
        _reply = path =>
        {
            if (path.EndsWith("/ping")) return (200, """{"capabilities":{"play_sessions":true}}""");
            if (path.EndsWith("/play-sessions")) return (201, """{"id":"q","total":20001,"index":0}""");
            if (!path.EndsWith("/commands")) return (200, "{}");
            sent.TrySetResult();
            gate.Wait(TimeSpan.FromSeconds(10));
            return (200, action == "failed" ? """{"confirmed":false}""" : """{"confirmed":true,"command":{"id":"load1"}}""");
        };
        await store.PlayQueueAsync(songs);
        Task next = Task.CompletedTask;
        var move = store.HandoffCurrentToTargetAsync(tv, cancel.Token);
        try
        {
            await Task.WhenAny(sent.Task, move).WaitAsync(TimeSpan.FromSeconds(10));
            Assert.True(sent.Task.IsCompleted);
            switch (action)
            {
                case "next": next = store.NextAsync(); break;
                case "pause": await store.TogglePlayPauseAsync(); break;
                case "account":
                    await store.ResetAccountAsync();
                    _repository.ConfigureServer(new ServerEndpointConfig("other", "Other", "http://127.0.0.1:1", "", ""));
                    break;
                case "cancel": cancel.Cancel(); break;
            }
        }
        finally { gate.Set(); }
        await next;
        Assert.Equal(action == "ok", await move);
        var undo = _bodies.Where(b => b.Contains("load_id")).ToList();
        if (action is "ok" or "failed") Assert.Empty(undo);
        else {
            using var pause = JsonDocument.Parse(Assert.Single(undo));
            Assert.Equal("load1", pause.RootElement.GetProperty("load_id").GetString());
            Assert.Equal("pause", pause.RootElement.GetProperty("action").GetString());
        }
        if (action == "ok") Assert.Equal(tv, store.ActiveOutputTarget);
        else if (action != "account")
        {
            Assert.Equal(local, store.ActiveOutputTarget);
            Assert.Equal(action != "pause", store.IsPlaying);
            Assert.Equal(action == "next" ? "2" : "1", store.CurrentTrack?.Id);
        }
    }

    [Fact]
    public async Task LargeFolderAndLibraryKeepTheWholeRoundAcrossPlaybackAndRelay()
    {
        const int count = 170_000;
        const string playlist = "libfolder:demo:recursive";
        int at = 84_999, offset = 0;
        bool shuffle = false;
        int Slot(int index) => shuffle ? (index + 90_000) % count : index;
        string Page(int length)
        {
            var rows = Enumerable.Range(offset, length).Select(index => new { index, slot = Slot(index), round = 0,
                id = Slot(index) + 1, title = $"歌曲{Slot(index) + 1}", duration_ms = 180000, playable = true });
            var body = JsonSerializer.Serialize(new { id = "round", rev = 4, total = count, index = at, at = Slot(at),
                mode = shuffle ? "shuffle" : "order", position_ms = at == 19_999 ? 7200 : 0,
                playlist_id = at == 84_999 ? "libfolder:demo" : playlist, check = "v1", round = 0, window = rows });
            offset += length;
            return body;
        }
        _reply = path =>
        {
            if (path.EndsWith("/ping")) return (200, """{"capabilities":{"play_sessions":true}}""");
            if (path.EndsWith("/play-sessions")) { offset = 0; return (201, Page(0)); }
            if (path.EndsWith("/window")) return (200, Page(500));
            if (path.EndsWith("/handoff")) return (200, """
                {"confirmed":true,"whole":false,"run_id":71,"index":0,"mode":"order","position_ms":7200,
                 "playlist_id":"libfolder:demo:recursive","tracks":[{"id":20000,"title":"歌曲20000","duration_ms":180000}]}
                """);
            if (path.EndsWith("/queue")) return (200, """{"total":170000,"wishes":[],"songs":[]}""");
            if (path.EndsWith("/control")) return (200, """{"phase":"playing"}""");
            if (path.Contains("/download/")) return (200, "fLaC" + new string('a', 4096));
            return (200, "{}");
        };
        using var api = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route, api);
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "85000" };
        foreach (var folder in new[] { false, true })
        {
            var before = GC.GetTotalMemory(true);
            var timer = Stopwatch.StartNew();
            if (folder) await store.PlayLargeFolderAsync(_repository, "demo", false, "title", song.Id, null, false);
            else Assert.True(await store.PlayLibraryAsync(_repository, start: song, hint: at, catalogByName: true, onlineCatalog: true));
            timer.Stop();
            _output.WriteLine($"folder={folder} {timer.ElapsedMilliseconds} ms, retained {GC.GetTotalMemory(true) - before} bytes");
            Assert.Equal(count, store.QueueTotalCount);
            Assert.Equal(song.Id, store.CurrentTrack?.Id);
            Assert.True(store.IsPlaying);
            Assert.Equal(count, offset);
            if (!folder) store.RetainCurrentQueueTrack();
            else Assert.Equal("libfolder:demo", store.ActivePlaylistId);
        }
        using (var doc = JsonDocument.Parse(_bodies.Last(b => b.Contains("folder"))))
        {
            var source = doc.RootElement.GetProperty("source");
            Assert.False(source.GetProperty("recursive").GetBoolean());
            Assert.Equal("title", source.GetProperty("sort").GetString());
            Assert.Equal(85000, doc.RootElement.GetProperty("track_id").GetInt32());
        }
        shuffle = true;
        at = 0;
        store.PlaybackMode = PlaybackMode.Shuffle;
        await store.PlayLargeFolderAsync(_repository, "demo", true, "", null, null, false);
        Assert.Equal("90001", store.CurrentTrack?.Id);
        Assert.Equal("90002", store.PeekUpcoming(1).Single().Track.Id);
        Assert.Equal(0, store.CaptureSessionSnapshot()!.OriginalRanks![80000]);
        shuffle = false;
        at = 19_999;
        await store.PlayLargeFolderAsync(_repository, "demo", true, "", null, null, false);
        using (var doc = JsonDocument.Parse(_bodies.Last(b => b.Contains("folder"))))
        {
            Assert.False(doc.RootElement.TryGetProperty("position_ms", out _));
            Assert.True(doc.RootElement.GetProperty("source").GetProperty("recursive").GetBoolean());
        }
        Assert.Equal(PlaybackMode.Sequential, store.PlaybackMode);
        Assert.Equal(7.2, store.PositionSeconds);
        var saved = store.CaptureSessionSnapshot()!;
        Assert.Equal(playlist, saved.PlaylistId);
        var local = store.ActiveOutputTarget;
        var speaker = new OutputTarget("desk", "测试音箱", OutputTargetKind.XiaoAiSpeaker, "", true, false);
        Assert.True(await store.HandoffCurrentToTargetAsync(speaker));
        using (var doc = JsonDocument.Parse(_bodies.Last(b => b.Contains("dealt"))))
        {
            var items = doc.RootElement.GetProperty("source").GetProperty("songs");
            Assert.Equal(count, items.GetArrayLength());
            Assert.Equal(20000, items[19999].GetProperty("id").GetInt32());
            Assert.Equal(count, items[count - 1].GetProperty("id").GetInt32());
        }
        await store.RefreshActiveRemoteSnapshotAsync();
        Assert.True(await store.HandoffCurrentToTargetAsync(local), store.StatusBanner);
        Assert.Equal(count, store.QueueTotalCount);
        Assert.Equal("20000", store.CurrentTrack?.Id);
        Assert.Equal(playlist, store.ActivePlaylistId);
        using var nextAudio = new SynthFallbackAudioEngine();
        using var reopened = new PlaybackStore(nextAudio, _repository, _route);
        var file = Path.Combine(_root.FullName, "queue.json");
        await using (var stream = File.Create(file)) await JsonSerializer.SerializeAsync(stream, saved);
        await using (var stream = File.OpenRead(file)) await reopened.RestoreAfterUpdateAsync((await JsonSerializer.DeserializeAsync<PlaybackUpdateState>(stream))!);
        Assert.Equal(7.2, reopened.PositionSeconds);
        Assert.Equal(playlist, reopened.ActivePlaylistId);
        var next = reopened.PeekUpcoming(1).Single().Track;
        _repository.PlaybackCache.Configure(new(PreloadNetwork.Off), () => PreloadConnection.Unmetered);
        await _repository.DownloadSelectionAsync([next]);
        _route.Configure(_route.CurrentConfig!, new(NetworkRouteKind.Disconnected, "", 0, 1, "断开"));
        Assert.True(File.Exists(await _repository.ResolveStreamUriAsync(next, AudioQuality.Original)));
        await reopened.NextAsync(isManual: false);
        Assert.Equal("20001", reopened.CurrentTrack?.Id);
        Assert.True(reopened.IsPlaying);
        reopened.RemoveQueueItem(reopened.CurrentQueueIndex + 1);
        Assert.Equal(count - 1, reopened.QueueTotalCount);
        Assert.Equal("20003", reopened.PeekUpcoming(1).Single().Track.Id);
    }
}
