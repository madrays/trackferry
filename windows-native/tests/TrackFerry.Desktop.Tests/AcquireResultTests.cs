using System.Text.Json;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class SettingsSafetyTests
{
    // 与 web/tests/acquireResult.test.ts 同组响应，连同 HTTP 解析、提示和重试资格一起核对。
    [Theory]
    [InlineData("""{"status":"failed","message":"下载到一半断了"}""", AcquireOutcome.DownloadFailed, AcquireTone.Error)]
    [InlineData("""{"status":"failed","saved_path":"demo.flac"}""", AcquireOutcome.Unindexed, AcquireTone.Attention)]
    [InlineData("""{"status":"failed","track_id":7,"saved_path":"demo.flac"}""", AcquireOutcome.Unsynced, AcquireTone.Attention)]
    [InlineData("""{"status":"failed","track_id":7,"saved_path":"demo.flac","message":"下载失败，文件不完整"}""", AcquireOutcome.DownloadFailed, AcquireTone.Error)]
    [InlineData("""{"status":"failed"}""", AcquireOutcome.Failed, AcquireTone.Error)]
    [InlineData("""{"status":"done","message":"已存好，自动扫描已关闭"}""", AcquireOutcome.Saved, AcquireTone.Success)]
    [InlineData("""{"status":"done","message":"已存进文件夹"}""", AcquireOutcome.Saved, AcquireTone.Success)]
    [InlineData("""{"status":"done","message":"已存好，曲库还没扫到"}""", AcquireOutcome.Unindexed, AcquireTone.Attention)]
    [InlineData("""{"status":"done","track_id":7}""", AcquireOutcome.Indexed, AcquireTone.Success)]
    [InlineData("""{"status":"scanning","saved_path":"demo.flac"}""", AcquireOutcome.Scanning, AcquireTone.Attention)]
    [InlineData("""{"status":"existed"}""", AcquireOutcome.Existed, AcquireTone.Success)]
    [InlineData("""{"status":"done"}""", AcquireOutcome.Saved, AcquireTone.Success)]
    [InlineData("""{"status":"queued","track_id":7,"message":"已入库"}""", AcquireOutcome.Queued, AcquireTone.Neutral)]
    [InlineData("""{"status":"downloading"}""", AcquireOutcome.Downloading, AcquireTone.Attention)]
    [InlineData("""{"status":"tagging"}""", AcquireOutcome.Tagging, AcquireTone.Attention)]
    [InlineData("""{"status":"other"}""", AcquireOutcome.Unknown, AcquireTone.Neutral)]
    [InlineData("""{"state":"failed","error":" 已入库，收藏未同步 ","want_playlists":null}""", AcquireOutcome.Unsynced, AcquireTone.Attention)]
    [InlineData("""{"status":"failed","track_id":null,"saved_path":" ","want_favorites":false}""", AcquireOutcome.Failed, AcquireTone.Error)]
    public async Task AcquireQueueUsesCurrentResultBeforeOldFields(string json, AcquireOutcome outcome, AcquireTone tone)
    {
        using var api = new LocalApi(_ => (200, """{"tasks":[""" + json + "]}"));
        var task = Assert.Single(await api.Client.GetAcquireTasksAsync());
        Assert.Equal(outcome, task.Outcome);
        Assert.Equal(tone, task.Status.Tone);
        Assert.Equal(task.State == "failed", task.CanRetry);
        var message = task.Explanation(retryHere: true);
        Assert.Equal(outcome == AcquireOutcome.Unindexed, message.Contains("扫描范围"));
        Assert.Equal(outcome == AcquireOutcome.Unsynced, message.Contains("写入权限"));
        Assert.Equal(task.CanRetry && tone == AcquireTone.Attention, message.Contains("重试"));
        Assert.Equal(task.CanRetry && outcome == AcquireOutcome.Unindexed, message.Contains("入库后"));
    }

    [Theory]
    [InlineData("已存好，曲库还没扫到，收藏和歌单没同步；点重试再同步", AcquireOutcome.Unindexed)]
    [InlineData("已入库，收藏和歌单有的没同步上；点重试再同步", AcquireOutcome.Unsynced)]
    [InlineData("曲库里已经有了，但收藏和歌单没同步上", AcquireOutcome.Unsynced)]
    public async Task OnlyRequestedTargetsAreNamedInOlderMessages(string message, AcquireOutcome outcome)
    {
        object Row(string[]? fav, string[]? lists) => new { status = "failed", message, want_favorites = fav, want_playlists = lists };
        object[] tasks = [Row(null, null), Row(null, ["demo~list"]), Row(["demo"], null), Row(["demo"], ["demo~list"])];
        using var api = new LocalApi(_ => (200, JsonSerializer.Serialize(new { tasks })));
        var rows = await api.Client.GetAcquireTasksAsync();
        Assert.Equal(4, rows.Count);
        Assert.All(rows, t => Assert.Equal(outcome, t.Outcome));
        var reasons = rows.Select(t => t.Explanation(retryHere: true)).ToArray();
        Assert.All(reasons, reason => Assert.DoesNotContain("点重试再同步", reason));
        Assert.DoesNotContain("收藏", reasons[0]);
        Assert.DoesNotContain("歌单", reasons[0]);
        Assert.Contains("歌单未同步", reasons[1]);
        Assert.DoesNotContain("收藏", reasons[1]);
        Assert.Contains("收藏未同步", reasons[2]);
        Assert.DoesNotContain("歌单", reasons[2]);
        Assert.Contains(outcome == AcquireOutcome.Unsynced ? "收藏和歌单未全部同步" : "收藏和歌单未同步", reasons[3]);
    }

    [Theory]
    [InlineData("已存好，曲库还没扫到，歌单未同步。请先确认转存目录在目标曲库的扫描范围内，再重试", "扫描范围", "写入权限")]
    [InlineData("已入库，收藏未同步。请先核对目标曲库的扫描范围和写入权限，再重试", "写入权限", "扫描范围")]
    public async Task OnlyQueueOffersDirectRetryAndChecksAreNotDuplicated(string message, string check, string unrelated)
    {
        var task = new { id = "demo", status = "failed", track_id = 7, message };
        using var api = new LocalApi(_ => (200, JsonSerializer.Serialize(new { tasks = new[] { task } })));
        var row = Assert.Single(await api.Client.GetAcquireTasksAsync());
        var here = row.Explanation(retryHere: true);
        var submitted = await api.Client.AcquireTrackToLibraryAsync("帆", "林");
        Assert.False(submitted.Ok);
        Assert.DoesNotContain("设置", here);
        Assert.Contains("原任务", submitted.Message);
        foreach (var hint in new[] { here, submitted.Message })
        {
            Assert.DoesNotContain(unrelated, hint);
            Assert.Equal(2, hint.Split(check).Length);
            Assert.Equal(2, hint.Split("重试").Length);
        }
        await api.Client.RetryAcquireTasksAsync(row.Id);
        await api.Client.RetryAcquireTasksAsync();
        var retries = api.Requests.Where(r => r.Path == "/api/acquire/tasks/retry").ToArray();
        Assert.Equal(2, retries.Length);
        Assert.Equal("demo", retries[0].Body.GetProperty("id").GetString());
        Assert.Empty(retries[1].Body.EnumerateObject());
    }

    [Fact]
    public async Task BatchCountsPendingActionsWithoutCallingThemDownloadFailures()
    {
        using var api = new LocalApi(_ => (202, """
            {"tasks":[{"status":"queued"},{"status":"existed"},{"status":"failed","track_id":7},{"state":"failed","saved_path":"demo.flac"}]}
            """));
        TrackItem Song(int id) => new($"demo:{id}", "帆", "", "林", "", "", TimeSpan.Zero,
            "", 0, 0, 0, null, 0, 0, false, false, false, "", "");
        var result = await api.Client.AcquireTracksAsync(Enumerable.Range(1, 4).Select(Song).ToList());
        Assert.False(result.Ok);
        Assert.Contains("待处理 2 首", result.Message);
        Assert.DoesNotContain("失败", result.Message);
    }

    [Fact]
    public async Task MissingMessageStillExplainsWhichTargetNeedsWriteAccess()
    {
        using var api = new LocalApi(_ => (200, """
            {"tasks":[{"status":"failed","track_id":7,"want_playlists":["demo~list"]}]}
            """));
        var task = Assert.Single(await api.Client.GetAcquireTasksAsync());
        var hint = task.Explanation(retryHere: true);
        Assert.Contains("歌单未同步", hint);
        Assert.Contains("写入权限", hint);
        Assert.DoesNotContain("收藏", hint);
    }
}
