using System.Text.Json;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.ViewModels;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class OnlineSearchTests
{
    private static OnlineSearchPage Parse(string json, int page = 1)
    {
        using var doc = JsonDocument.Parse(json);
        return CoreMusicRepository.ParseOnlineSearchPage(doc.RootElement, page, cover => cover);
    }

    private static OnlineSearchResults Results(OnlineSearchPage page) =>
        new(new SearchResultBundle("同名歌曲", [], page.Tracks, [], [], [], page.Error) { NextOnlinePage = page.NextPage });

    [Fact]
    public void OnlyBooleanTrueIsHiddenAndShowingItNeverUnlocksSongs()
    {
        var page = Parse("""
            {"songs":[
                {"key":"a:1","restricted":true},
                {"key":"a:2","dead":"expired"},
                {"key":"a:3","note":"会员试听","restricted":false},
                {"key":"a:4","restricted":"true"},
                {"key":"a:5","restricted":null},
                {"key":"a:6","restricted":1},
                {"key":"a:7"},
                {"key":"a:8","restricted":true,"dead":"expired"}
            ]}
            """);
        var results = Results(page);
        Assert.Equal(new[] { "a:2", "a:3", "a:4", "a:5", "a:6", "a:7" }, results.Visible(false).Select(t => t.Id));
        Assert.Equal(2, results.HiddenCount(false));
        Assert.Equal(0, results.HiddenCount(true));
        Assert.Equal(page.Tracks, results.Visible(true));
        Assert.Equal(new[] { "a:1", "a:2", "a:8" }, results.Visible(true).Where(t => !t.CanPlay).Select(t => t.Id));
        Assert.Equal(results.Visible(false).Where(t => t.CanPlay), results.Visible(true).Where(t => t.CanPlay));
        Assert.Null(results.NextPage);
    }

    [Fact]
    public void TogglingLeavesMissingRowsLocalMatchesAndOtherCategoriesIntact()
    {
        var page = Parse("""
            {"songs":[{"key":"a:1","restricted":true},{"key":"a:2"}],"sources":[{"state":"timeout"}]}
            """);
        var missing = page.Tracks[1] with { IsMissing = true };
        var first = new SearchResultBundle("同名歌曲", [page.Tracks[0]], [page.Tracks[0], missing],
            [new("album", "同名专辑", "artist", "歌手", 0, "", "", null, 0, 0, [])],
            [new("artist", "歌手", "", null, 0, [], [])], [], page.Error);
        var results = new OnlineSearchResults(first);
        Assert.Same(missing, Assert.Single(results.Visible(false)));
        Assert.False(missing.CanPlay);
        Assert.Equal(2, results.Visible(true).Count);
        Assert.Same(page.Tracks[0], Assert.Single(results.First.LocalTracks));
        Assert.Same(first.Albums, results.First.Albums);
        Assert.Same(first.Artists, results.First.Artists);
        Assert.NotNull(results.First.OnlineError);
    }

    [Fact]
    public async Task DuplicateRestrictedPageStillLeadsToAnOrdinarySong()
    {
        var results = Results(Parse("""{"page":1,"more":true,"songs":[{"key":"a:1","restricted":true}]}"""));
        await results.LoadMoreAsync((_, page, _) =>
        {
            Assert.Equal(2, page);
            return Task.FromResult(Parse("""{"page":2,"more":true,"songs":[{"key":"a:1","restricted":true}]}""", page));
        }, default);
        Assert.Empty(results.Visible(false));
        Assert.Equal(1, results.HiddenCount(false));
        Assert.Equal(3, results.NextPage);
        await results.LoadMoreAsync((_, page, _) =>
        {
            Assert.Equal(3, page);
            return Task.FromResult(Parse("""{"page":3,"more":false,"songs":[{"key":"b:1"}]}""", page));
        }, default);
        Assert.Equal("b:1", Assert.Single(results.Visible(false)).Id);
        Assert.Equal(new[] { "a:1", "b:1" }, results.Visible(true).Select(t => t.Id));
        Assert.NotNull(Assert.Single(AlarmSearchHit.ForResults([], results.Visible(false))).Song);
        Assert.Null(results.NextPage);
    }

    [Fact]
    public async Task RepeatedServerPageStopsEvenWithNewSongsAndMore()
    {
        var results = Results(Parse("""{"page":1,"more":true,"songs":[{"key":"a:1"}]}"""));
        await results.LoadMoreAsync((_, page, _) =>
        {
            Assert.Equal(2, page);
            return Task.FromResult(Parse("""{"page":1,"more":true,"songs":[{"key":"b:1"}]}""", page));
        }, default);
        Assert.Equal(2, results.RawCount);
        Assert.Null(results.NextPage);
        await results.LoadMoreAsync((_, _, _) => throw new Exception("页码没有前进"), default);
    }

    [Fact]
    public async Task HiddenPagesRestoreInPlatformOrder()
    {
        var results = Results(Parse("""
            {"page":1,"more":true,"songs":[{"key":"a:1","restricted":true},{"key":"a:1"}]}
            """));
        Assert.Empty(results.Visible(false));
        Assert.False(results.NoMatches);
        Assert.Equal(1, results.RawCount);
        await results.LoadMoreAsync((query, page, _) =>
        {
            Assert.Equal(results.First.Query, query);
            Assert.Equal(2, page);
            return Task.FromResult(Parse("""
                {"page":2,"more":true,"songs":[{"key":"a:1"},{"key":"b:1","restricted":true}]}
                """, page));
        }, default);
        Assert.Empty(results.Visible(false));
        Assert.Equal(2, results.HiddenCount(false));
        Assert.Equal(3, results.NextPage);
        await results.LoadMoreAsync((_, page, _) => Task.FromResult(Parse("""
            {"page":3,"more":true,"songs":[{"key":"b:1"},{"key":"a:2","title":"同名"},{"key":"b:2","title":"同名"}]}
            """, page)), default);
        Assert.Equal(new[] { "a:2", "b:2" }, results.Visible(false).Select(t => t.Id));
        Assert.Equal(new[] { "a:1", "b:1", "a:2", "b:2" }, results.Visible(true).Select(t => t.Id));
        Assert.Equal(4, results.NextPage);
        await results.LoadMoreAsync((_, _, _) => Task.FromResult(new OnlineSearchPage(results.First.OnlineTracks, 5)), default);
        Assert.Equal(5, results.NextPage);
        await results.LoadMoreAsync((_, _, _) => Task.FromResult(new OnlineSearchPage(results.First.OnlineTracks, 5)), default);
        Assert.Null(results.NextPage);
        Assert.Equal(4, results.RawCount);
        Assert.Equal(2, results.Visible(false).Count);
    }

    [Fact]
    public async Task MissingKeysKeepDistinctRowsAcrossDuplicatePages()
    {
        var page = Parse("""{"songs":[{"title":"甲"},{"title":"乙","restricted":true}],"more":true}""");
        var results = Results(page);
        Assert.Single(results.Visible(false));
        Assert.Equal(2, results.Visible(true).Count);
        await results.LoadMoreAsync((_, _, _) => Task.FromResult(page with { NextPage = 3 }), default);
        Assert.Equal(3, results.NextPage);
        Assert.Equal(2, results.RawCount);
        await results.LoadMoreAsync((_, _, _) => Task.FromResult(page with { NextPage = 3 }), default);
        Assert.Null(results.NextPage);
        Assert.Equal(2, results.RawCount);
    }

    [Fact]
    public void EmptyFailureAndPageBoundariesAreIndependentOfVisibleCount()
    {
        Assert.True(Results(Parse("""{"songs":[]}""")).NoMatches);
        Assert.False(Results(Parse("""{"songs":[],"sources":[{"state":"timeout"}]}""")).NoMatches);
        Assert.False(Results(Parse("""{"songs":[],"more":true}""")).NoMatches);
        Assert.False(Results(Parse("""{"songs":[{"key":"a:1","restricted":true}]}""")).NoMatches);
        Assert.Equal(5, Parse("""{"songs":[],"page":4,"more":true}""", 3).NextPage);
        Assert.Equal(4, Parse("""{"songs":[],"more":true}""", 3).NextPage);
        Assert.Null(Parse("""{"songs":[],"page":2,"more":true}""", 3).NextPage);
        Assert.Null(Parse("""{"songs":[],"page":3,"more":false}""", 3).NextPage);
        Assert.Equal(10, Parse("""{"songs":[],"page":9,"more":true}""", 9).NextPage);
        Assert.Null(Parse("""{"songs":[],"page":10,"more":true}""", 10).NextPage);
        Assert.Null(Parse("""{"songs":[],"page":11,"more":true}""", 2).NextPage);
        Assert.Null(Parse("""{"songs":[],"page":2147483648,"more":true}""", 2).NextPage);
        Assert.Null(Parse("""{"songs":[],"more":true}""", 10).NextPage);
    }

    [Fact]
    public async Task DuplicatePageWithSourceFailureCanRetryTheSamePage()
    {
        var results = Results(Parse("""{"songs":[{"key":"a:1"}],"more":true}"""));
        await results.LoadMoreAsync((_, page, _) => Task.FromResult(Parse("""
            {"page":2,"more":true,"songs":[{"key":"a:1"}],"sources":[{"state":"timeout"}]}
            """, page)), default);
        Assert.True(results.Retry);
        Assert.Equal(2, results.NextPage);
        await results.LoadMoreAsync((_, page, _) =>
        {
            Assert.Equal(2, page);
            return Task.FromResult(Parse("""{"page":2,"more":true,"songs":[{"key":"a:1"}]}""", page));
        }, default);
        Assert.False(results.Retry);
        Assert.Null(results.PageError);
        Assert.Equal(3, results.NextPage);
        Assert.Single(results.Visible(false));
    }

    [Fact]
    public async Task RetryKeepsPreviousRowsAndAnOldRequestCannotAppendAfterCancellation()
    {
        var first = Parse("""{"songs":[{"key":"a:1"}],"more":true}""");
        var results = Results(first);
        await results.LoadMoreAsync((_, _, _) => throw new InvalidOperationException("offline"), default);
        Assert.True(results.Retry);
        Assert.Equal(2, results.NextPage);
        Assert.Single(results.Visible(false));

        using var cancel = new CancellationTokenSource();
        var pending = new TaskCompletionSource<OnlineSearchPage>(TaskCreationOptions.RunContinuationsAsynchronously);
        var loading = results.LoadMoreAsync((_, page, _) =>
        {
            Assert.Equal(2, page);
            return pending.Task;
        }, cancel.Token);
        await results.LoadMoreAsync((_, _, _) => throw new Exception("重复请求"), cancel.Token);
        Assert.True(results.Loading);
        cancel.Cancel();
        var next = Parse("""{"songs":[{"key":"b:2","restricted":true}],"page":2}""", 2);
        pending.SetResult(next);
        await loading;
        Assert.Single(results.Visible(true));
        Assert.False(results.Loading);
        var fresh = Results(first);
        await fresh.LoadMoreAsync((_, _, _) => Task.FromResult(next), default);
        Assert.Equal(2, fresh.Visible(true).Count);
        Assert.Single(fresh.Visible(false));
        Assert.Null(fresh.NextPage);
    }

    [Fact]
    public void AlarmKeepsLocalChoicesAndCannotSelectLockedOnlineRows()
    {
        var results = Results(Parse("""
            {"songs":[{"key":"a:1","restricted":true},{"key":"a:2","dead":"expired"},{"key":"a:3"}]}
            """));
        var local = results.First.OnlineTracks[2] with { Id = "12", IsFavorite = true };
        var off = AlarmSearchHit.ForResults([local], results.Visible(false));
        var on = AlarmSearchHit.ForResults([local], results.Visible(true));
        Assert.Equal("track", off[0].Song?.Kind);
        Assert.Null(off[1].Song);
        Assert.Null(on[1].Song);
        Assert.Null(on[2].Song);
        Assert.Equal("online", on[3].Song?.Kind);
        Assert.Equal(off.Where(hit => hit.Song is not null), on.Where(hit => hit.Song is not null));
    }

    [Fact]
    public async Task ReorderedAndRecycledRowsOnlyAcceptTheirCurrentPlayableSong()
    {
        var seed = Parse("""{"songs":[{"key":"a:1"}]}""").Tracks.Single();
        var tracks = Enumerable.Range(1, 12000).Select(i => seed with
        {
            Id = $"a:{i}", Title = $"{i:D5}", Restricted = i % 2 == 1
        }).ToArray();
        var results = Results(new OnlineSearchPage(tracks, null));
        var table = new LibraryViewModel();
        await table.LoadExplicitTracks(results.Visible(true));
        Assert.Null(table.PlayableSearchRow(0, tracks[0]));
        Assert.Same(tracks[1], table.PlayableSearchRow(1, tracks[1]));
        await table.LoadExplicitTracks(results.Visible(false));
        Assert.Null(table.PlayableSearchRow(1, tracks[1]));
        Assert.Same(tracks[1], table.PlayableSearchRow(0, tracks[1]));
        Assert.Null(table.PlayableSearchRow(0, tracks[1] with { }));
        Assert.Null(table.PlayableSearchRow(-1, tracks[1]));
        Assert.Null(table.PlayableSearchRow(tracks.Length - 1, tracks[^1]));
        await table.ToggleSort(TrackSortColumn.Title);
        await table.ToggleSort(TrackSortColumn.Title);
        await table.LoadExplicitTracks(results.Visible(true));
        Assert.Same(tracks[^1], table.PlayableSearchRow(0, tracks[^1]));
        Assert.Equal(tracks.Length, table.DisplayedTracks.Count);
        Assert.Same(tracks[0], results.Visible(true)[0]);
    }

    [Fact]
    public void LocalPreferenceSurvivesReloadAndIsScopedToServerAndUser()
    {
        var prefs = new OnlineSearchPreferences();
        Assert.False(prefs.ShowsRestricted("one:1"));
        Assert.False(prefs.SetShowRestricted("", true));
        Assert.True(prefs.SetShowRestricted("one:1", true));
        var saved = JsonSerializer.Deserialize<OnlineSearchPreferences>(JsonSerializer.Serialize(prefs))!;
        Assert.True(saved.ShowsRestricted("one:1"));
        Assert.False(saved.ShowsRestricted("one:2"));
        Assert.False(saved.ShowsRestricted("two:1"));
        Assert.False(saved.ShowsRestricted("sandbox"));
        saved.SetShowRestricted("two:1", true);
        saved.SetShowRestricted("one:1", false);
        Assert.False(saved.ShowsRestricted("one:1"));
        Assert.True(saved.ShowsRestricted("two:1"));
    }
}
