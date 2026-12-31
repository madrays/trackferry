using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class HttpTrackFerryApiClient
{
    public Task<SpeakerSleepReply> GetSpeakerSleepAsync(string deviceId, CancellationToken ct = default)
        => RequestSpeakerSleepAsync(deviceId, null, null, ct);

    public Task<SpeakerSleepReply> SetSpeakerSleepAsync(string deviceId, int minutes, string expectedRevision, CancellationToken ct = default)
        => minutes is < 0 or > 1440 || string.IsNullOrWhiteSpace(expectedRevision)
            ? Task.FromResult(new SpeakerSleepReply(SpeakerSleepResult.Unconfirmed))
            : RequestSpeakerSleepAsync(deviceId, minutes, expectedRevision, ct);

    private async Task<SpeakerSleepReply> RequestSpeakerSleepAsync(string deviceId, int? minutes, string? expectedRevision, CancellationToken ct)
    {
        var path = $"/api/devices/{Uri.EscapeDataString(deviceId)}/sleep-timer";
        if (!AllowsRequest(path)) return new(SpeakerSleepResult.Forbidden);
        if (string.IsNullOrWhiteSpace(deviceId)) return new(SpeakerSleepResult.NoDevice);
        if (ct.IsCancellationRequested) return new(SpeakerSleepResult.Unconfirmed);
        var url = Url(path);
        try
        {
            var (request, sentToken) = CreateRequest(minutes.HasValue ? HttpMethod.Post : HttpMethod.Get, url);
            using var req = request;
            var uri = req.RequestUri;
            if (minutes.HasValue) req.Content = JsonContent.Create(new { minutes = minutes.Value, expected_revision = expectedRevision });
            else req.Headers.CacheControl = new CacheControlHeaderValue { NoCache = true };
            using var response = await _http.SendAsync(req, ct).ConfigureAwait(false);
            if (Url(path) != url || response.RequestMessage?.RequestUri != uri) return new(SpeakerSleepResult.Unconfirmed);
            CheckTokenRejection(response, sentToken);
            var body = await response.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            CheckMode(response, body);
            if (!AllowsRequest(path) || response.StatusCode is HttpStatusCode.Forbidden or HttpStatusCode.Unauthorized)
                return new(SpeakerSleepResult.Forbidden);
            var reply = ParseSpeakerSleep(response.StatusCode, body, !minutes.HasValue);
            return minutes is { } requested ? reply.CheckWrite(requested, expectedRevision!) : reply;
        }
        catch (Exception error) when (error is HttpRequestException or IOException or OperationCanceledException or InvalidOperationException)
        {
            return new(SpeakerSleepResult.Unconfirmed);
        }
    }

    private static SpeakerSleepReply ParseSpeakerSleep(HttpStatusCode status, string body, bool isRead)
    {
        JsonElement root = default;
        try
        {
            using var json = JsonDocument.Parse(body);
            root = json.RootElement.Clone();
        }
        catch (JsonException) { }
        var code = GetString(root, "error");
        return status switch
        {
            HttpStatusCode.NotFound when code == "no_device" => new(SpeakerSleepResult.NoDevice),
            HttpStatusCode.Conflict when code == "device_off" => new(SpeakerSleepResult.DeviceOff),
            HttpStatusCode.Conflict when code == "revision_conflict" => new(SpeakerSleepResult.Conflict),
            HttpStatusCode.NotFound when isRead && code == "not_found" => new(SpeakerSleepResult.Unsupported),
            HttpStatusCode.OK => ParseSpeakerSleepTimer(root),
            _ => new(SpeakerSleepResult.Unconfirmed)
        };
    }

    private static SpeakerSleepReply ParseSpeakerSleepTimer(JsonElement root)
    {
        SpeakerSleepPhase? phase = GetString(root, "state") switch
        {
            "idle" => SpeakerSleepPhase.Idle,
            "active" => SpeakerSleepPhase.Active,
            "stopping" => SpeakerSleepPhase.Stopping,
            "failed" => SpeakerSleepPhase.Failed,
            _ => null
        };
        var now = GetLong(root, "server_now_ms", -1);
        var deadline = GetLong(root, "deadline_ms", -1);
        var revision = GetString(root, "revision");
        var maxMs = DateTimeOffset.MaxValue.ToUnixTimeMilliseconds();
        if (phase is null || now <= 0 || now > maxMs || deadline > maxMs || string.IsNullOrWhiteSpace(revision) ||
            !ValidStrings(root, "message") ||
            (phase == SpeakerSleepPhase.Idle ? deadline != 0 || revision != "0" : deadline <= 0 || revision == "0"))
            return new(SpeakerSleepResult.Unconfirmed);
        return new(SpeakerSleepResult.Ok, new(phase.Value, now, deadline, revision, GetString(root, "message")));
    }
}
