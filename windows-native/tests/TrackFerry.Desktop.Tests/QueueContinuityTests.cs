using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.State;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class QueueContinuityTests
{
    private static TrackItem Song(int id) => new(id.ToString(), $"虚构歌曲{id}", "", "蓝鸟", "", "小岛",
        TimeSpan.FromMinutes(3), "flac", 0, 0, 0, null, 0, 0, false, false, false, "曲库", "");

    [Fact]
    public async Task SplitQueueRetainsOrderAndResumesOnlyUnconfirmedPart()
    {
        var plan = new QueuePlaylists(Enumerable.Range(1, 2002).Select(Song).Append(Song(1))
            .Append(Song(9) with { IsMissing = true }).ToArray());
        Assert.Equal((2, 2), (plan.Skipped, plan.Count));
        Assert.Equal(40, plan.Name(new string('琴', plan.TitleLimit), plan.Count - 1).Length);
        var created = new List<string>();
        var parts = new List<TrackItem[]>();
        Task Save(bool current) => plan.SaveAsync("旅程", name =>
        {
            created.Add(name);
            return Task.FromResult(new PlaylistItem(name, name, "", null, 0, []));
        }, (ids, songs) =>
        {
            parts.Add(songs);
            return Task.FromResult(parts.Count == 2 ? PlaylistWriteResult.Unconfirmed(ids, "") :
                new PlaylistWriteResult([new(ids[0], "changed", Added: songs.Length)]));
        }, id => Task.FromResult<IReadOnlySet<string>?>(new HashSet<string> { "2001" }), () => current);
        await Assert.ThrowsAsync<InvalidOperationException>(() => Save(true));
        Assert.Equal(1, plan.Saved);
        await Assert.ThrowsAsync<InvalidOperationException>(() => Save(false));
        await Save(true);
        Assert.Equal(2, created.Distinct().Count());
        Assert.Equal(2, created.Count);
        Assert.Equal(2000, parts[0].Length);
        Assert.Equal("2001", parts[1][0].Id);
        Assert.Equal("2002", Assert.Single(parts[2]).Id);
    }

    [Fact]
    public async Task RelatedPicksAvoidNeighborsAndDoNotStartPausedMusic()
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager());
        await store.RestoreAfterUpdateAsync(new([Song(1), Song(2)], 0, null, false, "1", false, 37, PlaybackMode.RepeatAll, 0));
        var same = store.CaptureQueue();
        var picks = store.RelatedPicks([Song(2), Song(1) with { Id = "other:1" }, Song(3), Song(3), Song(4) with { Restricted = true }]);
        Assert.Equal("3", Assert.Single(picks).Id);
        Assert.Equal(1, store.AppendRelated(picks, same));
        Assert.Equal(0, store.AppendRelated([Song(4)], same));
        Assert.Equal(["1", "2", "3"], (await store.PlaylistQueueAsync(default)).Select(t => t.Id));
        Assert.False(store.IsPlaying);
        Assert.Equal(37, store.PositionSeconds);
    }

    [Fact]
    public void AvatarIsLocalToOneServerAndMemberAndCanBeForgotten()
    {
        var root = Directory.CreateTempSubdirectory();
        try
        {
            var avatars = new LocalAvatars(root.FullName);
            avatars.Set("one:1", [1]);
            avatars.Set("one:2", [2]);
            avatars.Set("two:1", [3]);
            avatars.Set("one:1", null);
            Assert.Null(avatars.Read("one:1"));
            Assert.Equal(new byte[] { 2 }, avatars.Read("one:2"));
            Assert.Equal(new byte[] { 3 }, new LocalAvatars(root.FullName).Read("two:1"));
            Assert.Throws<ArgumentException>(() => avatars.Set("", [0]));
        }
        finally { root.Delete(true); }
    }

    [Fact]
    public async Task QueueChangesInvalidateConfirmationAndLaterSplitWrites()
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager());
        var rows = Enumerable.Range(1, 2001).Select(Song).ToArray();
        await store.RestoreAfterUpdateAsync(new(rows, 0, null, false, "1", false, 20, PlaybackMode.RepeatAll, 0));
        var current = store.CaptureQueue();
        var plan = new QueuePlaylists(await store.PlaylistQueueAsync(default));
        var calls = 0;
        await Assert.ThrowsAsync<InvalidOperationException>(() => plan.SaveAsync("早班", name =>
        {
            calls++;
            store.EnqueueEnd(Song(9001));
            return Task.FromResult(new PlaylistItem("a", name, "", null, 0, []));
        }, (_, _) => throw new Exception(), _ => throw new Exception(), current));
        Assert.Equal(1, calls);
        Assert.Equal(0, plan.Saved);
        Assert.False(current());
        var next = store.CaptureQueue();
        await store.PlayQueueIndexAsync(1);
        Assert.False(next());
    }

    [Fact]
    public async Task ArchiveRestoresLastPageAndKeepsDuplicatePositions()
    {
        var tracks = Enumerable.Range(1, 734).Select(Song).Append(Song(2)).ToArray();
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager());
        await store.RestoreAfterUpdateAsync(new(tracks, 734, null, false, "2", false, 31, PlaybackMode.Shuffle, 0));
        Assert.Equal(735, store.QueueTotalCount);
        Assert.Equal(734, store.CurrentQueueIndex + store.QueuePageOffset);
        Assert.Equal(31, store.PositionSeconds);
        Assert.False(store.IsPlaying);
        await store.BrowseQueuePageAsync(-1);
        var snapshot = store.CaptureSessionSnapshot()!;
        Assert.Equal(tracks, snapshot.Tracks);
        Assert.Equal(734, snapshot.Index);
        Assert.Equal(PlaybackMode.Shuffle, snapshot.Mode);
        store.EnqueueNext(Song(9));
        Assert.Equal("9", store.CaptureSessionSnapshot()!.Tracks[735].Id);
    }

    [Fact]
    public void LocateRechecksIdentityAndInvalidatesWhenServerChanges()
    {
        var current = true;
        using var queue = new SelectionPlaybackQueue(Enumerable.Range(1, 709).Select(Song), () => current);
        Assert.Equal(708, queue.Locate("709", 1, default));
        Assert.Equal(-1, queue.Locate("710", 1, default));
        Assert.Throws<OperationCanceledException>(() => queue.Complete(new CancellationToken(true)));
        current = false;
        Assert.Throws<InvalidDataException>(() => queue.Read(0, 60));
    }

    [Fact]
    public async Task LostLastSongStartsAtFirstPlayableWithoutBorrowingTime()
    {
        var rows = Enumerable.Range(1, 401).Select(Song).ToArray();
        rows[0] = rows[0] with { Restricted = true };
        rows[^1] = rows[^1] with { IsMissing = true };
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager());
        await store.RestoreAfterUpdateAsync(new(rows, 400, null, false, "401", false, 42, PlaybackMode.RepeatOne, 0));
        Assert.Equal("2", store.CurrentTrack?.Id);
        Assert.Equal(0, store.PositionSeconds);
    }

    [Fact]
    public async Task FilterAndRemoveByOccurrenceKeepCurrentAndAllOtherPages()
    {
        var rows = Enumerable.Range(1, 604).Select(Song).ToArray();
        rows[80] = rows[482] = rows[603] = Song(9999);
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager());
        await store.RestoreAfterUpdateAsync(new(rows, 482, null, false, "9999", false, 37, PlaybackMode.RepeatAll, 0));
        var matches = await store.SearchQueueAsync("歌曲9999", default);
        Assert.Equal(new[] { 80, 482, 603 }, matches.Select(m => m.Index));
        Assert.False((await store.RemoveSelectedAsync(matches)).Ok);
        Assert.True((await store.RemoveSelectedAsync([matches[0], matches[2]])).Ok);
        Assert.False((await store.RemoveSelectedAsync([matches[0]])).Ok);
        var saved = await store.PlaylistQueueAsync(default);
        Assert.Equal(602, saved.Count);
        Assert.Equal("9999", saved[481].Id);
        Assert.Equal(37, store.PositionSeconds);
        Assert.Single(await store.SearchQueueAsync("9999", default));
    }

    [Fact]
    public async Task PausedVersionSwapOnlyChangesSelectedOccurrenceAndPreservesProgress()
    {
        using var audio = new SynthFallbackAudioEngine();
        using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager());
        var songs = Enumerable.Range(1, 507).Select(Song).Append(Song(8)).ToArray();
        await store.RestoreAfterUpdateAsync(new(songs, 507, null, false, "8", false, 23, PlaybackMode.RepeatOne, 0));
        var before = store.QueueRevision;
        Assert.True((await store.ChangeVersionAsync(songs[^1], Song(700), before)).Ok);
        Assert.False(store.IsPlaying);
        Assert.Equal(23, store.PositionSeconds);
        var rows = await store.PlaylistQueueAsync(default);
        Assert.Equal("8", rows[7].Id);
        Assert.Equal("700", rows[507].Id);
        Assert.False((await store.ChangeVersionAsync(songs[^1], Song(701), before)).Ok);
    }

    [Fact]
    public async Task SearchesAndConfirmedPlaybackAreIndependentAndScoped()
    {
        var folder = Directory.CreateTempSubdirectory("tf-journal-");
        try
        {
            var book = new SearchJournal(folder.FullName);
            book.Search("one:7", "  岛 ");
            using var audio = new SynthFallbackAudioEngine();
            using var store = new PlaybackStore(audio, new SandboxMusicRepository(), new NetworkRouteManager());
            await store.PlayQueueAsync([Song(3) with { Restricted = true }], onConfirmed: t => book.Confirm("one:7", t));
            Assert.Empty(book.Read("one:7").Songs);
            await store.PlayQueueAsync([Song(3), Song(4)], 1, onConfirmed: t => book.Confirm("one:7", t));
            store.SyncFromClock();
            Assert.Equal("4", Assert.Single(book.Read("one:7").Songs).Id);
            Assert.Empty(book.Read("one:8").Songs);
            Assert.Empty(book.Read("two:7").Queries);
            book.Clear("one:7", true);
            Assert.Empty(book.Read("one:7").Songs);
            Assert.Equal("岛", Assert.Single(book.Read("one:7").Queries));
        }
        finally { folder.Delete(true); }
    }

    [Fact]
    public void NewAutosaveDoesNotDeleteNamedOrdersOrAnotherAccount()
    {
        var dir = Directory.CreateTempSubdirectory("tf-archive-");
        try
        {
            var auto = Path.Combine(dir.FullName, "account.json");
            var named = auto + "." + Guid.NewGuid().ToString("N") + ".archive";
            string Add(string file, string? id = null)
            {
                var path = PlaybackArchiveFiles.OrderPath(file, id ?? Guid.NewGuid().ToString("N"))!;
                File.WriteAllText(path, "虚构顺序");
                return path;
            }
            var old = Add(auto);
            var manual = Add(named);
            var other = Add(Path.Combine(dir.FullName, "other.json"));
            var id = Guid.NewGuid().ToString("N");
            var active = Add(auto, id);
            PlaybackArchiveFiles.CleanOrders(auto, id);
            Assert.False(File.Exists(old));
            Assert.True(File.Exists(active));
            Assert.True(File.Exists(manual));
            PlaybackArchiveFiles.CleanOrders(named);
            Assert.False(File.Exists(manual));
            Assert.True(File.Exists(active));
            Assert.True(File.Exists(other));
        }
        finally { dir.Delete(true); }
    }
}
