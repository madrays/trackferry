using System.Text.Json;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class CoreMusicRepository
{
    private const string Sessions = "/api/client/v1/play-sessions";
    internal long AccountGeneration => Volatile.Read(ref _accountGeneration);
    private long _accountGeneration;

    private async Task<JsonElement> SessionRequestAsync(long account, HttpMethod method, string path, object? body, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        if (account != AccountGeneration || _disposed) throw new OperationCanceledException();
        var (ok, raw) = await SendClientV1Async(method, path, body, ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        if (account != AccountGeneration || _disposed) throw new OperationCanceledException();
        if (!ok) throw new IOException("未能读取完整队列，设备可能已换歌或服务端不支持，请刷新后重试");
        if (method == HttpMethod.Delete) return default;
        using var doc = JsonDocument.Parse(raw);
        return doc.RootElement.Clone();
    }

    private async Task<bool> HasSessionsAsync(long account, CancellationToken ct)
    {
        var ping = await SessionRequestAsync(account, HttpMethod.Get, "/api/client/v1/ping", null, ct).ConfigureAwait(false);
        return ping.TryGetProperty("capabilities", out var caps) && caps.ValueKind == JsonValueKind.Object && GetBool(caps, "play_sessions");
    }

    public sealed record SavedQueue(string Id, string Title, int Count, string Current);

    public async Task<IReadOnlyList<SavedQueue>> SavedQueuesAsync(CancellationToken ct)
    {
        var account = AccountGeneration;
        if (!await HasSessionsAsync(account, ct).ConfigureAwait(false)) return [];
        var result = await SessionRequestAsync(account, HttpMethod.Get, Sessions, null, ct).ConfigureAwait(false);
        return result.GetProperty("sessions").EnumerateArray().Select(s => new SavedQueue(
            s.GetProperty("id").GetString()!, GetStr(s, "list") ?? "播放列表", GetInt(s, "total"),
            s.TryGetProperty("current", out var row) && row.ValueKind == JsonValueKind.Object
                ? GetStr(row, "title") ?? "" : "")).ToArray();
    }

    public Task DeleteSavedQueueAsync(string id, CancellationToken ct) =>
        SessionRequestAsync(AccountGeneration, HttpMethod.Delete, $"{Sessions}/{Uri.EscapeDataString(id)}", null, ct);

    public async Task<PlaybackUpdateState> ReadSavedQueueAsync(string id, CancellationToken ct)
    {
        var account = AccountGeneration;
        var state = await SessionRequestAsync(account, HttpMethod.Post,
            $"{Sessions}/{Uri.EscapeDataString(id)}/restore", new { }, ct).ConfigureAwait(false);
        return await ReadWindowsAsync(account, state, ct).ConfigureAwait(false);
    }

    // 各页必须同一轮、同一顺序和可用性版本。整份就绪之前不动播放器或来源设备。
    private async Task<PlaybackUpdateState> ReadWindowsAsync(long account, JsonElement state, CancellationToken ct)
    {
        var id = state.GetProperty("id").GetString()!;
        var total = GetInt(state, "total");
        int at = GetInt(state, "index", -1);
        var rev = GetLong(state, "rev");
        var check = GetStr(state, "check");
        int round = GetInt(state, "round");
        if (at < 0 || at >= total || GetInt(state, "skipped") > 0)
            throw new InvalidDataException("列表为空或有已失效的歌，已保留原播放");
        var rows = new List<TrackItem>();
        var slots = new HashSet<int>();
        while (rows.Count < total)
        {
            var limit = Math.Min(500, total - rows.Count);
            var page = await SessionRequestAsync(account, HttpMethod.Get,
                $"{Sessions}/{Uri.EscapeDataString(id)}/window?from={rows.Count}&limit={limit}", null, ct).ConfigureAwait(false);
            if (GetStr(page, "id") != id || GetLong(page, "rev") != rev || GetInt(page, "round") != round ||
                GetInt(page, "total") != total || GetStr(page, "check") != check || GetInt(page, "index", -1) != at ||
                !page.TryGetProperty("window", out var window) || window.GetArrayLength() != limit)
                throw new InvalidDataException("列表已更新或读取不完整，请重试");
            foreach (var row in window.EnumerateArray())
            {
                if (GetInt(row, "index", -1) != rows.Count || GetInt(row, "round") != round ||
                    !slots.Add(row.GetProperty("slot").GetInt32()))
                    throw new InvalidDataException("列表位置发生变化，请重试");
                var online = GetStr(row, "online");
                var track = ParseClientTrack(row);
                if (!string.IsNullOrEmpty(online))
                    track = track with { Id = online, SourceKey = GetStr(row, "source") ?? "online",
                        Origin = GetStr(row, "origin") ?? "", SourceTag = GetStr(row, "source") ?? "在线" };
                rows.Add(track with { IsMissing = !GetBool(row, "playable") || track.Id.Length == 0 });
            }
        }
        return new(rows, at, GetStr(state, "playlist_id"), false, rows[at].Id, false,
            GetLong(state, "position_ms") / 1000d, RemoteMode(GetStr(state, "mode")), 0);
    }

    internal static PlaybackMode RemoteMode(string? mode) => mode switch
    {
        "shuffle" => PlaybackMode.Shuffle, "one" => PlaybackMode.RepeatOne,
        "loop" => PlaybackMode.RepeatAll, _ => PlaybackMode.Sequential
    };

    internal static Dictionary<string, object> OutputSource(OutputTarget output, RemotePlaybackSnapshotModel snapshot)
    {
        if (output.Kind == OutputTargetKind.XiaoAiSpeaker && snapshot.RunId > 0)
            return new() { ["output"] = output.Id, ["run_id"] = snapshot.RunId };
        if (output.Kind is OutputTargetKind.AndroidTv or OutputTargetKind.DlnaRenderer &&
            snapshot.Revision is { Length: > 0 } revision && snapshot.Entry is { Length: > 0 } entry)
            return new() { ["output"] = "tv:" + output.Id, ["revision"] = snapshot.Whole ? revision : revision.Split('@')[0], ["entry"] = entry };
        throw new InvalidDataException("设备没有提供完整的播放标识，已保留原播放");
    }

    internal async Task<PlaybackUpdateState> ReceiveQueueAsync(OutputTarget output, RemotePlaybackSnapshotModel snapshot, CancellationToken ct)
    {
        var account = AccountGeneration;
        if (!HomeControlAllowed || !await HasSessionsAsync(account, ct).ConfigureAwait(false))
            throw new InvalidDataException("当前服务端不支持接回超长队列，原设备继续播放");
        var source = OutputSource(output, snapshot);
        source["type"] = "output";
        var state = await SessionRequestAsync(account, HttpMethod.Post, Sessions,
            new { key = Guid.NewGuid().ToString("N"), source, mode = snapshot.Mode ?? "order",
                position_ms = Math.Max(0, snapshot.PositionMs) }, ct).ConfigureAwait(false);
        var result = await ReadWindowsAsync(account, state, ct).ConfigureAwait(false);
        if (!HomeControlAllowed || !result.Tracks[result.Index].CanPlay || result.Tracks.Any(t => !t.CanPlay))
            throw new InvalidDataException("设备列表包含失效的歌曲，原设备继续播放");
        return result;
    }

    private async Task<bool> SendLongQueueAsync(OutputTargetKind kind, string target, IReadOnlyList<TrackItem> queue,
        int index, TimeSpan position, string? mode, string? list, string? playlist, CancellationToken ct)
    {
        var account = AccountGeneration;
        if (kind == OutputTargetKind.AndroidTv || !await HasSessionsAsync(account, ct).ConfigureAwait(false)) return false;
        var songs = queue.Select(t => long.TryParse(t.Id, out var id) && id > 0 ? (object)new { id }
            : new { online = t.Id, title = t.Title, artist = t.ArtistName });
        var state = await SessionRequestAsync(account, HttpMethod.Post, Sessions, new
        {
            key = Guid.NewGuid().ToString("N"), source = new { type = "songs", songs, dealt = true },
            start = index, mode = mode ?? "order", position_ms = (long)position.TotalMilliseconds, list
        }, ct).ConfigureAwait(false);
        if (GetInt(state, "skipped") != 0 || GetInt(state, "total") != queue.Count ||
            GetInt(state, "index", -1) != index || GetStr(state, "id") is not { Length: > 0 } session) return false;
        return await SendRelayAsync(kind, target, new { session }, position, mode, list, playlist, account, ct).ConfigureAwait(false);
    }

    internal async Task<bool> SendRelayAsync(OutputTargetKind kind, string target, object from, TimeSpan position,
        string? mode, string? list, string? playlist, long account, CancellationToken ct)
    {
        if (!HomeControlAllowed || account != AccountGeneration || ct.IsCancellationRequested ||
            kind is not (OutputTargetKind.XiaoAiSpeaker or OutputTargetKind.DlnaRenderer or OutputTargetKind.AndroidTv)) return false;
        var id = Uri.EscapeDataString(target);
        var body = new Dictionary<string, object?>
        {
            ["from"] = from, ["mode"] = mode, ["list"] = list, ["playlist_id"] = playlist,
            ["position_ms"] = Math.Max(0, (long)position.TotalMilliseconds), ["drift"] = false
        };
        if (!string.IsNullOrEmpty(playlist)) body["session_ms"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var path = $"/api/devices/{id}/handoff";
        if (kind is OutputTargetKind.DlnaRenderer or OutputTargetKind.AndroidTv)
        {
            path = $"/api/client/v1/outputs/{id}/commands";
            body["action"] = "load";
            body["wait_for_confirmation"] = true;
        }
        var (ok, raw) = await SendClientV1Async(HttpMethod.Post, path, body, ct, waitForConfirmation: true).ConfigureAwait(false);
        if (!ok || account != AccountGeneration || !HomeControlAllowed || ct.IsCancellationRequested) return false;
        using var response = JsonDocument.Parse(raw);
        return GetBool(response.RootElement, "confirmed");
    }
}
