using System.Globalization;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.CoreBridge.Mv;

/// <summary>问清单的结果。<c>Tracks</c> 是 null 时说明没变或没问到，保持原样。</summary>
public sealed record MvListAnswer(
    string Tag,
    IReadOnlyCollection<string>? Tracks,
    bool HasVideos = false,
    bool? AdminSupported = null);

/// <summary>
/// 哪些歌有 MV。整份清单一次读回来，之后凭 ETag 问有没有变，不逐首请求。
/// 都在界面线程上用。
/// </summary>
public sealed class MvIndex(Func<string, Task<MvListAnswer>> ask, Func<DateTimeOffset>? now = null)
{
    public static readonly TimeSpan Every = TimeSpan.FromMinutes(5);
    public static readonly TimeSpan AtLeast = TimeSpan.FromSeconds(30);

    private readonly Func<DateTimeOffset> _now = now ?? (() => DateTimeOffset.UtcNow);
    private readonly object _gate = new();
    private readonly Dictionary<string, Task<IReadOnlyList<MvItem>>> _reads = new(StringComparer.Ordinal);
    private readonly Dictionary<string, IReadOnlyList<MvItem>> _items = new(StringComparer.Ordinal);
    private volatile HashSet<string> _tracks = new(StringComparer.Ordinal);
    private string _tag = "";
    private DateTimeOffset _asked = DateTimeOffset.MinValue;
    private int _revision; // 换账号或改配后，之前读取的清单和视频不能再写回缓存
    private readonly Dictionary<string, int> _saving = new(StringComparer.Ordinal);
    private volatile bool _anyVideo;
    private int _adminRevision;
    private bool? _adminSupported;

    public event Action? Changed;

    public bool Has(string? track) => track is not null && _tracks.Contains(track);
    /// <summary>扫到过视频（哪怕一首都没配上），管理员菜单才显示「指定 MV」。</summary>
    public bool AnyVideo => _anyVideo;
    /// <summary>当前服务端是否支持 MV 管理接口（1.31.0 这类旧服务端不支持）。</summary>
    public bool AdminSupported { get { lock (_gate) return _adminSupported == true; } }

    /// <summary>只有曲库里编号为正整数的歌才能指定或更换 MV，在线歌不显示管理项。</summary>
    public static bool CanManageTrack(TrackItem? track) =>
        track is not null && !track.IsOnlineSource &&
        long.TryParse(track.Id, NumberStyles.None, CultureInfo.InvariantCulture, out var id) && id > 0;

    /// <summary>服务端支持管理接口且当前是管理员时，可以对曲库里的歌改配 MV。</summary>
    public bool CanManage(TrackItem? track, bool canSettings) =>
        canSettings && AdminSupported && CanManageTrack(track);

    /// <summary>歌曲右键菜单是否显示「指定 MV / 更换 MV」。</summary>
    public bool WantsManageMenu(TrackItem? track, bool canSettings) =>
        CanManage(track, canSettings) && AnyVideo;

    /// <summary>歌曲右键菜单是否至少有一条 MV 项。</summary>
    public bool WantsMenu(TrackItem? track, bool canSettings) =>
        track is not null && (Has(track.Id) || WantsManageMenu(track, canSettings));

    /// <summary>记录当前服务端是否支持 MV 管理接口（例如设置页读 mv/folders 拿到 200 或 404 时）。</summary>
    public void SetAdminSupported(bool supported)
    {
        lock (_gate)
        {
            _adminRevision++;
            if (_adminSupported == supported) return;
            _adminSupported = supported;
        }
        Changed?.Invoke();
    }

    /// <summary>窗口激活和定期检查共用节流，主动改配始终刷新。</summary>
    public Task RefreshAsync(TimeSpan atLeast) => RefreshCoreAsync(atLeast);
    public Task RefreshAsync() => RefreshCoreAsync(null);

