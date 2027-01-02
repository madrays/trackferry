using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Data;

public sealed partial class CoreMusicRepository
{
    public sealed record RelatedSongs(string Label, IReadOnlyList<TrackItem> Songs);

    public async Task<IReadOnlyList<RelatedSongs>> RelatedAsync(TrackItem song, CancellationToken ct)
    {
        var groups = new List<RelatedSongs>();
        var account = AccountGeneration;
        void Check()
        {
            ct.ThrowIfCancellationRequested();
            if (account != AccountGeneration) throw new OperationCanceledException();
        }
        void Add(string label, IEnumerable<TrackItem> candidates)
        {
            var songs = candidates.Where(t => t.CanPlay && t.Id.Length > 0 && t.Id != song.Id).DistinctBy(t => t.Id).Take(24).ToList();
            if (songs.Count > 0) groups.Add(new(label, songs));
        }
        if (!song.IsOnlineSource && song.AlbumId.Length > 0)
            Add("同专辑", await GetAlbumTracksAsync(song.AlbumId, ct));
        Check();
        if (song.ArtistName.Length > 0)
            Add("同歌手", await GetArtistTracksAsync(song.ArtistName, ct));

        foreach (var kind in new[] { "album", "artist" })
        {
            Check();
            if (!HomeControlAllowed || _routeManager.CurrentRoute == NetworkRouteKind.Disconnected) break;
            var name = kind == "album" ? song.AlbumTitle : song.ArtistName;
            if (string.IsNullOrWhiteSpace(name) || kind == "album" && groups.Any(g => g.Label == "同专辑")) continue;
            try
            {
                var found = await SearchOnlineShelvesAsync(kind, name, ct: ct);
                Check();
                var shelf = found.Items.Where(x => x.Name.Equals(name, StringComparison.OrdinalIgnoreCase) &&
                    (kind == "artist" || x.Artist.Equals(song.ArtistName, StringComparison.OrdinalIgnoreCase)))
                    .OrderByDescending(x => x.Source == song.EffectiveSourceKey && (song.Origin.Length == 0 || x.Origin == song.Origin))
                    .FirstOrDefault();
                if (shelf != null && await GetFixedListAsync(shelf.ListId, ct) is { } detail)
                    Add(kind == "artist" ? "热门作品" : "同专辑", detail.Entries.Select(e => e.Track));
            }
            catch (Exception e) when (e is IOException or HttpRequestException or InvalidOperationException) { }
        }
        Check();
        return groups;
    }
}
