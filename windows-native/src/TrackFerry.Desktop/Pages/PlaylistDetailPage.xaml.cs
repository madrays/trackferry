using TrackFerry.Desktop.Controls;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Navigation;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Data;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.Pages;

public sealed partial class PlaylistDetailPage : Page
{
    private readonly AppServices _services = AppServices.Instance;
    private PlaylistItem? _playlist;
    private string _playlistId = "";
    private int _loadRequest;
    private IDisposable? _loading;
    private bool _ordered;
    private FolderListeningPolicy? _policy;
    private bool? _excluded;
    private ListAboutModel? _about;
    private IReadOnlyList<TrackItem> _tracks = Array.Empty<TrackItem>();

    private SongFilter _filter;
    private IReadOnlyList<TrackItem> _all = [];
    private string? PlaybackId => _filter == SongFilter.All ? _playlist?.Id : null;

    public PlaylistDetailPage()
    {
        InitializeComponent();
        SongFilterMenu.Attach(SongScope, filter => { _filter = filter; ShowSongs(); });
    }

    protected override async void OnNavigatedTo(NavigationEventArgs e)
    {
        base.OnNavigatedTo(e);
        _playlist = e.Parameter as PlaylistItem;
        _playlistId = _playlist?.Id ?? e.Parameter as string ?? "";
        await LoadPlaylistAsync();
    }

    protected override void OnNavigatedFrom(NavigationEventArgs e)
    {
        ++_loadRequest;
        _loading?.Dispose();
        base.OnNavigatedFrom(e);
    }

    private async void OnRetryPlaylistClick(object sender, RoutedEventArgs e)
    {
        if (_services.ActiveRepository is CoreMusicRepository core)
        {
            core.NotifyPlaylistsChanged();
            _playlist = null;
        }
        await LoadPlaylistAsync();
    }

    private async Task LoadPlaylistAsync()
    {
        var request = ++_loadRequest;
        var repository = _services.ActiveRepository;
        bool IsCurrent() => request == _loadRequest && ReferenceEquals(repository, _services.ActiveRepository);
        PlaylistActions.Visibility = ResumeBanner.Visibility = RetryPlaylistBtn.Visibility = Visibility.Collapsed;
        PlaylistTitleText.Text = _playlist?.Name ?? "";
        PlaylistMetaTag.Text = PlaylistDescText.Text = "";
        PlayPlaylistText.Text = "播放全部";
        AboutView.Show(null, _services.ThemeManager.CurrentPalette);
        _tracks = [];
        EmptySelection.Visibility = Visibility.Collapsed;
        PlaylistTrackTable.BindTracks(_tracks);
        using (_loading = _services.MainWindow?.BeginLoading("正在读取歌单…"))
        {
            try
            {
                if (string.IsNullOrWhiteSpace(_playlistId)) throw new InvalidOperationException("缺少歌单编号");
                var playlist = _playlist ?? await repository.GetPlaylistAsync(_playlistId);
                if (!IsCurrent()) return;
                _playlist = playlist ?? throw new InvalidOperationException("找不到这张歌单，或暂时无法读取歌单信息");
                PlaylistTitleText.Text = _playlist.Name;
                PlaylistCoverImage.Source = BrandAssets.PlaylistCover(_playlist.CoverUri);
                if (repository is CoreMusicRepository core)
                {
                    var detail = await core.GetPlaylistDetailAsync(_playlistId);
                    if (!IsCurrent()) return;
                    _tracks = detail.Tracks;
                    _ordered = detail.Ordered;
                    _about = detail.About;
                    _policy = detail.Listening;
                    _excluded = detail.Excluded;
                    _playlist = _playlist with
                    {
                        IsReadOnly = _playlist.IsReadOnly || detail.ReadOnly, CanManage = detail.CanManage ?? _playlist.CanManage,
                        LastPlayedIndex = -1, LastPlayedTrackId = null, LastPlayedPosition = TimeSpan.Zero
                    };
                    if (detail.Index >= 0)
                        _playlist = _playlist with { LastPlayedTrackId = _tracks[detail.Index].Id,
                            LastPlayedPosition = detail.Position, LastPlayedIndex = detail.Index };
                }
                else
                {
                    var tracks = await repository.GetPlaylistTracksAsync(_playlistId);
                    if (!IsCurrent()) return;
                    _tracks = tracks;
                    _ordered = false;
                    _about = null;
                }
            }
            catch (Exception error)
            {
                if (!IsCurrent()) return;
                PlaylistTitleText.Text = _playlist?.Name ?? "歌单读取失败";
                PlaylistDescText.Text = error.Message;
                RetryPlaylistBtn.Visibility = Visibility.Visible;
                return;
            }
        }

        _all = _tracks;
        _filter = SongFilter.All;
        ShowSongs();
    }