    private async Task RefreshCoreAsync(TimeSpan? atLeast)
    {
        int revision, adminRevision;
        string sendTag;
        lock (_gate)
        {
            var now = _now();
            if (atLeast is { } interval && now >= _asked && now - _asked < interval) return;
            _asked = now;
            revision = ++_revision;
            adminRevision = _adminRevision;
            // 无配对时视频池可能已变，清单的 ETag 不会跟着变。
            sendTag = _tracks.Count == 0 && _anyVideo ? "" : _tag;
        }
        MvListAnswer answer;
        try { answer = await ask(sendTag); }
        catch { return; }
        lock (_gate)
        {
            if (revision != _revision) return;
            var admin = adminRevision == _adminRevision ? answer.AdminSupported ?? _adminSupported : _adminSupported;
            var changed = _adminSupported != admin;
            _adminSupported = admin;
            if (answer.Tracks is { } tracks)
            {
                var any = answer.HasVideos || tracks.Count > 0;
                var same = _tracks.SetEquals(tracks);
                if (!same || answer.Tag.Length == 0 || answer.Tag != _tag)
                {
                    _items.Clear();
                    _reads.Clear();
                }
                _tag = answer.Tag;
                changed |= !same || any != _anyVideo;
                if (!same) _tracks = new(tracks, StringComparer.Ordinal);
                _anyVideo = any;
            }
            if (!changed) return;
        }
        Changed?.Invoke();
    }

    /// <summary>换了账号或服务器：上一家的不能留着，正在问的也不算。</summary>
    public void Reset()
    {
        bool had;
        lock (_gate)
        {
            _revision++;
            _saving.Clear();
            _tag = "";
            _asked = DateTimeOffset.MinValue;
            _items.Clear();
            _reads.Clear();
            had = _tracks.Count > 0 || _anyVideo || _adminSupported is not null;
            _tracks = new(StringComparer.Ordinal);
            _anyVideo = false;
            _adminSupported = null;
        }
        if (had) Changed?.Invoke();
    }

    /// <summary>同一首共用在途读取。换服、换版或指定视频后，旧请求不得再填回缓存。</summary>
    public async Task<IReadOnlyList<MvItem>> ItemsAsync(string track, Func<string, Task<IReadOnlyList<MvItem>>> read)
    {
        Task<IReadOnlyList<MvItem>> pending;
        lock (_gate)
        {
            if (_items.TryGetValue(track, out var known)) return known;
            if (!_reads.TryGetValue(track, out pending!)) _reads[track] = pending = read(track);
        }
        try
        {
            var items = await pending;
            lock (_gate)
            {
                if (_reads.GetValueOrDefault(track) != pending) return _items.GetValueOrDefault(track) ?? [];
                if (items.Count > 0) _items[track] = items;
                return items;
            }
        }
        finally
        {
            lock (_gate)
                if (_reads.GetValueOrDefault(track) == pending) _reads.Remove(track);
        }
    }

    /// <summary>这首的视频打不开或断过：下次重新读。</summary>
    public void Forget(string track) => Remember(track, []);

    /// <summary>刚保存了这首的 MV，把服务端返回的结果记下，省得打开时再问一次。</summary>
    public void Remember(string track, IReadOnlyList<MvItem> items)
    {
        lock (_gate)
        {
            _reads.Remove(track);
            if (items.Count == 0) _items.Remove(track);
            else _items[track] = items;
        }
    }

    /// <summary>保存成功后弹窗就关闭了；刷新清单和检查解码能力期间，同一首歌可能又改配过。</summary>
    public async Task<bool> ApplySavedAsync(string track, IReadOnlyList<MvItem> items, MvController mv, Func<bool> connected)
    {
        int save;
        lock (_gate)
        {
            save = _saving[track] = ++_revision;
            Forget(track);
        }
        bool Latest() => _saving.TryGetValue(track, out var last) && last == save;
        bool Current()
        {
            lock (_gate) return Latest() && connected();
        }
        try
        {
            await RefreshAsync();
            lock (_gate)
            {
                if (!Current()) return false;
                Remember(track, items);
            }
            if (mv.Show?.Track?.Id == track) await mv.ApplyItemsAsync(items, Current);
            return Current();
        }
        finally
        {
            lock (_gate)
                if (Latest()) _saving.Remove(track);
        }
    }
}
