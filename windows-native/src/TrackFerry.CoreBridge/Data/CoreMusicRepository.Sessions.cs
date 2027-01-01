using System.Text.Json;
using System.Text;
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
        if (!ok)
        {
            if (raw.Length == 0) throw new SessionConnectionException();
            if (method == HttpMethod.Post && path == Sessions && raw.Contains("track_moved", StringComparison.Ordinal))
                throw new InvalidDataException("曲目已移走，请刷新文件夹");
            throw new IOException("未能读取完整队列，设备可能已换歌或服务端不支持，请刷新后重试");
        }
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
        if (GetStr(state, "id") != id) throw new InvalidDataException("返回的存档已变化，请重试");
        return await ReadWindowsAsync(account, state, ct).ConfigureAwait(false);
    }

    // 各页必须同一轮、同一顺序和可用性版本。整份就绪之前不动播放器或来源设备。
    private async Task<PlaybackUpdateState> ReadWindowsAsync(long account, JsonElement state, CancellationToken ct, bool preserveRanks = false)
    {
        if (GetStr(state, "id") is not { Length: > 0 } id) throw new InvalidDataException("没有取得播放会话编号");
        var total = GetInt(state, "total");
        int at = GetInt(state, "index", -1);
        var rev = GetLong(state, "rev");
        var check = GetStr(state, "check");
        int round = GetInt(state, "round");
        if (at < 0 || at >= total || GetInt(state, "skipped") > 0)
            throw new InvalidDataException("列表为空或有已失效的歌，已保留原播放");
        var rows = new List<TrackItem>();
        var slots = new HashSet<int>();
        var ranks = preserveRanks && GetStr(state, "mode") == "shuffle" ? new List<int>(total) : null;
        int expectedSlot = GetInt(state, "at", -1);
        while (rows.Count < total)
        {
            var limit = Math.Min(500, total - rows.Count);
            var page = await SessionRequestAsync(account, HttpMethod.Get,
                $"{Sessions}/{Uri.EscapeDataString(id)}/window?from={rows.Count}&limit={limit}", null, ct).ConfigureAwait(false);
            if (GetStr(page, "id") != id || GetLong(page, "rev") != rev || GetInt(page, "round") != round ||
                GetInt(page, "total") != total || GetStr(page, "check") != check || GetInt(page, "index", -1) != at ||
                !page.TryGetProperty("window", out var window) || window.GetArrayLength() != limit)
                throw new InvalidDataException("列表已更新或读取不完整，请重试");
            var ids = window.EnumerateArray().Select(row => GetLong(row, "id")).Where(number => number > 0)
                .Select(number => number.ToString()).Distinct().ToArray();
            var known = await MirrorTracksByIdAsync(ids, ct).ConfigureAwait(false);
            if (account != AccountGeneration) throw new OperationCanceledException();
            foreach (var row in window.EnumerateArray())
            {
                if (GetInt(row, "index", -1) != rows.Count || GetInt(row, "round") != round ||
                    rows.Count == at && expectedSlot >= 0 && GetInt(row, "slot", -1) != expectedSlot ||
                    !slots.Add(row.GetProperty("slot").GetInt32()))
                    throw new InvalidDataException("列表位置发生变化，请重试");
                var online = GetStr(row, "online");
                var track = ParseClientTrack(row);
                if (!string.IsNullOrEmpty(online))
                    track = track with { Id = online, SourceKey = GetStr(row, "source") ?? "online",
                        Origin = GetStr(row, "origin") ?? "", SourceTag = GetStr(row, "source") ?? "在线" };
                else if (known?.TryGetValue(track.Id, out var local) == true &&
                    local.Title == track.Title && local.ArtistName == track.ArtistName) track = local;
                rows.Add(track with { IsMissing = !track.CanPlay || !GetBool(row, "playable") || track.Id.Length == 0 });
                ranks?.Add(row.GetProperty("slot").GetInt32());
            }
        }
        return new(rows, at, GetStr(state, "playlist_id"), false, rows[at].Id, false,
            GetLong(state, "position_ms") / 1000d, RemoteMode(GetStr(state, "mode")), 0) { OriginalRanks = ranks };
    }

    internal async Task<LibraryPlaybackQueue> OpenByNameAsync(string scope, TrackItem song, bool online, CancellationToken ct)
    {
        var account = AccountGeneration;
        if (scope != LibraryScope) throw new OperationCanceledException();
        if (online && long.TryParse(song.Id, out var id))
        {
            try
            {
                if (await HasSessionsAsync(account, ct).ConfigureAwait(false))
                {
                    var state = await SessionRequestAsync(account, HttpMethod.Post, Sessions,
                        new { key = Guid.NewGuid().ToString("N"), source = new { type = "library", sort = "name" },
                            track_id = id, mode = "order", position_ms = 0 }, ct).ConfigureAwait(false);
                    var queue = await ReadWindowsAsync(account, state, ct).ConfigureAwait(false);
                    if (queue.TrackId != song.Id) throw new InvalidDataException("当前歌曲已变化，请重新选择");
                    return new SelectionPlaybackQueue(queue.Tracks, () => scope == LibraryScope && account == AccountGeneration);
                }
            }
            catch (IOException) when (!ct.IsCancellationRequested && account == AccountGeneration) { }
        }
        if (account != AccountGeneration) throw new OperationCanceledException();
        return await OpenSelectionAsync(scope, "", TitleOrder, ct).ConfigureAwait(false);
    }

    private sealed class SessionConnectionException() : IOException("无法连接播放列表服务");

    internal async Task<PlaybackUpdateState> ReadLargeFolderQueueAsync(string id, bool recursive, string sort,
        string? trackId, FolderResumeInfo? resume, bool restart, string mode, CancellationToken ct)
    {
        var account = AccountGeneration;
        var saved = !restart && trackId == null && resume?.Recursive == recursive ? resume : null;
        var selected = trackId ?? saved?.TrackId;
        if (selected != null && (!long.TryParse(selected, out var number) || number <= 0))
            throw new InvalidDataException("曲目已移走，请刷新文件夹");
        if (_routeManager.CurrentRoute != NetworkRouteKind.Disconnected)
        {
            try
            {
                if (!await HasSessionsAsync(account, ct).ConfigureAwait(false)) throw new FolderQueueLimitException();
                // 整夹不传 position_ms，服务端才会查这个范围的上次进度。
                var body = new Dictionary<string, object>
                {
                    ["key"] = Guid.NewGuid().ToString("N"), ["source"] = new { type = "folder", id, recursive, sort },
                    ["from_start"] = restart, ["mode"] = mode
                };
                if (selected != null)
                {
                    body["track_id"] = long.Parse(selected);
                    body["position_ms"] = saved?.PositionMs ?? 0;
                }
                var state = await SessionRequestAsync(account, HttpMethod.Post, Sessions, body, ct).ConfigureAwait(false);
                var queue = await ReadWindowsAsync(account, state, ct, preserveRanks: true).ConfigureAwait(false);
                if (selected != null && queue.TrackId != selected)
                    throw new InvalidDataException("曲目已移走，请刷新文件夹");
                return queue with { PlaylistId = queue.PlaylistId ?? ("libfolder:" + id + (recursive ? ":recursive" : "")) };
            }
            catch (SessionConnectionException) { /* 网络中断时重新从镜像读完整范围。 */ }
        }
        var folder = await ReadOfflineFolderAsync(id, "name", sort, recursive, ct).ConfigureAwait(false);
        if (account != AccountGeneration) throw new OperationCanceledException();
        if (folder == null || folder.Folder.Id != id) throw new InvalidDataException("无法读取离线文件夹，请刷新");
        var index = folder.IndexFor(trackId == null ? saved : new FolderResumeInfo("", trackId, "", 0, 0));
        if (index < 0) throw new InvalidDataException("曲目已移走，请刷新文件夹");
        return new(folder.Tracks, index, folder.PlaybackId, false, folder.Tracks[index].Id, false,
            (saved?.PositionMs ?? 0) / 1000d, restart || folder.Listening.Ordered ? PlaybackMode.Sequential : RemoteMode(mode), 0);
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

    private async Task<Dictionary<string, TrackItem>?> MirrorTracksByIdAsync(string[] ids, CancellationToken ct)
    {
        if (ids.Length == 0) return null;
        var mirror = await ReadMirrorAsync(new { op = "tracks_by_ids", ids }, ct).ConfigureAwait(false);
        return mirror is { ValueKind: JsonValueKind.Array } batch
            ? ParseMirrorTracks(batch).ToDictionary(t => t.Id) : null;
    }

    // 旧设备快照可能只有编号。接回前批量补齐，保留远端的顺序、重复位置和已发布的格式。
    internal async Task<IReadOnlyList<TrackItem>> FillHandoffFormatsAsync(IReadOnlyList<TrackItem> rows, CancellationToken ct)
    {
        static bool Missing(TrackItem row) => string.IsNullOrWhiteSpace(row.Format) &&
            row.EffectiveSourceKey is "library" or "feiniu" && long.TryParse(row.Id, out var id) && id > 0;
        var ids = rows.Where(Missing).Select(row => row.Id).ToHashSet();
        if (ids.Count == 0) return rows;
        var account = AccountGeneration;
        await _snapshotTask.ConfigureAwait(false);
        Dictionary<string, TrackItem>? known;
        try { known = await MirrorTracksByIdAsync(ids.ToArray(), ct).ConfigureAwait(false); }
        catch (Exception e) when (e is IOException or InvalidDataException or JsonException) { known = null; }
        known ??= _cachedTracks.Where(t => ids.Contains(t.Id)).ToDictionary(t => t.Id);
        if (account != AccountGeneration) throw new OperationCanceledException();
        return rows.Select(row => Missing(row) && known.TryGetValue(row.Id, out var song) && song.CanPlay
            ? row with { Format = song.Format } : row).ToArray();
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
        ValidateReceivedOutputQueue(output.Kind, snapshot, state);
        var result = await ReadWindowsAsync(account, state, ct).ConfigureAwait(false);
        if (!HomeControlAllowed || !result.Tracks[result.Index].CanPlay || result.Tracks.Any(t => !t.CanPlay))
            throw new InvalidDataException("设备列表包含失效的歌曲，原设备继续播放");
        return result;
    }

    internal static void ValidateReceivedOutputQueue(OutputTargetKind kind, RemotePlaybackSnapshotModel snapshot, JsonElement state)
    {
        var sourceCount = snapshot.HandoffQueue?.Count ?? snapshot.Total;
        if (kind == OutputTargetKind.XiaoAiSpeaker &&
            (sourceCount < 0 || GetInt(state, "total", -1) != sourceCount ||
             snapshot.HandoffIndex >= 0 && GetInt(state, "index", -1) != snapshot.HandoffIndex))
            throw new InvalidDataException("设备队列数量或当前位置已变化，原设备继续播放");
    }

    // 列表已经在本机时按位置选取，保留同曲的不同位置。随机从整份列表抽取，其余模式按原序。
    internal static (IReadOnlyList<TrackItem> Rows, int Index) TvWindow(IReadOnlyList<TrackItem> queue, int at, bool shuffle)
    {
        const int size = ListRules.MaxQueue;
        if (queue.Count <= size) return (queue, at);
        if (!shuffle)
        {
            int offset = Math.Clamp(at - size / 2, 0, queue.Count - size);
            return (queue.Skip(offset).Take(size).ToArray(), at - offset);
        }
        var order = Enumerable.Range(0, queue.Count).ToArray();
        (order[0], order[at]) = (order[at], order[0]);
        Random.Shared.Shuffle(order.AsSpan(1));
        return (order.Take(size).Select(i => queue[i]).ToArray(), 0);
    }

    internal async Task<bool> SendTvSourceAsync(string target, string source, string order, string mode, string? trackId,
        string? folder, bool recursive, bool restart, FolderResumeInfo? resume, CancellationToken ct)
    {
        var saved = !restart && trackId == null && resume?.Recursive == recursive ? resume : null;
        var selected = trackId ?? saved?.TrackId;
        var body = new Dictionary<string, object?> {
            ["action"] = "load", ["source"] = source, ["order"] = order, ["wait_for_confirmation"] = true, ["mode"] = mode
        };
        if (folder != null)
        {
            body["source_id"] = folder;
            body["only"] = recursive ? "recursive" : "direct";
            body["from_start"] = restart;
            body["playlist_id"] = "libfolder:" + folder + (recursive ? ":recursive" : "");
            body["session_ms"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            if (saved != null) body["position_ms"] = saved.PositionMs;
        }
        if (selected != null)
        {
            if (!long.TryParse(selected, out var number) || number <= 0)
                throw new InvalidDataException("曲目已移走，请刷新");
            body["track_id"] = number;
        }
        // 请求发出后等到确认，沿用接力的地址、凭据与加载编号，不能在新账号上暂停。
        var account = AccountGeneration;
        Func<Task<bool>>? undo = null;
        var ok = await SendConfirmedLoadAsync(OutputTargetKind.AndroidTv, target, body, 0, ct, rollback => undo = rollback).ConfigureAwait(false);
        if (ct.IsCancellationRequested || account != AccountGeneration || !HomeControlAllowed)
        {
            if (undo != null) await undo().ConfigureAwait(false);
            return false;
        }
        return ok;
    }

    // 中文歌名直接以 UTF-8 传给 JSON 接口，避免两万首歌在转义后突破体积上限。
    private static readonly JsonSerializerOptions TvJson = new()
    {
        Encoder = System.Text.Encodings.Web.JavaScriptEncoder.Create(System.Text.Unicode.UnicodeRanges.All)
    };

    public event Action<Diagnosis>? HandoffFailed;
    internal static (bool Ok, string? Load, long Run) HandoffReply(bool ok, string text, Action<string>? notice, Action<Diagnosis>? failed = null)
    {
        try
        {
            using var response = JsonDocument.Parse(text);
            var value = response.RootElement;
            if (value.ValueKind != JsonValueKind.Object) return default;
            if (!ok || !GetBool(value, "confirmed"))
            {
                if (Diagnosis.From(value) is { } report) failed?.Invoke(report);
                if (GetStr(value, "error") is "cannot_push" or "cannot_handoff" or "unconfirmed" &&
                    GetStr(value, "message") is { Length: > 0 and <= 200 } reason) notice?.Invoke(reason);
                return default;
            }
            var count = GetInt(value, "skipped");
            if (count > 0) notice?.Invoke($"已跳过 {count} 首音箱放不了的歌");
            return (true, value.TryGetProperty("command", out var command) && command.ValueKind == JsonValueKind.Object
                ? GetStr(command, "id") : null, GetLong(value, "run_id"));
        }
        catch (JsonException) { return default; }
    }

    private async Task<bool> SendConfirmedLoadAsync(OutputTargetKind kind, string target, Dictionary<string, object?> body, int total,
        CancellationToken ct, Action<Func<Task<bool>>>? registerUndo = null, Action<string>? notice = null)
    {
        if (!HomeControlAllowed || ct.IsCancellationRequested) return false;
        var account = AccountGeneration;
        var origin = ActiveBaseUrl;
        if (string.IsNullOrWhiteSpace(origin)) return false;
        var id = Uri.EscapeDataString(target);
        var speaker = kind == OutputTargetKind.XiaoAiSpeaker;
        var endpoint = speaker ? $"{origin}/api/devices/{id}/handoff" : $"{origin}/api/client/v1/outputs/{id}/commands";
        var url = body.ContainsKey("target_type") ? origin + "/api/client/v1/handoff" :
            endpoint + (total > ListRules.MaxQueue ? $"?total={total}" : "");
        // 发出后仍要收回执。撤回沿用当时的地址和凭据，只暂停这一次确认的条目。
        var (request, token) = CreateAuthorizedRequest(HttpMethod.Post, url);
        using (request)
        {
            if (ct.IsCancellationRequested || account != AccountGeneration || !HomeControlAllowed) return false;
            var confirmed = await ConfirmAsync(request, body, registerUndo == null ? ct : CancellationToken.None).ConfigureAwait(false);
            if (!confirmed.Ok) return false;
            if (registerUndo != null && (speaker ? confirmed.Run > 0 : !string.IsNullOrEmpty(confirmed.Load)))
            {
                var bearer = request.Headers.Authorization;
                registerUndo(async () =>
                {
                    using var pause = new HttpRequestMessage(HttpMethod.Post, speaker ? endpoint + "/pause" : endpoint);
                    pause.Headers.Authorization = bearer;
                    object condition = speaker ? new { run_id = confirmed.Run } :
                        new { action = "pause", load_id = confirmed.Load, wait_for_confirmation = true };
                    var result = await ConfirmAsync(pause, condition, CancellationToken.None).ConfigureAwait(false);
                    return result.Ok;
                });
            }
            return registerUndo != null || account == AccountGeneration && HomeControlAllowed && !ct.IsCancellationRequested;
        }

        async Task<(bool Ok, string? Load, long Run)> ConfirmAsync(HttpRequestMessage message, object payload, CancellationToken cancellation)
        {
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(cancellation);
            timeout.CancelAfter(TimeSpan.FromSeconds(35));
            message.Content = new StringContent(JsonSerializer.Serialize(payload, TvJson), Encoding.UTF8, "application/json");
            try
            {
                using var response = await _mediaHttp.SendAsync(message, timeout.Token).ConfigureAwait(false);
                CheckTokenRejection(response, token);
                if (speaker && payload != body && response.StatusCode == System.Net.HttpStatusCode.NoContent)
                    return (true, null, 0);
                var text = await response.Content.ReadAsStringAsync(timeout.Token).ConfigureAwait(false);
                // 1.34 对 items 在播放前拒绝 -1。from 取会话自身的位置，不能重建会话。
                if (response.StatusCode == System.Net.HttpStatusCode.BadRequest && message == request &&
                    body.ContainsKey("items") && body.GetValueOrDefault("index") is -1 && !ct.IsCancellationRequested &&
                    account == AccountGeneration && HomeControlAllowed)
                {
                    using var error = JsonDocument.Parse(text);
                    if (error.RootElement.ValueKind == JsonValueKind.Object && GetStr(error.RootElement, "error") == "bad_queue")
                    {
                        body["index"] = 0;
                        using var retry = new HttpRequestMessage(HttpMethod.Post, url);
                        retry.Headers.Authorization = request.Headers.Authorization;
                        return await ConfirmAsync(retry, body, timeout.Token).ConfigureAwait(false);
                    }
                }
                return HandoffReply(response.StatusCode == System.Net.HttpStatusCode.OK, text, payload == body ? notice : null,
                    payload == body && account == AccountGeneration && HomeControlAllowed ? HandoffFailed : null);
            }
            catch (Exception e) when (e is HttpRequestException or OperationCanceledException or JsonException or ObjectDisposedException)
            { return default; }
        }
    }

    private async Task<bool> SendLongQueueAsync(OutputTargetKind kind, string target, IReadOnlyList<TrackItem> queue,
        int index, TimeSpan position, string? mode, string? list, string? playlist, CancellationToken ct,
        Action<Func<Task<bool>>>? registerUndo, Action<string>? notice)
    {
        var account = AccountGeneration;
        if (!HomeControlAllowed || !await HasSessionsAsync(account, ct).ConfigureAwait(false)) return false;
        var songs = queue.Select(t => long.TryParse(t.Id, out var id) && id > 0 ? (object)new { id }
            : new { online = t.Id.StartsWith("online:", StringComparison.OrdinalIgnoreCase) ? t.Id[7..] : t.Id,
                title = t.Title, artist = t.ArtistName, source = t.EffectiveSourceKey, origin = t.Origin });
        var state = await SessionRequestAsync(account, HttpMethod.Post, Sessions, new
        {
            key = Guid.NewGuid().ToString("N"), source = new { type = "songs", songs, dealt = true },
            start = Math.Max(0, index), mode = mode ?? "order", position_ms = (long)position.TotalMilliseconds, list
        }, ct).ConfigureAwait(false);
        if (GetInt(state, "skipped") != 0 || GetInt(state, "total") != queue.Count ||
            GetInt(state, "index", -1) != Math.Max(0, index) || GetStr(state, "id") is not { Length: > 0 } session) return false;
        return await SendRelayAsync(kind, target, new { session }, position, mode, list, playlist, account, ct, registerUndo, notice, index).ConfigureAwait(false);
    }

    internal async Task<bool> SendRelayAsync(OutputTargetKind kind, string target, object from, TimeSpan position,
        string? mode, string? list, string? playlist, long account, CancellationToken ct, Action<Func<Task<bool>>>? registerUndo = null, Action<string>? notice = null, int index = 0)
    {
        if (!HomeControlAllowed || account != AccountGeneration || ct.IsCancellationRequested ||
            kind is not (OutputTargetKind.XiaoAiSpeaker or OutputTargetKind.DlnaRenderer or OutputTargetKind.AndroidTv)) return false;
        var body = new Dictionary<string, object?>
        {
            ["from"] = from, ["mode"] = mode, ["list"] = list, ["playlist_id"] = playlist,
            ["position_ms"] = Math.Max(0, (long)position.TotalMilliseconds), ["drift"] = false
        };
        if (index == -1) body["index"] = -1;
        if (!string.IsNullOrEmpty(playlist)) body["session_ms"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        if (kind is OutputTargetKind.DlnaRenderer or OutputTargetKind.AndroidTv)
        {
            body["action"] = "load";
            body["wait_for_confirmation"] = true;
        }
        return await SendConfirmedLoadAsync(kind, target, body, 0, ct, registerUndo, notice).ConfigureAwait(false);
    }
}
