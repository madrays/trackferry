using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class HttpTrackFerryApiClient
{
    public async Task<ApiActionResult> SetPlaylistCoverAsync(PlaylistItem list, byte[]? jpeg, CancellationToken ct = default)
    {
        if (!list.Editable || jpeg is { Length: 0 or > 4194304 }) return new(false, "无法保存这张封面");
        var path = $"/api/lists/{Uri.EscapeDataString(list.Id)}/cover";
        if (jpeg == null) return await SendJsonAsync(HttpMethod.Delete, path, null, "已恢复默认封面", ct);
        using var content = new ByteArrayContent(jpeg);
        content.Headers.ContentType = new("image/jpeg");
        return await SendJsonAsync(HttpMethod.Put, path, content, "已更换封面", ct);
    }

    public sealed record SyncChoice(string Id, string Name, bool Liked);
    public static bool CanSync(ClientMeInfo me) => me.User.IsAdmin && me.Can.Settings && me.CanUseHomeControl;

    public async Task<IReadOnlyList<SyncChoice>> SyncChoicesAsync(ClientMeInfo me, CancellationToken ct)
    {
        if (!CanSync(me) || !HomeControlAllowed) return [];
        var token = _bearerToken;
        using var state = await GetJsonAsync("/api/lists/netease", ct);
        if (state == null || !GetBool(state.RootElement, "linked") || token != _bearerToken || !HomeControlAllowed) return [];
        using var mine = await GetJsonAsync("/api/lists/netease/mine", ct);
        if (mine == null || !mine.RootElement.TryGetProperty("lists", out var rows) || rows.ValueKind != JsonValueKind.Array)
            return [new("", "我喜欢的音乐", true)];
        return rows.EnumerateArray().Where(row => string.IsNullOrEmpty(GetString(row, "followed")))
            .Select(row => new SyncChoice(GetString(row, "id") ?? "", GetBool(row, "liked") ? "我喜欢的音乐" :
                GetString(row, "name") ?? "", GetBool(row, "liked"))).Where(x => x.Liked || x.Id.Length > 0).ToArray();
    }

    public Task<ApiActionResult> FollowPlaylistAsync(ClientMeInfo me, string link, bool liked, CancellationToken ct = default)
        => SyncRequestAsync(me, "/api/lists/netease", liked ? new { liked = true } : new { link = link.Trim() }, ct);

    public async Task<ApiActionResult> UpdateMirrorAsync(ClientMeInfo me, string id, bool remove, CancellationToken ct = default)
    {
        if (!HomeControlAllowed || !CanSync(me) || !id.StartsWith("mirror:", StringComparison.Ordinal) ||
            !long.TryParse(id.AsSpan(7), out var n) || n <= 0) return new(false, "无法管理这张歌单");
        if (remove) return await SendJsonAsync(HttpMethod.Delete, $"/api/lists/{Uri.EscapeDataString(id)}", null, "已取消同步", ct);
        return await SyncRequestAsync(me, $"/api/lists/{Uri.EscapeDataString(id)}/sync", null, ct);
    }

    private async Task<ApiActionResult> SyncRequestAsync(ClientMeInfo me, string path, object? payload, CancellationToken ct)
    {
        if (!HomeControlAllowed || !CanSync(me)) return new(false, "当前不能同步歌单");
        var (ok, doc, error) = await SendJsonWithBodyAsync(HttpMethod.Post, path, payload, ct, TimeSpan.FromSeconds(70));
        using (doc)
        {
            if (!ok || doc == null) return new(false, error.Length > 0 ? error : "未收到同步结果");
            var root = doc.RootElement;
            if (GetString(root, "sync_error") is { Length: > 0 } reason) return new(false, reason);
            return GetString(root, "guid")?.StartsWith("mirror:", StringComparison.Ordinal) == true
                ? new(true, $"已同步「{GetString(root, "name")}」") : new(false, "未收到同步结果");
        }
    }
}
