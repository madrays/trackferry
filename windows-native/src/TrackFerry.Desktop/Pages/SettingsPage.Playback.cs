using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.Pages;

public sealed partial class SettingsPage
{
    private void SyncDesktop()
    {
        if (_services.DesktopLyricsWindow is not { } desktop) return;
        var previous = _isInitializing;
        _isInitializing = true;
        try
        {
            Status("desktop-lyrics", !desktop.IsVisible ? "未开启" : desktop.IsLocked ? "已锁定" : "已开启");
            DesktopVisibility.Content = !desktop.IsVisible ? "显示桌面歌词" : desktop.IsLocked ? "解锁桌面歌词" : "隐藏桌面歌词";
            DesktopLock.Content = desktop.IsLocked ? "解锁" : "锁定";
            DesktopLyricsFontSlider.Value = desktop.FontSize;
            DesktopLyricsFontSlider.Header = $"字号：{desktop.FontSize:0} pt";
            SelectComboByTag(DesktopColor, desktop.ColorPresetId);
            DesktopLayout.Content = _services.LyricsSingleLine ? "切换双行" : "切换单行";
            DesktopTranslation.Content = _services.LyricsShowTranslation ? "隐藏译文" : "显示译文";
            DesktopOutline.Content = desktop.EnableOutline ? "关闭描边" : "开启描边";
        }
        finally { _isInitializing = previous; }
    }

    private void OnDesktopColor(object sender, SelectionChangedEventArgs args)
    {
        if (!_isInitializing && GetSelectedTag(DesktopColor) is { } color)
            _services.DesktopLyricsWindow?.HandleToolbarAction("color:" + color);
    }

    private void OnDesktopAction(object sender, RoutedEventArgs args) =>
        _services.DesktopLyricsWindow?.HandleToolbarAction((string)((Button)sender).Tag);

    private void BindStage()
    {
        void Bind(ComboBox box, (string Id, string Label)[] options, Action<string> set)
        {
            foreach (var (id, label) in options) box.Items.Add(new ComboBoxItem { Content = label, Tag = id });
            box.SelectionChanged += (_, _) =>
            {
                if (!_isInitializing && GetSelectedTag(box) is { } id) set(id);
            };
        }

        Bind(Scene, StageStyles.Scenes, id => _services.StageScene = id);
        Bind(Cover, StageStyles.Covers, id => _services.StageCoverStyle = id);
        Bind(LyricStyle, StageStyles.Lyrics, id => _services.LyricsStyle = id);
        Bind(Wave, StageStyles.Waves, id => _services.StageWaveStyle = id);
    }

    private void SyncStage(object? sender = null, EventArgs? args = null)
    {
        var previous = _isInitializing;
        _isInitializing = true;
        try
        {
            var size = _services.StageLyricSize;
            FontMinus.IsEnabled = size > 18;
            FontPlus.IsEnabled = size < 32;
            FontValue.Text = size.ToString();
            TranslationSwitch.IsOn = _services.ShowStageTranslation;
            Bubbles.IsOn = _services.HotComments.Enabled;
            WaterStageSwitch.IsOn = _services.WaterStageEnabled;
            SelectComboByTag(Scene, _services.StageScene);
            SelectComboByTag(Cover, _services.StageCoverStyle);
            SelectComboByTag(LyricStyle, _services.LyricsStyle);
            SelectComboByTag(Wave, _services.StageWaveStyle);
            Status("lyrics", $"{(Scene.SelectedItem as ComboBoxItem)?.Content} · 字号 {size}" + (TranslationSwitch.IsOn ? " · 译文" : ""));
        }
        finally { _isInitializing = previous; }
    }

    private void OnMotionChanged(object? sender, bool enabled) => SyncStage();
    private void OnCommentsChanged(bool enabled) => SyncStage();
    private void OnLyricSize(object sender, RoutedEventArgs args) =>
        _services.ChangeStageLyrics(ReferenceEquals(sender, FontPlus) ? 2 : -2);

    private void OnTranslation(object sender, RoutedEventArgs args)
    {
        if (!_isInitializing) _services.ChangeStageLyrics(translation: TranslationSwitch.IsOn);
    }

    private void OnBubbles(object sender, RoutedEventArgs args)
    {
        if (!_isInitializing) _services.HotComments.Enabled = Bubbles.IsOn;
    }

    private void OnMembersChanged(object sender, RoutedEventArgs args)
    {
        if (_isInitializing || !Current || ShowRestricted.IsOn == _services.ShowRestrictedSearchSongs) return;
        _services.ShowRestrictedSearchSongs = ShowRestricted.IsOn;
        Status("members", ShowRestricted.IsOn ? "已开启" : "已关闭");
    }
}
