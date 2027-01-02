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

    [Fact]
    public async Task SingleLocationFavoriteRemovesImmediatelyWithTarget()
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => path switch
        {
            "/api/library/tracks/42/favorite" => (200, """{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"}]}"""),
            "/api/client/v1/favorites" => (200, """{"favorite":false,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}"""),
            _ => (404, "{}")
        };

        var step = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.Completed, step.Kind);
        Assert.False(step.IsFavorite);
        Assert.False(step.LegacyAll);
        Assert.False(store.CurrentTrack!.IsFavorite);
        Assert.False(store.Queue[0].IsFavorite);
        Assert.False(_repository.IsTrackFavorited(track));

        Assert.Contains(_calls, c => c == "GET /api/library/tracks/42/favorite");
        Assert.Contains(_calls, c => c == "DELETE /api/client/v1/favorites");
        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.Equal(42, sent.RootElement.GetProperty("track_id").GetInt64());
        Assert.Equal(["local"], sent.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());
    }

    [Fact]
    public async Task MultiLocationFavoriteRequiresChoiceAndKeepsHeartWhenRemovingOne()
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => path switch
        {
            "/api/library/tracks/42/favorite" => (200, """{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"},{"id":"feiniu","name":"飞牛音乐"}]}"""),
            "/api/client/v1/favorites" => (200, """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"}]}"""),
            _ => (404, "{}")
        };

        // 1. 常规入口发现多处收藏时，不发 DELETE，只返回位置列表供用户选。
        var step = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, step.Kind);
        Assert.True(step.IsFavorite);
        Assert.Equal(["local", "feiniu"], step.Choices!.Select(c => c.Id).ToArray());
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE "));

        // 2. 无法弹选择框的快捷入口（如迷你窗无主窗退路）同样绝不能默认全撤。
        var shortcutMessage = await store.ToggleCurrentFavoriteAsync();
        Assert.NotNull(shortcutMessage);
        Assert.Contains("多个位置", shortcutMessage);
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE "));
        Assert.True(store.CurrentTrack!.IsFavorite);

        // 3. 用户选中只撤「TrackFerry 本地」后，服务端确认别处仍收藏，红心保持点亮。
        var removed = await store.SubmitFavoriteWriteAsync(track, desired: false, targets: ["local"], pickedName: "TrackFerry 本地");
        Assert.Equal(FavoriteStepKind.Completed, removed.Kind);
        Assert.True(removed.IsFavorite);
        Assert.Contains("TrackFerry 本地", removed.Message);
        Assert.Contains("保留", removed.Message);
        Assert.True(store.CurrentTrack!.IsFavorite);
        Assert.True(store.Queue[0].IsFavorite);
        Assert.True(_repository.IsTrackFavorited(track));

        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.Equal(42, sent.RootElement.GetProperty("track_id").GetInt64());
        Assert.Equal(["local"], sent.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());
    }

    [Fact]
    public async Task OnlineMultiLocationPartialFailureRetriesOnlyFailedTarget()
    {
        var track = await SampleTrackAsync("online:kuwo:99", favorite: true, sourceKey: "kuwo");
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        var deleteCount = 0;
        _reply = path =>
        {
            if (path == "/api/library/online/favorite")
                return (200, """{"favorite":true,"locations":[{"id":"local","name":"TrackFerry 本地"},{"id":"feiniu","name":"飞牛音乐"}]}""");
            if (path == "/api/client/v1/favorites")
            {
                deleteCount++;
                return deleteCount == 1
                    ? (200, """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"},{"id":"feiniu","name":"飞牛音乐","status":"failed","message":"连不上飞牛"}]}""")
                    : (200, """{"favorite":false,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"changed"}]}""");
            }
            return (404, "{}");
        };

        var ask = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsChoice, ask.Kind);
        Assert.Contains(_calls, c => c == "GET /api/library/online/favorite");

        // 全撤：首次不传 targets，飞牛失败后保持红心，并给出需要重试的唯一失败项。
        var partial = await store.SubmitFavoriteWriteAsync(track, desired: false, targets: null);
        Assert.Equal(FavoriteStepKind.NeedsRetry, partial.Kind);
        Assert.True(partial.IsFavorite);
        Assert.True(store.CurrentTrack!.IsFavorite);
        Assert.Equal(["feiniu"], partial.Outcome!.FailedIds);
        using (var firstBody = JsonDocument.Parse(_bodies.Last()))
        {
            Assert.Equal("kuwo:99", firstBody.RootElement.GetProperty("online").GetString());
            Assert.False(firstBody.RootElement.TryGetProperty("targets", out _));
        }

        // 重试：仅重发失败的 feiniu，不再重发已成功的 local。
        var retried = await store.SubmitFavoriteWriteAsync(
            track,
            desired: false,
            targets: partial.Outcome.FailedIds,
            previous: partial.Outcome);
        Assert.Equal(FavoriteStepKind.Completed, retried.Kind);
        Assert.False(retried.IsFavorite);
        Assert.False(store.CurrentTrack!.IsFavorite);
        Assert.False(_repository.IsTrackFavorited(track));
        Assert.Equal(["changed", "changed"], retried.Outcome!.Targets.Select(t => t.Status).ToArray());
        using (var retryBody = JsonDocument.Parse(_bodies.Last()))
        {
            Assert.Equal("kuwo:99", retryBody.RootElement.GetProperty("online").GetString());
            Assert.Equal(["feiniu"], retryBody.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());
        }
    }

    [Theory]
    [InlineData(200, """{"favorite":true}""")]
    [InlineData(404, "404 page not found")]
    public async Task LegacyServerWithoutLocationsRemovesAllWithClearWarning(int getStatus, string getBody)
    {
        var track = await SampleTrackAsync("42", favorite: true);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        _reply = path => path switch
        {
            "/api/library/tracks/42/favorite" => (getStatus, getBody),
            "/api/client/v1/favorites" => (200, """{"favorite":false}"""),
            _ => (404, "{}")
        };

        var step = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.Completed, step.Kind);
        Assert.False(step.IsFavorite);
        Assert.True(step.LegacyAll);
        Assert.Contains("未提供收藏位置", step.Message);
        Assert.Contains("全部", step.Message);
        Assert.False(store.CurrentTrack!.IsFavorite);

        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.False(sent.RootElement.TryGetProperty("targets", out _));
    }

    [Theory]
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
        Assert.DoesNotContain(_calls, c => c.StartsWith("DELETE "));
    }

    [Fact]
    public void TargetedWriteRejectsUnconfirmedLegacyReply()
    {
        var unconfirmed = FavoriteWriteOutcome.Parse("""{"favorite":false}""", desired: false, ["local"]);
        Assert.False(unconfirmed.Confirmed);

        var mismatched = FavoriteWriteOutcome.Parse(
            """{"favorite":false,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"changed"}]}""",
            desired: false,
            ["local"]);
        Assert.False(mismatched.Confirmed);
    }

    [Fact]
    public async Task AddingFavoriteWithPartialFailureKeepsHeartAndRetriesOnlyFailed()
    {
        var track = await SampleTrackAsync("42", favorite: false);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, _repository, _route);
        await store.PrepareQueueAsync([track]);

        var postCount = 0;
        _reply = _ =>
        {
            postCount++;
            return postCount == 1
                ? (200, """{"favorite":true,"targets":[{"id":"local","name":"TrackFerry 本地","status":"changed"},{"id":"feiniu","name":"飞牛音乐","status":"failed","message":"飞牛离线"}]}""")
                : (200, """{"favorite":true,"targets":[{"id":"feiniu","name":"飞牛音乐","status":"changed"}]}""");
        };

        var first = await store.ToggleTrackFavoriteAsync(track);
        Assert.Equal(FavoriteStepKind.NeedsRetry, first.Kind);
        Assert.True(first.IsFavorite);
        Assert.True(store.CurrentTrack!.IsFavorite);
        Assert.Equal(["feiniu"], first.Outcome!.FailedIds);

        var second = await store.SubmitFavoriteWriteAsync(track, desired: true, targets: first.Outcome.FailedIds, previous: first.Outcome);
        Assert.Equal(FavoriteStepKind.Completed, second.Kind);
        Assert.True(second.IsFavorite);
        using var retryBody = JsonDocument.Parse(_bodies.Last());
        Assert.Equal(["feiniu"], retryBody.RootElement.GetProperty("targets").EnumerateArray().Select(x => x.GetString()!).ToArray());
    }
}
