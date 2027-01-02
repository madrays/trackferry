using Xunit;

namespace TrackFerry.Desktop.Tests;

public sealed class MvHighContrastSourceTests
{
    [Fact]
    public void MvHighContrastUsesUiSettingsLifecycleAndAccessibilityState()
    {
        var root = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "../../../../../src/TrackFerry.Desktop"));
        var source = File.ReadAllText(Path.Combine(root, "Controls/MvView.cs"));

        Assert.DoesNotContain("ThemeSettings", source);
        Assert.Contains("private readonly AccessibilitySettings _accessibility = new();", source);
        Assert.Contains("internal bool IsHighContrast => _accessibility.HighContrast;", source);
        Assert.Contains("_ui.ColorValuesChanged += OnColorValuesChanged;", source);
        Assert.Contains("_ui.ColorValuesChanged -= OnColorValuesChanged;", source);
        Assert.Contains("DispatcherQueue.TryEnqueue(() =>", source);
        Assert.Contains("if (!IsLoaded) return;", source);
        Assert.Contains("Restyle();", source);
        Assert.Contains("SyncTitleBarChrome();", source);
    }
}
