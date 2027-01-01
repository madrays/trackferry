using System.Text.Json;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    [Fact]
    public async Task OnlineProgressUsesTheLocalOutputClockAndStopsOnAcknowledgement()
    {
        using var s = new Scene();
        var reports = new List<JsonElement>();
        s.Http.Intercept = req =>
        {
            if (req.RequestUri?.AbsolutePath != "/api/client/v1/online/progress") return null;
            Assert.Equal(HttpMethod.Put, req.Method);
            Assert.Equal(s.Config.DeviceToken, req.Headers.Authorization?.Parameter);
            reports.Add(JsonSerializer.Deserialize<JsonElement>(req.Content!.ReadAsStringAsync().GetAwaiter().GetResult()));
            return Task.FromResult(new HttpResponseMessage(System.Net.HttpStatusCode.OK)
                { Content = new StringContent(reports.Count == 1 ? """{"done":false}""" : """{"done":true}""") });
        };
        var track = First with { Id = "online:fiction:42", SourceKey = "fiction" };
        await s.Store.PlayQueueAsync([track]);
        s.Audio.NoOutput = true;
        s.Tick(30);
        s.Tick(31);
        Assert.Empty(reports);
        s.Audio.NoOutput = false;
        for (var i = 32; i <= 48; i++) s.Tick(i);
        Assert.Equal(2, reports.Count);
        Assert.Equal("fiction:42", reports[0].GetProperty("online").GetString());
        var play = reports[0].GetProperty("play").GetInt64();
        Assert.True(play > 0);
        Assert.Equal(play, reports[1].GetProperty("play").GetInt64());
        Assert.InRange(reports[0].GetProperty("position_ms").GetInt64(), 32000L, 33000L);
        Assert.Equal(5000L, reports[1].GetProperty("position_ms").GetInt64() - reports[0].GetProperty("position_ms").GetInt64());
        await s.Store.PlayQueueAsync([track]);
        s.Tick(1);
        s.Tick(2);
        Assert.Equal(3, reports.Count);
        Assert.NotEqual(play, reports[^1].GetProperty("play").GetInt64());
    }
}
