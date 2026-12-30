namespace TrackFerry.CoreBridge.Models;

public sealed class OnlineSearchPreferences
{
    public HashSet<string> ShowRestrictedFor { get; init; } = [];

    public bool ShowsRestricted(string scope) => scope.Length > 0 && ShowRestrictedFor.Contains(scope);

    public bool SetShowRestricted(string scope, bool show) =>
        scope.Length > 0 && (show ? ShowRestrictedFor.Add(scope) : ShowRestrictedFor.Remove(scope));
}

public sealed record OnlineSearchPage(IReadOnlyList<TrackItem> Tracks, int? NextPage, string? Error = null);

/// <summary>每次搜索独立保留平台顺序和原始键。隐藏会员歌曲只改变展示，不改变翻页和去重。</summary>
public sealed class OnlineSearchResults
{
    internal const int MaxPage = 10;
    private readonly HashSet<string> _seen = new(StringComparer.Ordinal);
    private readonly HashSet<TrackItem> _withoutKey = [];
    private readonly List<TrackItem> _all = [];
    private readonly List<TrackItem> _unrestricted = [];

    public SearchResultBundle First { get; }
    public int? NextPage { get; private set; }
    public int RawCount => _all.Count;
    public bool NoMatches => RawCount == 0 && NextPage is null && First.OnlineError is null && PageError is null;
    public bool Loading { get; private set; }
    public string? PageError { get; private set; }
    public bool Retry { get; private set; }

    public OnlineSearchResults(SearchResultBundle first)
    {
        First = first;
        Append(first.OnlineTracks);
        NextPage = NextAfter(1, first.NextOnlinePage);
    }

    private static int? NextAfter(int page, int? next) => next > page && next <= MaxPage ? next : null;

    private void Append(IReadOnlyList<TrackItem> tracks)
    {
        foreach (var track in tracks)
        {
            // 旧数据没有键时只合并完全相同的行，不能把所有空键当成一首歌。
            if (string.IsNullOrWhiteSpace(track.Id) ? !_withoutKey.Add(track) : !_seen.Add(track.Id)) continue;
            _all.Add(track);
            if (!track.Restricted) _unrestricted.Add(track);
        }
    }

    public IReadOnlyList<TrackItem> Visible(bool showRestricted) => showRestricted ? _all : _unrestricted;
    public int HiddenCount(bool showRestricted) => RawCount - Visible(showRestricted).Count;

    public async Task LoadMoreAsync(Func<string, int, CancellationToken, Task<OnlineSearchPage>> fetch, CancellationToken ct)
    {
        if (Loading || NextPage is not { } page || ct.IsCancellationRequested) return;
        Loading = true;
        Retry = false;
        PageError = null;
        try
        {
            var next = await fetch(First.Query, page, ct);
            if (ct.IsCancellationRequested) return;
            PageError = next.Error;
            var before = _all.Count;
            Append(next.Tracks);
            // 报错且没有新歌时允许重试原页。成功时即使整页重复，也按服务端页码翻页。
            Retry = before == _all.Count && PageError is not null;
            if (!Retry) NextPage = NextAfter(page, next.NextPage);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
        catch (InvalidOperationException error)
        {
            PageError = error.Message;
            Retry = true;
        }
        finally { Loading = false; }
    }
}

/// <summary>闹钟搜索保留不可用的结果行，但只有能播放的歌才提供单曲选项。</summary>
public sealed record AlarmSearchHit(string Display, AlarmSourceOption? Song)
{
    public static IReadOnlyList<AlarmSearchHit> ForResults(IReadOnlyList<TrackItem> local, IReadOnlyList<TrackItem> online) =>
        local.Where(t => t.CanPlay).Select(t => FromTrack(t, online: false))
            .Concat(online.Select(t => FromTrack(t, online: true))).ToList();

    private static AlarmSearchHit FromTrack(TrackItem track, bool online)
    {
        var option = AlarmSourceOption.FromSong(track, online);
        var display = option.Display ?? option.Label;
        return track.CanPlay ? new(display, option) : new($"{display} · {track.AudioSpecLabel}", null);
    }
}
