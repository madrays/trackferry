using System.Text.RegularExpressions;
using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class ArtworkCompositionSourceTests
{
    [Fact]
    public void CompositionOwnedArtworkElementsDoNotUseXamlTransforms()
    {
        var root = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "../../../../../src/TrackFerry.Desktop"));
        Assert.Empty(Regex.Matches(File.ReadAllText(Path.Combine(root, "Controls/PlayerArtwork.cs")),
            @"(?:_face|Image)\.(?:Translation|Scale|Rotation|CenterPoint|\w+Transition)\s*="));
        Assert.Empty(Regex.Matches(File.ReadAllText(Path.Combine(root, "MainWindow.Artwork.cs")),
            @"Front\.(?:Translation|Scale)\s*="));
    }
}
