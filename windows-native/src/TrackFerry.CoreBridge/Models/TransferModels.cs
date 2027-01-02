namespace TrackFerry.CoreBridge.Models;

public sealed record LyricCandidateItem(
    string Id,
    string Origin,
    string Source,
    string OriginPlatform,
    string SourceLabel,
    string Title,
    string Artist,
    string Album,
    long DurationMs,
    string Format,
    string FormatLabel,
    bool HasTranslation,
    int LineCount,
    string Preview,
    string Lyrics,
    bool Selected);

public sealed record LyricCandidatesBundle(
    string Mode,
    string Selected,
    string Query,
    IReadOnlyList<LyricCandidateItem> Candidates);

public sealed record NonMusicWordsState(
    IReadOnlyList<string> Builtin,
    IReadOnlyList<string> Custom,
    int Max,
    IReadOnlyList<string>? Off = null)
{
    public int ActiveCount => Builtin.Count - (Off?.Count ?? 0) + Custom.Count;

    public static NonMusicWordsState? Merge(NonMusicWordsState? loaded, IEnumerable<string> incoming)
    {
        if (loaded is null) return null;
        var merged = loaded.Custom.ToList();
        var seen = new HashSet<string>(loaded.Builtin.Concat(loaded.Custom), StringComparer.OrdinalIgnoreCase);
        var off = loaded.Off?.ToList();
        foreach (var word in incoming)
        {
            off?.Remove(word);
            if (seen.Add(word)) merged.Add(word);
        }
        return loaded with { Custom = merged, Off = off };
    }
}

public sealed record IntentExplainState(
    string Why,
    string Word,
    string Title,
    string Artist);

public sealed record PlaylistImportPreviewItem(
    int Index,
    string RawTitle,
    string RawArtist,
    string RawAlbum,
    long DurationMs,
    string Status,
    string MatchLevel,
    long TrackId,
    string MatchedTitle,
    string MatchedArtist,
    string MatchedAlbum,
    string MatchedFormat,
    string OnlineKey);

public sealed record PlaylistImportPreviewList(
    string Name,
    bool IsFavorites,
    string ExistingId,
    int ExistingCount,
    int Total,
    int MatchedLibrary,
    int MatchedOnline,
    int FallbackName,
    int Unmatched,
    IReadOnlyList<PlaylistImportPreviewItem> Items,
    string ExistingHash = "");

public sealed record PlaylistImportPreview(
    string DetectedFormat,
    IReadOnlyList<PlaylistImportPreviewList> Playlists);

public sealed record PlaylistImportCommitItem(
    long TrackId,
    string OnlineKey,
    string Title,
    string Artist,
    string Album,
    long DurationMs,
    bool Skip);

public sealed record PlaylistImportCommitList(
    string Name,
    bool IsFavorites,
    IReadOnlyList<PlaylistImportCommitItem> Items,
    string? ExpectedId = null,
    string? ExpectedHash = null);

public sealed record PlaylistImportedSummary(
    string Id,
    string Name,
    string Action,
    int Added,
    int Skipped,
    int Total,
    string Warning);

public sealed record PlaylistImportCommitResult(
    IReadOnlyList<PlaylistImportedSummary> Imported,
    bool AcquireRequested = false,
    string AcquireBatchId = "",
    string AcquireBatchName = "",
    int AcquireSubmitted = 0,
    int AcquireExisting = 0,
    int AcquireSkipped = 0,
    int AcquireTotal = 0,
    string AcquireError = "");

public sealed record AcquireBatchCapability(
    bool Supported,
    bool Ready,
    string Error);

public sealed record AcquireBatchModel(
    string BatchId,
    string Name,
    int Total,
    int Existing,
    int AlreadyQueued,
    int Duplicates,
    int Skipped,
    int Retained,
    int Submitted,
    int Imported,
    int PendingScan,
    int Unsynced,
    int Failed,
    bool Finished,
    IReadOnlyList<AcquireTaskItemModel> Tasks,
    IReadOnlyList<AcquireTaskItemModel> RetainedTasks)
{
    public bool IsActive => !Finished || RetainedTasks.Any(t =>
        t.Outcome is AcquireOutcome.Queued or AcquireOutcome.Downloading or AcquireOutcome.Tagging or AcquireOutcome.Scanning);

    public string SummaryText()
    {
        if (Submitted > 0)
        {
            var imported = Imported + Unsynced;
            return Finished
                ? $"已入库 {imported} · 待扫描 {PendingScan} · 未完成 {Failed}"
                : $"已处理 {imported + PendingScan + Failed} / {Submitted}";
        }
        var parts = new List<string>();
        if (Existing > 0) parts.Add($"曲库已有 {Existing}");
        if (AlreadyQueued > 0) parts.Add($"已排队 {AlreadyQueued}");
        if (Duplicates > 0) parts.Add($"重复 {Duplicates}");
        if (Skipped > 0) parts.Add($"需核对 {Skipped}");
        if (Retained > 0) parts.Add($"保留原任务 {Retained}");
        return parts.Count > 0 ? string.Join(" · ", parts) : "本次没有新增任务";
    }
}
