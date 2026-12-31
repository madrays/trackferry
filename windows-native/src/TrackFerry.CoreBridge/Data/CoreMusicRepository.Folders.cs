using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed class FolderQueueLimitException() : HttpRequestException(
    "一次最多播放 20,000 首，请选择子目录或较小的歌单", null, System.Net.HttpStatusCode.BadRequest);

public sealed partial class CoreMusicRepository
{
    public async Task<FolderTreePayload> GetFoldersTreeAsync(CancellationToken ct = default, bool summary = false)
    {
        if (!IsSandboxMode && _apiClient is HttpTrackFerryApiClient http)
        {
            using var doc = await http.GetFoldersTreeJsonAsync(ct, summary).ConfigureAwait(false);
            if (doc != null)
            {
                return ParseFolderTree(doc.RootElement);
            }
        }
        return await Task.Run(ReadOfflineTree, ct).ConfigureAwait(false);
    }

    private FolderTreePayload ReadOfflineTree()
    {
        var mirror = OpenMirror(CurrentServerKey());
        if (mirror != null)
        {
            try
            {
                var data = MirrorCall(mirror, new { op = "folder_tree" });
                return ParseFolderTree(data);
            }
            catch (Exception error) when (error is InvalidDataException or IOException or JsonException or ObjectDisposedException) { }
        }
        return new FolderTreePayload(true, false, "", false, Array.Empty<FolderNodeItem>(), Array.Empty<string>());
    }

    public async Task<FolderDetailPayload?> GetFolderDetailAsync(
        string folderId,
        string childSort = "name",
        string sort = "",
        CancellationToken ct = default,
        bool? recursive = null,
        IProgress<FolderReadProgress>? progress = null)
    {
        if (!IsSandboxMode && _apiClient is HttpTrackFerryApiClient http)
        {
            try
            {
                void Report(JsonElement? first, int count)
                {
                    ct.ThrowIfCancellationRequested();
                    progress!.Report(new FolderReadProgress(count, first is { } header ? ParseFolderDetail(header) : null));
                }
                using var doc = await http.GetFolderDetailJsonAsync(folderId, childSort, sort, ct, recursive,
                    recursive == null && progress != null ? Report : null).ConfigureAwait(false);
                ct.ThrowIfCancellationRequested();
                if (doc != null) return ParseFolderDetail(doc.RootElement, includeVideos: recursive == null);
            }
            catch (HttpRequestException e) when (e.StatusCode == System.Net.HttpStatusCode.NotFound)
            {
                return null;
            }
        }

        return await ReadOfflineFolderAsync(folderId, childSort, sort, recursive, ct).ConfigureAwait(false);
    }

    private Task<FolderDetailPayload?> ReadOfflineFolderAsync(string folderId, string childSort, string sort,
        bool? recursive, CancellationToken ct)
    {
        var key = CurrentServerKey();
        return Task.Run(() =>
        {
            var mirror = OpenMirror(key);
            if (mirror == null) return null;
            try
            {
                var data = MirrorCall(mirror, new { op = "folder_detail", id = folderId, child_sort = childSort, sort });
                var detail = ParseFolderDetail(data, includeVideos: recursive == null, fromMirror: true);
                if (recursive != true) return detail;
                ct.ThrowIfCancellationRequested();
                var rows = MirrorCall(mirror, new { op = "folder_tracks", id = folderId, recursive, sort });
                return detail with
                {
                    Tracks = ParseMirrorTracks(rows),
                    PlaybackId = detail.ListId + ":recursive",
                };
            }
            catch (Exception e) when (e is InvalidDataException or IOException or JsonException or ObjectDisposedException)
            {
                return null;
            }
        }, ct);
    }

    public Task<(bool Ok, string Error)> SetFolderListeningAsync(
        string listId,
        FolderListeningPolicy policy,
        CancellationToken ct = default)
    {
        if (!IsSandboxMode && _apiClient is HttpTrackFerryApiClient http)
            return http.SetListListeningAsync(listId, policy, ct);
        return Task.FromResult((false, "离线状态下无法修改服务端规则"));
    }