    private void ShowSongs()
    {
        _tracks = _filter == SongFilter.All ? _all : _all.Where(t => _filter.Includes(t)).ToArray();
        ResumeBanner.Visibility = Visibility.Collapsed;
        PlayPlaylistText.Text = "播放全部";
        SongScope.Visibility = _playlist?.IsReadOnly == true ? Visibility.Visible : Visibility.Collapsed;
        SongScope.Content = _filter.Label(_tracks.Count);
        if (_playlist is not null)
        {
            var mgrSuffix = !string.IsNullOrWhiteSpace(_playlist.ManagersLabel)
                ? $" · 由 {_playlist.ManagersLabel} 管理"
                : string.Empty;
            PlaylistMetaTag.Text = $"精选歌单 · {_tracks.Count} 首{mgrSuffix}";
            PlaylistTitleText.Text = _playlist.Name;
            PlaylistDescText.Text = _playlist.Description;
            AboutView.Show(_about, _services.ThemeManager.CurrentPalette);
            var playable = _tracks.Any(track => track.CanPlay);
            PlayPlaylistBtn.Visibility = playable ? Visibility.Visible : Visibility.Collapsed;
            PushPlaylistBtn.Visibility = playable && _services.CanUseHomeControl ? Visibility.Visible : Visibility.Collapsed;
            PlaylistActions.Visibility = Visibility.Visible;
            FollowButton.Visibility = _services.CanFollow ? Visibility.Visible : Visibility.Collapsed;
            FollowButton.Content = _services.FollowLabel(_playlistId);
            SyncButton.Visibility = _playlist.IsReadOnly && _playlist.Id.StartsWith("mirror:", StringComparison.Ordinal) &&
                _services.CanSettings && !_services.IsSandboxMode && HttpTrackFerryApiClient.CanSync(_services.CurrentMe)
                ? Visibility.Visible : Visibility.Collapsed;
            var editable = _playlist.Editable && _services.LiveApiClient != null;
            PlaylistTrackTable.RemoveFromPlaylist = editable ? RemoveEntryAsync : null;
            RenameItem.Visibility = _playlist.CanRename ? Visibility.Visible : Visibility.Collapsed;
            RulesItem.Visibility = _policy != null || _excluded != null ? Visibility.Visible : Visibility.Collapsed;
            RestoreCoverItem.Visibility = _playlist.CustomCover ? Visibility.Visible : Visibility.Collapsed;
            EditButton.Visibility = editable ? Visibility.Visible : Visibility.Collapsed;
            // 和网页、安卓一致：有管理权，且是本地歌单或曲库那边允许删的，才给删除
            DeletePlaylistBtn.Visibility = _services.ActiveRepository is CoreMusicRepository && !_playlist.IsReadOnly && _playlist.CanManage
                && (_playlist.SourceKind == "local" || _playlist.Deletable) ? Visibility.Visible : Visibility.Collapsed;

            if (PlaybackId != null && !string.IsNullOrEmpty(_playlist.LastPlayedTrackId))
            {
                var idx = _playlist.LastPlayedIndex;
                var lastTrack = idx >= 0 && idx < _tracks.Count ? _tracks[idx] : _tracks.FirstOrDefault(t => t.Id == _playlist.LastPlayedTrackId);
                if (lastTrack is { CanPlay: true })
                {
                    var showIndex = idx >= 0 && idx < _tracks.Count ? idx : _tracks.ToList().FindIndex(t => t.Id == lastTrack.Id);
                    ResumeBannerText.Text = $"跨端进度记忆 · 上次听到第 {showIndex + 1} 首《{lastTrack.Title}》({TrackItem.FormatTime(_playlist.LastPlayedPosition)})";
                    ResumeBanner.Visibility = Visibility.Visible;
                    PlayPlaylistText.Text = "继续播放";
                }
            }
        }

        var emptyFilter = _tracks.Count == 0 && _filter != SongFilter.All;
        EmptySelection.Visibility = emptyFilter ? Visibility.Visible : Visibility.Collapsed;
        PlaylistTrackTable.Visibility = emptyFilter ? Visibility.Collapsed : Visibility.Visible;
        PlaylistTrackTable.BindTracks(_tracks, PlaybackId, _ordered);
    }

