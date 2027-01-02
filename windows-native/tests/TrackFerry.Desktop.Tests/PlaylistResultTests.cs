using System.Text.Json;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class WindowsPlaybackRegressionTests
{
    [Fact]
    public async Task PlaylistManagementUsesEntryReferenceAndReadsRulesAndRights()
    {
        using var api = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        var list = new PlaylistItem("a", "歌单", "", null, 0, []);
        Assert.False((await api.RenamePlaylistAsync(list with { SourceKind = "server" }, "新")).Ok);
        Assert.False((await api.RemovePlaylistEntryAsync(list with { IsReadOnly = true }, "local:7")).Ok);
        Assert.False((await api.RemovePlaylistEntryAsync(list with { CanManage = false }, "local:7")).Ok);
        Assert.Empty(_calls);
        _reply = _ => (200, """{"entries":[],"can_manage":false,"random_excluded":true,"listening":{"ordered":true,"remember":true}}""");
        Assert.True((await api.RenamePlaylistAsync(list, "新")).Ok);
        Assert.True((await api.RemovePlaylistEntryAsync(list, "on:demo:1")).Ok);
        Assert.Contains("DELETE /api/lists/a/items", _calls);
        using var doc = JsonDocument.Parse(_bodies.Last());
        Assert.Equal("on:demo:1", doc.RootElement.GetProperty("ref").GetString());
        var detail = await _repository.GetPlaylistDetailAsync("a");
        Assert.False(detail.CanManage);
        Assert.True(detail.Excluded);
        Assert.Equal(new FolderListeningPolicy(true, true, false), detail.Listening);
    }

    [Fact]
    public async Task MirrorChangesRequireAdminAndNeverDeleteOrdinaryLists()
    {
        using var api = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        var admin = ClientMeInfo.DefaultAdmin;
        var member = admin with { User = admin.User with { Role = "member" } };
        Assert.False((await api.FollowPlaylistAsync(member, "7", false)).Ok);
        Assert.False((await api.UpdateMirrorAsync(admin, "local:7", true)).Ok);
        Assert.False((await api.UpdateMirrorAsync(admin with { ExperienceMode = "local_player" }, "mirror:7", false)).Ok);
        Assert.Empty(_calls);
        _reply = path => (200, path.EndsWith("/mine") ? """{"lists":[{"id":"1","liked":true},{"id":"2","followed":"mirror:3"}]}""" :
            """{"guid":"mirror:7","linked":true}""");
        Assert.True(Assert.Single(await api.SyncChoicesAsync(admin, default)).Liked);
        Assert.True((await api.FollowPlaylistAsync(admin, "", true)).Ok);
        Assert.True((await api.UpdateMirrorAsync(admin, "mirror:7", false)).Ok);
        Assert.True((await api.UpdateMirrorAsync(admin, "mirror:7", true)).Ok);
        Assert.StartsWith("DELETE /api/lists/", _calls.Last());
    }

    [Fact]
    public async Task FolderViewReadsSummaryAndOnlyChangesVisibility()
    {
        using var api = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        _reply = path => (200, path.EndsWith("/tree") ? """{"enabled":true,"available":true}""" :
            """{"folders_enabled":false,"folders_available":true}""");
        var resets = 0;
        api.PlaybackSourcesChanged += (_, _) => resets++;
        Assert.True((await api.FoldersViewAsync()).Enabled);
        var hidden = await api.FoldersViewAsync(false);
        Assert.False(hidden.Enabled);
        Assert.True(hidden.Available);
        Assert.Equal(0, resets);
        Assert.Equal(["GET /api/client/v1/folders/tree", "PUT /api/library/folders/setting"], _calls);
        using var body = JsonDocument.Parse(_bodies.Last());
        Assert.False(body.RootElement.GetProperty("enabled").GetBoolean());
        _reply = _ => (200, "{}");
        Assert.Null((await api.FoldersViewAsync()).Enabled);
        _reply = _ => (404, "{}");
        Assert.Null((await api.FoldersViewAsync()).Enabled);
        Assert.Equal(4, _calls.Count);
        api.HomeControlAllowed = false;
        Assert.Null((await api.FoldersViewAsync(true)).Enabled);
        Assert.Equal(4, _calls.Count);
    }

    [Fact]
    public async Task ListCoverReadsInventoryAndResetsWithoutDeletingPlaylist()
    {
        using var api = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        var custom = true;
        _reply = path => (200, path.EndsWith("covers") ? (custom ? """{"ids":["a"]}""" : "{}") :
            """{"playlists":[{"guid":"a","coverId":"old","local":true}]}""");
        var list = Assert.Single(await _repository.GetPlaylistsAsync());
        Assert.True(list.CustomCover);
        Assert.EndsWith("/api/lists/a/cover", list.CoverUri);
        Assert.False((await api.SetPlaylistCoverAsync(list with { CanManage = false }, [1])).Ok);
        Assert.False((await api.SetPlaylistCoverAsync(list with { IsReadOnly = true }, null)).Ok);
        Assert.True((await api.SetPlaylistCoverAsync(list, [65, 66])).Ok);
        Assert.Equal("AB", _bodies.Last());
        Assert.True((await api.SetPlaylistCoverAsync(list, null)).Ok);
        Assert.Equal("DELETE /api/lists/a/cover", _calls.Last());
        custom = false;
        _repository.NotifyPlaylistsChanged();
        Assert.EndsWith("/api/client/v1/cover/old", Assert.Single(await _repository.GetPlaylistsAsync()).CoverUri);
    }

    [Fact]
    public async Task SetupRequiresKnownEmptyDevicesAndExplicitlyUnlinkedAdmin()
    {
        using var api = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        var me = ClientMeInfo.DefaultAdmin;
        Assert.False(await api.NeedsSpeakerSetupAsync(me with { User = me.User with { Role = "member" } }));
        Assert.False(await api.NeedsSpeakerSetupAsync(me with { ExperienceMode = "local_player" }));
        Assert.Empty(_calls);
        var account = "{}";
        var devices = """{"devices":[]}""";
        _reply = path => (200, path == "/api/xiaomi" ? account : devices);
        Assert.False(await api.NeedsSpeakerSetupAsync(me));
        account = """{"account":{"linked":true}}""";
        Assert.False(await api.NeedsSpeakerSetupAsync(me));
        account = """{"account":{"linked":false}}""";
        Assert.True(await api.NeedsSpeakerSetupAsync(me));
        devices = """{"devices":[{}]}""";
        Assert.False(await api.NeedsSpeakerSetupAsync(me));
        devices = "{}";
        Assert.False(await api.NeedsSpeakerSetupAsync(me));
    }

    [Fact]
    public async Task DirectAcquireDoesNotRequireAutomaticPlaylistWrites()
    {
        var track = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "demo:5" };
        _reply = _ => (200, """{"status":{"ready":true},"settings":{"auto_playlist":false}}""");
        var available = await PlaylistTargets.ForAsync(_repository, [track]);
        Assert.True(available.AcquireReady);
        Assert.False(available.Server);
        Assert.False((await PlaylistTargets.ForAsync(_repository, [track with { Restricted = true }])).AcquireReady);
        _reply = _ => (403, "{}");
        Assert.False((await PlaylistTargets.ForAsync(_repository, [track])).AcquireReady);
    }

    [Fact]
    public void SharedPlaylistActions()
    {
        var root = new DirectoryInfo(AppContext.BaseDirectory);
        while (!Directory.Exists(Path.Combine(root.FullName, "native-core"))) root = root.Parent!;
        using var doc = JsonDocument.Parse(File.ReadAllText(Path.Combine(root.FullName, "native-core", "testdata", "policy_cases.json")));
        foreach (var test in doc.RootElement.EnumerateArray())
        {
            if (!test.TryGetProperty("playlist_actions", out var actions)) continue;
            var request = test.GetProperty("request");
            var ids = request.GetProperty("expected").EnumerateArray().Select(id => id.GetString()!).ToArray();
            var result = PlaylistWriteResult.Read(request, ids, false);
            Assert.Equal(actions.EnumerateArray().Select(a => a.GetString()),
                result.Targets.SelectMany(t => t.Rows(true)).Select(r => r.Action.ToString().ToLowerInvariant()));
        }
    }

    [Theory]
    [InlineData("true", true)]
    [InlineData("false", false)]
    [InlineData("null", null)]
    public async Task PlaylistBatchKeepsRealCountsAndScanSetting(string scan, bool? expected)
    {
        using var client = new HttpTrackFerryApiClient(_route.ActiveBaseUrl);
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "demo:1" };
        _reply = path => path == "/api/acquire"
            ? (200, $$$"""{"status":{"ready":true},"settings":{"auto_playlist":true,"auto_scan":{{{scan}}}}}""")
            : (200, """{"targets":[{"id":"b","status":"failed","message":"歌单已满"},{"id":"a","status":"changed","added":2,"unchanged":1,"queued":3}]}""");
        var targets = await PlaylistTargets.ForAsync(_repository, [song]);
        Assert.Equal(expected, targets.AutoScan);
        var response = await client.AddTracksToPlaylistsAsync(["a", "b"], [song, song with { Id = "42" }]);
        Assert.False(response.Ok);
        var first = response.Targets[0];
        Assert.Equal((2, 1, 3), (first.Added, first.Unchanged, first.Queued));
        var queued = first.Rows(targets.AutoScan).Single(row => row.Action == PlaylistAction.Progress);
        Assert.Equal(expected == true, queued.Detail.Contains("自动加入"));
        Assert.Equal(expected == false, queued.Detail.Contains("手动加入"));
        Assert.Equal("歌单已满", response.Targets[1].Rows(null).Single().Detail);
        using var sent = JsonDocument.Parse(_bodies.Last());
        Assert.Equal("demo:1", sent.RootElement.GetProperty("songs")[0].GetProperty("key").GetString());
        Assert.Equal(42, sent.RootElement.GetProperty("songs")[1].GetProperty("track_id").GetInt32());
    }

    [Fact]
    public async Task RetryOnlyContinuesTheFailedPlaylistAndBatch()
    {
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0];
        var a = new PlaylistItem("a", "通勤", "", null, 0, []);
        var b = a with { Id = "b", SourceKind = "feiniu" };
        var choices = PlaylistChoice.For([a, b]).ToList();
        Assert.Equal([1, 1, 2], choices.Select(c => c.Lists.Count));
        var write = new PlaylistWrite(choices.Last().Lists, Enumerable.Range(1, 2001).Select(i => song with { Id = i.ToString() }).ToArray());
        var calls = new List<(string, string)>();
        Task<PlaylistWriteResult> Send(string[] ids, TrackItem[] part)
        {
            calls.Add((string.Join(",", ids), part[0].Id));
            return Task.FromResult(new PlaylistWriteResult(ids.Select(id => id == "b" && calls.Count == 2
                ? new PlaylistWriteTarget(id, "failed", Message: "中断") : new PlaylistWriteTarget(id, "changed", Added: part.Length)).ToArray()));
        }
        await write.SubmitAsync(null, Send);
        Assert.False(write.Complete);
        Assert.Equal(2000, write["b"].Added);
        await write.SubmitAsync("a", Send);
        await write.SubmitAsync("b", Send, read: _ => Task.FromResult<IReadOnlySet<string>?>(new HashSet<string>()));
        Assert.True(write.Complete);
        Assert.Equal([("a,b", "1"), ("a,b", "2001"), ("b", "2001")], calls);
        Assert.Equal(2001, write["b"].Added);
    }

    [Fact]
    public async Task MissingReceiptChecksOnlyFailedListAndDoesNotCreditExistingSongs()
    {
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0];
        var list = new PlaylistItem("a", "通勤", "", null, 0, []);
        var write = new PlaylistWrite([list, list with { Id = "b" }],
            Enumerable.Range(1, 2001).Append(1).Select(i => song with { Id = i.ToString() }).ToArray());
        await write.SubmitAsync(null, (ids, part) => Task.FromResult(new PlaylistWriteResult(ids.Select(id =>
            id == "a" ? new PlaylistWriteTarget(id, "failed", Added: 1, Failed: 1998, Unchanged: 1) :
                new PlaylistWriteTarget(id, "changed", Added: part.Length)).ToArray())));
        Assert.Equal(2001, write["b"].Added);
        _reply = _ => (200, """{"list":{"guid":"a"},"total":3,"entries":[]}""");
        Task<IReadOnlySet<string>?> Read(string id) => _repository.ReadPlaylistMembershipAsync(id);
        await write.SubmitAsync("a", (_, _) => throw new Exception(), read: Read);
        Assert.False(write.Complete);
        _reply = _ => (200, """{"list":{"guid":"a","read_only":true},"total":0,"entries":[]}""");
        await write.SubmitAsync("a", (_, _) => throw new Exception(), read: Read);
        _reply = _ => (200, """{"list":{"guid":"a"},"total":3,"entries":[{"track":{"id":1}},{"track":{"id":4}},{"track":{"id":2001}}]}""");
        await write.SubmitAsync("a", (ids, part) =>
        {
            Assert.Equal("a", Assert.Single(ids));
            Assert.Equal(1998, part.Length);
            Assert.DoesNotContain(part, t => t.Id is "1" or "4" or "2001");
            return Task.FromResult(new PlaylistWriteResult([new("a", "changed", Added: part.Length)]));
        }, read: Read);
        Assert.True(write.Complete);
        Assert.Equal((1999, 2), (write["a"].Added, write["a"].Unchanged));
    }

    [Fact]
    public async Task LostReceiptRequiresFullReadAndLatePermissionFailureKeepsConfirmedPrefix()
    {
        var song = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0];
        var write = new PlaylistWrite([new("a", "通勤", "", null, 0, [])],
            Enumerable.Range(1, 2001).Select(i => song with { Id = i.ToString() }).ToArray());
        var sent = new List<string[]>();
        Task<PlaylistWriteResult> Send(string[] ids, TrackItem[] rows)
        {
            sent.Add(rows.Select(x => x.Id).ToArray());
            return Task.FromResult(sent.Count == 2 ? PlaylistWriteResult.Unconfirmed(ids, "断线")
                : new PlaylistWriteResult([new("a", "changed", Added: rows.Length)]));
        }
        Task<IReadOnlySet<string>?> Read(string id) => _repository.ReadPlaylistMembershipAsync(id);
        await write.SubmitAsync(null, Send);
        _reply = _ => (403, "{}");
        await write.SubmitAsync("a", Send, read: Read);
        Assert.False(write.Complete);
        Assert.Equal(2000, write["a"].Added);
        _reply = _ => (200, """{"list":{"guid":"other"},"total":0,"entries":[]}""");
        await write.SubmitAsync("a", Send, read: Read);
        Assert.False(write.Complete);
        _reply = _ => (200, """{"list":{"guid":"a"},"total":1,"entries":[{"track":{"id":2001}}]}""");
        await write.SubmitAsync("a", Send, read: Read);
        Assert.True(write.Complete);
        Assert.Equal(2, sent.Count);
        Assert.Equal("2001", Assert.Single(sent[1]));
        Assert.Equal((2000, 1), (write["a"].Added, write["a"].Unchanged));
    }

    [Fact]
    public async Task SplitWriteTransportLossDoesNotCreateAgainOrReplayConfirmedSongs()
    {
        var track = (await new SandboxMusicRepository().GetLibraryTracksAsync())[0] with { Id = "23" };
        var plan = new QueuePlaylists([track, track with { Id = "24" }]);
        var created = 0;
        Task<PlaylistItem> Create(string title)
        {
            created++;
            return Task.FromResult(new PlaylistItem("a", title, "", null, 0, []));
        }
        Task<IReadOnlySet<string>?> Read(string id) => Task.FromResult<IReadOnlySet<string>?>(new HashSet<string> { "23" });
        await Assert.ThrowsAsync<InvalidOperationException>(() => plan.SaveAsync("下午", Create,
            (_, _) => throw new HttpRequestException(), Read, () => true));
        await plan.SaveAsync("下午", Create, (ids, songs) =>
        {
            Assert.Equal("24", Assert.Single(songs).Id);
            return Task.FromResult(new PlaylistWriteResult([new("a", "changed", Added: 1)]));
        }, Read, () => true);
        Assert.Equal(1, created);
        Assert.Equal(1, plan.Saved);
    }

    [Fact]
    public void UnconfirmedTargetsCannotLookLikeExistingSongs()
    {
        using var reply = JsonDocument.Parse("""{"targets":[{"id":"a","status":"queued"},{"id":"b","status":"changed"},{"id":"b","status":"unchanged"}]}""");
        var targets = PlaylistWriteResult.Read(reply.RootElement, ["a", "b", "c"], true).Targets;
        Assert.Equal(1, targets[0].Queued);
        Assert.All(targets.Skip(1), t => Assert.Equal(PlaylistAction.Retry, t.Rows(true).Single().Action));
        Assert.Equal(0, PlaylistWriteResult.Read(reply.RootElement, ["a"], false).Targets[0].Queued);
    }
}
