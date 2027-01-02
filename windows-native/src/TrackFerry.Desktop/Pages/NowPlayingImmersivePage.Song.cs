using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;

namespace TrackFerry.Desktop.Pages;

public sealed partial class NowPlayingImmersivePage
{
    private async void OnArtistLink(object sender, RoutedEventArgs e) => await OpenRelatedAsync(true);
    private async void OnAlbumLink(object sender, RoutedEventArgs e) => await OpenRelatedAsync(false);

    private async Task OpenRelatedAsync(bool artist)
    {
        var store = _services.PlaybackStore;
        if (store.CurrentTrack is not { } song || _services.MainWindow is not { } window) return;
        var scope = _services.SearchScope;
        var name = artist ? song.ArtistName : song.AlbumTitle;
        if (string.IsNullOrWhiteSpace(name)) return;
        try
        {
            var repository = _services.ActiveRepository;
            object? detail = null;
            if (!song.IsOnlineSource)
            {
                if (artist) detail = await repository.GetArtistAsync(string.IsNullOrEmpty(song.ArtistId) ? name : song.ArtistId);
                else if (song.AlbumId.Length > 0) detail = await repository.GetAlbumAsync(song.AlbumId);
            }
            else if (repository is CoreMusicRepository core)
            {
                var page = await core.SearchOnlineShelvesAsync(artist ? "artist" : "album", name);
                var hits = page.Items.Where(item => item.Source == song.EffectiveSourceKey &&
                    (song.Origin.Length == 0 || item.Origin == song.Origin) &&
                    string.Equals(item.Name, name, StringComparison.OrdinalIgnoreCase) &&
                    (artist || string.Equals(item.Artist, song.ArtistName, StringComparison.OrdinalIgnoreCase))).Take(2).ToList();
                if (hits.Count == 1) detail = hits[0];
            }
            if (scope != _services.SearchScope || store.CurrentTrack?.Id != song.Id || !IsLoaded) return;
            if (detail is OnlineShelfItem shelf) window.NavigateToSection("online-detail", shelf);
            else if (detail == null) window.NavigateToSection("search", name);
            else window.NavigateToSection(artist ? "artist-detail" : "album-detail", detail);
        }
        catch (Exception) { window.ShowToast("暂时无法打开，请稍后重试"); }
    }

