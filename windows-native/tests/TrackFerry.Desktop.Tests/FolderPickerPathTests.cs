using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Pages;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public class FolderPickerPathTests
{
    [Fact]
    public async Task TypingWhileBrowsingWinsUntilTheNextFolderClick()
    {
        var path = "";
        var reply = new TaskCompletionSource<(MusicFolderBrowse? Folder, string Error)>();
        var picker = new FolderPickerPath(_ => reply.Task, value => path = value);
        void Type(string text) { path = text; picker.Edited(); }

        var root = picker.OpenAsync("");
        Type("/music");
        reply.SetResult((new("", "", [], []), ""));
        await root;
        Assert.Equal("/music", path);

        reply = new();
        var child = picker.OpenAsync("/live");
        Assert.Equal("/live", path);
        Type("/clips");
        reply.SetResult((null, "denied"));
        await child;
        Assert.Equal("/clips", path);

        reply = new();
        var next = picker.OpenAsync("/other/");
        reply.SetResult((new("/other", "", [], []), ""));
        await next;
        Assert.Equal("/other", path);
    }
}
