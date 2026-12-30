using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using TrackFerry.CoreBridge.State;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.Desktop.Services;

public sealed partial class AppServices
{
    private sealed record PersistedPlaybackSession(string Scope, PlaybackUpdateState Playback, string? Order = null);

    private static string PlaybackSessionDir => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "TrackFerry",
        "playback-sessions");

    private readonly object _sessionSaveGate = new();
    private readonly object _sessionFiles = new();
    private CancellationTokenSource? _sessionSaveCts;
    private bool _restoringPlaybackSession;

    private string CurrentPlaybackScopeId
    {
        get
        {
            if (IsSandboxMode) return "sandbox";
            var userId = CurrentMe.User.Id;
            if (userId <= 0) return "";
            var serverId = !string.IsNullOrWhiteSpace(CurrentMe.ServerId)
                ? CurrentMe.ServerId
                : (RouteManager.CurrentConfig?.ServerId ?? "");
            if (string.IsNullOrWhiteSpace(serverId)) return "";
            return $"{serverId}:{userId}";
        }
    }

    private static string PlaybackSessionPathFor(string scope)
    {
        var hash = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(scope))).ToLowerInvariant();
        return Path.Combine(PlaybackSessionDir, $"{hash}.json");
    }

    internal void SchedulePlaybackSessionSave()
    {
        if (_restoringPlaybackSession || IsExiting) return;
        CancellationToken token;
        lock (_sessionSaveGate)
        {
            _sessionSaveCts?.Cancel();
            _sessionSaveCts?.Dispose();
            _sessionSaveCts = new CancellationTokenSource();
            token = _sessionSaveCts.Token;
        }
        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(1200, token).ConfigureAwait(false);
                SavePlaybackSessionNow();
            }
            catch (OperationCanceledException) { }
        }, token);
    }

    private static string? OrderPath(string path, PersistedPlaybackSession saved) =>
        Guid.TryParseExact(saved.Order, "N", out _) ? path + "." + saved.Order + ".sqlite3" : null;

    internal void SavePlaybackSessionNow()
    {
        if (_restoringPlaybackSession) return;
        var scope = CurrentPlaybackScopeId;
        if (scope.Length == 0) return;
        try { SaveSession(scope, PlaybackSessionPathFor(scope)); }
        catch { /* 保留上一份能恢复的播放列表。 */ }
    }

    private void SaveSession(string scope, string path)
    {
        lock (_sessionFiles)
        {
            if (scope != CurrentPlaybackScopeId) return;
            Directory.CreateDirectory(PlaybackSessionDir);
            var order = Guid.NewGuid().ToString("N");
            var orderPath = path + "." + order + ".sqlite3";
            var tmp = path + ".tmp";
            var published = false;
            try
            {
                var revision = PlaybackStore.QueueRevision;
                var snap = PlaybackStore.CaptureSessionSnapshot(orderPath);
                if (snap == null || revision != PlaybackStore.QueueRevision || scope != CurrentPlaybackScopeId) return;
                var saved = new PersistedPlaybackSession(scope, snap, snap.AllLibrary ? order : null);
                File.WriteAllText(tmp, JsonSerializer.Serialize(saved));
                File.Move(tmp, path, overwrite: true);
                published = true;
                foreach (var file in Directory.EnumerateFiles(PlaybackSessionDir, Path.GetFileName(path) + ".*.sqlite3"))
                    if (file != orderPath) File.Delete(file);
            }
            finally
            {
                File.Delete(tmp);
                if (!published) File.Delete(orderPath);
            }
        }
    }

    internal sealed record QueueArchive(string Scope, string Path, string Title, string? ServerId = null);

    internal async Task SaveArchiveAsync()
    {
        var scope = CurrentPlaybackScopeId;
        if (scope.Length == 0 || PlaybackStore.CurrentTrack == null ||
            PlaybackStore.ActiveOutputTarget.Kind != OutputTargetKind.LocalDesktop)
            throw new InvalidOperationException("请先在本机打开一个列表");
        var path = PlaybackSessionPathFor(scope) + "." + Guid.NewGuid().ToString("N") + ".archive";
        await Task.Run(() => SaveSession(scope, path));
        if (!File.Exists(path)) throw new IOException("队列已变化，请重试");
    }

    internal async Task<IReadOnlyList<QueueArchive>> ArchivesAsync(CancellationToken ct)
    {
        var scope = CurrentPlaybackScopeId;
        if (scope.Length == 0) return [];
        var list = await Task.Run(() =>
        {
            var result = new List<QueueArchive>();
            if (!Directory.Exists(PlaybackSessionDir)) return result;
            var pattern = Path.GetFileName(PlaybackSessionPathFor(scope)) + ".*.archive";
            foreach (var file in Directory.EnumerateFiles(PlaybackSessionDir, pattern).OrderByDescending(File.GetLastWriteTimeUtc))
            {
                ct.ThrowIfCancellationRequested();
                try
                {
                    var saved = JsonSerializer.Deserialize<PersistedPlaybackSession>(File.ReadAllText(file));
                    if (saved?.Scope != scope) continue;
                    var state = saved.Playback;
                    var song = state.Tracks.ElementAtOrDefault(state.Index)?.Title ?? "全部歌曲";
                    result.Add(new(scope, file, $"{File.GetLastWriteTime(file):MM-dd HH:mm} · {song} · 第 {state.Index + 1} 首"));
                }
                catch (JsonException) { result.Add(new(scope, file, "损坏的存档")); }
            }
            return result;
        }, ct);
        if (!IsSandboxMode && scope == CurrentPlaybackScopeId)
        {
            try
            {
                foreach (var row in await CoreRepository.SavedQueuesAsync(ct))
                    list.Add(new(scope, "", $"服务端 · {row.Title} · {row.Count} 首 · {row.Current}", row.Id));
            }
            catch (Exception e) when (e is IOException or JsonException or InvalidOperationException or KeyNotFoundException) { }
        }
        return scope == CurrentPlaybackScopeId ? list : [];
    }

    internal async Task DeleteArchiveAsync(QueueArchive archive, CancellationToken ct)
    {
        if (archive.Scope != CurrentPlaybackScopeId) return;
        if (archive.ServerId is string id) await CoreRepository.DeleteSavedQueueAsync(id, ct);
        else
        {
            File.Delete(archive.Path);
            foreach (var file in Directory.EnumerateFiles(PlaybackSessionDir, Path.GetFileName(archive.Path) + ".*.sqlite3"))
                File.Delete(file);
        }
    }

    internal async Task RestoreArchiveAsync(QueueArchive archive, CancellationToken ct)
    {
        var store = PlaybackStore;
        var revision = store.QueueRevision;
        var scope = archive.Scope;
        if (scope != CurrentPlaybackScopeId || store.ActiveOutputTarget.Kind != OutputTargetKind.LocalDesktop)
            throw new InvalidOperationException("请先切回本机");
        var saved = archive.ServerId is string id
            ? new PersistedPlaybackSession(scope, await CoreRepository.ReadSavedQueueAsync(id, ct))
            : await Task.Run(() => JsonSerializer.Deserialize<PersistedPlaybackSession>(File.ReadAllText(archive.Path)), ct);
        if (saved?.Scope != scope || scope != CurrentPlaybackScopeId || revision != store.QueueRevision ||
            store.ActiveOutputTarget.Kind != OutputTargetKind.LocalDesktop) throw new InvalidDataException("队列已变化，请重新打开存档");
        ct.ThrowIfCancellationRequested();
        if (store.IsPlaying) await store.TogglePlayPauseAsync(ct);
        if (scope == CurrentPlaybackScopeId && revision == store.QueueRevision)
            await store.RestoreAfterUpdateAsync(saved.Playback with { Playing = false }, OrderPath(archive.Path, saved), ct);
    }

    internal async Task RestorePlaybackSessionAsync()
    {
        if (PlaybackStore.CurrentTrack is not null) return;
        var scope = CurrentPlaybackScopeId;
        if (scope.Length == 0) return;
        var path = PlaybackSessionPathFor(scope);
        if (!File.Exists(path)) return;
        _restoringPlaybackSession = true;
        try
        {
            var saved = await Task.Run(() => JsonSerializer.Deserialize<PersistedPlaybackSession>(File.ReadAllText(path)));
            if (saved?.Scope != scope || scope != CurrentPlaybackScopeId || PlaybackStore.CurrentTrack != null) return;
            await PlaybackStore.RestoreAfterUpdateAsync(saved.Playback with { Playing = false }, OrderPath(path, saved));
        }
        catch { OnUi(() => MainWindow?.ShowToast("无法恢复上次播放，已保留原存档")); }
        finally { _restoringPlaybackSession = false; }
    }
}