    private async void OnSongDetails(object sender, RoutedEventArgs e)
    {
        var store = _services.PlaybackStore;
        if (store.CurrentTrack is not { } song || XamlRoot == null) return;
        var fields = new StackPanel { Spacing = 8 };
        void Line(string text) => fields.Children.Add(new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap, IsTextSelectionEnabled = true });
        Line(song.DisplayTitle);
        Line($"{song.ArtistName} · {song.AlbumTitle}");
        Line($"{store.ResolveTrackSource(song).Label} · {store.QualityFor(song)} · {TrackItem.FormatTime(song.Duration)}");
        if (store.CurrentTech is { } tech && tech.Label.Length > 0) Line(tech.Label);
        if (store.ResolveTrackSource(song).Tooltip is { Length: > 0 } where) Line(where);
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot, Title = "歌曲详情", Content = fields, CloseButtonText = "关闭",
            PrimaryButtonText = "选择版本", SecondaryButtonText = "查看热评",
            IsPrimaryButtonEnabled = !_services.IsSandboxMode && !store.IsSwitchingTrack
        };
        using var discovery = new CancellationTokenSource();
        if (!_secondary && store.ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop &&
            _services.ActiveRepository is CoreMusicRepository core)
        {
            var scope = _services.SearchScope;
            var same = store.CaptureQueue();
            var more = new Button { Content = "顺着听" };
            fields.Children.Add(more);
            more.Click += async (_, _) =>
            {
                more.IsEnabled = false;
                more.Content = "正在找歌…";
                bool Current() => !discovery.IsCancellationRequested && IsLoaded && scope == _services.SearchScope && same();
                try
                {
                    var groups = await core.RelatedAsync(song, discovery.Token);
                    if (!Current()) { more.Content = "队列已变化"; return; }
                    foreach (var group in groups)
                    {
                        var songs = store.RelatedPicks(group.Songs);
                        if (songs.Count == 0) continue;
                        var append = new Button { Content = $"{group.Label} · {songs.Count} 首加入队尾" };
                        var preview = new MenuFlyout();
                        foreach (var track in songs)
                            preview.Items.Add(new MenuFlyoutItem { Text = track.DisplayTitle, IsEnabled = false });
                        append.ContextFlyout = preview;
                        append.Click += (_, _) =>
                        {
                            var count = store.AppendRelated(songs, Current);
                            dialog.Hide();
                            _services.MainWindow?.ShowToast(count == 0 ? "队列已变化或已满" : $"已将 {count} 首放到队尾");
                        };
                        fields.Children.Add(append);
                    }
                    if (fields.Children.Last() != more) more.Visibility = Visibility.Collapsed;
                    else more.Content = "暂无其他可播歌曲";
                }
                catch (OperationCanceledException) { }
                catch (Exception) { more.IsEnabled = true; more.Content = "重新找歌"; }
            };
        }
        dialog.Closed += (_, _) => discovery.Cancel();
        var action = await dialog.ShowAsync();
        if (store.CurrentTrack?.Id != song.Id || !IsLoaded) return;
        if (action == ContentDialogResult.Primary) await ChooseVersionAsync();
        if (action == ContentDialogResult.Secondary && _services.MainWindow is { } window)
            await window.OpenCommentsDrawerAsync(song);
    }

    private async void OnVersions(object sender, RoutedEventArgs e) => await ChooseVersionAsync();

    private async Task ChooseVersionAsync()
    {
        var store = _services.PlaybackStore;
        if (store.CurrentTrack is not { } song || _services.ActiveRepository is not CoreMusicRepository repo ||
            _services.MainWindow is not { } window || XamlRoot == null) return;
        var scope = _services.SearchScope;
        int revision = store.QueueRevision;
        var output = store.ActiveOutputTarget;
        using var cancel = new CancellationTokenSource();
        var choices = new ListView { Height = Math.Clamp(XamlRoot.Size.Height - 300, 110, 350), SelectionMode = ListViewSelectionMode.Single };
        var hint = new TextBlock { Text = "正在查找可用版本…", TextWrapping = TextWrapping.Wrap };
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot, Title = "选择版本", PrimaryButtonText = "切换", CloseButtonText = "取消",
            IsPrimaryButtonEnabled = false, Content = new StackPanel { Spacing = 8, Children = { hint, choices } }
        };
        IReadOnlyList<CoreMusicRepository.VersionChoice> options = [];
        choices.SelectionChanged += (_, _) => dialog.IsPrimaryButtonEnabled = choices.SelectedIndex >= 0;
        dialog.Opened += async (_, _) =>
        {
            try
            {
                options = await repo.VersionsAsync(song, cancel.Token);
                if (cancel.IsCancellationRequested || scope != _services.SearchScope) return;
                hint.Text = options.Count == 0 ? "暂时没有其他可用版本" : $"《{song.Title}》 · 保留播放位置和列表";
                choices.ItemsSource = options.Select(v => v.Label).ToArray();
                choices.Focus(FocusState.Keyboard);
            }
            catch (Exception) { if (!cancel.IsCancellationRequested) hint.Text = "未能读取版本，请稍后重试"; }
        };
        try
        {
            var result = await dialog.ShowAsync();
            cancel.Cancel();
            if (result != ContentDialogResult.Primary || choices.SelectedIndex < 0 || !IsLoaded) return;
            if (scope != _services.SearchScope || output != store.ActiveOutputTarget || store.QueueRevision != revision)
            {
                window.ShowToast("播放已变化，请重新选择");
                return;
            }
            var changed = await store.ChangeVersionAsync(song, options[choices.SelectedIndex].Track, revision);
            window.ShowToast(changed.Message);
        }
        catch (Exception) { window.ShowToast("无法切换版本，请检查播放设备和网络"); }
    }

    private async void OnResetOffset(object sender, RoutedEventArgs e)
    {
        var store = _services.PlaybackStore;
        if (store.CurrentLyrics is not { } lyrics) return;
        var result = await store.AdjustLyricOffsetAsync(-lyrics.OffsetMs);
        _services.MainWindow?.ShowToast(result.Message);
    }
}
