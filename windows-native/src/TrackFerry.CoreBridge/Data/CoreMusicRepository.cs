using System.Net.Http.Headers;
using System.Text;
using System.Text.Json;
using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Lyrics;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Native;

namespace TrackFerry.CoreBridge.Data;

/// <summary>
/// 正式连接仓储（1:1 对齐 Go internal/api/client*.go）：
/// - 优先与 Rust tf_core.dll 通信，同时完整实现 /api/client/v1/* 分页同步、双鉴权配对、全量搜索、热评、榜单、输出与接力；
/// - 真实连服时不再混用沙盒假数据，仅在未连服时提供本地演示仓储兜底。
/// </summary>
public sealed partial class CoreMusicRepository : IMusicRepository, IDisposable
{
    private static readonly JsonSerializerOptions s_jsonOptions = new()
    {
        PropertyNameCaseInsensitive = true,
    };

    private readonly SafeTfCoreHandle? _coreHandle;
    private readonly SandboxMusicRepository _fallback;
    private readonly NetworkRouteManager _routeManager;
    private readonly string _dataDirectory;
    private volatile string _mediaRoot;
    public string MediaRoot => _mediaRoot;
    public string StreamCacheDirectory => Path.Combine(_mediaRoot, "stream-cache");
    private string LocationFile => Path.Combine(_dataDirectory, "media-location.txt");
    private readonly string _deviceName;
    private readonly HttpClient _http;
    private readonly HttpClient _mediaHttp;
    private readonly HttpClient _preloadHttp;
    public PlaybackCache PlaybackCache { get; }
    private ITrackFerryApiClient? _apiClient;
    private ServerEndpointConfig? _serverConfig;
    private volatile bool _disposed;

    // 增量分页同步状态与持久化快照（失败时完整保留原曲库，不留下残缺数据）
    private readonly SemaphoreSlim _syncGate = new(1, 1);
    private DateTimeOffset _lastSyncAt = DateTimeOffset.MinValue;
    private long _syncVersion;
    private string _catalogTag = string.Empty;
    private List<TrackItem> _cachedTracks = new();
    private List<AlbumItem> _cachedAlbums = new();
    private List<ArtistItem> _cachedArtists = new();
    private HashSet<string> _favoriteTrackIds = new(StringComparer.OrdinalIgnoreCase);
    private readonly System.Collections.Concurrent.ConcurrentDictionary<string, bool> _confirmedFavorites = new(StringComparer.OrdinalIgnoreCase);
    private string? _deviceToken;
    private int _revocationNotified;
    private bool _snapshotLoaded;
    private volatile bool _homeControlAllowed = true;
    public bool HomeControlAllowed
    {
        get => _homeControlAllowed;
        set => _homeControlAllowed = value;
    }

    private sealed class LibrarySnapshotDto
    {
        public string ServerKey { get; set; } = string.Empty;
        public long Version { get; set; }
        public string CatalogTag { get; set; } = string.Empty;
        public List<TrackItem> Tracks { get; set; } = new();
        public List<AlbumItem> Albums { get; set; } = new();
        public List<ArtistItem> Artists { get; set; } = new();
    }

    public event EventHandler<string>? TokenRevoked;

    /// <summary>后台同步拿到了新曲目、专辑或歌单时触发（在线程池上），页面收到后自己重画。</summary>
    public event EventHandler? LibraryChanged;

    private Task _snapshotTask = Task.CompletedTask;
    private int _backgroundSyncing;
    private List<PlaylistItem>? _cachedPlaylists;
    private int _playlistsRefreshing;
    /// <summary>本机改了歌单（新建、加歌）后丢掉缓存，下次直接读新的。</summary>
    private void ForgetPlaylists() => _cachedPlaylists = null;

    public void NotifyFoldersChanged() => LibraryChanged?.Invoke(this, EventArgs.Empty);

    public void NotifyPlaylistsChanged()
    {
        ForgetPlaylists();
        LibraryChanged?.Invoke(this, EventArgs.Empty);
    }

    public bool HasNativeCore => _coreHandle is not null && !_coreHandle.IsInvalid;
    // 正式连接仓储永不自动退回沙盒假数据；演示模式只能由用户主动切换到 SandboxMusicRepository。
    public bool IsSandboxMode => false;
    public long SyncVersion => _syncVersion;
    public string CatalogTag => _catalogTag;
    public FaultInjectionConfig FaultConfig => _fallback.FaultConfig;

    private string LibrarySnapshotPath => Path.Combine(_dataDirectory, "library-snapshot.json");

    public CoreMusicRepository(
        string dataDirectory,
        string deviceName,
        NetworkRouteManager routeManager,
        SandboxMusicRepository? fallback = null)
        : this(dataDirectory, deviceName, routeManager, fallback, null) { }

    internal CoreMusicRepository(string dataDirectory, string deviceName, NetworkRouteManager routeManager,
        SandboxMusicRepository? fallback, HttpMessageHandler? handler, TimeProvider? timeProvider = null)
    {
        PlaybackCache = new(this, timeProvider);
        _dataDirectory = string.IsNullOrWhiteSpace(dataDirectory) ? AppContext.BaseDirectory : dataDirectory;
        _mediaRoot = _dataDirectory;
        try
        {
            if (File.Exists(LocationFile))
            {
                var saved = File.ReadAllText(LocationFile);
                if (Path.IsPathFullyQualified(saved) && Directory.Exists(saved)) _mediaRoot = saved;
            }
        }
        catch (IOException) { }
        catch (UnauthorizedAccessException) { }
        _deviceName = string.IsNullOrWhiteSpace(deviceName) ? Environment.MachineName : deviceName;
        _routeManager = routeManager;
        _routeManager.RouteChanged += OnPlaybackRouteChanged;
        _fallback = fallback ?? new SandboxMusicRepository();
        _http = handler is null ? new HttpClient() : new HttpClient(handler, false);
        _http.Timeout = TimeSpan.FromSeconds(15);
        _mediaHttp = handler is null ? new HttpClient() : new HttpClient(handler, false);
        _mediaHttp.Timeout = Timeout.InfiniteTimeSpan;
        // 预取带成员核对头，不跟随重定向。拒收超限响应时也不继续排空响应体。
        _preloadHttp = new HttpClient(handler ?? new SocketsHttpHandler
        {
            AllowAutoRedirect = false, UseCookies = false, MaxResponseDrainSize = 0
        }, handler is null) { Timeout = Timeout.InfiniteTimeSpan };
        PlaybackCache.RemoveOrphans();
        RequestStreamTrim();

        if (handler is null && TfCoreNative.IsAvailable)
        {
            var ptr = TfCoreNative.tf_core_create(dataDirectory);
            if (ptr != IntPtr.Zero)
            {
                _coreHandle = new SafeTfCoreHandle(ptr);
            }
        }
    }

    public bool ConfigureServer(ServerEndpointConfig config, NetworkRouteManager.Probe? route = null)
    {
        var prevServerKey = CurrentServerKey();
        if (_serverConfig?.ServerId != config.ServerId || _serverConfig?.DeviceToken != config.DeviceToken)
        {
            Interlocked.Increment(ref _accountGeneration);
            PlaybackCache.Bind("");
            _favoriteTrackIds.Clear();
            _confirmedFavorites.Clear();
        }
        else if (_serverConfig != config) PlaybackCache.Reset(routeChanged: true);
        _serverConfig = config;
        _deviceToken = string.IsNullOrWhiteSpace(config.DeviceToken) ? null : config.DeviceToken.Trim();
        Interlocked.Exchange(ref _revocationNotified, 0);
        _routeManager.Configure(config, route);

        var nextServerKey = CurrentServerKey();
        if (!string.Equals(prevServerKey, nextServerKey, StringComparison.OrdinalIgnoreCase))
        {
            _lastSyncAt = DateTimeOffset.MinValue;
            _offlineTrackCursors = new();
            _syncVersion = 0;
            _mirrorTrackCount = 0;
            _catalogTag = string.Empty;
            // 换新列表而不是原地清空：后台读快照或同步的线程可能还拿着旧列表
            _cachedTracks = new List<TrackItem>();
            _cachedAlbums = new List<AlbumItem>();
            _cachedArtists = new List<ArtistItem>();
            _favoriteTrackIds.Clear();
            _confirmedFavorites.Clear();
            _cachedPlaylists = null;
            _snapshotLoaded = false;
            StartSnapshotLoad(nextServerKey);
        }
        else if (!_snapshotLoaded)
        {
            StartSnapshotLoad(nextServerKey);
        }

        // 严禁把令牌写入 HttpClient.DefaultRequestHeaders，改为每个请求按同源 Origin 动态附带。
        _http.DefaultRequestHeaders.Authorization = null;
        _mediaHttp.DefaultRequestHeaders.Authorization = null;

        if (!HasNativeCore) return true;

        var profileJson = JsonSerializer.Serialize(new
        {
            id = string.IsNullOrWhiteSpace(config.ServerId) ? "default" : config.ServerId,
            name = string.IsNullOrWhiteSpace(config.InstanceName) ? "TrackFerry" : config.InstanceName,
            lan_url = string.IsNullOrWhiteSpace(config.LanUrl) ? null : config.LanUrl.TrimEnd('/'),
            wan_url = string.IsNullOrWhiteSpace(config.WanUrl) ? null : config.WanUrl.TrimEnd('/'),
            server_id = string.IsNullOrWhiteSpace(config.ServerId) ? null : config.ServerId,
            token = string.IsNullOrWhiteSpace(config.DeviceToken) ? null : config.DeviceToken.Trim(),
            device_id = $"win-{_deviceName}",
            device_name = _deviceName,
            device_kind = "desktop",
            lan_quality = "original",
            wan_quality = config.WanQuality switch
            {
                AudioQuality.Original => "original",
                AudioQuality.High320 => "320",
                AudioQuality.Low128 => "128",
                _ => "192"
            },
            manual_quality_override = (string?)null
        });

        var resp = TfCoreNative.ConsumeJsonString(TfCoreNative.tf_core_configure_server(_coreHandle!, profileJson));
        return IsEnvelopeOk(resp);
    }

    // ==================== P1: 客户端认证与 6 位码配对（严格对齐 internal/api/client_auth.go） ====================

    public sealed record ServerProbeStatus(
        bool Reachable,
        bool SetupRequired,
        string ServerId,
        string InstanceName,
        string Version,
        string Error,
        bool MultiUser = false,
        bool SupportsUsers = false);

    /// <summary>
    /// 探测指定地址是否为 TrackFerry 服务端以及是否尚未初始化管理密码（setup_required）、是否启用多用户。
    /// </summary>
    public async Task<ServerProbeStatus> ProbeServerStatusAsync(string baseUrl, CancellationToken ct = default)
    {
        var clean = baseUrl.Trim().TrimEnd('/');
        if (string.IsNullOrWhiteSpace(clean))
        {
            return new ServerProbeStatus(false, false, "", "", "", "服务器地址不能为空");
        }
        try
        {
            using var pingReq = new HttpRequestMessage(HttpMethod.Get, $"{clean}/api/client/v1/ping");
            using var pingResp = await _http.SendAsync(pingReq, ct).ConfigureAwait(false);
            if (!pingResp.IsSuccessStatusCode)
            {
                return new ServerProbeStatus(false, false, "", "", "", $"服务器响应 {(int)pingResp.StatusCode}");
            }
            var pingText = await pingResp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            using var pingDoc = JsonDocument.Parse(pingText);
            var pr = pingDoc.RootElement;
            var serverId = GetStr(pr, "server_id") ?? "";
            var name = GetStr(pr, "name") ?? "TrackFerry";
            var version = GetStr(pr, "version") ?? "";
            var multiUser = GetBool(pr, "multi_user");
            var supportsUsers = pr.TryGetProperty("capabilities", out var capsEl) &&
                                capsEl.ValueKind == JsonValueKind.Object &&
                                GetBool(capsEl, "users");

            var setupRequired = false;
            try
            {
                using var sessReq = new HttpRequestMessage(HttpMethod.Get, $"{clean}/api/session");
                using var sessResp = await _http.SendAsync(sessReq, ct).ConfigureAwait(false);
                if (sessResp.IsSuccessStatusCode)
                {
                    var sessText = await sessResp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
                    using var sessDoc = JsonDocument.Parse(sessText);
                    setupRequired = GetBool(sessDoc.RootElement, "setup_required");
                    if (!multiUser) multiUser = GetBool(sessDoc.RootElement, "multi_user");
                }
            }
            catch { }

            return new ServerProbeStatus(true, setupRequired, serverId, name, version, "", multiUser, supportsUsers);
        }
        catch (Exception ex)
        {
            return new ServerProbeStatus(false, false, "", "", "", $"无法连接服务器：{ex.Message}");
        }
    }

