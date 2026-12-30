using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.State;

// 历史只留可重新搜索的文字和歌曲身份，不保存音频地址或旧的可播放状态。
public sealed class SearchJournal(string directory)
{
    public sealed record Played(string Id, string Source, string Title, string Artist)
    {
        public string Query => $"{Title} {Artist}".Trim();
        public string Label => $"{Title} · {Artist} · {Source}";
    }
    public sealed record History(string[] Queries, Played[] Songs);
    private readonly object _gate = new();
    public event Action? Changed;

    private string FileFor(string scope) =>
        Path.Combine(directory, Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(scope))) + ".json");

    public History Read(string scope)
    {
        lock (_gate)
        {
            if (scope.Length != 0)
            {
                try
                {
                    var file = FileFor(scope);
                    if (File.Exists(file) && JsonSerializer.Deserialize<History>(File.ReadAllText(file)) is
                        { Queries: not null, Songs: not null } history) return history;
                }
                catch (Exception e) when (e is IOException or UnauthorizedAccessException or JsonException) { }
            }
            return new([], []);
        }
    }

    private void Change(string scope, Func<History, History> edit)
    {
        if (scope.Length == 0) return;
        lock (_gate)
        {
            try
            {
                var next = edit(Read(scope));
                var path = FileFor(scope);
                Directory.CreateDirectory(directory);
                File.WriteAllText(path + ".tmp", JsonSerializer.Serialize(next));
                File.Move(path + ".tmp", path, true);
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { return; }
        }
        Changed?.Invoke();
    }

    public void Search(string scope, string query)
    {
        var term = query.Trim();
        if (term.Length == 0) return;
        Change(scope, h => h with { Queries = [term, .. h.Queries.Where(q => !string.Equals(term, q, StringComparison.OrdinalIgnoreCase)).Take(19)] });
    }

    public void Confirm(string scope, TrackItem item)
    {
        if (!item.CanPlay || item.Id.Length == 0 || item.Id.Contains("://")) return;
        var song = new Played(item.Id, item.SourceTag, item.Title, item.ArtistName);
        Change(scope, h => h with { Songs = [song, .. h.Songs.Where(s => s.Id != song.Id || s.Source != song.Source).Take(19)] });
    }

    public void Clear(string scope, bool songs) =>
        Change(scope, h => songs ? h with { Songs = [] } : h with { Queries = [] });
}
