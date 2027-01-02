namespace TrackFerry.CoreBridge.Models;

public enum SongFilter { All, Library, Missing, Playable }

public static class SongFilters
{
    public static bool Includes(this SongFilter filter, TrackItem song, string query = "")
    {
        var library = !song.IsMissing && !song.IsOnlineSource;
        var matches = filter switch
        {
            SongFilter.Library => library,
            SongFilter.Missing => !library,
            SongFilter.Playable => song.CanPlay,
            _ => true
        };
        return matches && (query.Length == 0 || song.Title.Contains(query, StringComparison.OrdinalIgnoreCase) ||
            song.ArtistName.Contains(query, StringComparison.OrdinalIgnoreCase) ||
            song.AlbumTitle.Contains(query, StringComparison.OrdinalIgnoreCase) ||
            song.PinyinInitials.Contains(query, StringComparison.OrdinalIgnoreCase));
    }
}