    /// <summary>
    /// 首次初始化服务端管理密码（POST /api/setup，携带启动码与新密码）。
    /// </summary>
    public async Task<(bool Ok, string Error)> SetupAdminPasswordAsync(
        string baseUrl,
        string setupCode,
        string password,
        CancellationToken ct = default)
    {
        try
        {
            var url = $"{baseUrl.Trim().TrimEnd('/')}/api/setup";
            using var req = new HttpRequestMessage(HttpMethod.Post, url)
            {
                Content = new StringContent(
                    JsonSerializer.Serialize(new { setup_code = setupCode.Trim(), password }),
                    Encoding.UTF8,
                    "application/json")
            };
            req.Headers.Add("X-Requested-With", "trackferry");
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            var text = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                return (false, ExtractServerError(text) ?? $"设置管理密码失败 ({(int)resp.StatusCode})");
            }
            return (true, string.Empty);
        }
        catch (Exception ex)
        {
            return (false, $"请求失败：{ex.Message}");
        }
    }

    public async Task<(bool Ok, string? Token, string? ServerId, string Error, bool SetupRequired)> AuthWithPasswordAsync(
        string baseUrl,
        string adminPassword,
        string deviceName,
        CancellationToken ct = default,
        string? username = null)
    {
        try
        {
            var url = $"{baseUrl.TrimEnd('/')}/api/client/v1/auth";
            var payload = new Dictionary<string, object?>
            {
                ["password"] = adminPassword,
                ["device_name"] = string.IsNullOrWhiteSpace(deviceName) ? _deviceName : deviceName.Trim(),
                ["platform"] = "desktop",
                ["os_version"] = Environment.OSVersion.VersionString,
                ["app_version"] = "1.20.0"
            };
            if (!string.IsNullOrWhiteSpace(username))
            {
                payload["username"] = username.Trim();
            }
            using var req = new HttpRequestMessage(HttpMethod.Post, url)
            {
                Content = new StringContent(JsonSerializer.Serialize(payload), Encoding.UTF8, "application/json")
            };
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            var text = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                var setupReq = (int)resp.StatusCode == 409 &&
                               text.Contains("setup_required", StringComparison.OrdinalIgnoreCase);
                var err = ExtractServerError(text) ?? $"认证失败 ({(int)resp.StatusCode})";
                return (false, null, null, err, setupReq);
            }
            using var doc = JsonDocument.Parse(text);
            var r = doc.RootElement;
            return (true, GetStr(r, "token"), GetStr(r, "server_id"), string.Empty, false);
        }
        catch (Exception ex)
        {
            return (false, null, null, $"连接失败：{ex.Message}", false);
        }
    }

    public async Task<(bool Ok, string? PairId, string? Code, string Error)> StartSixDigitPairAsync(string baseUrl, string deviceName, CancellationToken ct = default)
    {
        try
        {
            var url = $"{baseUrl.TrimEnd('/')}/api/client/v1/pair";
            var payload = new
            {
                device_name = string.IsNullOrWhiteSpace(deviceName) ? _deviceName : deviceName.Trim(),
                platform = "desktop",
                os_version = Environment.OSVersion.VersionString,
                app_version = "1.20.0"
            };
            using var req = new HttpRequestMessage(HttpMethod.Post, url)
            {
                Content = new StringContent(JsonSerializer.Serialize(payload), Encoding.UTF8, "application/json")
            };
            using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
            var text = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                return (false, null, null, ExtractServerError(text) ?? $"发起配对失败 ({(int)resp.StatusCode})");
            }
            using var doc = JsonDocument.Parse(text);
            var r = doc.RootElement;
            return (true, GetStr(r, "id"), GetStr(r, "code"), string.Empty);
        }
        catch (Exception ex)
        {
            return (false, null, null, $"请求失败：{ex.Message}");
        }
    }

    public async Task<(string Status, string? Token, string? ServerId)> PollSixDigitPairAsync(string baseUrl, string pairId, CancellationToken ct = default)
    {
        try
        {
            var url = $"{baseUrl.TrimEnd('/')}/api/client/v1/pair/{Uri.EscapeDataString(pairId)}";
            using var resp = await _http.GetAsync(url, ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode) return ("failed", null, null);
            var text = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            using var doc = JsonDocument.Parse(text);
            var r = doc.RootElement;
            return (GetStr(r, "status") ?? "pending", GetStr(r, "token"), GetStr(r, "server_id"));
        }
        catch
        {
            return ("pending", null, null);
        }
    }

    public void UpdateFaultConfig(FaultInjectionConfig config) => _fallback.UpdateFaultConfig(config);

    private string? ActiveBaseUrl => _routeManager.ActiveBaseUrl?.TrimEnd('/');

    private List<Uri> AllowedServerOrigins()
    {
        var origins = new List<Uri>(3);
        void Add(string? raw)
        {
            var uri = ServerAuthGuard.TryParseOrigin(raw);
            if (uri is not null && !ServerAuthGuard.IsSameOriginOfAny(uri, origins))
            {
                origins.Add(uri);
            }
        }
        Add(ActiveBaseUrl);
        Add(_serverConfig?.LanUrl);
        Add(_serverConfig?.WanUrl);
        return origins;
    }

    private (HttpRequestMessage Req, string? SentToken) CreateAuthorizedRequest(HttpMethod method, string fullUrl)
    {
        var req = new HttpRequestMessage(method, fullUrl);
        var sent = ServerAuthGuard.AttachBearerIfSameOrigin(req, _deviceToken, AllowedServerOrigins());
        return (req, sent);
    }

    public string? GetStreamBearer(string url)
    {
        var (request, bearer) = CreateAuthorizedRequest(HttpMethod.Get, url);
        request.Dispose();
        return bearer;
    }

    public string StreamCacheNamespace => CurrentServerKey();

    private void CheckTokenRejection(HttpResponseMessage resp, string? sentToken)
    {
        if (ServerAuthGuard.IsTokenRejection(resp, sentToken, _deviceToken, AllowedServerOrigins()))
        {
            if (Interlocked.Exchange(ref _revocationNotified, 1) == 0)
            {
                TokenRevoked?.Invoke(this, "此设备已被移除或登录已失效，请重新登录。");
            }
        }
    }

    private async Task<JsonDocument?> GetClientV1Async(string path, CancellationToken ct)
    {
        var baseUrl = ActiveBaseUrl;
        if (string.IsNullOrWhiteSpace(baseUrl)) return null;
        try
        {
            var (req, sentToken) = CreateAuthorizedRequest(HttpMethod.Get, $"{baseUrl}{path}");
            using (req)
            using (var resp = await _http.SendAsync(req, ct).ConfigureAwait(false))
            {
                CheckTokenRejection(resp, sentToken);
                if (!resp.IsSuccessStatusCode) return null;
                var text = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
                return string.IsNullOrWhiteSpace(text) ? null : JsonDocument.Parse(text);
            }
        }
        catch
        {
            return null;
        }
    }

    // 搜索和歌单详情要区分“没读到”和“读到了空列表”，并保留服务端给用户的原因。
    private async Task<JsonDocument> GetRequiredObjectAsync(string path, CancellationToken ct)
    {
        var (ok, body) = await SendClientV1Async(HttpMethod.Get, path, null, ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        if (string.IsNullOrWhiteSpace(body)) throw new InvalidOperationException("服务器没有回应");
        try
        {
            var doc = JsonDocument.Parse(body);
            if (ok && doc.RootElement.ValueKind == JsonValueKind.Object) return doc;
            using (doc)
            {
                var reason = doc.RootElement.ValueKind == JsonValueKind.Object ? GetStr(doc.RootElement, "message") : null;
                throw new InvalidOperationException(string.IsNullOrWhiteSpace(reason) ? "服务器未返回有效数据" : reason);
            }
        }
        catch (JsonException) { throw new InvalidOperationException("服务器返回的数据格式不正确"); }
    }

    private async Task<(bool Ok, string Body)> SendClientV1Async(HttpMethod method, string path, object? body, CancellationToken ct)
    {
        var baseUrl = ActiveBaseUrl;
        if (string.IsNullOrWhiteSpace(baseUrl)) return (false, string.Empty);
        try
        {
            var (req, sentToken) = CreateAuthorizedRequest(method, $"{baseUrl}{path}");
            using (req)
            {
                if (body is not null)
                    req.Content = new StringContent(JsonSerializer.Serialize(body), Encoding.UTF8, "application/json");
                using var resp = await _http.SendAsync(req, ct).ConfigureAwait(false);
                CheckTokenRejection(resp, sentToken);
                return (resp.IsSuccessStatusCode, await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false));
            }
        }
        catch { return (false, string.Empty); }
    }

    // ==================== P9: 版本号增量同步 + catalog_tag + 失败保留原曲库 ====================

    private string CurrentServerKey()
    {
        if (!string.IsNullOrWhiteSpace(_serverConfig?.ServerId)) return _serverConfig.ServerId.Trim();
        if (!string.IsNullOrWhiteSpace(_serverConfig?.LanUrl)) return _serverConfig.LanUrl.Trim().TrimEnd('/');
        if (!string.IsNullOrWhiteSpace(_serverConfig?.WanUrl)) return _serverConfig.WanUrl.Trim().TrimEnd('/');
        return "default";
    }

    /// <summary>整份曲库快照可能有几十 MB，放到线程池上读，不卡界面；取数前会先等它读完。</summary>
    private void StartSnapshotLoad(string expectedServerKey)
    {
        _snapshotLoaded = true;
        _snapshotTask = Task.Run(() =>
        {
            var sqlite = OpenMirror(expectedServerKey);
            if (sqlite is null) TryLoadLibrarySnapshot(expectedServerKey);
            else LoadMirrorMetadata(sqlite, expectedServerKey);
            // 页面可能在快照读完前就取过一次空数据，读完通知它们重画
            if (CachedLibraryCount > 0) LibraryChanged?.Invoke(this, EventArgs.Empty);
        });
    }

    private void TryLoadLibrarySnapshot(string expectedServerKey)
    {
        _snapshotLoaded = true;
        try
        {
            if (!File.Exists(LibrarySnapshotPath)) return;
            var dto = JsonSerializer.Deserialize<LibrarySnapshotDto>(File.ReadAllText(LibrarySnapshotPath));
            if (dto is null || !string.Equals(dto.ServerKey, expectedServerKey, StringComparison.OrdinalIgnoreCase)) return;
            _syncVersion = dto.Version;
            _catalogTag = dto.CatalogTag ?? string.Empty;
            _cachedTracks = dto.Tracks ?? new List<TrackItem>();
            _cachedAlbums = dto.Albums ?? new List<AlbumItem>();
            _cachedArtists = dto.Artists ?? new List<ArtistItem>();
            _favoriteTrackIds = _cachedTracks.Where(t => t.IsFavorite).Select(t => t.Id).ToHashSet(StringComparer.OrdinalIgnoreCase);
        }
        catch { }
    }

    private void SaveLibrarySnapshot()
    {
        try
        {
            Directory.CreateDirectory(_dataDirectory);
            var dto = new LibrarySnapshotDto
            {
                ServerKey = CurrentServerKey(),
                Version = _syncVersion,
                CatalogTag = _catalogTag,
                Tracks = _cachedTracks,
                Albums = _cachedAlbums,
                Artists = _cachedArtists
            };
            var tmp = LibrarySnapshotPath + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(dto));
            File.Move(tmp, LibrarySnapshotPath, overwrite: true);
        }
        catch { }
    }

    public async Task<bool> SyncLibraryNowAsync(bool forceFull = false, CancellationToken ct = default)
    {
        if (forceFull)
        {
            await _syncGate.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                _lastSyncAt = DateTimeOffset.MinValue;
            }
            finally
            {
                _syncGate.Release();
            }
        }
        return await EnsureLibrarySyncedInternalAsync(forceFull, ct).ConfigureAwait(false);
    }

    private Task EnsureLibrarySyncedAsync(CancellationToken ct) =>
        EnsureLibrarySyncedInternalAsync(forceFull: false, ct, allowStale: true);

    /// <summary>
    /// 手里有曲库时先把它交出去、后台去同步（同步到新东西再发 LibraryChanged）；
    /// 只有一首都没有时才等网络。这样打开和切页都不用等同步。
    /// </summary>
    private async Task<bool> EnsureLibrarySyncedInternalAsync(bool forceFull, CancellationToken ct, bool allowStale = false)
    {
        if (!_snapshotLoaded)
        {
            StartSnapshotLoad(CurrentServerKey());
        }
        await _snapshotTask.ConfigureAwait(false);
        if (string.IsNullOrWhiteSpace(ActiveBaseUrl)) return false;
        var serverKey = CurrentServerKey();
        if (OpenMirror(serverKey) is { } mirror)
        {
            return await SyncMirrorAsync(mirror, serverKey, forceFull, allowStale, ct).ConfigureAwait(false);
        }
        if (!forceFull && _cachedTracks.Count > 0 && DateTimeOffset.UtcNow - _lastSyncAt < TimeSpan.FromSeconds(45))
        {
            return true;
        }
        if (allowStale && !forceFull && _cachedTracks.Count > 0)
        {
            StartBackgroundSync();
            return true;
        }

        await _syncGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (!forceFull && _cachedTracks.Count > 0 && DateTimeOffset.UtcNow - _lastSyncAt < TimeSpan.FromSeconds(45))
            {
                return true;
            }

            var startSince = forceFull ? 0L : _syncVersion;
            // 手里没有专辑或歌手（旧快照、上次被清空）时不报标记，让服务端把整份目录重发一次
            var sentCatalog = forceFull || _cachedAlbums.Count == 0 || _cachedArtists.Count == 0 ? string.Empty : _catalogTag;
            var isFullSync = startSince == 0L;

            // 在临时副本中完成整轮增量/全量同步；任何一页失败直接返回 false，绝不污染已有曲库。
            var stagingMap = isFullSync
                ? new Dictionary<string, TrackItem>(StringComparer.OrdinalIgnoreCase)
                : _cachedTracks.ToDictionary(t => t.Id, StringComparer.OrdinalIgnoreCase);
            var stagingOrder = isFullSync
                ? new List<string>()
                : _cachedTracks.Select(t => t.Id).ToList();
            List<AlbumItem>? nextAlbums = null;
            List<ArtistItem>? nextArtists = null;
            var nextCatalogTag = _catalogTag;
            var nextVersion = _syncVersion;

            long cursor = 0;
            const int maxPages = 120;
            var completed = false;

            for (var page = 0; page < maxPages; page++)
            {
                var qs = new StringBuilder($"/api/client/v1/library/sync?since={startSince}&limit=1000");
                if (cursor > 0) qs.Append("&cursor=").Append(cursor);
                if (!string.IsNullOrEmpty(sentCatalog)) qs.Append("&catalog=").Append(Uri.EscapeDataString(sentCatalog));

                JsonDocument? doc = null;
                for (var attempt = 0; attempt < 3 && doc is null; attempt++)
                {
                    if (attempt > 0) await Task.Delay(250 * attempt, ct).ConfigureAwait(false);
                    doc = await GetClientV1Async(qs.ToString(), ct).ConfigureAwait(false);
                    if (Volatile.Read(ref _revocationNotified) == 1) return false;
                }

                // 单页重试后仍失败：立即放弃本轮临时数据，完整保留原曲库！
                if (doc is null) return false;

                using (doc)
                {
                    var root = doc.RootElement;
                    var pageVersion = GetLong(root, "version", nextVersion);
                    var full = GetBool(root, "full_sync");
                    if (page == 0 && full && !isFullSync)
                    {
                        // The server invalidated the old scope or pruned the change log.
                        stagingMap.Clear();
                        stagingOrder.Clear();
                        isFullSync = true;
                    }
                    if (page > 0 && (full != isFullSync || (full && pageVersion != nextVersion))) return false;
                    if (!isFullSync && pageVersion < startSince) return false;
                    nextVersion = pageVersion;

                    if (root.TryGetProperty("tracks", out var tArr) && tArr.ValueKind == JsonValueKind.Array)
                    {
                        var batch = ParseClientTracks(tArr);
                        foreach (var t in batch)
                        {
                            if (!stagingMap.ContainsKey(t.Id))
                            {
                                stagingOrder.Add(t.Id);
                            }
                            stagingMap[t.Id] = t;
                        }
                    }

                    if (root.TryGetProperty("deleted_track_ids", out var delArr) && delArr.ValueKind == JsonValueKind.Array)
                    {
                        foreach (var el in delArr.EnumerateArray())
                        {
                            var delId = el.ValueKind == JsonValueKind.Number
                                ? el.GetInt64().ToString()
                                : el.GetString();
                            if (!string.IsNullOrWhiteSpace(delId))
                            {
                                stagingMap.Remove(delId);
                            }
                        }
                    }

                    // 专辑和歌手只在带 catalog_tag 的那一页里：全量同步是第一页，增量同步是最后一页。
                    // 其余页、以及标记和手里一样时，服务端发的是空清单，不能拿来覆盖，否则曲库墙清零。
                    var tag = GetStr(root, "catalog_tag");
                    if (!string.IsNullOrWhiteSpace(tag))
                    {
                        if (tag != sentCatalog)
                        {
                            nextAlbums = root.TryGetProperty("albums", out var albArr) && albArr.ValueKind == JsonValueKind.Array
                                ? ParseClientAlbums(albArr) : new List<AlbumItem>();
                            nextArtists = root.TryGetProperty("artists", out var artArr) && artArr.ValueKind == JsonValueKind.Array
                                ? ParseClientArtists(artArr) : new List<ArtistItem>();
                        }
                        nextCatalogTag = tag;
                    }

                    var hasMore = GetBool(root, "has_more");
                    var nextCursor = GetLong(root, "next_cursor");
                    if (!hasMore)
                    {
                        completed = true;
                        break;
                    }
                    if (isFullSync)
                    {
                        if (nextCursor <= cursor) return false;
                        cursor = nextCursor;
                    }
                    else
                    {
                        if (pageVersion <= startSince) return false;
                        startSince = pageVersion;
                    }
                }
            }

            if (!completed || serverKey != CurrentServerKey()) return false;

            var mergedTracks = new List<TrackItem>(stagingMap.Count);
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (var id in stagingOrder)
            {
                if (seen.Add(id) && stagingMap.TryGetValue(id, out var item))
                {
                    mergedTracks.Add(item);
                }
            }

            _cachedTracks = mergedTracks;
            if (nextAlbums is not null) _cachedAlbums = nextAlbums;
            if (nextArtists is not null) _cachedArtists = nextArtists;
            _favoriteTrackIds = mergedTracks.Where(t => t.IsFavorite).Select(t => t.Id).ToHashSet(StringComparer.OrdinalIgnoreCase);
            _confirmedFavorites.Clear();
            _syncVersion = nextVersion;
            _catalogTag = nextCatalogTag;
            _lastSyncAt = DateTimeOffset.UtcNow;
            SaveLibrarySnapshot();
            return true;
        }
        finally
        {
            _syncGate.Release();
        }
    }

    /// <summary>连上服务器后调一次：后台增量同步，有变化发 LibraryChanged，不阻塞调用方。</summary>
    public void RefreshInBackground() => StartBackgroundSync();

    private void StartBackgroundSync()
    {
        if (Interlocked.CompareExchange(ref _backgroundSyncing, 1, 0) != 0) return;
        _ = Task.Run(async () =>
        {
            try
            {
                var before = (_syncVersion, _catalogTag, CachedLibraryCount);
                var ok = await EnsureLibrarySyncedInternalAsync(forceFull: false, CancellationToken.None).ConfigureAwait(false);
                if (ok && before != (_syncVersion, _catalogTag, CachedLibraryCount))
                {
                    PlaybackCache.Reset();
                    LibraryChanged?.Invoke(this, EventArgs.Empty);
                }
            }
            catch { }
            finally
            {
                Interlocked.Exchange(ref _backgroundSyncing, 0);
            }
        });
    }

    public async Task<IReadOnlyList<TrackItem>> GetLibraryTracksAsync(CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.GetLibraryTracksAsync(ct).ConfigureAwait(false);
        await EnsureLibrarySyncedAsync(ct).ConfigureAwait(false);
        if (await ReadMirrorListAsync("tracks", ParseMirrorTracks, ct).ConfigureAwait(false) is { } stored)
            return stored;
        return _cachedTracks.ToList();
    }

    private async Task<JsonDocument> FetchFavoritePageAsync(int offset, int limit, string session, CancellationToken ct)
    {
        var doc = await GetRequiredObjectAsync($"/api/client/v1/favorites?from={offset}&limit={limit}", ct).ConfigureAwait(false);
        if (session == SessionKey) return doc;
        doc.Dispose();
        throw new InvalidOperationException("已切换服务器，请重新加载");
    }

    private async Task<(IReadOnlyList<TrackItem> Tracks, int Total)> ReadFavoritePageAsync(
        int offset, int limit, string session, CancellationToken ct)
    {
        using var doc = await FetchFavoritePageAsync(offset, limit, session, ct).ConfigureAwait(false);
        var total = GetInt(doc.RootElement, "total", -1);
        var page = ParseCollection(doc.RootElement);
        return (page.Select(t => t with { IsFavorite = true }).ToArray(), total < 0 ? offset + page.Count : total);
    }

    public Task<(IReadOnlyList<TrackItem> Tracks, int Total)> GetFavoritePageAsync(int offset, int limit, CancellationToken ct = default)
        => ReadFavoritePageAsync(offset, limit, SessionKey, ct);

    public async Task<IReadOnlyList<TrackItem>> GetFavoriteTracksAsync(CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.GetFavoriteTracksAsync(ct).ConfigureAwait(false);
        var list = new List<TrackItem>();
        var session = SessionKey;
        while (true)
        {
            var (page, total) = await ReadFavoritePageAsync(list.Count, 200, session, ct).ConfigureAwait(false);
            list.AddRange(page);
            if (list.Count >= total) break;
            if (page.Count == 0) throw new InvalidOperationException("收藏列表不完整，请刷新");
        }
        _favoriteTrackIds = list.Select(t => t.Id).ToHashSet(StringComparer.OrdinalIgnoreCase);
        _confirmedFavorites.Clear();
        return list;
    }

    public async Task<IReadOnlyList<AlbumItem>> GetAlbumsAsync(CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.GetAlbumsAsync(ct).ConfigureAwait(false);
        await EnsureLibrarySyncedAsync(ct).ConfigureAwait(false);
        if (await ReadMirrorListAsync("albums", ParseClientAlbums, ct).ConfigureAwait(false) is { } stored)
            return stored;
        return _cachedAlbums.ToList();
    }

    public async Task<AlbumItem?> GetAlbumAsync(string albumId, CancellationToken ct = default)
    {
        await EnsureLibrarySyncedAsync(ct).ConfigureAwait(false);
        if (await ReadMirrorAsync(new { op = "album", id = albumId }, ct).ConfigureAwait(false) is { } known)
            return known.ValueKind == JsonValueKind.Object ? ParseClientAlbum(known) : null;
        var albums = await GetAlbumsAsync(ct).ConfigureAwait(false);
        return albums.FirstOrDefault(a => a.Id == albumId);
    }

    public async Task<IReadOnlyList<TrackItem>> GetAlbumTracksAsync(string albumId, CancellationToken ct = default)
    {
        await EnsureLibrarySyncedAsync(ct).ConfigureAwait(false);
        if (await ReadMirrorAsync(new { op = "album_tracks", id = albumId }, ct).ConfigureAwait(false) is { } known)
            return ParseMirrorTracks(known);
        var tracks = IsSandboxMode ? await _fallback.GetLibraryTracksAsync(ct).ConfigureAwait(false) : _cachedTracks;
        return tracks.Where(t => t.AlbumId == albumId || string.Equals(t.AlbumTitle, albumId, StringComparison.OrdinalIgnoreCase)).ToList();
    }

    public async Task<IReadOnlyList<ArtistItem>> GetArtistsAsync(CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.GetArtistsAsync(ct).ConfigureAwait(false);
        await EnsureLibrarySyncedAsync(ct).ConfigureAwait(false);
        if (await ReadMirrorListAsync("artists", ParseClientArtists, ct).ConfigureAwait(false) is { } stored)
            return stored;
        return _cachedArtists.ToList();
    }

    public async Task<ArtistItem?> GetArtistAsync(string artistId, CancellationToken ct = default)
    {
        await EnsureLibrarySyncedAsync(ct).ConfigureAwait(false);
        if (await ReadMirrorAsync(new { op = "artist", id = artistId }, ct).ConfigureAwait(false) is { } known)
        {
            if (known.ValueKind == JsonValueKind.Object) return ParseClientArtist(known);
            var byName = await ReadMirrorAsync(new { op = "artist_by_name", name = artistId }, ct).ConfigureAwait(false);
            return byName is { ValueKind: JsonValueKind.Object } artist ? ParseClientArtist(artist) : null;
        }
        var artists = await GetArtistsAsync(ct).ConfigureAwait(false);
        return artists.FirstOrDefault(a => a.Id == artistId || a.Name == artistId);
    }

    // ==================== P7: 歌单读取 guid 主键、trackCount 与真实来源归属 ====================

    /// <summary>
    /// 歌单先交手里的，同时在后台重读一次，读到变化发 LibraryChanged。
    /// 别处（网页、别的设备、本机管理页）改了歌单，下一次取数后马上会被刷新出来。
    /// </summary>
    public async Task<IReadOnlyList<PlaylistItem>> GetPlaylistsAsync(CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.GetPlaylistsAsync(ct).ConfigureAwait(false);
        var cached = _cachedPlaylists;
        if (cached is not null)
        {
            if (Interlocked.CompareExchange(ref _playlistsRefreshing, 1, 0) == 0)
            {
                _ = Task.Run(async () =>
                {
                    try
                    {
                        var fresh = await FetchPlaylistsAsync(CancellationToken.None).ConfigureAwait(false);
                        if (fresh is not null && !fresh.Select(p => (p.Id, p.TrackCount, p.Name, p.CoverUri, p.CanManage, p.IsReadOnly)).SequenceEqual(cached.Select(p => (p.Id, p.TrackCount, p.Name, p.CoverUri, p.CanManage, p.IsReadOnly))))
                        {
                            LibraryChanged?.Invoke(this, EventArgs.Empty);
                        }
                    }
                    catch { }
                    finally { Interlocked.Exchange(ref _playlistsRefreshing, 0); }
                });
            }
            return cached.ToList();
        }
        return (IReadOnlyList<PlaylistItem>?)await FetchPlaylistsAsync(ct).ConfigureAwait(false) ?? Array.Empty<PlaylistItem>();
    }

    /// <summary>从服务端读歌单；读不到返回 null，不动缓存。</summary>
    private async Task<List<PlaylistItem>?> FetchPlaylistsAsync(CancellationToken ct)
    {
        var session = SessionKey;
        using var doc = await GetClientV1Async("/api/client/v1/playlists?source=all", ct).ConfigureAwait(false);
        if (doc is not null && doc.RootElement.TryGetProperty("playlists", out var arr) && arr.ValueKind == JsonValueKind.Array)
        {
            var baseUrl = ActiveBaseUrl ?? "";
            using var covers = await GetClientV1Async("/api/lists/covers", ct).ConfigureAwait(false);
            if (session != SessionKey) return null;
            var custom = covers?.RootElement is { ValueKind: JsonValueKind.Object } data &&
                data.TryGetProperty("ids", out var ids) && ids.ValueKind == JsonValueKind.Array
                ? ids.EnumerateArray().Where(x => x.ValueKind == JsonValueKind.String).Select(x => x.GetString()).ToHashSet() : [];
            var list = new List<PlaylistItem>();
            foreach (var el in arr.EnumerateArray())
            {
                var guid = GetStr(el, "guid") ?? GetStr(el, "id") ?? "";
                var trackCount = GetInt(el, "trackCount", GetInt(el, "track_count", 0));
                var isLocal = GetBool(el, "local");
                var from = GetStr(el, "from") ?? GetStr(el, "source") ?? (isLocal ? "local" : "server");
                var kind = GetStr(el, "kind") ?? "";
                var readOnly = GetBool(el, "read_only") || kind == "mirror" || kind == "chart";
                var coverId = GetStr(el, "coverId") ?? GetStr(el, "cover");
                string? coverUri = null;
                if (!string.IsNullOrWhiteSpace(coverId))
                {
                    coverUri = coverId.StartsWith("http", StringComparison.OrdinalIgnoreCase)
                        ? coverId
                        : (!string.IsNullOrEmpty(baseUrl) ? $"{baseUrl}/api/client/v1/cover/{Uri.EscapeDataString(coverId)}" : null);
                }
                var canManage = ClientPolicy.PlaylistAccess(el.TryGetProperty("can_manage", out var cmEl)
                    ? cmEl.ValueKind != JsonValueKind.False : null);
                var mgrNames = new List<string>();
                if (el.TryGetProperty("managers", out var mgrsEl) && mgrsEl.ValueKind == JsonValueKind.Array)
                {
                    foreach (var m in mgrsEl.EnumerateArray())
                    {
                        var mn = GetStr(m, "name");
                        if (!string.IsNullOrWhiteSpace(mn)) mgrNames.Add(mn);
                    }
                }
                list.Add(new PlaylistItem(
                    Id: guid,
                    Name: GetStr(el, "name") ?? "未命名歌单",
                    Description: from == "local" ? "TrackFerry 本地歌单" : $"来自 {from}",
                    CoverUri: custom.Contains(guid) ? $"{baseUrl}/api/lists/{Uri.EscapeDataString(guid)}/cover" : coverUri,
                    AccentColorRgb: 0x2F7F8A,
                    TrackIds: Array.Empty<string>(),
                    LastPlayedTrackId: null,
                    LastPlayedPosition: TimeSpan.Zero,
                    LastPlayedAt: null,
                    TrackCount: trackCount,
                    SourceKind: isLocal ? "local" : guid.IndexOf('~') is var separator && separator > 0 ? guid[..separator] : from,
                    IsReadOnly: readOnly,
                    CanManage: canManage,
                    ManagersLabel: mgrNames.Count > 0 ? string.Join("、", mgrNames) : "",
                    Deletable: GetBool(el, "deletable")) { CustomCover = custom.Contains(guid) });
            }
            _cachedPlaylists = list;
            return list;
        }
        return null;
    }

    internal async Task<PlaylistTargets> OnlinePlaylistTargetsAsync(CancellationToken ct = default)
    {
        if (!HomeControlAllowed) return new(true, false);
        using var doc = await GetClientV1Async("/api/acquire", ct).ConfigureAwait(false);
        if (!HomeControlAllowed || doc?.RootElement is not { ValueKind: JsonValueKind.Object } root ||
            !root.TryGetProperty("status", out var status) || status.ValueKind != JsonValueKind.Object || !GetBool(status, "ready"))
            return new(true, false);
        if (!root.TryGetProperty("settings", out var settings) || settings.ValueKind != JsonValueKind.Object || !GetBool(settings, "auto_playlist"))
            return new(true, false, AcquireReady: true);
        return new(true, true, settings.TryGetProperty("auto_scan", out var scan) &&
            scan.ValueKind is JsonValueKind.True or JsonValueKind.False ? scan.GetBoolean() : null, AcquireReady: true);
    }

    public async Task<IReadOnlyList<(string Id, string Name)>> GetPlaylistDestinationsAsync(CancellationToken ct = default)
    {
        using var doc = await GetClientV1Async("/api/client/v1/playlists?source=local", ct).ConfigureAwait(false);
        if (doc is null || !doc.RootElement.TryGetProperty("sources", out var sources) || sources.ValueKind != JsonValueKind.Array)
            return [];
        var destinations = new List<(string, string)>();
        foreach (var source in sources.EnumerateArray())
        {
            var id = GetStr(source, "id");
            if (string.IsNullOrWhiteSpace(id) || !GetBool(source, "can_create")) continue;
            destinations.Add((id, GetStr(source, "name") ?? SourceNames.Of(id)));
        }
        return destinations;
    }

    public async Task<PlaylistItem?> GetPlaylistAsync(string playlistId, CancellationToken ct = default)
    {
        var list = await GetPlaylistsAsync(ct).ConfigureAwait(false);
        return list.FirstOrDefault(p => p.Id == playlistId);
    }

    public async Task<IReadOnlySet<string>?> ReadPlaylistMembershipAsync(string id, CancellationToken ct = default)
    {
        using var doc = await GetClientV1Async($"/api/client/v1/playlists/{Uri.EscapeDataString(id)}", ct).ConfigureAwait(false);
        if (doc?.RootElement is not { ValueKind: JsonValueKind.Object } root ||
            !root.TryGetProperty("list", out var list) || list.ValueKind != JsonValueKind.Object ||
            GetStr(list, "guid") != id || GetBool(list, "read_only") || GetStr(list, "kind") is "mirror" or "chart" ||
            !root.TryGetProperty("entries", out var entries) || entries.ValueKind != JsonValueKind.Array ||
            GetInt(root, "total", -1) != entries.GetArrayLength() || GetBool(root, "more")) return null;

        var keys = new HashSet<string>();
        foreach (var entry in entries.EnumerateArray())
        {
            if (entry.ValueKind != JsonValueKind.Object) return null;
            if (entry.TryGetProperty("track", out var track) && track.ValueKind == JsonValueKind.Object &&
                GetLong(track, "id") is > 0 and var number) keys.Add(number.ToString());
            else if (GetStr(entry, "state") is "online" or "missing")
            {
                var key = ListEntryKey(entry, GetStr(entry, "ref") ?? "");
                if (key.Length > 0) keys.Add(key);
            }
            else return null;
        }
        return keys;
    }

    public async Task<IReadOnlyList<TrackItem>> GetPlaylistTracksAsync(string playlistId, CancellationToken ct = default)
    {
        return (await GetPlaylistDetailAsync(playlistId, ct).ConfigureAwait(false)).Tracks;
    }

    public async Task<(IReadOnlyList<TrackItem> Tracks, int Index, TimeSpan Position, bool Ordered, ListAboutModel? About,
        FolderListeningPolicy? Listening, bool? Excluded, bool? CanManage, bool ReadOnly)> GetPlaylistDetailAsync(string playlistId, CancellationToken ct = default)
    {
        if (IsSandboxMode) return (await _fallback.GetPlaylistTracksAsync(playlistId, ct).ConfigureAwait(false), -1, TimeSpan.Zero, false, null, null, null, null, false);
        using var doc = await GetRequiredObjectAsync($"/api/client/v1/playlists/{Uri.EscapeDataString(playlistId)}", ct).ConfigureAwait(false);
        var tracks = ParseCollection(doc.RootElement);
        var (index, position) = ParseResume(doc.RootElement, tracks);
        var root = doc.RootElement;
        bool? Flag(string key) => root.TryGetProperty(key, out var flag) && flag.ValueKind is JsonValueKind.True or JsonValueKind.False
            ? flag.GetBoolean() : null;
        var rules = root.TryGetProperty("listening", out var info) && info.ValueKind == JsonValueKind.Object
            ? new FolderListeningPolicy(ListeningRule(root, "ordered"), ListeningRule(root, "remember"), ListeningRule(root, "by_title")) : null;
        var readOnly = root.TryGetProperty("list", out var list) && list.ValueKind == JsonValueKind.Object &&
            (GetBool(list, "read_only") || GetStr(list, "kind") is "mirror" or "chart");
        return (tracks, index, position, rules?.Ordered == true, ListAboutModel.From(root),
            rules, Flag("random_excluded"), Flag("can_manage"), readOnly);
    }

    public async Task<(IReadOnlyList<TrackItem> Tracks, int Index, TimeSpan Position, bool Remember, bool Ordered, ListAboutModel? About)> GetAlbumDetailAsync(string albumId, CancellationToken ct = default)
    {
        if (IsSandboxMode) return (await GetAlbumTracksAsync(albumId, ct).ConfigureAwait(false), -1, TimeSpan.Zero, false, false, null);
        try
        {
            using var doc = await GetClientV1Async($"/api/client/v1/playlists/{Uri.EscapeDataString($"libalbum:{albumId}")}", ct).ConfigureAwait(false);
            if (doc is not null)
            {
                var tracks = ParseCollection(doc.RootElement);
                var remember = ListeningRule(doc.RootElement, "remember");
                var (index, position) = remember ? ParseResume(doc.RootElement, tracks) : (-1, TimeSpan.Zero);
                return (tracks, index, position, remember, ListeningRule(doc.RootElement, "ordered"), ListAboutModel.From(doc.RootElement));
            }
        }
        catch (OperationCanceledException) { throw; }
        catch
        {
            // 服务端离线或专辑暂未同步时退回本地曲库缓存。
        }
        return (await GetAlbumTracksAsync(albumId, ct).ConfigureAwait(false), -1, TimeSpan.Zero, false, false, null);
    }

    /// <summary>列表自己的播放设置：ordered 按顺序放一次，remember 记住进度。</summary>
    private static bool ListeningRule(JsonElement root, string rule) =>
        root.TryGetProperty("listening", out var listening) && listening.ValueKind == JsonValueKind.Object && GetBool(listening, rule);

    private static (int Index, TimeSpan Position) ParseResume(JsonElement root, IReadOnlyList<TrackItem> tracks)
    {
        if (!root.TryGetProperty("resume", out var resume) || resume.ValueKind != JsonValueKind.Object)
            return (-1, TimeSpan.Zero);
        // 同一首在歌单里可能出现几次：先认服务端给的位置，对不上才按歌去找
        var index = GetInt(resume, "index", -1);
        var trackId = GetLong(resume, "track_id");
        var idText = trackId.ToString();
        if (trackId > 0 && (index < 0 || index >= tracks.Count || tracks[index].Id != idText))
        {
            for (var i = 0; i < tracks.Count; i++)
            {
                if (tracks[i].Id == idText) { index = i; break; }
            }
        }
        if (index >= 0 && index < tracks.Count && !tracks[index].IsMissing)
            return (index, TimeSpan.FromMilliseconds(Math.Clamp(GetLong(resume, "position_ms"), 0, 604800000)));
        return (-1, TimeSpan.Zero);
    }

    private List<TrackItem> ParseCollection(JsonElement root)
    {
        if (root.TryGetProperty("entries", out var entries) && entries.ValueKind == JsonValueKind.Array)
            return ParseListEntries(entries);
        if (root.TryGetProperty("tracks", out var tracks) && tracks.ValueKind == JsonValueKind.Array)
            return ParseClientTracks(tracks);
        throw new InvalidOperationException("服务器未返回曲目清单");
    }

    public void AttachApiClient(ITrackFerryApiClient? apiClient)
    {
        _apiClient = apiClient;
    }

    public async Task<PlaylistItem> CreatePlaylistAsync(string name, string description, CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.CreatePlaylistAsync(name, description, ct).ConfigureAwait(false);
        if (_apiClient is null)
        {
            throw new InvalidOperationException("尚未建立服务端管理会话，无法新建歌单；请在设置页点击「管理员登录」。");
        }
        var (ok, created, message) = await _apiClient.CreateServerPlaylistAsync(name, "local", ct).ConfigureAwait(false);
        if (!ok || created is null)
        {
            throw new InvalidOperationException(string.IsNullOrWhiteSpace(message) ? "服务端新建歌单失败。" : message);
        }
        ForgetPlaylists();
        return created;
    }

    public async Task<ApiActionResult> DeletePlaylistAsync(string playlistId, CancellationToken ct = default)
    {
        if (IsSandboxMode || _apiClient is null) return new ApiActionResult(false, "没有连上服务端，删不了歌单。");
        var result = await _apiClient.DeleteListAsync(playlistId, ct).ConfigureAwait(false);
        if (result.Ok) ForgetPlaylists();
        return result;
    }

    public async Task AddTrackToPlaylistAsync(string playlistId, string trackId, CancellationToken ct = default)
    {
        if (IsSandboxMode)
        {
            await _fallback.AddTrackToPlaylistAsync(playlistId, trackId, ct).ConfigureAwait(false);
            return;
        }
        if (_apiClient is null)
        {
            throw new InvalidOperationException("尚未建立服务端管理会话，无法加入歌单；请在设置页点击「管理员登录」。");
        }
        var track = await GetLocalTrackAsync(trackId, ct).ConfigureAwait(false)
            ?? new TrackItem(trackId, trackId, "", "", "", "", TimeSpan.Zero, "", 0, 0, 0, null, 0, 0, false, false, false, "曲库", "");
        var res = await _apiClient.AddTrackToServerPlaylistsAsync(new[] { playlistId }, track, ct).ConfigureAwait(false);
        if (!res.Ok)
        {
            throw new InvalidOperationException(string.IsNullOrWhiteSpace(res.Message) ? "加入歌单失败。" : res.Message);
        }
        ForgetPlaylists();
    }

    public async Task ReorderPlaylistTrackAsync(string playlistId, int oldIndex, int newIndex, CancellationToken ct = default)
    {
        if (IsSandboxMode)
        {
            await _fallback.ReorderPlaylistTrackAsync(playlistId, oldIndex, newIndex, ct).ConfigureAwait(false);
            return;
        }
        // Go 服务端暂未提供歌单内曲目顺序拖拽重排接口，不向不存在的 /api/client/v1/playlists/{id}/order 发 404 请求
        await Task.CompletedTask;
    }

    // ==================== P8: 歌单进度（int64 track_id / online + session_ms + sampled_ms） ====================

    internal async Task<bool> ReportOnlineProgressAsync(string id, long play, double seconds)
    {
        if (IsSandboxMode || !double.IsFinite(seconds) || seconds < 0) return false;
        var key = id.StartsWith("online:", StringComparison.OrdinalIgnoreCase) ? id[7..] : id;
        var payload = new { online = key, play, position_ms = (long)(seconds * 1000) };
        var (ok, body) = await SendClientV1Async(HttpMethod.Put, "/api/client/v1/online/progress", payload, CancellationToken.None)
            .ConfigureAwait(false);
        if (!ok) return body.Length > 0; // 旧服务不接受这个请求。断线时则留给下一次报告。
        try
        {
            using var doc = JsonDocument.Parse(body);
            return doc.RootElement.ValueKind == JsonValueKind.Object && GetBool(doc.RootElement, "done");
        }
        catch (JsonException) { return true; }
    }

    public Task SavePlaylistProgressAsync(string playlistId, string trackId, TimeSpan position, CancellationToken ct = default)
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        return ReportPlaylistProgressAsync(playlistId, trackId, position, now, now, false, ct);
    }

    public async Task ReportPlaylistProgressAsync(string playlistId, string trackId, TimeSpan position, long sessionMs, long sampledMs, bool finished, CancellationToken ct = default)
    {
        if (IsSandboxMode)
        {
            await _fallback.SavePlaylistProgressAsync(playlistId, trackId, position, ct).ConfigureAwait(false);
            return;
        }
        var body = ClientPolicy.PlaylistProgress(trackId, position, sessionMs, sampledMs, finished)
            ?? throw new InvalidOperationException("无法生成歌单进度");
        var result = await SendClientV1Async(HttpMethod.Put, $"/api/client/v1/playlists/{Uri.EscapeDataString(playlistId)}/progress", body, ct).ConfigureAwait(false);
        if (!result.Ok) throw new InvalidOperationException("歌单播放进度未保存");
    }

    // ==================== P5: 收藏支持位置查询、定点移除与重试 ====================

    private static string StripOnlinePrefix(string trackId) =>
        trackId.StartsWith("online:", StringComparison.OrdinalIgnoreCase) ? trackId[7..] : trackId;

    public string SessionKey => $"{CurrentServerKey()}:{Volatile.Read(ref _accountGeneration)}";

    public bool IsTrackFavorited(TrackItem track)
    {
        if (IsSandboxMode) return _fallback.IsTrackFavorited(track);
        if (_confirmedFavorites.TryGetValue(track.Id, out var confirmed)) return confirmed;
        if (_favoriteTrackIds.Contains(track.Id)) return true;
        return track.IsFavorite;
    }

    public Task<FavoriteState> GetFavoriteStateAsync(TrackItem track, CancellationToken ct = default) =>
        IsSandboxMode ? _fallback.GetFavoriteStateAsync(track, ct) : ReadFavoriteStateAsync(track.Id, SessionKey, ct);

    internal async Task<FavoriteState> ReadFavoriteStateAsync(
        string trackId, string session, CancellationToken ct, FavoriteTrackLink? link = null)
    {
        var key = CurrentServerKey();
        var favKey = StripOnlinePrefix(trackId);
        if (link != null && link.OnlineKey != favKey) throw new InvalidOperationException("歌曲已切换，请重新操作");
        var path = long.TryParse(link?.LibraryId ?? trackId, out var numericId) && numericId > 0
            ? $"/api/library/tracks/{numericId}/favorite"
            : $"/api/library/online/favorite?key={Uri.EscapeDataString(favKey)}";
        using var doc = await GetRequiredObjectAsync(path, ct).ConfigureAwait(false);
        if (session != SessionKey) throw new InvalidOperationException("服务器已切换，请重新加载");
        var state = FavoriteWriteOutcome.ParseState(doc.RootElement);
        // 单曲能识别同一录音的其他版本，只有从首页读收藏才能看到尚未扫入的远端变更。
        var legacy = !doc.RootElement.TryGetProperty("locations", out _);
        var live = await ReadLiveFavoriteAsync(session, favKey, ct, link, legacy).ConfigureAwait(false);
        state = new(state.IsFavorite || live.IsFavorite, state.Locations.UnionBy(live.Locations, l => l.Id).ToArray())
            { TrackLink = live.TrackLink };
        if (!legacy && state.IsFavorite && state.Locations.Count == 0) throw new InvalidOperationException("无法确认收藏位置");
        await RecordConfirmedFavoriteAsync(session, key, trackId, state.IsFavorite, ct).ConfigureAwait(false);
        return state;
    }

    // 写入前要读完所有分页。只核对编号、在线键和位置，不为整份收藏构造播放对象。
    private async Task<FavoriteState> ReadLiveFavoriteAsync(
        string session, string favKey, CancellationToken ct, FavoriteTrackLink? link, bool legacy = false)
    {
        bool Matches(string? id) => id != null && string.Equals(StripOnlinePrefix(id), favKey, StringComparison.OrdinalIgnoreCase);
        var locations = new List<FavoriteLocation>();
        var found = false;
        var offset = 0;
        int? expected = null;
        do
        {
            using var doc = await FetchFavoritePageAsync(offset, 2000, session, ct).ConfigureAwait(false);
            var root = doc.RootElement;
            var total = GetInt(root, "total", -1);
            expected ??= total;
            if (root.TryGetProperty("unavailable", out var u) && u.ValueKind != JsonValueKind.Null &&
                (u.ValueKind != JsonValueKind.Array || u.GetArrayLength() > 0))
                throw new InvalidOperationException("无法读全收藏位置，请稍后再试");
            if (!root.TryGetProperty("entries", out var rows) && legacy) root.TryGetProperty("tracks", out rows);
            var count = rows.ValueKind == JsonValueKind.Array ? rows.GetArrayLength() : -1;
            if (total < 0 || total != expected || count < 0 || count > total - offset || (count == 0 && offset < total))
                throw new InvalidOperationException("收藏列表不完整，请刷新");
            foreach (var row in rows.EnumerateArray())
            {
                var track = row.TryGetProperty("track", out var t) && t.ValueKind == JsonValueKind.Object ? t : row;
                var id = track.TryGetProperty("id", out var value) ? value.ToString() : null;
                var online = ListEntryKey(row, GetStr(row, "ref") ?? "");
                if (string.IsNullOrWhiteSpace(id) && online.Length == 0 && GetStr(row, "state") != "missing")
                    throw new InvalidOperationException("收藏列表不完整，请刷新");
                // 本地收藏移除后，远端保留同一个曲库编号，但不再带原来的 on: 引用。
                var sameOnline = Matches(online);
                if (!sameOnline && !Matches(id) && (link == null || link.LibraryId != id)) continue;
                if (sameOnline && long.TryParse(id, out var number) && number > 0)
                {
                    if (link != null && link.LibraryId != id) throw new InvalidOperationException("曲库歌曲已变化，请重新操作");
                    link ??= new(favKey, id);
                }
                var rowLocations = FavoriteWriteOutcome.ParseLocations(row);
                if (!legacy && rowLocations.Count == 0) throw new InvalidOperationException("无法确认收藏位置");
                found = true;
                locations.AddRange(rowLocations);
            }
            offset += count;
        } while (offset < expected);
        return new(found, locations) { TrackLink = link };
    }

    public async Task<bool> ToggleFavoriteAsync(string trackId, CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.ToggleFavoriteAsync(trackId, ct).ConfigureAwait(false);
        var session = SessionKey;
        var state = await ReadFavoriteStateAsync(trackId, session, ct).ConfigureAwait(false);
        if (state.NeedsConfirm) return true;
        var slot = await GetLocalTrackAsync(trackId, ct).ConfigureAwait(false);
        var outcome = await WriteFavoriteCoreAsync(trackId, slot?.Title, slot?.ArtistName, !state.IsFavorite,
            state.Locations.Select(l => l.Id).ToArray(), session, state, ct).ConfigureAwait(false);
        return outcome.Confirmed && !outcome.Incomplete ? outcome.IsFavorite : state.IsFavorite;
    }

    public async Task<string?> SetFavoriteAsync(TrackItem track, bool favorite, CancellationToken ct = default)
    {
        var outcome = await WriteFavoriteAsync(track, favorite, null, null, ct).ConfigureAwait(false);
        return !outcome.Confirmed ? outcome.Error ?? "收藏没改成，再试一次" : outcome.Incomplete ? $"收藏未完全同步。{outcome.Problems}" : null;
    }

    public async Task<FavoriteWriteOutcome> WriteFavoriteAsync(
        TrackItem track, bool favorite, IReadOnlyList<string>? targets = null, string? expectedSession = null, CancellationToken ct = default)
    {
        if (FavoriteRules.BlockReason(track) is { } reason)
            return new(false, IsTrackFavorited(track), [], Error: reason);
        if (IsSandboxMode) return await _fallback.WriteFavoriteAsync(track, favorite, targets, expectedSession, ct).ConfigureAwait(false);
        var session = expectedSession ?? SessionKey;
        if (session != SessionKey) return new(false, !favorite, [], Error: "服务器已切换，请重新操作");
        FavoriteState before;
        try { before = await ReadFavoriteStateAsync(track.Id, session, ct).ConfigureAwait(false); }
        catch (InvalidOperationException e) { return new(false, IsTrackFavorited(track), [], e.Message); }
        catch (JsonException) { return new(false, IsTrackFavorited(track), [], "无法确认收藏状态"); }
        return await ApplyFavoriteAsync(track, favorite, targets, session, before, ct).ConfigureAwait(false);
    }

    internal Task<FavoriteWriteOutcome> ApplyFavoriteAsync(TrackItem track, bool favorite, IReadOnlyList<string>? targets,
        string session, FavoriteState before, CancellationToken ct) =>
        WriteFavoriteCoreAsync(track.Id, track.Title, track.ArtistName, favorite, targets, session, before, ct);

    private async Task<FavoriteWriteOutcome> WriteFavoriteCoreAsync(
        string trackId, string? title, string? artist, bool favorite, IReadOnlyList<string>? targets, string session, FavoriteState before, CancellationToken ct)
    {
        if (session != SessionKey)
            return new(false, !favorite, [], Error: "服务器已切换，请重新操作");
        if (!favorite && !before.IsFavorite) return new(true, false, []);
        var reqTargets = targets?.Distinct(StringComparer.Ordinal).ToArray() ?? [];
        if (reqTargets.Any(string.IsNullOrWhiteSpace) || (!favorite &&
            (targets is { Count: 0 } || reqTargets.Except(before.Locations.Select(l => l.Id)).Any())))
            return new(false, before.IsFavorite, [], "收藏位置已变化，请重新选择");
        var key = CurrentServerKey();
        // 在线接口会按歌名和歌手重新选曲。撤销沿用本次核实的编号，原在线键仍用于同步红心。
        var targetId = favorite ? trackId : before.TrackLink?.LibraryId ?? trackId;
        var isLib = long.TryParse(targetId, out var numId) && numId > 0;
        if (!favorite && !isLib && reqTargets is not ["local"] && before.Locations.Any(l => l.Id != "local"))
            return new(false, before.IsFavorite, [], "无法确认曲库中的录音，请从收藏页选择对应版本后再试");
        var favKey = StripOnlinePrefix(trackId);
        // v1.21.0～1.21.2 的 DELETE 可能漏报部分失败。有位置时全撤也走逐项回执的 PUT。
        var usePut = reqTargets.Length > 0 || (!favorite && before.Locations.Count > 0);
        var body = new Dictionary<string, object?>();
        if (usePut)
        {
            body["on"] = favorite;
            if (!isLib) body["key"] = favKey;
            if (reqTargets.Length > 0) body["targets"] = reqTargets;
        }
        else if (isLib) body["track_id"] = numId;
        else { body["online"] = favKey; body["title"] = title; body["artist"] = artist; }
        var method = usePut ? HttpMethod.Put : favorite ? HttpMethod.Post : HttpMethod.Delete;
        var path = !usePut ? "/api/client/v1/favorites" : isLib ? $"/api/library/tracks/{numId}/favorite" : "/api/library/online/favorite";
        var (ok, text) = await SendClientV1Async(method, path, body, ct).ConfigureAwait(false);
        if (!ok)
            return new(false, !favorite, [], Error: ExtractServerError(text) ?? (string.IsNullOrEmpty(text) ? "连不上服务器，收藏没改成" : "收藏没改成，再试一次"));
        if (session != SessionKey)
            return new(false, !favorite, [], Error: "服务器已切换，请重新加载");

        var outcome = FavoriteWriteOutcome.Parse(text, favorite, reqTargets);
        if (!outcome.Confirmed) return outcome;
        if (usePut && outcome.Targets.Count == 0) return new(false, !favorite, [], "未收到收藏位置的更新结果");

        // 旧服按编号移除时可能漏掉本地的在线记录，回执却说无需改动。
        var checkLocal = !favorite && before.TrackLink != null && before.Locations.Any(l => l.Id == "local") &&
            outcome.Targets.Any(t => t is { Id: "local", Status: "unchanged" });
        // 总红心也可能漏掉尚未扫入的远端。两种情况共用一次实时复核。
        var checkRemaining = !favorite && !outcome.IsFavorite && before.Locations.ExceptBy(
            outcome.Targets.Where(t => t.Status is "changed" or "unchanged").Select(t => t.Id), l => l.Id).Any();
        if (checkLocal || checkRemaining)
        {
            FavoriteState? live;
            try { live = await ReadLiveFavoriteAsync(session, favKey, ct, before.TrackLink).ConfigureAwait(false); }
            catch (InvalidOperationException) when (session == SessionKey) { live = null; }
            outcome = outcome with { IsFavorite = outcome.IsFavorite || live?.IsFavorite != false };
            if (checkLocal && (live == null || live.Locations.Any(l => l.Id == "local")))
                outcome = outcome with { Targets = outcome.Targets.Select(t => t.Id == "local"
                    ? t with { Status = "unconfirmed", Message = "未能确认本地收藏已移除，请刷新后核对" } : t).ToArray() };
        }
        await RecordConfirmedFavoriteAsync(session, key, trackId, outcome.IsFavorite, ct).ConfigureAwait(false);
        return outcome;
    }

    private async Task RecordConfirmedFavoriteAsync(string session, string serverKey, string trackId, bool actualFavorite, CancellationToken ct)
    {
        if (session != SessionKey) return;
        _confirmedFavorites[trackId] = actualFavorite;
        if (actualFavorite) _favoriteTrackIds.Add(trackId);
        else _favoriteTrackIds.Remove(trackId);
        var idx = _cachedTracks.FindIndex(t => t.Id == trackId);
        if (idx >= 0) _cachedTracks[idx] = _cachedTracks[idx] with { IsFavorite = actualFavorite };
        if (OpenMirror(serverKey) is { } mirror)
        {
            await _syncGate.WaitAsync(ct).ConfigureAwait(false);
            try
            {
                if (session == SessionKey) MirrorCall(mirror, new { op = "set_favorite", id = trackId, enabled = actualFavorite });
            }
            finally { _syncGate.Release(); }
        }
    }

    // ==================== P11: 真实榜单 ====================

    public async Task<IReadOnlyList<ChartItem>> GetChartsAsync(CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.GetChartsAsync(ct).ConfigureAwait(false);
        using var doc = await GetClientV1Async("/api/client/v1/charts", ct).ConfigureAwait(false);
        if (doc is null || !doc.RootElement.TryGetProperty("platforms", out var plats) || plats.ValueKind != JsonValueKind.Array)
            return Array.Empty<ChartItem>();

        var result = new List<ChartItem>();
        foreach (var p in plats.EnumerateArray())
        {
            var pKey = GetStr(p, "key") ?? "";
            var pName = GetStr(p, "name") ?? pKey;
            if (!p.TryGetProperty("charts", out var chartsArr) || chartsArr.ValueKind != JsonValueKind.Array) continue;
            foreach (var c in chartsArr.EnumerateArray())
            {
                var cKey = GetStr(c, "key") ?? "";
                var cTitle = GetStr(c, "title") ?? cKey;
                result.Add(new ChartItem($"{pKey}:{cKey}", cTitle, pName, DateTimeOffset.Now, Array.Empty<ChartEntry>()));
            }
        }
        return result;
    }

    // ==================== P6: 聚合搜索完整解析 tracks + online + albums + artists ====================

    public async Task<SearchResultBundle> SearchAsync(string query, CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.SearchAsync(query, ct).ConfigureAwait(false);
        var localTask = SearchLocalLibraryAsync(query, ct);
        var remoteTask = SearchServerAsync(query, ct);
        await Task.WhenAll(localTask, remoteTask).ConfigureAwait(false);
        var remote = await remoteTask.ConfigureAwait(false);
        return remote with { LocalTracks = MergeSearchTracks(await localTask.ConfigureAwait(false), remote.LocalTracks) };
    }

    public static IReadOnlyList<TrackItem> MergeSearchTracks(IEnumerable<TrackItem> indexed, IEnumerable<TrackItem> server) =>
        indexed.Concat(server).DistinctBy(track => track.Id).Take(200).ToArray();

    // ==================== 在线专辑、在线歌手（同网页搜索页与 FixedListPage） ====================

    /// <summary>在线专辑或歌手搜索；kind 为 album 或 artist。</summary>
    public async Task<OnlineShelfResult> SearchOnlineShelvesAsync(string kind, string query, int page = 1, CancellationToken ct = default)
    {
        if (IsSandboxMode || string.IsNullOrWhiteSpace(query)) return OnlineShelfResult.Empty;
        using var doc = await GetRequiredObjectAsync(
            $"/api/library/online/{(kind == "artist" ? "artists" : "albums")}?q={Uri.EscapeDataString(query.Trim())}&page={Math.Max(1, page)}", ct).ConfigureAwait(false);
        if (!doc.RootElement.TryGetProperty("items", out var items) || items.ValueKind is not (JsonValueKind.Array or JsonValueKind.Null))
            throw new InvalidOperationException("服务器未返回搜索结果");
        return ParseShelfPage(doc.RootElement, page, kind);
    }

    /// <summary>在线歌手的专辑，一页页往后取。</summary>
    public async Task<OnlineShelfResult> GetOnlineArtistAlbumsAsync(string source, string artistId, int page = 1, CancellationToken ct = default)
    {
        if (IsSandboxMode) return OnlineShelfResult.Empty;
        using var doc = await GetClientV1Async(
            $"/api/library/online/artists/{Uri.EscapeDataString(source)}/{Uri.EscapeDataString(artistId)}/albums?page={Math.Max(1, page)}", ct).ConfigureAwait(false);
        return doc is null ? OnlineShelfResult.Empty : ParseShelfPage(doc.RootElement, page, "album");
    }

    /// <summary>「全部歌曲」的一页：服务端已排好序，每页 50 首，可直接跳页。</summary>
    public sealed record TrackCatalogPage(IReadOnlyList<TrackItem> Items, int Page, int Pages, int Total, bool FromMirror = false);

    /// <summary>
    /// 曲库首页的随机抽取，与网页、安卓同一份：Picks 是「随手翻到的」（有封面、原版、一位歌手一首、
    /// 避开不参与随机的歌单），Wall 是从全部有封面的专辑里随机抽的一批。连不上服务器时返回 null，
    /// 由调用方退回本机已同步的那部分里抽。
    /// </summary>
    public async Task<IReadOnlyList<TrackItem>> GetRandomLibraryTracksAsync(CancellationToken ct = default)
    {
        using var doc = await GetClientV1Async("/api/here?source=library_random", ct).ConfigureAwait(false);
        return doc is not null && doc.RootElement.TryGetProperty("songs", out var songs) && songs.ValueKind == JsonValueKind.Array
            ? ParseClientTracks(songs) : [];
    }

    public async Task<(IReadOnlyList<TrackItem> Picks, IReadOnlyList<AlbumItem> Wall)?> GetLibraryShelfAsync(CancellationToken ct = default)
    {
        using var doc = await GetClientV1Async("/api/library/shelf", ct).ConfigureAwait(false);
        if (doc is null) return null;
        var root = doc.RootElement;
        IReadOnlyList<TrackItem> picks = root.TryGetProperty("picks", out var pk) && pk.ValueKind == JsonValueKind.Array ? ParseClientTracks(pk) : [];
        IReadOnlyList<AlbumItem> wall = root.TryGetProperty("wall", out var wl) && wl.ValueKind == JsonValueKind.Array ? ParseClientAlbums(wl) : [];
        return (picks, wall);
    }

    /// <summary>按收录时间或歌名分页；离线用同一排序的镜像。</summary>
    public async Task<TrackCatalogPage> GetAllTracksPageAsync(int page, string sort, CancellationToken ct = default)
    {
        var scope = LibraryScope;
        var account = AccountGeneration;
        bool Current() => account == AccountGeneration && LibraryScope == scope;
        page = Math.Max(1, page);
        using (var doc = await GetClientV1Async(
            $"/api/library/tracks?page={page}&sort={(sort == "name" ? "name" : "added")}", ct).ConfigureAwait(false))
        {
            ct.ThrowIfCancellationRequested();
            if (!Current()) throw new OperationCanceledException();
            if (doc is not null && doc.RootElement.TryGetProperty("items", out var items) && items.ValueKind == JsonValueKind.Array)
            {
                var root = doc.RootElement;
                return new TrackCatalogPage(ParseClientTracks(items), GetInt(root, "page", page),
                    Math.Max(1, GetInt(root, "pages", 1)), GetInt(root, "total"));
            }
        }
        const int size = State.ListRules.LibraryPage;
        await EnsureLibrarySyncedAsync(ct).ConfigureAwait(false);
        if (!Current()) throw new OperationCanceledException();
        if (sort == "name")
        {
            using var sorted = await Task.Run(() => OpenSelectionAsync(scope, "", TitleOrder, ct), ct).ConfigureAwait(false);
            var count = sorted.Read(0, 1).Count;
            var last = Math.Max(1, (count + size - 1) / size);
            var selected = Math.Min(last, page);
            return new(sorted.Read((selected - 1) * size, size).Rows.OfType<TrackItem>().ToArray(), selected, last, count, true);
        }
        // 游标只在同一台服务器、同一版曲库上复用。并发跳页时旧请求不能写进新一轮。
        for (var attempt = 0; attempt < 2; attempt++)
        {
            var version = SyncVersion;
            var total = CachedLibraryCount;
            var pages = Math.Max(1, (total + size - 1) / size);
            var target = Math.Min(page, pages);
            var cursors = _offlineTrackCursors;
            var known = cursors.Where(pair => pair.Key.Account == account && pair.Key.Version == version &&
                pair.Key.Page <= target).DefaultIfEmpty().MaxBy(pair => pair.Key.Page);
            var after = known.Value;
            for (var at = Math.Max(1, known.Key.Page); ; at++)
            {
                ct.ThrowIfCancellationRequested();
                if (!Current()) throw new OperationCanceledException();
                var rows = await GetLibraryPageAsync(after, size, ct).ConfigureAwait(false);
                if (!Current()) throw new OperationCanceledException();
                if (rows.Reset || version != SyncVersion)
                {
                    Interlocked.CompareExchange(ref _offlineTrackCursors, new(), cursors);
                    break;
                }
                if (at == target || rows.Next == null) return new(rows.Rows, at, pages, total, true);
                if (rows.Rows.Count == 0 || after?.GetRawText() == rows.Next?.GetRawText()) break;
                after = rows.Next;
                cursors[(account, version, at + 1)] = after;
            }
        }
        throw new InvalidDataException("曲库正在更新，请重新打开");
    }

    private System.Collections.Concurrent.ConcurrentDictionary<(long Account, long Version, int Page), JsonElement?> _offlineTrackCursors = new();

    internal static IReadOnlyList<TrackItem> TitleOrder(IReadOnlyList<TrackItem> tracks)
    {
        var comparer = StringComparer.Create(System.Globalization.CultureInfo.GetCultureInfo("zh-CN"), true);
        return tracks.OrderBy(song => System.Text.RegularExpressions.Regex.Replace(song.Title, "[0-9]+",
            match => match.Value.PadLeft(20, '0')), comparer).ThenBy(song => long.TryParse(song.Id, out var id) ? id : 0).ToArray();
    }

    /// <summary>只读列表详情（album:… / artist:… / chart:…），曲库有的放曲库的。</summary>
    public async Task<FixedListDetail?> GetFixedListAsync(string listId, CancellationToken ct = default)
    {
        if (IsSandboxMode) return null;
        using var doc = await GetClientV1Async($"/api/lists/{Uri.EscapeDataString(listId)}", ct).ConfigureAwait(false);
        if (doc is null) return null;
        var root = doc.RootElement;
        var l = root.TryGetProperty("list", out var lo) && lo.ValueKind == JsonValueKind.Object ? lo : root;
        var source = GetStr(l, "source") ?? (listId.Split(':') is { Length: > 1 } parts ? parts[1] : "");
        var entries = new List<FixedListEntry>();
        if (root.TryGetProperty("entries", out var arr) && arr.ValueKind == JsonValueKind.Array)
        {
            var i = 0;
            foreach (var e in arr.EnumerateArray())
            {
                i++;
                var state = GetStr(e, "state") ?? "missing";
                var title = GetStr(e, "title") ?? "未知曲目";
                var artist = GetStr(e, "artist") ?? "";
                var album = GetStr(e, "album") ?? "";
                var why = GetStr(e, "why");
                TrackItem track;
                if (e.TryGetProperty("track", out var tr) && tr.ValueKind == JsonValueKind.Object)
                {
                    track = ParseClientTrack(tr);
                }
                else
                {
                    var key = GetStr(e, "key") ?? GetStr(e, "ref") ?? "";
                    var rawSrc = GetStr(e, "source") ?? "online";
                    var rawOrigin = GetStr(e, "origin") ?? "";
                    var src = state == "missing" ? "没找到"
                        : GetBool(e, "by_name") ? "按歌名找"
                        : ClientPolicy.SourceName(rawSrc, rawOrigin, SourceNames.LabelOf(rawSrc));
                    track = new TrackItem(key, title, artist, artist, album, album,
                        TimeSpan.FromMilliseconds(GetLong(e, "duration_ms")), "", 0, 0, 0,
                        NormalizeCover(GetStr(e, "cover")), 0x1A4E5E, 0xF4C95D, false, false, false, src, title, i,
                        IsMissing: state == "missing" || key.Length == 0, SourceKey: state == "missing" ? "" : rawSrc,
                        Origin: rawOrigin, Restricted: GetBool(e, "restricted") || GetBool(e, "vip"), Dead: GetStr(e, "dead") ?? why ?? "");
                }
                entries.Add(new FixedListEntry(GetStr(e, "ref") ?? $"entry-{i}", track, state, string.IsNullOrWhiteSpace(why) ? null : why));
            }
        }
        var sum = root.TryGetProperty("summary", out var so) && so.ValueKind == JsonValueKind.Object ? so : default;
        int SumOf(string name, Func<FixedListEntry, bool> count) =>
            sum.ValueKind == JsonValueKind.Object ? GetInt(sum, name) : entries.Count(count);
        return new FixedListDetail(
            GetStr(l, "name") ?? "",
            GetStr(l, "from") ?? "",
            NormalizeCover(GetStr(l, "coverId") ?? GetStr(l, "cover")),
            source,
            string.IsNullOrEmpty(source) ? "" : ClientPolicy.SourceName(source, null, null),
            SumOf("total", _ => true),
            SumOf("library", x => x.State == "library"),
            SumOf("online", x => x.State == "online"),
            sum.ValueKind == JsonValueKind.Object ? GetInt(sum, "by_name") : 0,
            SumOf("missing", x => x.State == "missing"),
            entries,
            ListAboutModel.From(root));
    }

    /// <summary>只读列表里曲库没有的歌，CSV 文本；取不到给 null。</summary>
    public async Task<string?> GetFixedListMissingCsvAsync(string listId, CancellationToken ct = default)
    {
        var baseUrl = ActiveBaseUrl;
        if (IsSandboxMode || string.IsNullOrWhiteSpace(baseUrl)) return null;
        try
        {
            var (req, sentToken) = CreateAuthorizedRequest(HttpMethod.Get, $"{baseUrl}/api/lists/{Uri.EscapeDataString(listId)}/missing.csv");
            using (req)
            using (var resp = await _http.SendAsync(req, ct).ConfigureAwait(false))
            {
                CheckTokenRejection(resp, sentToken);
                return resp.IsSuccessStatusCode ? await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false) : null;
            }
        }
        catch
        {
            return null;
        }
    }

    private OnlineShelfResult ParseShelfPage(JsonElement r, int page, string kind)
    {
        var items = new List<OnlineShelfItem>();
        if (r.TryGetProperty("items", out var arr) && arr.ValueKind == JsonValueKind.Array)
        {
            foreach (var x in arr.EnumerateArray())
            {
                var id = GetStr(x, "id");
                var name = GetStr(x, "name");
                var source = GetStr(x, "source");
                if (string.IsNullOrWhiteSpace(id) || string.IsNullOrWhiteSpace(name) || string.IsNullOrWhiteSpace(source)) continue;
                var origin = GetStr(x, "origin") ?? "";
                items.Add(new OnlineShelfItem(
                    GetStr(x, "kind") ?? kind, source, origin, id, name, GetStr(x, "artist") ?? "",
                    NormalizeCover(GetStr(x, "cover")), GetInt(x, "songs"), GetInt(x, "albums"), GetLong(x, "released_ms"),
                    ClientPolicy.SourceName(source, origin, null)));
            }
        }
        return new OnlineShelfResult(items, GetInt(r, "total", items.Count), GetBool(r, "more"), Math.Max(GetInt(r, "page", page), page));
    }

    public async Task<SearchResultBundle> SearchServerAsync(string query, CancellationToken ct = default)
    {
        // 聚合搜索不带各平台的失败原因，也不标记近期播放失败的歌。在线部分与网页使用同一接口。
        var q = Uri.EscapeDataString(query);
        var library = GetRequiredObjectAsync($"/api/client/v1/search?q={q}&scope=library", ct);
        var online = SearchOnlineSongsAsync(query, 1, ct);
        var result = new SearchResultBundle(query, [], [], [], [], []);
        try
        {
            using var doc = await library.ConfigureAwait(false);
            var r = doc.RootElement;
            result = result with
            {
                LocalTracks = r.TryGetProperty("tracks", out var tracks) && tracks.ValueKind == JsonValueKind.Array ? ParseClientTracks(tracks) : [],
                Albums = r.TryGetProperty("albums", out var albums) && albums.ValueKind == JsonValueKind.Array ? ParseClientAlbums(albums) : [],
                Artists = r.TryGetProperty("artists", out var artists) && artists.ValueKind == JsonValueKind.Array ? ParseClientArtists(artists) : []
            };
        }
        catch (InvalidOperationException error) { result = result with { LibraryError = error.Message }; }

        try
        {
            var page = await online.ConfigureAwait(false);
            return result with { OnlineTracks = page.Tracks, OnlineError = page.Error, NextOnlinePage = page.NextPage };
        }
        catch (InvalidOperationException error) { return result with { OnlineError = error.Message }; }
    }

    public async Task<OnlineSearchPage> SearchOnlineSongsAsync(string query, int page, CancellationToken ct = default)
    {
        using var doc = await GetRequiredObjectAsync(
            $"/api/library/online?q={Uri.EscapeDataString(query)}&page={page}", ct).ConfigureAwait(false);
        return ParseOnlineSearchPage(doc.RootElement, page, NormalizeCover);
    }

    internal static OnlineSearchPage ParseOnlineSearchPage(JsonElement root, int requested, Func<string?, string?> normalizeCover)
    {
        if (!root.TryGetProperty("songs", out var songs) || songs.ValueKind != JsonValueKind.Array)
            throw new InvalidOperationException("服务器未返回在线歌曲");
        string? reason = null;
        if (root.TryGetProperty("sources", out var sources) && sources.ValueKind == JsonValueKind.Array)
        {
            foreach (var source in sources.EnumerateArray())
            {
                if (GetStr(source, "state") is not ("error" or "open" or "timeout")) continue;
                reason = GetStr(source, "detail") is { Length: > 0 } detail ? detail : "部分在线平台没有回应";
                break;
            }
        }
        var page = root.TryGetProperty("page", out _) ? GetInt(root, "page") : requested;
        int? next = GetBool(root, "more") && requested > 0 && page >= requested && page < OnlineSearchResults.MaxPage
            ? page + 1 : null;
        return new OnlineSearchPage(ParseOnlineSongs(songs, normalizeCover), next, reason);
    }

    // ==================== 歌词与偏移（±60s） ====================

    public async Task<LyricDocument> GetLyricsAsync(string trackId, CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.GetLyricsAsync(trackId, ct).ConfigureAwait(false);
        var online = trackId.StartsWith("online:", StringComparison.OrdinalIgnoreCase) ? trackId[7..] : trackId;
        var path = long.TryParse(trackId, out _)
            ? $"/api/client/v1/tracks/{Uri.EscapeDataString(trackId)}/lyrics"
            : $"/api/client/v1/lyrics?online={Uri.EscapeDataString(online)}";
        using var doc = await GetClientV1Async(path, ct).ConfigureAwait(false);
        if (doc is not null)
        {
            var lrc = GetStr(doc.RootElement, "lyrics") ?? GetStr(doc.RootElement, "lrc");
            if (!string.IsNullOrWhiteSpace(lrc))
            {
                var trans = GetStr(doc.RootElement, "translation") ?? GetStr(doc.RootElement, "tlyric");
                var offset = GetInt(doc.RootElement, "offset_ms");
                return LrcParser.Parse(trackId, lrc, trans, offset, false);
            }
        }
        return new LyricDocument(trackId, true, false, 0, Array.Empty<LyricLine>());
    }

    public async Task SaveLyricOffsetAsync(string trackId, int offsetMs, CancellationToken ct = default)
    {
        if (IsSandboxMode)
        {
            await _fallback.SaveLyricOffsetAsync(trackId, offsetMs, ct).ConfigureAwait(false);
            return;
        }
        var clamped = Math.Clamp(offsetMs, -60000, 60000);
        if (!long.TryParse(trackId, out var id) || id <= 0) return;
        var (ok, _) = await SendClientV1Async(HttpMethod.Put, $"/api/client/v1/tracks/{id}/lyrics/offset", new { offset_ms = clamped }, ct).ConfigureAwait(false);
        ct.ThrowIfCancellationRequested();
        if (!ok) throw new InvalidOperationException("歌词偏移保存失败");
    }

    // ==================== P4: 热评（?title=&artist=&tab=hot|new&offset=，读 items[]） ====================

    public async Task<CommentPage> GetCommentsAsync(string trackId, int page = 1, int pageSize = 10, CancellationToken ct = default)
    {
        var track = await GetLocalTrackAsync(trackId, ct).ConfigureAwait(false);
        return await GetCommentsAsync(trackId, track?.Title, track?.ArtistName, "hot", Math.Max(0, (page - 1) * pageSize), ct).ConfigureAwait(false);
    }

    public async Task<CommentPage> GetCommentsAsync(string trackId, string? title, string? artist, string tab = "hot", int offset = 0, CancellationToken ct = default)
    {
        if (IsSandboxMode)
        {
            var sb = await _fallback.GetCommentsAsync(trackId, offset / 20 + 1, 20, ct).ConfigureAwait(false);
            if (tab == "new")
            {
                return sb with { Items = sb.Items.OrderByDescending(c => c.CreatedAt).ToList() };
            }
            return sb;
        }

        var t = title;
        var a = artist;
        if (string.IsNullOrWhiteSpace(t))
        {
            var found = await GetLocalTrackAsync(trackId, ct).ConfigureAwait(false);
            t = found?.Title ?? trackId;
            a ??= found?.ArtistName ?? "";
        }

        var qs = new StringBuilder($"/api/client/v1/comments?title={Uri.EscapeDataString(t ?? "")}&artist={Uri.EscapeDataString(a ?? "")}&tab={Uri.EscapeDataString(tab)}&offset={Math.Max(0, offset)}");
        if (!long.TryParse(trackId, out _))
        {
            var onlineKey = trackId.StartsWith("online:", StringComparison.OrdinalIgnoreCase)
                ? trackId[7..]
                : trackId;
            if (!string.IsNullOrWhiteSpace(onlineKey))
            {
                qs.Append("&online=").Append(Uri.EscapeDataString(onlineKey));
            }
        }

        JsonDocument response;
        try { response = await GetRequiredObjectAsync(qs.ToString(), ct).ConfigureAwait(false); }
        catch (Exception ex) when (ex is InvalidOperationException or OperationCanceledException)
        {
            return new CommentPage(trackId, offset / 20 + 1, 20, 0, false, [], Failed: true) { FailureReason = ex.Message };
        }
        using var doc = response;
        var r = doc.RootElement;
        if (r.TryGetProperty("on", out var onEl) && onEl.ValueKind == JsonValueKind.False)
        {
            return new CommentPage(trackId, offset / 20 + 1, 20, 0, false, Array.Empty<TrackComment>(), null, Enabled: false);
        }
        var items = new List<TrackComment>();
        if (r.TryGetProperty("items", out var arr) && arr.ValueKind == JsonValueKind.Array)
        {
            var matchedBy = GetStr(r, "by");
            var badge = string.IsNullOrWhiteSpace(matchedBy) ? "网易云" : $"翻唱 · {matchedBy}";
            foreach (var c in arr.EnumerateArray())
            {
                var atMs = GetLong(c, "at");
                items.Add(new TrackComment(
                    c.TryGetProperty("id", out var idEl) ? idEl.ToString() : Guid.NewGuid().ToString("N"),
                    GetStr(c, "user") ?? "渡客",
                    badge,
                    GetStr(c, "text") ?? "",
                    GetInt(c, "likes"),
                    atMs > 0 ? DateTimeOffset.FromUnixTimeMilliseconds(atMs) : DateTimeOffset.Now,
                    tab == "hot"));
            }
        }
        var total = GetInt(r, "total", items.Count);
        int? nextOff = r.TryGetProperty("next", out var nextEl) && nextEl.ValueKind == JsonValueKind.Number
            ? nextEl.GetInt32()
            : null;
        var more = GetBool(r, "more") || (nextOff.HasValue && nextOff.Value > offset);
        return new CommentPage(trackId, offset / 20 + 1, 20, total, more, items, nextOff);
    }

    // ==================== P2: 输出设备（解析 { speakers, tvs }） ====================

    public async Task<IReadOnlyList<OutputTarget>> GetOutputTargetsAsync(CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.GetOutputTargetsAsync(ct).ConfigureAwait(false);
        var list = new List<OutputTarget>
        {
            new("local", "本机高解析输出 (WASAPI)", OutputTargetKind.LocalDesktop, "Windows 桌面端", true, true, null)
        };
        if (!HomeControlAllowed) return list;
        using var doc = await GetClientV1Async("/api/client/v1/outputs", ct).ConfigureAwait(false);
        if (!HomeControlAllowed) return list;
        if (doc is not null)
        {
            var r = doc.RootElement;
            if (r.TryGetProperty("speakers", out var spkArr) && spkArr.ValueKind == JsonValueKind.Array)
            {
                foreach (var s in spkArr.EnumerateArray())
                {
                    list.Add(new OutputTarget(
                        GetStr(s, "id") ?? "",
                        GetStr(s, "name") ?? "小爱音箱",
                        OutputTargetKind.XiaoAiSpeaker,
                        GetStr(s, "kind") ?? "speaker",
                        GetBool(s, "online"),
                        true,
                        GetStr(s, "current_title"))
                    {
                        CanTakeOverSpeaker = GetStr(s, "mode") == "takeover" && GetBool(s, "takeover_allowed")
                    });
                }
            }
            if (r.TryGetProperty("tvs", out var tvArr) && tvArr.ValueKind == JsonValueKind.Array)
            {
                foreach (var t in tvArr.EnumerateArray())
                {
                    var rawKind = GetStr(t, "kind") ?? "tv";
                    var targetKind = rawKind.Contains("dlna", StringComparison.OrdinalIgnoreCase) ||
                                     rawKind.Contains("cast", StringComparison.OrdinalIgnoreCase) ||
                                     rawKind.Contains("renderer", StringComparison.OrdinalIgnoreCase)
                        ? OutputTargetKind.DlnaRenderer
                        : OutputTargetKind.AndroidTv;
                    list.Add(new OutputTarget(
                        GetStr(t, "id") ?? "",
                        GetStr(t, "name") ?? "电视 / 投放",
                        targetKind,
                        rawKind,
                        GetBool(t, "online"),
                        true,
                        GetStr(t, "current_title")));
                }
            }
        }
        return list;
    }

    // ==================== P3: 播放接力（完整 target_type + items/track_ids + index + position_ms） ====================

    public Task PushTrackToRemoteTargetAsync(string targetId, TrackItem track, TimeSpan position, CancellationToken ct = default)
        => HandoffToRemoteAsync(OutputTargetKind.XiaoAiSpeaker, targetId, new[] { track }, 0, position, null, null, null, ct);

    public Task<bool> HandoffToRemoteAsync(
        OutputTargetKind targetKind,
        string targetId,
        IReadOnlyList<TrackItem> queue,
        int index,
        TimeSpan position,
        string? mode = null,
        string? listName = null,
        string? playlistId = null,
        CancellationToken ct = default, Action<string>? notice = null)
        => SendQueueAsync(targetKind, targetId, queue, index, position, mode, listName, playlistId, ct, notice: notice);

    internal async Task<bool> SendQueueAsync(OutputTargetKind targetKind, string targetId, IReadOnlyList<TrackItem> queue,
        int index, TimeSpan position, string? mode, string? listName, string? playlistId, CancellationToken ct,
        Action<Func<Task<bool>>>? registerUndo = null, Action<string>? notice = null)
    {
        if (!HomeControlAllowed || queue.Count == 0) return false;
        if (IsSandboxMode)
        {
            await _fallback.PushTrackToRemoteTargetAsync(targetId, queue[Math.Clamp(index, 0, queue.Count - 1)], position, ct).ConfigureAwait(false);
            return true;
        }

        if (index < -1 || index >= queue.Count) return false;
        if (index == -1 && targetKind == OutputTargetKind.AndroidTv) index = 0;
        int total = queue.Count;
        bool tvWindow = targetKind == OutputTargetKind.AndroidTv && total > State.ListRules.MaxQueue;
        if (tvWindow)
        {
            (queue, index) = TvWindow(queue, index, mode == "shuffle");
        }
        else if (queue.Count > State.ListRules.MaxQueue)
        {
            try { return await SendLongQueueAsync(targetKind, targetId, queue, index, position, mode, listName, playlistId, ct, registerUndo, notice).ConfigureAwait(false); }
            catch (Exception e) when (e is IOException or InvalidDataException or JsonException or InvalidOperationException or OperationCanceledException) { return false; }
        }
        var targetType = targetKind is OutputTargetKind.AndroidTv or OutputTargetKind.DlnaRenderer ? "tv" : "speaker";
        var items = queue.Select(t => long.TryParse(t.Id, out var numId)
            ? queue.Count > 2000 ? (object)new { id = numId } : new { id = numId, title = t.Title, artist = t.ArtistName }
            : new { online = t.Id.StartsWith("online:", StringComparison.OrdinalIgnoreCase) ? t.Id[7..] : t.Id,
                title = t.Title, artist = t.ArtistName }).ToArray();

        var body = new Dictionary<string, object?>
        {
            ["target_type"] = targetType,
            ["target_id"] = targetId,
            ["wait_for_confirmation"] = true,
            ["drift"] = queue.Count == 1 && string.IsNullOrEmpty(playlistId),
            ["items"] = items,
            ["index"] = index,
            ["position_ms"] = Math.Max(0, (long)position.TotalMilliseconds)
        };
        if (!string.IsNullOrWhiteSpace(mode)) body["mode"] = mode;
        if (!string.IsNullOrWhiteSpace(listName)) body["list"] = listName;
        if (!string.IsNullOrWhiteSpace(playlistId))
        {
            body["playlist_id"] = playlistId;
            body["session_ms"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        }

        if (tvWindow)
        {
            body.Remove("target_type");
            body.Remove("target_id");
            body["action"] = "load";
        }
        return await SendConfirmedLoadAsync(targetKind, targetId, body, total, ct, registerUndo, notice).ConfigureAwait(false);
    }

    // ==================== P12: 带 Bearer Token 拉取封面字节 ====================

    public async Task<byte[]?> FetchAuthenticatedBytesAsync(string url, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(url) || !url.StartsWith("http", StringComparison.OrdinalIgnoreCase))
            return null;
        try
        {
            var (req, sentToken) = CreateAuthorizedRequest(HttpMethod.Get, url);
            using (req)
            using (var resp = await _http.SendAsync(req, ct).ConfigureAwait(false))
            {
                CheckTokenRejection(resp, sentToken);
                if (!resp.IsSuccessStatusCode) return null;
                return await resp.Content.ReadAsByteArrayAsync(ct).ConfigureAwait(false);
            }
        }
        catch
        {
            return null;
        }
    }

    /// <summary>
    /// 长超时（InfiniteTimeSpan）流式下载受 Bearer 鉴权的音频文件到本地磁盘，
    /// 按响应首块魔数与 Content-Type 自动写入真实扩展名（.flac / .mp3 / .m4a / .wav / .ogg），
    /// 彻底避免 15s 超时与大无损 FLAC 内存峰值。
    /// </summary>
    public Task<string?> DownloadAuthenticatedAudioToFileAsync(
        string url, string destinationWithoutExt, string? fallbackExt, CancellationToken ct = default)
        => SaveAudioAsync(url, destinationWithoutExt, fallbackExt, null, ct);

    private async Task<string?> SaveAudioAsync(string url, string destinationWithoutExt,
        string? fallbackExt, PreloadTransfer? preload, CancellationToken ct, string? wmaExtension = null,
        string? downloadScope = null, bool permanent = false)
    {
        if (ServerAuthGuard.TryParseOrigin(url) is null) return null;
        string? tmpPath = null;
        try
        {
            ct.ThrowIfCancellationRequested();
            var (request, sentToken) = CreateAuthorizedRequest(HttpMethod.Get, url);
            using var req = request;
            if (downloadScope is not null && downloadScope != PlaybackCache.WmaScope) return null;
            if (preload is not null)
            {
                if (sentToken is null) return null;
                req.Headers.Add(PreloadTransfer.Header, preload.Owner);
                req.Headers.Add("Priority", "u=7, i");
                req.Headers.Range = new RangeHeaderValue(0, preload.Limit - 1);
                req.Headers.AcceptEncoding.ParseAdd("identity");
            }
            var client = preload is null ? _mediaHttp : _preloadHttp;
            using var resp = await client.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
            ct.ThrowIfCancellationRequested();
            CheckTokenRejection(resp, sentToken);
            if (preload is null && downloadScope is null && resp.StatusCode == System.Net.HttpStatusCode.BadGateway)
                await AudioUnavailableException.CheckAsync(resp, ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode || preload is not null && !preload.Accepts(resp)) return null;
            // A playable MP3 is not a successful download of the DTS original.
            // Check the actual type too, since earlier servers omit the marker.
            if (resp.Headers.TryGetValues("X-TrackFerry-DTS-Fallback", out var fallback) && fallback.Contains("1")) return null;
            var dts = req.RequestUri!.Query.TrimStart('?').Split('&').Any(p => p is "originals=dts" or "originals=dts-wav");
            if (dts && resp.Content.Headers.ContentType?.MediaType?.ToLowerInvariant() is "audio/mpeg" or "audio/mp3") return null;
            if (wmaExtension is not null && !AcceptsWmaResponse(resp, wmaExtension)) return null;
            if (permanent && !AcceptDownload(resp)) return null;
            var stream = preload is null && downloadScope is null;
            if (stream && wmaExtension is null && !CompleteResponse(resp)) return null;

            var dir = Path.GetDirectoryName(destinationWithoutExt);
            if (!string.IsNullOrWhiteSpace(dir))
            {
                var directory = Directory.CreateDirectory(dir);
                if (stream && !SafeCacheDirectory(directory)) return null;
            }
            await using var input = await resp.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
            var buffer = new byte[64 * 1024];
            var expected = resp.Content.Headers.ContentLength;
            var initial = (int)Math.Min(expected ?? buffer.Length, buffer.Length);
            var count = await input.ReadAtLeastAsync(buffer.AsMemory(0, initial), 16,
                throwOnEndOfStream: false, cancellationToken: ct).ConfigureAwait(false);
            if (count <= 0) return null;
            var ext = preload is null && wmaExtension is null && !permanent
                ? DetectAudioExtension(buffer.AsSpan(0, count), resp.Content.Headers.ContentType?.MediaType, fallbackExt)
                : PreloadTransfer.AudioExtension(buffer.AsSpan(0, count));
            if (dts && ext is not (".dts" or ".wav")) return null;
            if (wmaExtension is not null && ext != wmaExtension) return null;
            if (ext is null || preload is { LossyOnly: true } && ext is not (".mp3" or ".aac")) return null;
            if (preload is not null && ext == ".wma" && wmaExtension is null) return null;
            var finalPath = destinationWithoutExt + ext;
            var staging = preload is null ? finalPath + "." + Guid.NewGuid().ToString("N") + ".tmp" : finalPath + ".tmp";
            await using (var output = new FileStream(staging, FileMode.CreateNew, FileAccess.Write, FileShare.None,
                65536, FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                tmpPath = staging;
                long written = 0;
                while (count > 0)
                {
                    ct.ThrowIfCancellationRequested();
                    if (permanent && (!AllowedFile(ext) || downloadScope != PlaybackCache.WmaScope)) return null;
                    written += count;
                    if (expected is long length && written > length) return null;
                    await output.WriteAsync(buffer.AsMemory(0, count), ct).ConfigureAwait(false);
                    preload?.Progress(written);
                    var read = expected is long size ? (int)Math.Min(size - written + 1, buffer.Length) : buffer.Length;
                    count = await input.ReadAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
                }
                if (expected is long total && written != total) return null;
                if ((stream || permanent || wmaExtension is not null) && written <= 1024) return null;
            }
            ct.ThrowIfCancellationRequested();
            if (downloadScope is not null && downloadScope != PlaybackCache.WmaScope) return null;
            File.Move(tmpPath, finalPath, overwrite: true);
            tmpPath = null;
            if (stream && IsStreamCacheFile(Path.GetFileName(finalPath))) RequestStreamTrim();
            return finalPath;
        }
        catch (AudioUnavailableException) { throw; }
        catch { return null; }
        finally
        {
            if (tmpPath is not null)
                try { File.Delete(tmpPath); } catch { }
        }
    }

    private static string DetectAudioExtension(ReadOnlySpan<byte> head, string? contentType, string? fallbackExt)
    {
        if (head.Length >= 12)
        {
            if (OriginalAudio.Extension(head) is { } extended) return extended;
            if (head[0] == (byte)'f' && head[1] == (byte)'L' && head[2] == (byte)'a' && head[3] == (byte)'C') return ".flac";
            if (head[0] == (byte)'R' && head[1] == (byte)'I' && head[2] == (byte)'F' && head[3] == (byte)'F') return ".wav";
            if (head[0] == (byte)'O' && head[1] == (byte)'g' && head[2] == (byte)'g' && head[3] == (byte)'S') return ".ogg";
            if (head[4] == (byte)'f' && head[5] == (byte)'t' && head[6] == (byte)'y' && head[7] == (byte)'p') return ".m4a";
            if ((head[0] == (byte)'I' && head[1] == (byte)'D' && head[2] == (byte)'3') || (head[0] == 0xFF && (head[1] & 0xE0) == 0xE0)) return ".mp3";
        }
        var ct = (contentType ?? string.Empty).ToLowerInvariant();
        if (ct == "audio/x-ms-wma") return ".wma";
        if (ct.Contains("flac")) return ".flac";
        if (ct.Contains("wav")) return ".wav";
        if (ct.Contains("ogg") || ct.Contains("opus")) return ".ogg";
        if (ct.Contains("mp4") || ct.Contains("aac") || ct.Contains("m4a")) return ".m4a";
        if (ct.Contains("mpeg") || ct.Contains("mp3")) return ".mp3";
        return string.IsNullOrWhiteSpace(fallbackExt) ? ".mp3" : fallbackExt;
    }

    private static string QualityParameter(AudioQuality quality) => quality switch
    {
        AudioQuality.Original => "original",
        AudioQuality.High320 => "320",
        AudioQuality.Standard192 => "192",
        _ => "128"
    };

    internal string Originals(TrackItem track, AudioQuality quality)
    {
        if (quality != AudioQuality.Original) return "";
        if (string.Equals(track.Format, "alac", StringComparison.OrdinalIgnoreCase)) return "&originals=alac";
        return HasLocalDecoder && track.ExtendedFormat() is { } format && format != "wma" ? "&originals=" + format : "";
    }

    internal string CompatibilityStream(TrackItem track)
    {
        if (track.IsLibraryWma()) return WmaCompatibilityStream(track);
        return LocalStream(track, AudioQuality.Original, compatibleOnly: true);
    }

    public async Task<string> ResolveStreamUriAsync(TrackItem track, AudioQuality quality, CancellationToken ct = default)
    {
        var effectiveQuality = _routeManager.ResolveEffectiveQuality(quality);
        if (track.IsLibraryWma())
            return (await ResolveWmaAsync(track, effectiveQuality, ct).ConfigureAwait(false)).Uri;
        if (!track.CanPlay) throw new InvalidOperationException("这首歌不可播放");
        return LocalStream(track, effectiveQuality, track.ExtendedFormat() != null && !HasLocalDecoder);
    }

    private string LocalStream(TrackItem track, AudioQuality effectiveQuality, bool compatibleOnly)
    {
        var localOffline = PinnedFile(track, effectiveQuality, compatibleOnly);
        if (localOffline != null) return localOffline;
        var baseUrl = ActiveBaseUrl;
        var q = QualityParameter(effectiveQuality);
        var declaration = compatibleOnly ? "" : Originals(track, effectiveQuality);
        if (string.IsNullOrWhiteSpace(baseUrl))
            return PlaybackCache.FindStreamFile(PlaybackCache.StreamKeyForOptions(track, declaration is { Length: > 0 } options ? $"{options[1..]}&quality={q}" : $"quality={q}")) ?? "";

        if (long.TryParse(track.Id, out _))
        {
            return $"{baseUrl}/api/client/v1/stream/{Uri.EscapeDataString(track.Id)}?quality={q}{declaration}";
        }

        // Go 后端 /api/client/v1/stream/{ref} 要求在线曲目 ref 以 online: 为前缀，并可附 title/artist
        var refVal = track.Id.StartsWith("online:", StringComparison.OrdinalIgnoreCase)
            ? track.Id
            : $"online:{track.Id}";
        return $"{baseUrl}/api/client/v1/stream/{Uri.EscapeDataString(refVal)}?quality={q}&title={Uri.EscapeDataString(track.Title)}&artist={Uri.EscapeDataString(track.ArtistName)}";
    }

    // ==================== P11: 真实本地离线下载与缓存池管理 + 局域网探测 ====================

    private readonly List<DownloadTaskItem> _localDownloads = new();
    private long _cacheLimitBytes = PlaybackCacheLimit.Default;
    private volatile bool _wifiOnlyLossless = true;
    private bool _downloadsLoaded;

    private string DownloadsDir => Path.Combine(_mediaRoot, "downloads");
    private readonly Dictionary<string, string> _offlinePaths = new();

    public void SetMediaFolder(string? parent)
    {
        var root = parent is null ? _dataDirectory : Path.Combine(Path.GetFullPath(parent), "TrackFerry");
        EnsureDownloadsLoaded();
        foreach (var folder in new[] { "downloads", "stream-cache" })
        {
            var directory = Directory.CreateDirectory(Path.Combine(root, folder));
            if (!SafeCacheDirectory(directory)) throw new IOException("保存位置不能使用目录链接。");
            using var probe = new FileStream(Path.Combine(directory.FullName, Path.GetRandomFileName()),
                FileMode.CreateNew, FileAccess.Write, FileShare.None, 1, FileOptions.DeleteOnClose);
        }
        lock (_cacheIO)
        {
            File.WriteAllText(LocationFile + ".tmp", root);
            File.Move(LocationFile + ".tmp", LocationFile, overwrite: true);
            PlaybackCache.Reset();
            _mediaRoot = root;
            PlaybackCache.RemoveOrphans();
            ResetStreamWatcher();
        }
        RequestStreamTrim();
    }
    private string DownloadsManifestPath => Path.Combine(_dataDirectory, "downloads-manifest.json");

    private void EnsureDownloadsLoaded()
    {
        lock (_localDownloads)
        {
            if (!_downloadsLoaded) LoadDownloadsManifest();
        }
    }

    private void LoadDownloadsManifest()
    {
        Directory.CreateDirectory(DownloadsDir);
        try
        {
            var r = ReadDownloadsManifest();
            ReadCachePolicy(r);
            var migratedAny = false;
            if (r.TryGetProperty("items", out var arr) && arr.ValueKind == JsonValueKind.Array)
            {
                foreach (var el in arr.EnumerateArray())
                {
                    var tid = GetStr(el, "track_id") ?? "";
                    var wmaKey = GetStr(el, "wma_key");
                    var downloadKey = GetStr(el, "download_key");
                    var fileKey = wmaKey ?? downloadKey ?? tid;
                    var file = GetStr(el, "file_path");
                    if (string.IsNullOrWhiteSpace(file) || !File.Exists(file))
                    {
                        var found = TryFindOfflineFile(fileKey, persistIfMigrated: false);
                        if (!string.IsNullOrWhiteSpace(found))
                        {
                            file = found;
                            migratedAny = true;
                        }
                    }
                    else if (file.EndsWith(".audio", StringComparison.OrdinalIgnoreCase))
                    {
                        var migrated = TryFindOfflineFile(fileKey, persistIfMigrated: false);
                        if (!string.IsNullOrWhiteSpace(migrated) && !string.Equals(migrated, file, StringComparison.OrdinalIgnoreCase))
                        {
                            file = migrated;
                            migratedAny = true;
                        }
                    }
                    var exists = !string.IsNullOrWhiteSpace(file) && File.Exists(file);
                    var bytes = GetLong(el, "bytes");
                    if (exists && (wmaKey ?? downloadKey) is not null)
                        exists = bytes > 1024 && new FileInfo(file!).Length == bytes &&
                            Path.GetFileNameWithoutExtension(file) == Path.GetFileName(GetOfflineFilePrefix(fileKey));
                    if (exists) _offlinePaths[fileKey] = file!;
                    if (exists && wmaKey is null) bytes = new FileInfo(file!).Length;
                    _localDownloads.Add(new DownloadTaskItem(
                        GetStr(el, "task_id") ?? Guid.NewGuid().ToString("N"),
                        tid,
                        GetStr(el, "title") ?? "未知曲目",
                        GetStr(el, "artist") ?? "",
                        Enum.TryParse<AudioQuality>(GetStr(el, "quality"), out var aq) ? aq : AudioQuality.Original,
                        bytes > 0 ? bytes : 1,
                        exists ? bytes : 0,
                        exists ? "Completed" : "Failed",
                        DateTimeOffset.UtcNow) { DownloadKey = downloadKey, WmaDownloadKey = wmaKey, WmaMp3 = wmaKey is not null &&
                            file?.EndsWith(".mp3", StringComparison.OrdinalIgnoreCase) == true });
                }
            }
            _downloadsLoaded = true;
            if (migratedAny) SaveDownloadsManifest();
        }
        catch
        {
            // 不把读到一半的旧清单当成完整清单写回。
            _offlinePaths.Clear();
            _localDownloads.Clear();
        }
    }

    private void SaveDownloadsManifest()
    {
        lock (_localDownloads)
        {
            try
            {
                if (!_downloadsLoaded) return;
                var payload = new
                {
                    limit_bytes = _cacheLimitBytes,
                    wifi_only_lossless = _wifiOnlyLossless,
                    items = _localDownloads.Select(d => new
                    {
                        task_id = d.Id,
                        track_id = d.TrackId,
                        title = d.Title,
                        artist = d.ArtistName,
                        quality = d.Quality.ToString(),
                        bytes = d.DownloadedBytes,
                        wma_key = d.WmaDownloadKey,
                        download_key = d.DownloadKey,
                        file_path = _offlinePaths.GetValueOrDefault(d.FileKey) ?? TryFindOfflineFile(d.FileKey, persistIfMigrated: false) ?? (GetOfflineFilePrefix(d.FileKey) + ".flac")
                    })
                };
                WriteDownloadsManifest(payload);
            }
            catch { }
        }
    }

    private string GetOfflineFilePrefix(string trackId)
    {
        var safe = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(Encoding.UTF8.GetBytes(trackId))).ToLowerInvariant()[..20];
        return Path.Combine(DownloadsDir, safe);
    }

    private string? TryFindOfflineFile(string trackId, bool persistIfMigrated = true)
    {
        lock (_localDownloads)
        {
            if (_offlinePaths.TryGetValue(trackId, out var stored) && File.Exists(stored)) return stored;
        }
        if (!Directory.Exists(DownloadsDir)) return null;
        var safe = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(Encoding.UTF8.GetBytes(trackId))).ToLowerInvariant()[..20];
        foreach (var file in Directory.EnumerateFiles(DownloadsDir, $"{safe}.*"))
        {
            if (file.EndsWith(".part", StringComparison.OrdinalIgnoreCase) ||
                file.EndsWith(".tmp", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }
            if (new FileInfo(file).Length <= 1024) continue;
            if (file.EndsWith(".audio", StringComparison.OrdinalIgnoreCase))
            {
                try
                {
                    var head = new byte[16];
                    int read;
                    using (var fs = File.OpenRead(file))
                    {
                        read = fs.Read(head, 0, head.Length);
                    }
                    var realExt = DetectAudioExtension(head.AsSpan(0, read), null, ".mp3");
                    var renamed = Path.ChangeExtension(file, realExt);
                    File.Move(file, renamed, overwrite: true);
                    if (persistIfMigrated && _downloadsLoaded) SaveDownloadsManifest();
                    return renamed;
                }
                catch { }
            }
            return file;
        }
        return null;
    }

    private string? TryGetCompletedOfflineFile(string trackId)
    {
        EnsureDownloadsLoaded();
        return TryFindOfflineFile(trackId);
    }

    public async Task<IReadOnlyList<DownloadTaskItem>> GetDownloadTasksAsync(CancellationToken ct = default)
    {
        if (IsSandboxMode) return await _fallback.GetDownloadTasksAsync(ct).ConfigureAwait(false);
        await Task.Run(EnsureDownloadsLoaded, ct).ConfigureAwait(false);
        var scope = PlaybackCache.WmaScope + "/";
        lock (_localDownloads)
            return _localDownloads.Where(d => (d.WmaDownloadKey ?? d.DownloadKey) is not { } key || key.StartsWith(scope, StringComparison.Ordinal)).ToList();
    }

    public static bool IsStreamCacheFile(string name)
    {
        var stem = Path.GetFileNameWithoutExtension(name);
        return stem.Length == 24 && stem.All(Uri.IsHexDigit) && AudioExtension(name);
    }

    private static bool AudioExtension(string name) =>
            OriginalAudio.IsExtension(Path.GetExtension(name).ToLowerInvariant()) ||
            Path.GetExtension(name).ToLowerInvariant() is ".flac" or ".mp3" or ".wav" or ".ogg" or ".opus" or ".aac" or ".m4a" or ".mp4" or ".audio" or ".wma";

    public async Task<IReadOnlyList<DiscoveredServer>> DiscoverLanServersAsync(CancellationToken ct = default)
    {
        var candidates = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        if (!string.IsNullOrWhiteSpace(_serverConfig?.LanUrl)) candidates.Add(_serverConfig.LanUrl.TrimEnd('/'));

        // 通过 RFC 6762 mDNS 查询 _trackferry._tcp.local.，优先采用 TXT 中的 port（SRV 端口为电视端端口）
        try
        {
            var mdnsRecords = await LanMdnsDiscovery.DiscoverAsync(TimeSpan.FromMilliseconds(1200), ct).ConfigureAwait(false);
            foreach (var rec in mdnsRecords)
            {
                if (!string.IsNullOrWhiteSpace(rec.LanUrl)) candidates.Add(rec.LanUrl.TrimEnd('/'));
            }
        }
        catch { }

        candidates.Add("http://127.0.0.1:18561");
        candidates.Add("http://localhost:18561");

        var probeTasks = candidates.Select(async cand =>
        {
            try
            {
                using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                cts.CancelAfter(TimeSpan.FromMilliseconds(900));
                var sw = System.Diagnostics.Stopwatch.StartNew();
                using var req = new HttpRequestMessage(HttpMethod.Get, $"{cand}/api/client/v1/ping");
                using var resp = await _http.SendAsync(req, cts.Token).ConfigureAwait(false);
                sw.Stop();
                if (!resp.IsSuccessStatusCode) return (DiscoveredServer?)null;
                var txt = await resp.Content.ReadAsStringAsync(cts.Token).ConfigureAwait(false);
                using var doc = JsonDocument.Parse(txt);
                var r = doc.RootElement;
                return new DiscoveredServer(
                    GetStr(r, "server_id") ?? cand,
                    GetStr(r, "name") ?? "TrackFerry 实例",
                    cand,
                    GetStr(r, "version") ?? "",
                    GetStr(r, "client_proto") ?? "1",
                    (int)sw.ElapsedMilliseconds);
            }
            catch
            {
                return null;
            }
        });

        var probed = await Task.WhenAll(probeTasks).ConfigureAwait(false);
        var byServerId = new Dictionary<string, DiscoveredServer>(StringComparer.OrdinalIgnoreCase);
        foreach (var item in probed)
        {
            if (item is null) continue;
            if (!byServerId.TryGetValue(item.ServerId, out var existing) || item.LatencyMs < existing.LatencyMs)
            {
                byServerId[item.ServerId] = item;
            }
        }
        return byServerId.Values.OrderBy(x => x.LatencyMs).ToList();
    }

    // ==================== 解析辅助 ====================

    private string? NormalizeCover(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        if (raw.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
            raw.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ||
            raw.StartsWith("ms-appx:", StringComparison.OrdinalIgnoreCase) ||
            raw.StartsWith("data:", StringComparison.OrdinalIgnoreCase))
            return raw;
        var baseUrl = ActiveBaseUrl;
        if (string.IsNullOrWhiteSpace(baseUrl)) return null;
        if (raw.StartsWith("/api/", StringComparison.OrdinalIgnoreCase))
            return $"{baseUrl}{raw}";
        // 保留 / 分隔符（仅按段 URL 编码），匹配 Go /api/client/v1/cover/{id...} 路径路由
        var encoded = string.Join("/", raw.TrimStart('/').Split('/').Select(Uri.EscapeDataString));
        return $"{baseUrl}/api/client/v1/cover/{encoded}";
    }

    private List<TrackItem> ParseClientTracks(JsonElement arr)
    {
        var list = new List<TrackItem>();
        foreach (var el in arr.EnumerateArray())
        {
            list.Add(ParseClientTrack(el));
        }
        return list;
    }

    private TrackItem ParseClientTrack(JsonElement el, bool fromMirror = false)
    {
        var id = el.TryGetProperty("id", out var idEl) ? idEl.ToString() : "";
        var title = GetStr(el, "title") ?? "未知曲目";
        var artist = GetStr(el, "artist") ?? "未知歌手";
        var album = GetStr(el, "album") ?? "";
        var track = new TrackItem(
            id, title, artist, artist, GetStr(el, "album_id") ?? album, album,
            TimeSpan.FromMilliseconds(GetLong(el, "duration_ms")),
            GetStr(el, "format") ?? GetStr(el, "codec") ?? "",
            GetInt(el, "sample_rate"),
            GetInt(el, "bits", GetInt(el, "bit_depth")),
            GetInt(el, "bitrate_kbps"),
            NormalizeCover(GetStr(el, "cover") ?? GetStr(el, "cover_url")),
            0x1A4E5E, 0xF4C95D,
            GetBool(el, "favorite") || GetBool(el, "is_favorite"), false,
            GetBool(el, "is_instrumental"), "曲库", title,
            GetInt(el, "track_no", GetInt(el, "track_number", 1)),
            MediaRevision: MediaRevision(el),
            SourceKey: "library", Restricted: GetBool(el, "restricted") || GetBool(el, "vip"),
            Dead: GetStr(el, "dead") ?? "");
        return WithWmaMetadata(track, el, fromMirror);
    }

    private static List<TrackItem> ParseOnlineSongs(JsonElement arr, Func<string?, string?> normalizeCover)
    {
        var list = new List<TrackItem>();
        foreach (var el in arr.EnumerateArray())
        {
            var key = GetStr(el, "key") ?? GetStr(el, "online") ?? GetStr(el, "id") ?? "";
            var title = GetStr(el, "title") ?? "未知曲目";
            var artist = GetStr(el, "artist") ?? "未知歌手";
            var album = GetStr(el, "album") ?? "";
            var rawSrc = GetStr(el, "source") ?? "online";
            var rawOrigin = GetStr(el, "origin") ?? "";
            var src = ClientPolicy.SourceName(rawSrc, rawOrigin,
                GetStr(el, "source_name") ?? SourceNames.LabelOf(rawSrc));
            list.Add(new TrackItem(
                key, title, artist, artist, album, album,
                TimeSpan.FromMilliseconds(GetLong(el, "duration_ms")),
                GetStr(el, "format") ?? GetStr(el, "codec") ?? "", GetInt(el, "sample_rate"), GetInt(el, "bits"), GetInt(el, "bitrate_kbps"),
                normalizeCover(GetStr(el, "cover")),
                0x1A4E5E, 0xF4C95D,
                false, false, false, src, title,
                SourceKey: rawSrc, Origin: rawOrigin, Also: GetStr(el, "also") ?? "",
                Restricted: GetBool(el, "restricted"), Dead: GetStr(el, "dead") ?? ""));
        }
        return list;
    }

    private static string ListEntryKey(JsonElement entry, string entryRef) =>
        GetStr(entry, "key") ?? GetStr(entry, "online") ?? (entryRef.StartsWith("on:", StringComparison.Ordinal) ? entryRef[3..] : "");

    private List<TrackItem> ParseListEntries(JsonElement arr)
    {
        var list = new List<TrackItem>();
        foreach (var el in arr.EnumerateArray())
        {
            TrackItem item;
            if (el.TryGetProperty("track", out var tr) && tr.ValueKind == JsonValueKind.Object)
            {
                item = ParseClientTrack(tr) with { EntryRef = GetStr(el, "ref") ?? "" };
            }
            else
            {
                var entryRef = GetStr(el, "ref") ?? "";
                var key = ListEntryKey(el, entryRef);
                var missing = GetStr(el, "state") == "missing" || key.Length == 0;
                var title = GetStr(el, "title") ?? "未知曲目";
                var artist = GetStr(el, "artist") ?? "未知歌手";
                var album = GetStr(el, "album") ?? "";
                var rawSrc = GetStr(el, "source") ?? GetStr(el, "state") ?? "online";
                var rawOrigin = GetStr(el, "origin") ?? "";
                var srcLabel = missing ? "暂不可播" : GetBool(el, "by_name") ? "按歌名找" : ClientPolicy.SourceName(rawSrc, rawOrigin, SourceNames.LabelOf(rawSrc));
                item = new TrackItem(
                    missing ? $"missing:{list.Count}" : key, title, artist, artist, album, album,
                    TimeSpan.FromMilliseconds(GetLong(el, "duration_ms")),
                    "", 0, 0, 0,
                    NormalizeCover(GetStr(el, "cover")),
                    0x1A4E5E, 0xF4C95D, false, false, false, srcLabel, title, IsMissing: missing, EntryRef: entryRef,
                    SourceKey: missing ? "" : rawSrc, Origin: rawOrigin,
                    Restricted: GetBool(el, "restricted") || GetBool(el, "vip"), Dead: GetStr(el, "dead") ?? GetStr(el, "why") ?? "");
            }
            list.Add(item);
        }
        return list;
    }

    private List<AlbumItem> ParseClientAlbums(JsonElement arr)
    {
        var list = new List<AlbumItem>();
        foreach (var el in arr.EnumerateArray())
        {
            list.Add(ParseClientAlbum(el));
        }
        return list;
    }

    private AlbumItem ParseClientAlbum(JsonElement el)
    {
        var artist = GetStr(el, "artist") ?? "未知歌手";
        return new AlbumItem(
            GetStr(el, "id") ?? "", GetStr(el, "name") ?? GetStr(el, "title") ?? "未知专辑",
            artist, artist, GetInt(el, "year"), "", "",
            NormalizeCover(GetStr(el, "cover") ?? GetStr(el, "cover_url")),
            0x1A4E5E, 0xF4C95D, Array.Empty<string>());
    }

    private List<ArtistItem> ParseClientArtists(JsonElement arr)
    {
        var list = new List<ArtistItem>();
        foreach (var el in arr.EnumerateArray())
        {
            list.Add(ParseClientArtist(el));
        }
        return list;
    }

    private ArtistItem ParseClientArtist(JsonElement el)
    {
        var name = GetStr(el, "name") ?? "未知歌手";
        return new ArtistItem(
            GetStr(el, "id") ?? name, name, GetStr(el, "bio") ?? "",
            NormalizeCover(GetStr(el, "cover") ?? GetStr(el, "avatar_url")),
            0x2F7F8A, Array.Empty<string>(), Array.Empty<string>());
    }

    private static string? ExtractServerError(string text)
    {
        if (string.IsNullOrWhiteSpace(text)) return null;
        try
        {
            using var doc = JsonDocument.Parse(text);
            return GetStr(doc.RootElement, "message") ?? GetStr(doc.RootElement, "error");
        }
        catch { return null; }
    }

    private static bool IsEnvelopeOk(string json)
    {
        if (string.IsNullOrWhiteSpace(json)) return false;
        try
        {
            using var doc = JsonDocument.Parse(json);
            return doc.RootElement.TryGetProperty("ok", out var okProp) && okProp.GetBoolean();
        }
        catch { return false; }
    }

    private static string? GetStr(JsonElement el, string prop)
        => el.TryGetProperty(prop, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    private static int GetInt(JsonElement el, string prop, int fallback = 0)
        => el.TryGetProperty(prop, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetInt32(out var i) ? i : fallback;

    private static long GetLong(JsonElement el, string prop, long fallback = 0)
        => el.TryGetProperty(prop, out var v) && v.ValueKind == JsonValueKind.Number && v.TryGetInt64(out var l) ? l : fallback;

    private static bool GetBool(JsonElement el, string prop)
        => el.TryGetProperty(prop, out var v) && (v.ValueKind == JsonValueKind.True || v.ValueKind == JsonValueKind.False) && v.GetBoolean();

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _routeManager.RouteChanged -= OnPlaybackRouteChanged;
        CloseMirrors();
        _coreHandle?.Dispose();
        _http.Dispose();
        PlaybackCache.Close();
        CloseStreamMaintenance();
        _preloadHttp.Dispose();
        _mediaHttp.Dispose();
        _syncGate.Dispose();
    }
}
