using System.Text.Json;

namespace TrackFerry.CoreBridge.Models;

public sealed record Diagnosis(string Code, string Reason, string Evidence, string Advice, string Copy,
    string[][] Fields, string? Related, string[]? Timeline, string? Action, string? Button, Diagnosis? Check)
{
    public string DeviceId { get; init; } = "";
    public long RunId { get; init; }
    private static readonly JsonSerializerOptions Options = new(JsonSerializerDefaults.Web);

    internal static Diagnosis? From(JsonElement? item)
    {
        if (item is not { ValueKind: JsonValueKind.Object } root ||
            !root.TryGetProperty("diagnosis", out var data) || data.ValueKind != JsonValueKind.Object) return null;
        var report = Read(data);
        return report with
        {
            DeviceId = root.TryGetProperty("device_id", out var dev) ? dev.GetString() ?? "" : "",
            RunId = root.TryGetProperty("id", out var id) && id.ValueKind == JsonValueKind.Number ? id.GetInt64() : 0
        };
    }

    internal static Diagnosis Read(JsonElement data) => data.Deserialize<Diagnosis>(Options)!;
}
