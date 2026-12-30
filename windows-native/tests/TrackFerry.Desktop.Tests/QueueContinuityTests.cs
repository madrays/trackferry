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
        Assert.False(store.RemoveSelected(matches).Ok);
        Assert.True(store.RemoveSelected([matches[0], matches[2]]).Ok);
        Assert.False(store.RemoveSelected([matches[0]]).Ok);
        var saved = await store.PlaylistQueueAsync(default);
        Assert.Equal(602, saved.Count);
        Assert.Equal("9999", saved[481].Id);
        Assert.Equal(37, store.PositionSeconds);
        Assert.Single(await store.SearchQueueAsync("9999", default));
    }
}