    // 有进度时主按钮接着听，和专辑页、网页、安卓一致；要重听点横条里的「从头播放」
    private void OnPlayPlaylistClick(object sender, RoutedEventArgs e)
    {
        if (ResumeBanner.Visibility == Visibility.Visible) OnResumeProgressClick(sender, e);
        else OnPlayFromStartClick(sender, e);
    }

    private async void OnPlayFromStartClick(object sender, RoutedEventArgs e)
    {
        if (_tracks.Count > 0) await _services.PlaybackStore.PlayQueueAsync(_tracks, -1, PlaybackId, ordered: _ordered);
    }

    private async void OnPushPlaylistClick(object sender, RoutedEventArgs e)
    {
        var targets = await _services.ActiveRepository.GetOutputTargetsAsync();
        var flyout = new MenuFlyout();
        foreach (var target in targets.Where(t => t.Kind != OutputTargetKind.LocalDesktop))
        {
            var t = target;
            var item = new MenuFlyoutItem { Text = $"推送歌单到 {t.Name}" };
            item.Click += async (_, _) =>
            {
                if (_tracks.Count > 0)
                {
                    // 位置只属于上次那首：序号对不上时从头放，不带旧位置
                    var hasResume = PlaybackId != null && _playlist is not null && !string.IsNullOrEmpty(_playlist.LastPlayedTrackId)
                        && _playlist.LastPlayedIndex >= 0 && _playlist.LastPlayedIndex < _tracks.Count;
                    var startIndex = hasResume ? _playlist!.LastPlayedIndex : -1;
                    TimeSpan? startPos = hasResume ? _playlist!.LastPlayedPosition : null;
                    var ok = await _services.PlaybackStore.PushQueueToTargetAsync(t, _tracks, startIndex, _playlist?.Name, PlaybackId, startPos, ordered: _ordered);
                    _services.MainWindow?.ShowToast(ok ? $"已将歌单「{_playlist?.Name}」（{_tracks.Count} 首）推送至 {t.Name}" : $"推送至 {t.Name} 失败");
                }
            };
            flyout.Items.Add(item);
        }
        flyout.ShowAt(PushPlaylistBtn);
    }

    private async void OnResumeProgressClick(object sender, RoutedEventArgs e)
    {
        if (_playlist is null || _tracks.Count == 0) return;
        var idx = _playlist.LastPlayedIndex;
        if (idx < 0 || idx >= _tracks.Count)
            idx = _tracks.ToList().FindIndex(track => track.Id == _playlist.LastPlayedTrackId);
        // 上次那首已经不在歌单里：从头放，不把它的位置套到第一首上
        await _services.PlaybackStore.PlayQueueAsync(_tracks, idx, _playlist.Id, idx < 0 ? null : _playlist.LastPlayedPosition, ordered: _ordered);
    }

    private async void OnDownloadAllClick(object sender, RoutedEventArgs e)
    {
        var result = await _services.ActiveRepository.DownloadSelectionAsync(_tracks);
        _services.MainWindow?.ShowToast(result);
    }

    private async void OnExportPlaylistClick(object sender, RoutedEventArgs e)
    {
        if (_playlist is null) return;
        await LibraryPage.ExportPlaylistWithPickerAsync(this, _playlist.Id, _playlist.Name);
    }