    public Task<(bool Ok, bool RandomExcluded, string Error)> SetFolderRandomExclusionAsync(
        string listId,
        bool exclude,
        CancellationToken ct = default)
    {
        if (!IsSandboxMode && _apiClient is HttpTrackFerryApiClient http)
            return http.SetListRandomExclusionAsync(listId, exclude, ct);
        return Task.FromResult((false, exclude, "离线状态下无法修改服务端规则"));
    }

    private FolderNodeItem ParseFolderNode(JsonElement el)
    {
        var coverRaw = GetStr(el, "cover");
        var coverUri = string.IsNullOrWhiteSpace(coverRaw) ? null : ResolveCoverUri(coverRaw);
        var previews = new List<string>();
        if (el.TryGetProperty("preview_covers", out var arr) && arr.ValueKind == JsonValueKind.Array)
        {
            foreach (var item in arr.EnumerateArray())
            {
                var c = item.GetString();
                if (!string.IsNullOrWhiteSpace(c))
                {
                    var resolved = ResolveCoverUri(c);
                    if (!string.IsNullOrWhiteSpace(resolved)) previews.Add(resolved);
                }
            }
        }
        return new FolderNodeItem(
            Id: GetStr(el, "id") ?? "",
            ParentId: GetStr(el, "parent_id") ?? "",
            Name: GetStr(el, "name") ?? "",
            Source: GetStr(el, "source") ?? "",
            SourceName: GetStr(el, "source_name") ?? "",
            RelPath: GetStr(el, "rel_path") ?? "",
            CoverUri: coverUri,
            PreviewCoverUris: previews,
            DirectTracks: GetInt(el, "direct_tracks"),
            TotalTracks: GetInt(el, "total_tracks"),
            ChildCount: GetInt(el, "child_count"),
            AddedMs: GetLong(el, "added_ms"),
            RandomExcluded: GetBool(el, "random_excluded"),
            InheritedExcluded: GetBool(el, "inherited_excluded"),
            DirectMvs: GetInt(el, "direct_mvs"),
            TotalMvs: GetInt(el, "total_mvs"));
    }

    private FolderTreePayload ParseFolderTree(JsonElement root)
    {
        var nodes = new List<FolderNodeItem>();
        if (root.TryGetProperty("nodes", out var arr) && arr.ValueKind == JsonValueKind.Array)
        {
            nodes.Capacity = arr.GetArrayLength();
            foreach (var el in arr.EnumerateArray())
                nodes.Add(ParseFolderNode(el));
        }
        var missing = new List<string>();
        if (root.TryGetProperty("missing_sources", out var marr) && marr.ValueKind == JsonValueKind.Array)
        {
            foreach (var el in marr.EnumerateArray())
            {
                var s = el.GetString();
                if (!string.IsNullOrWhiteSpace(s)) missing.Add(s);
            }
        }
        var enabled = !root.TryGetProperty("enabled", out var en) || en.ValueKind != JsonValueKind.False;
        return new FolderTreePayload(
            Enabled: enabled,
            Available: GetBool(root, "available"),
            RootId: GetStr(root, "root_id") ?? "",
            MultiSource: GetBool(root, "multi_source"),
            Nodes: nodes,
            MissingSources: missing);
    }

    private IReadOnlyList<FolderVideoItem> ParseFolderVideos(JsonElement root)
    {
        if (!root.TryGetProperty("videos", out var videos) || videos.ValueKind != JsonValueKind.Array) return [];
        var result = new List<FolderVideoItem>(videos.GetArrayLength());
        foreach (var v in videos.EnumerateArray())
        {
            if (v.ValueKind != JsonValueKind.Object) continue;
            var id = GetLong(v, "id");
            if (id <= 0) continue;
            var cover = GetStr(v, "cover");
            var track = GetLong(v, "track_id");
            result.Add(new FolderVideoItem(id, GetStr(v, "name") ?? "", GetStr(v, "container") ?? "",
                GetStr(v, "video") ?? "", GetStr(v, "audio") ?? "", GetInt(v, "width"), GetInt(v, "height"),
                GetLong(v, "duration_ms"), GetLong(v, "size"), track > 0 ? track : null,
                string.IsNullOrWhiteSpace(cover) ? null : ResolveCoverUri(cover)));
        }
        return result;
    }

