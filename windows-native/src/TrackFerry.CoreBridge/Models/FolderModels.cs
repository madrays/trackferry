using TrackFerry.CoreBridge.Mv;

namespace TrackFerry.CoreBridge.Models;

public sealed record FolderNodeItem(
    string Id,
    string ParentId,
    string Name,
    string Source,
    string SourceName,
    string RelPath,
    string? CoverUri,
    IReadOnlyList<string> PreviewCoverUris,
    int DirectTracks,
    int TotalTracks,
    int ChildCount,
    long AddedMs,
    bool RandomExcluded,
    bool InheritedExcluded,
    int DirectMvs = 0,
    int TotalMvs = 0)
{
    public bool HasSongs => TotalTracks > 0;
    public string TotalLabel => Counts(TotalTracks, TotalMvs);
    public string DirectLabel => Counts(DirectTracks, DirectMvs);

    private static string Counts(int songs, int videos) =>
        videos <= 0 ? $"{songs:N0} 首" : songs <= 0 ? $"{videos:N0} 个 MV" : $"{songs:N0} 首 · {videos:N0} 个 MV";
}

/// <summary>按视频编号播放。配对只提供封面和同曲判断，不参与歌曲队列。</summary>
public sealed record FolderVideoItem(
    long Id, string Name, string Container, string Video, string Audio,
    int Width, int Height, long DurationMs, long Size, long? TrackId = null, string? CoverUri = null)
    : MvItem(Id, Name, Container, Video, Audio, Width, Height, DurationMs, Size, Auto: false)
{
    public string Facts => MvRules.Facts(this);
}

public sealed record FolderBreadcrumbItem(string Id, string Name);

public sealed record FolderTreePayload(
    bool Enabled,
    bool Available,
    string RootId,
    bool MultiSource,
    IReadOnlyList<FolderNodeItem> Nodes,
    IReadOnlyList<string> MissingSources);

public sealed record FolderListeningPolicy(
    bool Ordered,
    bool Remember,
    bool ByTitle);

public sealed record FolderResumeInfo(
    string Ref,
    string TrackId,
    string Title,
    long PositionMs,
    int Index,
    bool Recursive = false);

public sealed record FolderDetailPayload(
    FolderNodeItem Folder,
    IReadOnlyList<FolderBreadcrumbItem> Breadcrumbs,
    IReadOnlyList<FolderNodeItem> Children,
    IReadOnlyList<TrackItem> Tracks,
    string ListId,
    FolderListeningPolicy Listening,
    bool RandomExcluded,
    FolderBreadcrumbItem? InheritedFrom,
    FolderResumeInfo? Resume,
    string PlaybackId = "",
    ListAboutModel? About = null)
{
    public IReadOnlyList<FolderVideoItem> Videos { get; init; } = [];

    public int IndexFor(FolderResumeInfo? saved)
    {
        if (saved == null) return Tracks.Count == 0 ? -1 : 0;
        if (string.IsNullOrWhiteSpace(saved.TrackId)) return -1;
        for (var i = 0; i < Tracks.Count; i++)
            if (Tracks[i].Id == saved.TrackId) return i;
        return -1;
    }
}

/// <summary>首批带只读预览，后续只更新已读数量。完整列表由原请求返回。</summary>
public sealed record FolderReadProgress(int TracksRead, FolderDetailPayload? Preview);
