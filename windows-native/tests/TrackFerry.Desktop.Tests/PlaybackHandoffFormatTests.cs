using System.Text.Json;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    [Theory]
    [InlineData(null, "ape")]
    [InlineData("wv", "wv")]
    public async Task TvHandoffUsesPublishedFormatOrTheLocalLibrary(string? published, string expected)
    {
        var song = new { id = 202, title = "帆", artist = "林", duration_ms = 180000, format = published };
        using var api = new SettingsSafetyTests.LocalApi(path => path.EndsWith("/snapshot")
            ? (200, JsonSerializer.Serialize(new
            {
                playback = new { phase = "playing", revision = "r", entry = "e", index = 1, count = 3,
                    current = new { id = 202 }, position_ms = 23000, duration_ms = 180000 },
                items = new object[] { song, song, new { id = 303, title = "山" } }
            })) : (200, "{}"));
        using var s = new Scene(api: api.Client);
        s.Audio.HasLocalDecoder = true;
        s.Http.JsonReplies["/api/client/v1/library/sync"] = """
            {"version":1,"full_sync":true,"has_more":false,"tracks":[
               {"id":202,"title":"帆","artist":"林","format":"ape"},
               {"id":303,"title":"山","format":"aiff"}]}
            """;
        Assert.True(await s.Repo.SyncLibraryNowAsync());
        var local = s.Store.ActiveOutputTarget;
        await s.Store.SelectOutputTargetAsync(new("tv", "电视", OutputTargetKind.AndroidTv, "", true, false));
        Assert.True(await s.Store.HandoffCurrentToTargetAsync(local), s.Store.StatusBanner);
        Assert.Equal(1, s.Store.CurrentQueueIndex);
        Assert.Equal(23, s.Audio.At);
        Assert.Contains("originals=" + expected, Assert.Single(s.Audio.Opened));
        Assert.Equal(new[] { expected, expected, "aiff" }, s.Store.Queue.Select(t => t.Format.ToLowerInvariant()));
        s.Stable();
        await s.Cache.Pending;
        Assert.Contains("originals=aiff", Assert.Single(s.Http.Requests).Query);
    }
}
