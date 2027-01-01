using System.Text.Json;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public class DiagnosisTests
{
    [Fact]
    public void RetainsReportAfterResponseIsDisposed()
    {
        const string raw = """
        {"id":42,"device_id":"test","diagnosis":{"code":"F01","reason":"r","evidence":"a","advice":"b","fields":[["source","FLAC"]],"action":"mp3","button":"do","timeline":["step"],"copy":"safe","check":{"code":"S01"}}}
        """;
        Diagnosis? value;
        using (var doc = JsonDocument.Parse(raw)) value = Diagnosis.From(doc.RootElement);
        Assert.Equal(42, value!.RunId);
        Assert.Equal("test", value.DeviceId);
        Assert.Equal("FLAC", value.Fields[0][1]);
        Assert.Equal("mp3", value.Action);
        Assert.Equal("safe", value.Copy);
        Assert.Equal("S01", value.Check?.Code);
        using var old = JsonDocument.Parse("""{"outcome":"fetched"}""");
        Assert.Null(Diagnosis.From(old.RootElement));
    }

    [Fact]
    public void CastFailureIsNeverAnAcknowledgement()
    {
        Diagnosis? report = null;
        var result = CoreMusicRepository.HandoffReply(false, """{"error":"unconfirmed","diagnosis":{"code":"C01","copy":"safe"}}""", null, d => report = d);
        Assert.False(result.Ok);
        Assert.Equal("C01", report?.Code);
    }
}