    private FolderDetailPayload ParseFolderDetail(JsonElement root, bool includeVideos = true, bool fromMirror = false)
    {
        var folder = root.TryGetProperty("folder", out var fEl) ? ParseFolderNode(fEl)
            : new FolderNodeItem("", "", "", "", "", "", null, Array.Empty<string>(), 0, 0, 0, 0, false, false);
        var breadcrumbs = new List<FolderBreadcrumbItem>();
        if (root.TryGetProperty("breadcrumbs", out var bArr) && bArr.ValueKind == JsonValueKind.Array)
        {
            foreach (var b in bArr.EnumerateArray())
                breadcrumbs.Add(new FolderBreadcrumbItem(GetStr(b, "id") ?? "", GetStr(b, "name") ?? ""));
        }
        var children = new List<FolderNodeItem>();
        if (root.TryGetProperty("children", out var cArr) && cArr.ValueKind == JsonValueKind.Array)
        {
            children.Capacity = cArr.GetArrayLength();
            foreach (var c in cArr.EnumerateArray())
                children.Add(ParseFolderNode(c));
        }
        var tracks = new List<TrackItem>();
        if (root.TryGetProperty("tracks", out var tArr) && tArr.ValueKind == JsonValueKind.Array)
        {
            tracks.Capacity = tArr.GetArrayLength();
            foreach (var t in tArr.EnumerateArray())
                tracks.Add(ParseClientTrack(t, fromMirror));
        }
        var listening = new FolderListeningPolicy(false, false, false);
        if (root.TryGetProperty("listening", out var lEl) && lEl.ValueKind == JsonValueKind.Object)
        {
            listening = new FolderListeningPolicy(
                Ordered: GetBool(lEl, "ordered"),
                Remember: GetBool(lEl, "remember"),
                ByTitle: GetBool(lEl, "by_title"));
        }
        FolderBreadcrumbItem? inherited = null;
        if (root.TryGetProperty("inherited_random_excluded_from", out var iEl) && iEl.ValueKind == JsonValueKind.Object)
        {
            var id = GetStr(iEl, "id");
            if (!string.IsNullOrWhiteSpace(id))
                inherited = new FolderBreadcrumbItem(id, GetStr(iEl, "name") ?? "");
        }
        FolderResumeInfo? resume = null;
        if (root.TryGetProperty("resume", out var rEl) && rEl.ValueKind == JsonValueKind.Object)
        {
            var title = GetStr(rEl, "title") ?? "";
            var tid = rEl.TryGetProperty("track_id", out var tidEl) ? tidEl.ToString() : "";
            if (!string.IsNullOrWhiteSpace(title) || (!string.IsNullOrWhiteSpace(tid) && tid != "0"))
            {
                resume = new FolderResumeInfo(
                    Ref: GetStr(rEl, "ref") ?? "",
                    TrackId: tid == "0" ? "" : tid,
                    Title: title,
                    PositionMs: GetLong(rEl, "position_ms"),
                    Index: GetInt(rEl, "index"),
                    Recursive: GetBool(rEl, "recursive"));
            }
        }
        var listId = GetStr(root, "list_id");
        if (string.IsNullOrWhiteSpace(listId)) listId = $"libfolder:{folder.Id}";
        return new FolderDetailPayload(
            Folder: folder,
            Breadcrumbs: breadcrumbs,
            Children: children,
            Tracks: tracks,
            ListId: listId,
            Listening: listening,
            RandomExcluded: GetBool(root, "random_excluded"),
            InheritedFrom: inherited,
            Resume: resume,
            PlaybackId: GetStr(root, "playback_id") ?? listId,
            About: ListAboutModel.From(root))
        {
            Videos = includeVideos ? ParseFolderVideos(root) : [],
        };
    }

    private string ResolveCoverUri(string raw)
    {
        if (raw.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
            raw.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            return raw;
        if (_apiClient is HttpTrackFerryApiClient http && !string.IsNullOrWhiteSpace(http.BaseUrl))
            return $"{http.BaseUrl.TrimEnd('/')}/api/client/v1/cover/{Uri.EscapeDataString(raw)}?size=600";
        return raw;
    }
}