    private async void OnFollow(object sender, RoutedEventArgs e)
    {
        if (_playlist == null) return;
        await _services.ChangeFollowAsync(this, _playlist.Id, _playlist.Name);
        FollowButton.Content = _services.FollowLabel(_playlistId);
    }

    private async void OnSyncChange(object sender, RoutedEventArgs e)
    {
        if (_services.LiveApiClient is not { } api || _playlist is not { IsReadOnly: true } list) return;
        var scope = _services.SearchScope;
        var remove = sender is MenuFlyoutItem { Tag: "stop" };
        bool Current() => IsLoaded && _playlist == list && _services.LiveApiClient == api &&
            scope == _services.SearchScope && _services.CanSettings;
        if (remove)
        {
            var confirm = new ContentDialog
            {
                Title = $"取消同步「{list.Name}」？", Content = "只移除这里的同步副本，网易云原歌单会保留。",
                XamlRoot = XamlRoot, RequestedTheme = DialogLook.Theme, PrimaryButtonText = "取消同步", CloseButtonText = "保留"
            };
            if (await confirm.ShowAsync() != ContentDialogResult.Primary) return;
        }
        if (!Current()) return;
        SyncButton.IsEnabled = false;
        try
        {
            using var loading = _services.MainWindow?.BeginLoading("正在更新歌单…");
            var result = await api.UpdateMirrorAsync(_services.CurrentMe, list.Id, remove);
            if (!Current()) return;
            _services.MainWindow?.ShowToast(result.Message);
            _services.CoreRepository.NotifyPlaylistsChanged();
            if (remove && result.Ok)
            {
                if (Frame.CanGoBack) Frame.GoBack();
                else _services.MainWindow?.NavigateToSection("library", "playlists");
            }
            else { _playlist = null; await LoadPlaylistAsync(); }
        }
        finally { SyncButton.IsEnabled = true; }
    }

    private async Task EditAsync(string title, object content, string submit, Func<HttpTrackFerryApiClient, PlaylistItem, Task<ApiActionResult>> apply)
    {
        if (!EditButton.IsEnabled || _playlist is not { Editable: true } list || _services.LiveApiClient is not { } api) return;
        var request = _loadRequest;
        var scope = _services.SearchScope;
        bool Current() => request == _loadRequest && scope == _services.SearchScope && api == _services.LiveApiClient;
        var dialog = new ContentDialog
        {
            XamlRoot = XamlRoot, RequestedTheme = DialogLook.Theme, CornerRadius = DialogLook.Corner,
            Title = title, Content = content, PrimaryButtonText = submit, CloseButtonText = "取消"
        };
        if (await dialog.ShowAsync() != ContentDialogResult.Primary || !Current()) return;
        EditButton.IsEnabled = false;
        try
        {
            var result = await apply(api, list);
            if (!Current()) return;
            _services.MainWindow?.ShowToast(result.Message);
            _services.CoreRepository.NotifyPlaylistsChanged();
            _playlist = null;
            await LoadPlaylistAsync();
        }
        catch (Exception ex) { if (Current()) _services.MainWindow?.ShowToast(ex.Message); }
        finally { EditButton.IsEnabled = true; }
    }

    private async void OnChangeCover(object sender, RoutedEventArgs e)
    {
        if (_playlist is not { Editable: true } list || _services.LiveApiClient is not { } api) return;
        var scope = _services.SearchScope;
        bool Current() => IsLoaded && _playlist == list && api == _services.LiveApiClient && scope == _services.SearchScope;
        EditButton.IsEnabled = false;
        try
        {
            var reset = sender is MenuFlyoutItem { Tag: "reset" };
            var image = reset ? null : await SquarePicture.PickAsync(800);
            if ((!reset && image == null) || !Current()) return;
            var result = await api.SetPlaylistCoverAsync(list, image);
            if (!Current()) return;
            _services.MainWindow?.ShowToast(result.Message);
            if (!result.Ok) return;
            _services.CoreRepository.NotifyPlaylistsChanged();
            _playlist = null;
            await LoadPlaylistAsync();
        }
        catch (Exception ex) { if (Current()) _services.MainWindow?.ShowToast(ex.Message); }
        finally { EditButton.IsEnabled = true; }
    }

