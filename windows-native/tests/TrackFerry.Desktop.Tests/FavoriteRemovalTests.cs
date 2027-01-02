using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class WindowsPlaybackRegressionTests
{
    private static async Task<TrackItem> SampleTrackAsync(string id, bool favorite = true, string sourceKey = "library") =>
        (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with
        {
            Id = id,
            Title = "夜航船",
            ArtistName = "林渡",
            AlbumTitle = "旧港",
            IsFavorite = favorite,
            SourceKey = sourceKey,
            SourceTag = sourceKey == "library" ? "曲库" : sourceKey,
        };

    private bool ReadingFavorite => _calls.Last().StartsWith("GET ");

    // 同一首歌的单曲状态和实时收藏页。需要模拟扫库延迟、断页或离线的用例分别提供两份响应。
    private static (int, string) FavoriteRead(string path, TrackItem song, params string[] ids)
    {
        var library = long.TryParse(song.Id, out var id);
        var locations = ids.Select(id => new { id, name = id switch
            { "local" => "TrackFerry 本地", "feiniu" => "飞牛音乐", _ => id } }).ToArray();
        if (path == (library ? $"/api/library/tracks/{id}/favorite" : "/api/library/online/favorite"))
            return (200, JsonSerializer.Serialize(new { favorite = ids.Length > 0, locations }));
        if (path != "/api/client/v1/favorites") return (404, "{}");
        if (ids.Length == 0) return (200, EmptyFavorites);
        var entry = new { track = library ? new { id } : null, key = library ? null : song.Id.Replace("online:", ""), locations };
        return (200, JsonSerializer.Serialize(new { total = 1, entries = new[] { entry } }));
    }

    [Fact]
    public async Task SingleLocationFavoriteRemovesImmediatelyWithPutTarget()
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => ReadingFavorite ? FavoriteRead(path, track, "local") :
            (200, """{"favorite":false,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""");

        var step = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.Completed, step.Kind);
        Assert.False(step.IsFavorite);
        Assert.Null(step.Choices);
        Assert.False(store.CurrentTrack!.IsFavorite);
        Assert.False(store.Queue[0].IsFavorite);
        Assert.False(_repository.IsTrackFavorited(track));

        Assert.Contains(_calls, c => c == "GET /api/library/tracks/42/favorite");
        Assert.Contains(_calls, c => c == "PUT /api/library/tracks/42/favorite");
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE "));
        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.False(sent.RootElement.GetProperty("on").GetBoolean());
        Assert.Equal(["local"], sent.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());
    }

    [Fact]
    public async Task MultiLocationFavoriteRequiresChoiceAndUsesPutToKeepHeart()
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => ReadingFavorite ? FavoriteRead(path, track, "local", "feiniu") :
            (200, """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""");

        var step = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, step.Kind);
        Assert.True(step.IsFavorite);
        Assert.Equal(["local", "feiniu"], step.Choices!.Select(c => c.Id).ToArray());
        Assert.DoesNotContain(_calls, c => c.StartsWith("PUT ") || c.StartsWith("DELETE "));

        var shortcutMessage = await store.ToggleCurrentFavoriteAsync();
        Assert.NotNull(shortcutMessage);
        Assert.Contains("多个位置", shortcutMessage);
        Assert.DoesNotContain(_calls, c => c.StartsWith("PUT ") || c.StartsWith("DELETE "));
        Assert.True(store.CurrentTrack!.IsFavorite);

        var removed = await store.SubmitFavoriteWriteAsync(track, desired: false, targets: ["local"], pickedName: "TrackFerry 本地");
        Assert.Equal(FavoriteStepKind.Completed, removed.Kind);
        Assert.True(removed.IsFavorite);
        Assert.Contains("TrackFerry 本地", removed.Message);
        Assert.DoesNotContain("保留", removed.Message);
        Assert.True(store.CurrentTrack!.IsFavorite);
        Assert.True(store.Queue[0].IsFavorite);
        Assert.True(_repository.IsTrackFavorited(track));

        Assert.Contains(_calls, c => c == "PUT /api/library/tracks/42/favorite");
        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.False(sent.RootElement.GetProperty("on").GetBoolean());
        Assert.Equal(["local"], sent.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());
    }

    [Fact]
    public async Task TargetedOnlineCancelUsesPutEndpointSafeOnV121()
    {
        var track = await SampleTrackAsync("online:kuwo:99", favorite: true, sourceKey: "kuwo");
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => ReadingFavorite ? FavoriteRead(path, track, "local", "feiniu") :
            (200, """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""");

        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);

        var removed = await store.SubmitFavoriteWriteAsync(track, desired: false, targets: ["local"], pickedName: "TrackFerry 本地");
        Assert.Equal(FavoriteStepKind.Completed, removed.Kind);
        Assert.True(removed.IsFavorite);
        Assert.Contains(_calls, c => c == "PUT /api/library/online/favorite");
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE "));
        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.Equal("kuwo:99", sent.RootElement.GetProperty("key").GetString());
        Assert.False(sent.RootElement.GetProperty("on").GetBoolean());
        Assert.False(sent.RootElement.TryGetProperty("title", out _));
        Assert.Equal(["local"], sent.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());
    }

    [Theory]
    [InlineData("online:kuwo:99", false)]
    [InlineData("42", false)]
    [InlineData("online:kuwo:99", true)]
    public async Task MultiLocationPartialFailureRetriesOnlyFailedTargetViaPut(string id, bool remains)
    {
        var track = await SampleTrackAsync(id, sourceKey: id == "42" ? "library" : "kuwo");
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        var puts = 0;
        // 在线歌入库后，全部移除与失败重试都必须锁定同一编号。
        var libraryTrack = track with { Id = "42" };
        _reply = path => _calls.Last() switch
        {
            "GET /api/library/online/favorite" => FavoriteRead(path, track, "local", "feiniu"),
            "GET /api/client/v1/favorites" when id != "42" && puts == 0 =>
                (200, """{"total":1,"entries":[{"ref":"on:kuwo:99","track":{"id":42},"locations":[{"id":"local"},{"id":"feiniu"}]}]}"""),
            _ when ReadingFavorite => FavoriteRead(path, libraryTrack, puts == 0 ? ["local", "feiniu"] : ["feiniu"]),
            "PUT /api/library/tracks/42/favorite" when ++puts == 1 =>
                (200, """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"},{"id":"feiniu","name":"飞牛音乐","status":"failed","message":"连不上飞牛"}]}"""),
            "PUT /api/library/tracks/42/favorite" =>
                (200, JsonSerializer.Serialize(new { favorite = remains, targets = new[] { new { id = "feiniu", status = "changed" } } })),
            _ => (404, "{}")
        };

        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);

        var partial = await store.SubmitFavoriteWriteAsync(track, desired: false, targets: null, previous: ask);
        Assert.Equal(FavoriteStepKind.NeedsRetry, partial.Kind);
        Assert.True(partial.IsFavorite);
        Assert.Equal(["feiniu"], partial.Outcome!.FailedIds);
        using (var firstBody = JsonDocument.Parse(_bodies.Last()))
        {
            Assert.False(firstBody.RootElement.TryGetProperty("key", out _));
            Assert.False(firstBody.RootElement.GetProperty("on").GetBoolean());
            Assert.False(firstBody.RootElement.TryGetProperty("targets", out _));
        }

        var retried = await store.SubmitFavoriteWriteAsync(
            track, desired: false, targets: partial.Outcome.FailedIds, previous: partial);
        Assert.Equal(remains ? FavoriteStepKind.Failed : FavoriteStepKind.Completed, retried.Kind);
        Assert.Equal(remains, retried.IsFavorite);
        Assert.Equal(remains, store.CurrentTrack!.IsFavorite);
        Assert.Equal(2, puts);
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE "));
        using (var retryBody = JsonDocument.Parse(_bodies.Last()))
        {
            Assert.False(retryBody.RootElement.TryGetProperty("key", out _));
            Assert.False(retryBody.RootElement.GetProperty("on").GetBoolean());
            Assert.Equal(["feiniu"], retryBody.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());
        }
    }

    [Fact]
    public async Task SingleLocationFailureRetryPreservesPickedNameAndKeepsHeart()
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        var puts = 0;
        _reply = path =>
        {
            if (ReadingFavorite) return FavoriteRead(path, track, "feiniu");
            if (path == "/api/library/tracks/42/favorite")
            {
                puts++;
                return puts == 1
                    ? (200, """{"favorite":true,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"failed","message":"飞牛离线"}]}""")
                    : (200, """{"favorite":true,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"changed"}]}""");
            }
            return (404, "{}");
        };

        var first = await store.SubmitFavoriteWriteAsync(track, desired: false, targets: ["feiniu"], pickedName: "飞牛音乐");
        Assert.Equal(FavoriteStepKind.NeedsRetry, first.Kind);
        Assert.Equal("飞牛音乐", first.PickedName);
        Assert.Equal("飞牛离线", first.Outcome!.Targets[0].FailureDetail);

        var retried = await store.SubmitFavoriteWriteAsync(
            track, desired: false, targets: first.Outcome.FailedIds, pickedName: first.PickedName, previous: first);
        Assert.Equal(FavoriteStepKind.Completed, retried.Kind);
        Assert.True(retried.IsFavorite);
        Assert.Contains("飞牛音乐", retried.Message);
        Assert.DoesNotContain("所有收藏位置", retried.Message);
        Assert.DoesNotContain("保留", retried.Message);
    }

    [Fact]
    public async Task LegacyServerWithoutLocationsRequiresConfirmationBeforeRemovingAll()
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => path switch
        {
            "/api/library/tracks/42/favorite" => (200, """{"favorite":true}"""),
            "/api/client/v1/favorites" when ReadingFavorite => (200, """{"total":1,"tracks":[{"id":42}]}"""),
            "/api/client/v1/favorites" => (200, """{"favorite":false}"""),
            _ => (404, "{}")
        };

        var step = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, step.Kind);
        Assert.True(step.IsFavorite);
        Assert.Empty(step.Choices!);
        Assert.Contains("未提供收藏位置", step.Message);
        Assert.True(store.CurrentTrack!.IsFavorite);
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE ") || c.StartsWith("PUT "));

        var shortcut = await store.ToggleCurrentFavoriteAsync();
        Assert.NotNull(shortcut);
        Assert.Contains("未提供收藏位置", shortcut);
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE ") || c.StartsWith("PUT "));

        var confirmed = await store.SubmitFavoriteWriteAsync(track, desired: false, targets: null);
        Assert.Equal(FavoriteStepKind.Completed, confirmed.Kind);
        Assert.False(confirmed.IsFavorite);
        Assert.False(store.CurrentTrack!.IsFavorite);
        Assert.Contains("所有收藏位置", confirmed.Message);
        Assert.Equal("DELETE /api/client/v1/favorites", _calls.Last());
        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.False(sent.RootElement.TryGetProperty("targets", out _));
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task OnlineRemovalWithoutLibraryIdAllowsLegacyDeleteButProtectsRemoteFavorites(bool hasRemote)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync("online:demo:7", sourceKey: "demo");
        _reply = path => _calls.Last() switch
        {
            _ when hasRemote && ReadingFavorite => FavoriteRead(path, track, "local", "emby"),
            "GET /api/library/online/favorite" => (200, """{"favorite":true}"""),
            "GET /api/client/v1/favorites" => (200, """{"total":1,"tracks":[{"key":"demo:7"}]}"""),
            "DELETE /api/client/v1/favorites" => (200, """{"favorite":false}"""),
            _ => (404, "{}")
        };

        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));

        var result = await store.SubmitFavoriteWriteAsync(track, false, previous: ask);
        Assert.Equal(hasRemote ? FavoriteStepKind.Failed : FavoriteStepKind.Completed, result.Kind);
        Assert.Equal(hasRemote, result.IsFavorite);
        Assert.Equal(hasRemote, _repository.IsTrackFavorited(track));
        if (hasRemote) Assert.All(_calls, call => Assert.StartsWith("GET ", call));
        else
        {
            Assert.Equal("DELETE /api/client/v1/favorites", Assert.Single(_calls, call => !call.StartsWith("GET ")));
            using var sent = JsonDocument.Parse(_bodies.Last());
            Assert.Equal("demo:7", sent.RootElement.GetProperty("online").GetString());
        }
    }

    [Theory]
    [InlineData(404, "404 page not found")]
    [InlineData(500, """{"message":"曲库暂时不可用"}""")]
    [InlineData(404, """{"error":"no_track","message":"曲库里没有这首歌了"}""")]
    public async Task StateReadFailureNeverFallsBackToDeletingAll(int status, string body)
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => path == "/api/library/tracks/42/favorite" ? (status, body) : (200, """{"favorite":false}""");

        var step = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.Failed, step.Kind);
        Assert.True(step.IsFavorite);
        Assert.True(store.CurrentTrack!.IsFavorite);
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE ") || c.StartsWith("PUT "));
    }

    [Fact]
    public async Task TotalStateValidationRejectsContradictoryAddAndAllRemove()
    {
        Assert.False(FavoriteWriteOutcome.Parse("""{"favorite":false}""", desired: false, ["local"]).Confirmed);
        Assert.False(FavoriteWriteOutcome.Parse(
            """{"favorite":false,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"changed"}]}""",
            desired: false, ["local"]).Confirmed);
        Assert.False(FavoriteWriteOutcome.Parse(
            """{"favorite":false,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""",
            desired: true, []).Confirmed);
        Assert.False(FavoriteWriteOutcome.Parse(
            """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""",
            desired: false, []).Confirmed);

        var kept = FavoriteWriteOutcome.Parse(
            """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""",
            desired: false, ["local"]);
        Assert.True(kept.Confirmed);
        Assert.True(kept.IsFavorite);
        Assert.Equal("", kept.Targets[0].FailureDetail);

        var track = await SampleTrackAsync("42", favorite: false);
        _reply = path => ReadingFavorite ? FavoriteRead(path, track) :
            (200, """{"favorite":false,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""");
        var err = await _repository.SetFavoriteAsync(track, true);
        Assert.NotNull(err);
        Assert.Equal("POST /api/client/v1/favorites", _calls.Last());
    }

    [Fact]
    public async Task StaleTrackSyncsFavoriteOnEnqueueAndEmptyHeartNeverDeletes()
    {
        var staleTrack = await SampleTrackAsync("42", favorite: false);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);

        var saved = false;
        _reply = path =>
        {
            if (ReadingFavorite) return FavoriteRead(path, staleTrack, saved ? ["local"] : []);
            saved = true;
            return (200, """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}""");
        };
        var added = await store.ToggleTrackFavoriteAsync(staleTrack);
        Assert.Equal(FavoriteStepKind.Completed, added.Kind);
        Assert.True(_repository.IsTrackFavorited(staleTrack));

        // 列表里仍拿着旧的未收藏对象去入队播放，播放页和队列必须同步成已收藏。
        await store.PrepareQueueAsync([staleTrack]);
        Assert.True(store.CurrentTrack!.IsFavorite);
        Assert.True(store.Queue[0].IsFavorite);

        store.EnqueueEnd(staleTrack);
        Assert.True(store.Queue[^1].IsFavorite);

        // 即使某处按钮仍画着空心，点击空心只能发添加，绝不能发取消。
        _calls.Clear();
        var clickedEmpty = await store.ToggleTrackFavoriteAsync(staleTrack with { IsFavorite = false });
        Assert.Equal(FavoriteStepKind.Completed, clickedEmpty.Kind);
        Assert.Contains(_calls, c => c == "POST /api/client/v1/favorites");
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE ") || c.StartsWith("PUT "));
    }

    [Fact]
    public async Task RemoteFavoriteBeforeScanSyncReverifiesLiveListInsteadOfLying()
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        // 1. 远端刚收藏、尚未扫盘入库（对应 policy_test.go:427）：列表里有 emby，但状态查询返回空。
        _reply = path => path switch
        {
            "/api/client/v1/favorites" when _calls.Last().StartsWith("GET ") =>
                (200, """{"total":1,"entries":[{"track":{"id":42,"title":"夜航船","artist":"林渡","favorite":true},"locations":[{"id":"emby","name":"Emby"}]}],"unavailable":[]}"""),
            "/api/library/tracks/42/favorite" when _calls.Last().StartsWith("GET ") =>
                (200, """{"favorite":false,"locations":null}"""),
            "/api/library/tracks/42/favorite" =>
                (200, """{"favorite":false,"targets":[{"id":"emby","name":"Emby","status":"changed"}]}"""),
            _ => (404, "{}")
        };

        var listed = await _repository.GetFavoriteTracksAsync();
        Assert.Single(listed);
        var step = await store.ToggleTrackFavoriteAsync(listed[0]);
        Assert.Equal(FavoriteStepKind.Completed, step.Kind);
        Assert.False(step.IsFavorite);
        Assert.Contains(_calls, c => c == "PUT /api/library/tracks/42/favorite");
        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.Equal(["emby"], sent.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());

        // 2. 冲突复核时收藏列表不可用：不能谎报已取消收藏，红心回滚。
        _calls.Clear();
        var second = await SampleTrackAsync("43", favorite: true);
        await store.PrepareQueueAsync([second]);
        _reply = path => path switch
        {
            "/api/library/tracks/43/favorite" => (200, """{"favorite":false,"locations":null}"""),
            "/api/client/v1/favorites" => (502, """{"message":"远端暂不可用"}"""),
            _ => (404, "{}")
        };
        var failedVerify = await store.ToggleTrackFavoriteAsync(second);
        Assert.Equal(FavoriteStepKind.Failed, failedVerify.Kind);
        Assert.True(store.CurrentTrack!.IsFavorite);
    }

    private const string BothLocations = """{"total":1,"entries":[{"track":{"id":42},"locations":[{"id":"local"},{"id":"emby"}]}]}""";
    private const string LocalOnly = """{"favorite":true,"locations":[{"id":"local"}]}""";
    private const string EmptyFavorites = """{"total":0,"entries":[]}""";
    private const string OfflineFavorites = """{"total":1,"entries":[{"track":{"id":42},"locations":[{"id":"local"},{"id":"emby"}]}],"unavailable":[{"id":"feiniu"}]}""";

    [Theory]
    [InlineData(false, FavoriteStepKind.NeedsRetry)]
    [InlineData(true, FavoriteStepKind.Queued)]
    public async Task FailedOrQueuedAddCannotReviveAFavoriteRemovedElsewhere(bool online, FavoriteStepKind expected)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync(online ? "online:demo:7" : "42", false, online ? "demo" : "library");
        _reply = path => FavoriteRead(path, track, "local");
        Assert.Single(await _repository.GetFavoriteTracksAsync());
        _reply = _ => (200, EmptyFavorites);
        Assert.Empty(await _repository.GetFavoriteTracksAsync());
        await store.PrepareQueueAsync([track]);
        Assert.False(store.CurrentTrack!.IsFavorite);

        _calls.Clear();
        _reply = path => !ReadingFavorite
            ? (200, online ? """{"favorite":false,"targets":[{"id":"emby","status":"queued"}]}"""
                          : """{"favorite":false,"targets":[{"id":"local","status":"failed"}]}""")
            : _calls.Any(c => c.StartsWith("POST ")) ? (200, OfflineFavorites) : FavoriteRead(path, track);

        var result = await store.ToggleTrackFavoriteAsync(store.CurrentTrack);
        Assert.Equal(expected, result.Kind);
        Assert.False(result.IsFavorite);
        Assert.False(store.CurrentTrack.IsFavorite);
        Assert.False(store.Queue.Single().IsFavorite);
        Assert.False(_repository.IsTrackFavorited(track));
        Assert.Equal("POST /api/client/v1/favorites", _calls.Last());
    }

    [Fact]
    public async Task UnavailablePageAfterLocalFavoriteCannotTriggerSingleLocationRemoval()
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        _reply = _ => (200, """{"total":1,"entries":[{"track":{"id":42},"locations":[{"id":"local"}]}]}""");
        Assert.Single(await _repository.GetFavoriteTracksAsync());
        _reply = path => path.EndsWith("/favorites") ? (200, OfflineFavorites)
            : ReadingFavorite ? (200, LocalOnly)
            : (200, """{"favorite":false,"targets":[{"id":"local","status":"changed"}]}""");
        var track = Assert.Single((await _repository.GetFavoritePageAsync(0, 200)).Tracks);
        await store.PrepareQueueAsync([track]);
        _calls.Clear();
        var result = await store.ToggleTrackFavoriteAsync(track);
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));
        Assert.Equal(FavoriteStepKind.Failed, result.Kind);
        Assert.True(store.CurrentTrack!.IsFavorite);

        _reply = path => (200, path.EndsWith("/favorite") ? LocalOnly : BothLocations);
        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);
        Assert.Equal(["local", "emby"], ask.Choices!.Select(l => l.Id));
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task LastPageUnavailableBlocksAddingAndConfirmingRemoval(bool add)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync("42", !add);
        await store.PrepareQueueAsync([track]);
        var page = 0;
        _reply = path => path.EndsWith("/favorite") ? FavoriteRead(path, track, add ? [] : ["local", "emby"])
            : (200, ++page == 1 ? """{"total":2,"entries":[{"track":{"id":42},"locations":[{"id":"local"}]}]}"""
                                : """{"total":2,"entries":[{"track":{"id":43},"locations":[{"id":"local"}]}],"unavailable":[{"id":"emby"}]}""");
        var result = add ? await store.ToggleTrackFavoriteAsync(track) : await store.SubmitFavoriteWriteAsync(track, false);
        Assert.Equal(FavoriteStepKind.Failed, result.Kind);
        Assert.Equal(!add, store.CurrentTrack!.IsFavorite);
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));
    }

    private const string ConvertedFavorite = """{"total":1,"entries":[{"ref":"on:demo:7","track":{"id":42},"locations":[{"id":"local"},{"id":"emby"}]}]}""";

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task ConvertedOnlineRemovalStaysOnTheVerifiedRecordingWhenTheOnlineKeyDisappears(bool rejected)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync("online:demo:7", sourceKey: "demo");
        await store.PrepareQueueAsync([track]);
        _reply = path => (200, path.EndsWith("/favorite") ? LocalOnly : ConvertedFavorite);
        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);

        // 另一台设备撤了本地。按歌名和歌手查会选到 43，选择框里确认的是 42。
        var emby = new HashSet<int> { 42, 43 };
        _calls.Clear();
        _reply = path =>
        {
            if (path.EndsWith("/favorites"))
                return (200, JsonSerializer.Serialize(new { total = emby.Count, entries = emby.Select(id => new
                {
                    track = new { id, title = track.Title, artist = track.ArtistName, duration_ms = id == 42 ? 180000 : 240000 },
                    locations = new[] { new { id = "emby" } }
                }) }));
            if (ReadingFavorite) return (200, """{"favorite":false,"locations":null}""");
            if (path == "/api/library/tracks/42/favorite" && rejected) return (404, """{"message":"歌曲已移除"}""");
            emby.Remove(path == "/api/library/tracks/42/favorite" ? 42 : 43);
            return (200, """{"favorite":false,"targets":[{"id":"emby","status":"changed"}]}""");
        };
        var result = await store.SubmitFavoriteWriteAsync(track, false, ["emby"], "Emby", previous: ask);
        Assert.Contains(43, emby);
        Assert.Equal(rejected, emby.Contains(42));
        Assert.Equal(rejected ? FavoriteStepKind.Failed : FavoriteStepKind.Completed, result.Kind);
        Assert.Equal(rejected, store.CurrentTrack!.IsFavorite);
        Assert.Equal("GET /api/library/tracks/42/favorite", _calls.First());
        Assert.Equal("PUT /api/library/tracks/42/favorite", Assert.Single(_calls, call => !call.StartsWith("GET ")));
        using var body = JsonDocument.Parse(_bodies.Last());
        Assert.False(body.RootElement.GetProperty("on").GetBoolean());
        Assert.False(body.RootElement.TryGetProperty("key", out _));
        Assert.Equal("emby", Assert.Single(body.RootElement.GetProperty("targets").EnumerateArray()).GetString());
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task ConvertedOnlineLocalRemovalChecksUnchangedOnOlderServers(bool stillLocal)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync("online:demo:7", sourceKey: "demo");
        const string local = """{"total":1,"entries":[{"ref":"on:demo:7","track":{"id":42},"locations":[{"id":"local"}]}]}""";
        _reply = path => !ReadingFavorite ? (200, """{"favorite":false,"targets":[{"id":"local","status":"unchanged"}]}""")
            : path.EndsWith("/favorite") ? (200, LocalOnly)
            : (200, stillLocal || !_calls.Any(c => c.StartsWith("PUT ")) ? local : EmptyFavorites);

        var result = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(stillLocal, result.IsFavorite);
        Assert.Equal(stillLocal ? FavoriteStepKind.NeedsRetry : FavoriteStepKind.Completed, result.Kind);
        if (stillLocal) Assert.Equal(["local"], result.Outcome!.FailedIds);
        Assert.Equal("PUT /api/library/tracks/42/favorite", Assert.Single(_calls, call => !call.StartsWith("GET ")));
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task UnknownRecordingCannotRemoveRemoteFavoritesByName(bool all)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync("online:demo:7", sourceKey: "demo");
        _reply = path => FavoriteRead(path, track, "local", "emby");
        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);
        var result = await store.SubmitFavoriteWriteAsync(track, false, all ? null : ["emby"], previous: ask);
        Assert.Equal(FavoriteStepKind.Failed, result.Kind);
        Assert.True(result.IsFavorite);
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));
    }

    [Fact]
    public async Task ConvertedOnlineFavoriteRechecksThePickedLocationBeforeWriting()
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync("online:demo:7", sourceKey: "demo");
        _reply = path => (200, path.EndsWith("/favorite") ? LocalOnly : ConvertedFavorite);
        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);
        Assert.Equal(["local", "emby"], ask.Choices!.Select(l => l.Id));

        // 对话框打开后，另一端已经移除了本地。旧选择不能改到仍保留的曲库。
        _reply = path => FavoriteRead(path, track with { Id = "42" }, "emby");
        var result = await store.SubmitFavoriteWriteAsync(track, false, ["local"], previous: ask);
        Assert.Equal(FavoriteStepKind.Failed, result.Kind);
        Assert.True(result.IsFavorite);
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));
    }

    [Theory]
    [InlineData(false, 42, true)]
    [InlineData(true, 42, true)]
    [InlineData(false, 43, false)]
    public async Task ConvertedOnlineFavoriteKeepsTheMatchingRemoteAfterLocalRemoval(
        bool removedElsewhere, int remoteId, bool remains)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync("online:demo:7", sourceKey: "demo");
        await store.PrepareQueueAsync([track]);
        var local = true;
        _reply = path =>
        {
            if (!ReadingFavorite)
            {
                local = false;
                return (200, """{"favorite":false,"targets":[{"id":"local","status":"changed"}]}""");
            }
            if (path.EndsWith("/favorite")) return (200, local ? LocalOnly : """{"favorite":false,"locations":null}""");
            return (200, local ? ConvertedFavorite
                : $$"""{"total":1,"entries":[{"track":{"id":{{remoteId}},"title":"夜航船"},"locations":[{"id":"emby"}]}]}""");
        };
        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);
        local = !removedElsewhere;
        var result = await store.SubmitFavoriteWriteAsync(track, false, ["local"], "本地", previous: ask);
        Assert.Equal(removedElsewhere ? FavoriteStepKind.Failed : FavoriteStepKind.Completed, result.Kind);
        Assert.Equal(remains, result.IsFavorite);
        Assert.Equal(remains, store.CurrentTrack!.IsFavorite);
        Assert.Equal(remains, store.Queue.Single().IsFavorite);
        Assert.Equal(remains, _repository.IsTrackFavorited(track));
        var writes = _calls.Where(c => !c.StartsWith("GET "));
        if (removedElsewhere) Assert.Empty(writes);
        else Assert.Equal("PUT /api/library/tracks/42/favorite", Assert.Single(writes));
    }

    [Fact]
    public async Task ConvertedOnlineFavoriteRetryFindsTheRemoteByLibraryId()
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync("online:demo:7", sourceKey: "demo");
        var writes = 0;
        _reply = path =>
        {
            if (!ReadingFavorite) return ++writes == 1
                ? (200, """{"favorite":false,"targets":[{"id":"local","status":"changed"},{"id":"emby","status":"failed"}]}""")
                : (200, """{"favorite":false,"targets":[{"id":"emby","status":"changed"}]}""");
            if (path.EndsWith("/favorite")) return (200, writes == 0 ? LocalOnly : """{"favorite":false,"locations":null}""");
            return (200, writes == 0 ? ConvertedFavorite :
                """{"total":1,"entries":[{"track":{"id":42},"locations":[{"id":"emby"}]}]}""");
        };
        var ask = await store.ToggleTrackFavoriteAsync(track);
        var partial = await store.SubmitFavoriteWriteAsync(track, false, previous: ask);
        Assert.Equal(FavoriteStepKind.NeedsRetry, partial.Kind);
        Assert.True(partial.IsFavorite);
        var retry = await store.SubmitFavoriteWriteAsync(track, false, partial.Outcome!.FailedIds, previous: partial);
        Assert.Equal(FavoriteStepKind.Completed, retry.Kind);
        Assert.False(retry.IsFavorite);
        Assert.Equal(2, writes);
        Assert.All(_calls.Where(call => !call.StartsWith("GET ")), call => Assert.Equal("PUT /api/library/tracks/42/favorite", call));
        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.False(sent.RootElement.TryGetProperty("key", out _));
        Assert.Equal("emby", Assert.Single(sent.RootElement.GetProperty("targets").EnumerateArray()).GetString());
    }

    [Fact]
    public async Task DirectWriteCannotTreatIncompleteLocationsAsLegacyConfirmation()
    {
        var track = await SampleTrackAsync("42");
        _reply = path => (200, path.EndsWith("/favorite") ? """{"favorite":true,"locations":null}""" : EmptyFavorites);
        Assert.NotNull(await _repository.SetFavoriteAsync(track, false));
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public async Task APartialListCannotEraseLocationsConfirmedByAnAddOrEarlierList(bool fromAdd)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        if (fromAdd)
        {
            var track = await SampleTrackAsync("42", false);
            _reply = path => ReadingFavorite ? FavoriteRead(path, track) :
                (200, """{"favorite":true,"targets":[{"id":"local","status":"changed"},{"id":"emby","status":"changed"}]}""");
            Assert.True((await store.ToggleTrackFavoriteAsync(track)).IsFavorite);
        }
        else
        {
            _reply = _ => (200, BothLocations);
            await _repository.GetFavoriteTracksAsync();
            var page = 0;
            _reply = _ => (200, ++page == 1 ? """{"total":2,"entries":[{"track":{"id":42},"locations":[{"id":"local"}]}]}""" :
                """{"total":2,"entries":[]}""");
            await Assert.ThrowsAsync<InvalidOperationException>(() => _repository.GetFavoriteTracksAsync());
        }
        _calls.Clear();
        _reply = path => (200, path.EndsWith("/favorite") ? LocalOnly : BothLocations);
        var ask = await store.ToggleTrackFavoriteAsync(await SampleTrackAsync("42"));
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);
        Assert.Equal(["local", "emby"], ask.Choices!.Select(l => l.Id));
    }

    [Theory]
    [InlineData("""{"total":1,"entries":[{"track":{"id":42},"locations":[{"id":"local"}]}],"unavailable":[{"id":"emby"}]}""")]
    [InlineData("""{"total":2,"entries":[{"track":{"id":42},"locations":[{"id":"local"}]}]}""")]
    [InlineData("""{"total":2,"entries":[{"track":{"id":43},"locations":[{"id":"local"}]}]}""")]
    [InlineData("""{"total":1,"entries":[{"track":{"id":42},"locations":[{"id":"local"},{}]}]}""")]
    [InlineData("""{"total":1,"entries":[{"track":{"id":42}}]}""")]
    [InlineData("""{"total":1,"entries":[{"track":{},"locations":[{"id":"emby"}]}]}""")]
    [InlineData("""{"entries":[{"track":{"id":42},"locations":[{"id":"local"}]}]}""")]
    public async Task IncompleteRecheckNeverDeletesOrReplacesKnownLocations(string firstPage)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        _reply = _ => (200, BothLocations);
        var track = Assert.Single(await _repository.GetFavoriteTracksAsync());
        await store.PrepareQueueAsync([track]);
        var pages = 0;
        _reply = path => (200, path.EndsWith("/favorite") ? LocalOnly :
            ++pages == 1 ? firstPage : """{"total":2,"entries":[]}""");
        Assert.Equal(FavoriteStepKind.Failed, (await store.ToggleTrackFavoriteAsync(track)).Kind);
        Assert.True(store.CurrentTrack!.IsFavorite);
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));
        _reply = path => (200, path.EndsWith("/favorite") ? LocalOnly : BothLocations);
        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);
        Assert.Equal(["local", "emby"], ask.Choices!.Select(l => l.Id));
        Assert.All(_calls, call => Assert.StartsWith("GET ", call));
    }

    [Theory]
    [InlineData(200)]
    [InlineData(503)]
    public async Task RemovingOneRechecksUnscannedLocationBeforeClearingHeart(int status)
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        _reply = _ => (200, BothLocations);
        var track = Assert.Single(await _repository.GetFavoriteTracksAsync());
        await store.PrepareQueueAsync([track]);
        _reply = path => (200, path.EndsWith("/favorite") ? LocalOnly : BothLocations);
        Assert.Equal(FavoriteStepKind.NeedsChoice, (await store.ToggleTrackFavoriteAsync(track)).Kind);
        var remote = """{"total":1,"entries":[{"track":{"id":42},"locations":[{"id":"emby"}]}]}""";
        _calls.Clear();
        _reply = path => !ReadingFavorite
            ? (200, """{"favorite":false,"targets":[{"id":"local","status":"changed"}]}""")
            : _calls.Any(c => c.StartsWith("PUT ")) ? (status, remote)
            : (200, path.EndsWith("/favorite") ? LocalOnly : BothLocations);
        var result = await store.SubmitFavoriteWriteAsync(track, false, ["local"], pickedName: "本地");
        Assert.Equal(FavoriteStepKind.Completed, result.Kind);
        Assert.True(result.IsFavorite);
        Assert.True(store.Queue.Single().IsFavorite);
        Assert.True(_repository.IsTrackFavorited(track));
        Assert.Equal(["GET /api/library/tracks/42/favorite", "GET /api/client/v1/favorites",
            "PUT /api/library/tracks/42/favorite", "GET /api/client/v1/favorites"], _calls);
        _reply = path => (200, path.EndsWith("/favorite") ? """{"favorite":false}""" : remote);
        Assert.Equal("emby", Assert.Single((await _repository.GetFavoriteStateAsync(track)).Locations).Id);
    }

    [Fact]
    public async Task QueuedOnlyFavoriteLeavesTheHeartEmpty()
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        var track = await SampleTrackAsync("online:demo:7", false, "demo");
        await store.PrepareQueueAsync([track]);
        _reply = path => ReadingFavorite ? FavoriteRead(path, track) :
            (200, """{"favorite":false,"targets":[{"id":"emby","status":"queued"}]}""");
        var result = await store.ToggleTrackFavoriteAsync(track);
        Assert.True(result.Outcome!.Queued);
        Assert.False(store.CurrentTrack!.IsFavorite);
        Assert.Equal(FavoriteStepKind.Queued, result.Kind);
    }

    [Fact]
    public async Task RefreshingUnchangedRemoteQueueAfterFavoriteKeepsRevision()
    {
        using var api = System.Reflection.DispatchProxy.Create<ITrackFerryApiClient, PlaybackStoreTests.PlaybackStub>();
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route, api);
        await store.SelectOutputTargetAsync(new("speaker", "音箱", OutputTargetKind.XiaoAiSpeaker, "", true, false));
        var revision = store.QueueRevision;
        _reply = path => ReadingFavorite ? FavoriteRead(path, store.CurrentTrack!) :
            (200, """{"favorite":true,"targets":[{"id":"local","status":"changed"}]}""");
        Assert.True((await store.ToggleTrackFavoriteAsync(store.CurrentTrack!)).IsFavorite);
        for (int i = 0; i < 3; i++) await store.RefreshActiveRemoteSnapshotAsync();
        Assert.Equal(revision, store.QueueRevision);
        Assert.All(store.Queue, track => Assert.True(track.IsFavorite));
        var stub = (PlaybackStoreTests.PlaybackStub)api;
        stub.Snapshot = stub.Snapshot! with { CurrentIndex = 1 };
        await store.RefreshActiveRemoteSnapshotAsync();
        Assert.True(store.QueueRevision > revision);
        Assert.Equal(1, store.CurrentQueueIndex);
    }

    [Fact]
    public async Task SwitchingServerOrAccountBlocksStaleFavoriteDelete()
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => FavoriteRead(path, track, "local", "feiniu");

        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);
        Assert.False(string.IsNullOrEmpty(ask.SessionKey));
        _calls.Clear();

        // 1. 同一仓储实例切换服务器：旧会话的提交必须被挡住，绝不向乙服发请求。
        _repository.ConfigureServer(new ServerEndpointConfig("srv-b", "乙服", "http://127.0.0.1:18561", "", "tok-b"));
        var blockedServer = await store.SubmitFavoriteWriteAsync(track, false, ["local"], previous: ask);
        Assert.Equal(FavoriteStepKind.Failed, blockedServer.Kind);
        Assert.Empty(_calls);

        // 2. 同服务器切换账号令牌：会话变化同样拦截。
        var sessionB = _repository.SessionKey;
        _repository.ConfigureServer(new ServerEndpointConfig("srv-b", "乙服", "http://127.0.0.1:18561", "", "tok-b-user2"));
        var blockedAccount = await store.SubmitFavoriteWriteAsync(track, false, ["local"], expectedSession: sessionB);
        Assert.Equal(FavoriteStepKind.Failed, blockedAccount.Kind);
        Assert.Empty(_calls);
    }

    [Fact]
    public async Task RealModeFlipsHeartImmediatelyAndRollsBackOnFailureOrChoice()
    {
        var track = await SampleTrackAsync("42", favorite: false);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        var events = new List<bool>();
        store.FavoriteChanged += (_, e) => { if (e.TrackId == "42") events.Add(e.IsFavorite); };

        var gate = new ManualResetEventSlim(false);
        var entered = new ManualResetEventSlim(false);
        try
        {
            _reply = path =>
            {
                if (!path.Contains("favorite")) return (404, "{}");
                if (ReadingFavorite) return FavoriteRead(path, track);
                entered.Set();
                gate.Wait(TimeSpan.FromSeconds(5));
                return (500, """{"message":"服务器忙"}""");
            };

            var addTask = Task.Run(() => store.ToggleTrackFavoriteAsync(store.CurrentTrack!));
            Assert.True(entered.Wait(TimeSpan.FromSeconds(5)));
            Assert.True(store.CurrentTrack!.IsFavorite);
            Assert.Equal([true], events);

            gate.Set();
            var failed = await addTask;
            Assert.Equal("POST /api/client/v1/favorites", _calls.Last());
            Assert.Equal(FavoriteStepKind.Failed, failed.Kind);
            Assert.False(store.CurrentTrack!.IsFavorite);
            Assert.Equal([true, false], events);

            // 多处收藏取消：先即时熄灭，读到多处后立即回滚点亮并要求选位置。
            var starred = track with { IsFavorite = true };
            _reply = path => FavoriteRead(path, starred, "local", "feiniu");
            await _repository.GetFavoriteTracksAsync();
            await store.PrepareQueueAsync([starred]);
            events.Clear();
            gate.Reset();
            entered.Reset();
            _reply = path =>
            {
                if (!path.Contains("favorite")) return (404, "{}");
                entered.Set();
                gate.Wait(TimeSpan.FromSeconds(5));
                return FavoriteRead(path, track, "local", "feiniu");
            };
            var cancelTask = Task.Run(() => store.ToggleTrackFavoriteAsync(store.CurrentTrack!));
            Assert.True(entered.Wait(TimeSpan.FromSeconds(5)));
            Assert.False(store.CurrentTrack!.IsFavorite);
            gate.Set();
            var choice = await cancelTask;
            Assert.Equal(FavoriteStepKind.NeedsChoice, choice.Kind);
            Assert.True(store.CurrentTrack!.IsFavorite);
            Assert.Equal([false, true], events);
        }
        finally { gate.Set(); }
    }

    [Fact]
    public async Task AddingFavoriteWithPartialFailureKeepsHeartAndRetriesOnlyFailedViaPut()
    {
        var track = await SampleTrackAsync("42", favorite: false);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => ReadingFavorite ? FavoriteRead(path, track, _calls.Any(c => c.StartsWith("POST ")) ? ["local"] : []) : path switch
        {
            "/api/client/v1/favorites" =>
                (200, """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"},{"id":"feiniu","name":"飞牛音乐","status":"failed","message":"飞牛离线"}]}"""),
            "/api/library/tracks/42/favorite" =>
                (200, """{"favorite":true,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"changed"}]}"""),
            _ => (404, "{}")
        };

        var first = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsRetry, first.Kind);
        Assert.True(first.IsFavorite);
        Assert.True(store.CurrentTrack!.IsFavorite);
        Assert.Equal(["feiniu"], first.Outcome!.FailedIds);

        var second = await store.SubmitFavoriteWriteAsync(track, desired: true, targets: first.Outcome.FailedIds, previous: first);
        Assert.Equal(FavoriteStepKind.Completed, second.Kind);
        Assert.True(second.IsFavorite);
        Assert.Contains(_calls, c => c == "PUT /api/library/tracks/42/favorite");
        using var retryBody = JsonDocument.Parse(_bodies.Last());
        Assert.True(retryBody.RootElement.GetProperty("on").GetBoolean());
        Assert.Equal(["feiniu"], retryBody.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());
    }
}
