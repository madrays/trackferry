using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

/// <summary>加入歌单和新建歌单使用同一组可选位置。管理权只影响删歌等操作。</summary>
public readonly record struct PlaylistTargets(bool Local, bool Server, bool? AutoScan = null, bool AcquireReady = false)
{
    public static async Task<PlaylistTargets> ForAsync(IMusicRepository repository, IReadOnlyList<TrackItem> tracks)
    {
        if (tracks.Count == 0 || tracks.Any(t => !t.CanPlay)) return default;
        if (!tracks.Any(t => t.IsOnlineSource)) return new(true, true);
        return repository is CoreMusicRepository core ? await core.OnlinePlaylistTargetsAsync().ConfigureAwait(false) : new(true, false);
    }

    public bool CanCreateAt(string source) => source == "local" ? Local : Server;
    public bool CanAdd(PlaylistItem list) => !list.IsReadOnly && CanCreateAt(list.SourceKind);

    public Task<PlaylistWriteResult> AddAsync(ITrackFerryApiClient client, TrackItem track, PlaylistItem list)
    {
        if (!track.CanPlay || !CanAdd(list)) return Task.FromResult(PlaylistWriteResult.Unconfirmed([list.Id], "当前无法加入这张歌单"));
        return client.AddTrackToServerPlaylistsAsync([list.Id], track);
    }
}

/// <summary>一次选歌弹窗内，建好歌单后即使加歌失败，重试也沿用同一张。</summary>
public sealed class PlaylistCreations
{
    private readonly Dictionary<(string Source, string Name), PlaylistItem> _created = new();

    public async Task<PlaylistItem> GetOrCreateAsync(string source, string name, Func<Task<PlaylistItem>> create)
    {
        if (_created.TryGetValue((source, name), out var list)) return list;
        return _created[(source, name)] = await create();
    }
}

/// <summary>保留单独的入口。跨曲库同名时，只有明确选了「全部」才一起写入。</summary>
public sealed record PlaylistChoice(string Title, string Detail, IReadOnlyList<PlaylistItem> Lists)
{
    public static string Source(PlaylistItem list)
    {
        var key = list.SourceKind == "server" ? list.Id.Split('~')[0] : list.SourceKind;
        return key == "local" ? "TrackFerry 本地" : SourceNames.Of(key);
    }

    public static IEnumerable<PlaylistChoice> For(IEnumerable<PlaylistItem> playlists)
    {
        foreach (var group in playlists.DistinctBy(l => l.Id).GroupBy(l =>
            string.Join(" ", l.Name.Split((char[]?)null, StringSplitOptions.RemoveEmptyEntries)), StringComparer.OrdinalIgnoreCase))
        {
            var lists = group.ToArray();
            foreach (var list in lists)
                yield return new(list.Name, $"{Source(list)} · {list.DisplayTrackCount} 首", [list]);
            if (lists.Length is > 1 and <= 30)
                yield return new($"{lists[0].Name}（全部 {lists.Length} 张）", string.Join("、", lists.Select(Source)) + " 都加一份", lists);
        }
    }
}