    private async void OnRename(object sender, RoutedEventArgs e)
    {
        var name = new TextBox { Text = _playlist?.Name ?? "", MaxLength = 40 };
        await EditAsync("重命名歌单", name, "保存", (api, list) => api.RenamePlaylistAsync(list, name.Text));
    }

    private Task RemoveEntryAsync(TrackItem song) =>
        !_tracks.Contains(song, ReferenceEqualityComparer.Instance) ? Task.CompletedTask : EditAsync("从歌单移除", $"移除《{song.Title}》？曲库文件会保留。", "移除",
            (api, list) => api.RemovePlaylistEntryAsync(list, song.EntryRef));

    private async void OnRules(object sender, RoutedEventArgs e)
    {
        var ordered = new CheckBox { Content = "按顺序播放一次", IsChecked = _policy?.Ordered };
        var remember = new CheckBox { Content = "跨设备记住播放进度", IsChecked = _policy?.Remember };
        var byTitle = new CheckBox { Content = "按歌名排序", IsChecked = _policy?.ByTitle };
        var exclude = new CheckBox { Content = "不参与音乐随机", IsChecked = _excluded };
        var panel = new StackPanel();
        if (_policy != null) { panel.Children.Add(ordered); panel.Children.Add(remember); panel.Children.Add(byTitle); }
        if (_excluded != null) panel.Children.Add(exclude);
        var scope = _services.SearchScope;
        await EditAsync("顺序与进度", panel, "保存", async (api, list) =>
        {
            var policy = new FolderListeningPolicy(ordered.IsChecked == true, remember.IsChecked == true, byTitle.IsChecked == true);
            if (_policy != null && policy != _policy)
            {
                var result = await api.SetListListeningAsync(list.Id, policy);
                if (!result.Ok) return new(false, result.Error);
            }
            if (_excluded != null && _excluded != exclude.IsChecked && api == _services.LiveApiClient && scope == _services.SearchScope)
            {
                var result = await api.SetListRandomExclusionAsync(list.Id, exclude.IsChecked == true);
                if (!result.Ok) return new(false, result.Error);
            }
            return new(true, "已保存");
        });
    }

    private async void OnDeletePlaylistClick(object sender, RoutedEventArgs e)
    {
        if (_playlist is not { Editable: true } list || _services.ActiveRepository is not CoreMusicRepository repository) return;
        var scope = _services.SearchScope;
        var owner = _services.LiveApiClient;
        bool Current() => IsLoaded && owner != null && owner == _services.LiveApiClient && scope == _services.SearchScope && _playlist == list;
        var where = _playlist.SourceKind == "local" ? "" : "在曲库服务器上";
        var dialog = new ContentDialog
        {
            RequestedTheme = DialogLook.Theme, Foreground = DialogLook.Ink, BorderBrush = DialogLook.Line, CornerRadius = DialogLook.Corner,
            XamlRoot = XamlRoot,
            Title = "删除歌单",
            Content = _playlist.SourceKind == "local"
                ? $"删除「{_playlist.Name}」？里面的歌曲会留在曲库和收藏中。"
                : $"{where}删除「{_playlist.Name}」？那边的 App 里也会一起消失，里面的歌曲会留在曲库和收藏中。",
            PrimaryButtonText = "删除",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Close,
        };
        if (await dialog.ShowAsync() != ContentDialogResult.Primary || !Current()) return;
        DeletePlaylistBtn.IsEnabled = false;
        var result = await repository.DeletePlaylistAsync(list.Id);
        if (!Current()) return;
        _services.MainWindow?.ShowToast(result.Message);
        if (!result.Ok)
        {
            DeletePlaylistBtn.IsEnabled = true;
            return;
        }
        if (Frame.CanGoBack) Frame.GoBack();
    }

    private void OnBackClick(object sender, RoutedEventArgs e)
    {
        if (Frame.CanGoBack) Frame.GoBack();
    }
}
