using TrackFerry.CoreBridge.Audio;
using TrackFerry.CoreBridge.Models;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed partial class PlaybackPreloadTests
{
    [Theory]
    [InlineData("flac")]
    [InlineData("ape")]
    [InlineData("wma")]
    public async Task ManualSelectionSilencesOldTrackBeforeWaitingForBytes(string format)
    {
        using var s = new Scene();
        s.Audio.HasLocalDecoder = s.Audio.WmaSupported = true;
        var song = format == "wma" ? Wma : Next with { Format = format };
        await s.Store.PlayQueueAsync([First, song]);
        Assert.True(s.Audio.Running);
        var entered = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var bytes = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        s.Audio.OpeningStream = () => { entered.TrySetResult(); return bytes.Task; };
        var selection = s.Store.NextAsync();
        try
        {
            await entered.Task.WaitAsync(TimeSpan.FromSeconds(5));
            Assert.Equal(song.Id, s.Store.CurrentTrack?.Id);
            Assert.False(s.Audio.Running);
            await s.Store.TogglePlayPauseAsync();
        }
        finally { bytes.TrySetResult(); await selection; }
        Assert.False(s.Audio.Running);
        Assert.Equal(1, s.Audio.Starts);
    }

    [Theory]
    [InlineData("flac")]
    [InlineData("ape")]
    public async Task ExhaustedReadPausesAtLastOutputAndPlayReopensTheSameEntry(string format)
    {
        using var s = new Scene();
        s.Audio.HasLocalDecoder = true;
        var song = First with { Format = format };
        await s.Store.PlayQueueAsync([song, Next]);
        s.Tick(18);
        s.Audio.Running = false;
        s.Audio.ReadFailed = true;
        s.Tick(23);
        Assert.False(s.Store.IsPlaying);
        Assert.Equal(23, s.Store.DisplayedPositionSeconds);
        Assert.Equal(song, s.Store.CurrentTrack);
        Assert.Single(s.Audio.Opened);
        s.Audio.ReadFailed = false;
        s.Audio.OpeningStream = () => throw new IOException();
        await s.Store.TogglePlayPauseAsync();
        Assert.False(s.Store.IsPlaying);
        Assert.Equal(23, s.Store.DisplayedPositionSeconds);
        s.Audio.OpeningStream = null;
        await s.Store.TogglePlayPauseAsync();
        Assert.Equal(3, s.Audio.Opened.Count);
        Assert.All(s.Audio.Opened, path => Assert.Equal(s.Audio.Opened[0], path));
        Assert.Equal(23, s.Audio.At);
        Assert.True(s.Audio.Running);
        s.Tick(24);
        Assert.Single(s.History);
    }

    [Theory]
    [InlineData("flac")]
    [InlineData("ape")]
    public async Task ResumePositionAloneCannotConfirmPlayback(string format)
    {
        using var s = new Scene();
        s.Audio.HasLocalDecoder = true;
        s.Audio.NoOutput = true;
        await s.Store.PlayQueueAsync([First with { Format = format }, Next], startPosition: TimeSpan.FromSeconds(37));
        s.Store.SyncFromClock();
        Assert.Equal(37, s.Store.DisplayedPositionSeconds);
        Assert.Empty(s.History);
        await s.Store.NextAsync();
        s.Audio.NoOutput = false;
        s.Tick(.2);
        Assert.Equal([Next.Id], s.History);
    }
}
