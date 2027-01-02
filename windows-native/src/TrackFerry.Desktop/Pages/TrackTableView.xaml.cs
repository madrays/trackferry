using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Data;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using System.Collections.Specialized;
using System.Text.Json;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Controls;
using TrackFerry.Desktop.Services;
using TrackFerry.Desktop.ViewModels;

namespace TrackFerry.Desktop.Pages;

public sealed partial class TrackTableView : UserControl
{
    private readonly AppServices _services = AppServices.Instance;
    private CoreMusicRepository? _pagedRepository;
    private JsonElement? _nextPage;
    private int _pageGeneration;
    private int _loadingGeneration = -1;
    private CancellationTokenSource? _opening;
    private string _query = "";
    public LibraryViewModel ViewModel { get; } = new();

    public string? SourcePlaylistId { get; set; }
    private bool _sourceOrdered;

    internal bool IsSearchResults { get; set; }

    public TrackTableView()
    {
        InitializeComponent();
        TracksListView.ItemsSource = ViewModel.DisplayedTracks;
        SizeChanged += OnViewSizeChanged;
        Loaded += (_, _) =>
        {
            _services.MvTracks.Changed -= MarkMvs;
            _services.MvTracks.Changed += MarkMvs;
            _services.PlaybackStore.FavoriteChanged -= OnFavoriteChanged;
            _services.PlaybackStore.FavoriteChanged += OnFavoriteChanged;
            _services.ThemeManager.ThemeChanged -= OnThemeChanged;
            _services.ThemeManager.ThemeChanged += OnThemeChanged;
            MarkMvs();
            MarkFavorites();
            ViewModel.DisplayedTracks.CollectionChanged += OnRowsChanged;
            QueueRowNumbers();
        };
        Unloaded += (_, _) =>
        {
            _services.MvTracks.Changed -= MarkMvs;
            _services.PlaybackStore.FavoriteChanged -= OnFavoriteChanged;
            _services.ThemeManager.ThemeChanged -= OnThemeChanged;
            ViewModel.DisplayedTracks.CollectionChanged -= OnRowsChanged;
            TracksListView.LayoutUpdated -= RefreshRowNumbers;
            _opening?.Cancel();
        };
        TracksListView.KeyDown += async (_, e) =>
        {
            if (_searchRevision != 0 || e.Key != global::Windows.System.VirtualKey.Enter || e.Handled || _picking ||
                e.KeyStatus.WasKeyDown || e.OriginalSource is not ListViewItem item || !item.IsEnabled ||
                ViewModel.PlayableSearchRow(TracksListView.IndexFromContainer(item), item.Content) is not { } row) return;
            e.Handled = true;
            await PlayRowAsync(row);
        };
    }

    private bool _picking;

    /// <summary>选了好几首时是在挑歌，小标先收起来。</summary>
    private void OnTracksSelectionChanged(object sender, SelectionChangedEventArgs args)
    {
        var picking = TracksListView.SelectedItems.Count > 1;
        if (picking == _picking) return;
        _picking = picking;
        MarkMvs();
    }

    private void ForEachVisibleRow(Action<DependencyObject, TrackItem> apply)
    {
        if (TracksListView.ItemsPanelRoot is not Panel panel) return;
        foreach (var child in panel.Children)
            if (child is ListViewItem { ContentTemplateRoot: { } root } row && TracksListView.ItemFromContainer(row) is TrackItem track) apply(root, track);
    }

    private void MarkMvs() => ForEachVisibleRow(MarkMv);

    private void MarkMv(DependencyObject root, TrackItem track)
    {
        if (FindDescendant<Button>(root, "RowMvMark") is { } mark)
            MvMark.Apply(mark, track, !_picking && _services.MvTracks.Has(track.Id));
    }

    private void OnFavoriteChanged(object? sender, (string TrackId, bool IsFavorite) e)
        => DispatcherQueue.TryEnqueue(() => { if (IsLoaded) MarkFavorites(e.TrackId); });

    private void OnThemeChanged(object? sender, TrackFerry.Desktop.Design.ThemePreset e)
        => DispatcherQueue.TryEnqueue(() => { if (IsLoaded) MarkFavorites(); });

    private void MarkFavorites(string? onlyTrackId = null) => ForEachVisibleRow((root, track) =>
    {
        if (onlyTrackId is null || track.Id == onlyTrackId) MarkFavorite(root, track);
    });

    private void MarkFavorite(DependencyObject root, TrackItem track)
    {
        if (FindDescendant<Button>(root, "RowFavoriteButton") is not { } btn) return;
        var canFavorite = FavoriteRules.CanFavorite(track);
        btn.Visibility = canFavorite ? Visibility.Visible : Visibility.Collapsed;
        if (!canFavorite) return;
        var isFav = _services.PlaybackStore.IsTrackFavorited(track);
        btn.Tag = isFav;
        ToolTipService.SetToolTip(btn, isFav ? "取消收藏" : "收藏");
        if (FindDescendant<MorphIcon>(root, "RowFavoriteIcon") is { } icon)
        {
            icon.SetActive(isFav);
            icon.Foreground = new SolidColorBrush(isFav ? _services.ThemeManager.CurrentPalette.Heart : _services.ThemeManager.CurrentPalette.Ink2);
        }
    }

    private async void OnRowFavoriteClick(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: TrackItem track } fe || !FavoriteRules.CanFavorite(track)) return;
        var shown = fe.Tag is bool fav ? fav : _services.PlaybackStore.IsTrackFavorited(track);
        await _services.ToggleFavoriteAsync(track with { IsFavorite = shown });
    }

    private void OnRowMvClick(object sender, RoutedEventArgs e)
    {
        if (!_picking && sender is FrameworkElement { DataContext: TrackItem track } && _services.MvTracks.Has(track.Id))
            _services.MainWindow?.OpenMv(track);
    }

    private void OnRowMvTapped(object sender, TappedRoutedEventArgs e) => e.Handled = true;
    private void OnRowMvDoubleTapped(object sender, DoubleTappedRoutedEventArgs e) => e.Handled = true;

    public void BindTracks(IReadOnlyList<TrackItem> tracks, string? playlistId = null, bool ordered = false,
        bool albumTrackNumbers = false)
    {
        _opening?.Cancel();
        _pageGeneration++;
        _pagedRepository = null;
        _nextPage = null;
        SourcePlaylistId = playlistId;
        _sourceOrdered = ordered;
        _ = ViewModel.LoadExplicitTracks(tracks, _query, albumTrackNumbers);
        UpdateSortHeaders();
    }

    public Task BindPagedTracksAsync(CoreMusicRepository repository)
    {
        SourcePlaylistId = null;
        _sourceOrdered = false;
        _pagedRepository = repository;
        return ResetPagesAsync();
    }

    public void SetFilter(string query)
    {
        _query = query.Trim();
        if (_pagedRepository is null) ViewModel.SetFilter(_query);
        else _ = ResetPagesAsync();
    }

    private async Task ResetPagesAsync()
    {
        var repository = _pagedRepository;
        if (repository is null) return;
        _opening?.Cancel();
        var generation = ++_pageGeneration;
        _nextPage = null;
        ViewModel.Clear();
        if (_query.Length == 0)
        {
            await LoadPageAsync(generation, first: true);
            return;
        }
        try
        {
            var rows = await repository.SearchLocalLibraryAsync(_query);
            if (generation == _pageGeneration) await ViewModel.LoadExplicitTracks(rows);
        }
        catch (IOException) { }
    }

    private async Task LoadPageAsync(int generation, bool first = false)
    {
        if (_pagedRepository is not { } repository || generation != _pageGeneration ||
            _loadingGeneration == generation || (!first && _nextPage is null)) return;
        _loadingGeneration = generation;
        try
        {
            var page = await repository.GetLibraryPageAsync(first ? null : _nextPage, 80);
            if (generation != _pageGeneration) return;
            if (page.Reset)
            {
                await ResetPagesAsync();
                return;
            }
            if (first) await ViewModel.LoadExplicitTracks(page.Rows);
            else await ViewModel.AppendTracks(page.Rows);
            if (generation != _pageGeneration) return;
            _nextPage = page.Next;
            UpdateSortHeaders();
        }
        catch (IOException) { }
        finally
        {
            if (_loadingGeneration == generation) _loadingGeneration = -1;
        }
    }

    // 删除或拖动后，仍在屏幕上的行可能只换位置，不重新绑定内容。
    // 在这次布局完成后只刷新已生成的行。尾部续页不影响已有序号。
    private void OnRowsChanged(object? sender, NotifyCollectionChangedEventArgs change)
    {
        if (change.Action == NotifyCollectionChangedAction.Add &&
            change.NewStartingIndex + change.NewItems?.Count == ViewModel.DisplayedTracks.Count) return;
        QueueRowNumbers();
    }

    private void QueueRowNumbers()
    {
        TracksListView.LayoutUpdated -= RefreshRowNumbers;
        TracksListView.LayoutUpdated += RefreshRowNumbers;
    }

    private void RefreshRowNumbers(object? sender, object args)
    {
        TracksListView.LayoutUpdated -= RefreshRowNumbers;
        if (TracksListView.ItemsPanelRoot is not Panel panel) return;
        foreach (var child in panel.Children)
            if (child is ListViewItem { ContentTemplateRoot: { } root } row)
                SetRowNumber(root, TracksListView.IndexFromContainer(row), row.Content);
    }

    private bool SetRowNumber(DependencyObject? root, int index, object? content)
    {
        if (root is null || FindDescendant<TextBlock>(root, "RowNumber") is not { } number) return false;
        var text = ViewModel.RowNumber(index, content);
        number.Text = text;
        return text.Length != 0;
    }

    private void OnContainerContentChanging(ListViewBase sender, ContainerContentChangingEventArgs args)
    {
        var root = args.ItemContainer.ContentTemplateRoot;
        if (args.InRecycleQueue || args.Item is not TrackItem track)
        {
            SetRowNumber(root, -1, null);
            return;
        }
        // 首次建行时模板可能还没就绪，等布局结束再按容器的最新位置补一次。
        if (!SetRowNumber(root, args.ItemIndex, track)) QueueRowNumbers();
        args.ItemContainer.IsEnabled = track.CanPlay;
        if (_nextPage is not null && args.ItemIndex >= ViewModel.DisplayedTracks.Count - 16)
            _ = LoadPageAsync(_pageGeneration);
        if (root is not null)
        {
            if (!_services.CanUseHomeControl && FindDescendant<Button>(root, "RowPushButton") is { } push)
                push.Visibility = Visibility.Collapsed;
            var img = FindDescendant<Image>(root, "RowCoverImage");
            if (img is not null)
            {
                img.Source = BrandAssets.CoverFor(track.CoverUri, track.AlbumTitle ?? track.Title, args.ItemIndex);
            }
            var srcIcon = FindDescendant<SourceBadgeControl>(root, "RowSourceIcon");
            if (srcIcon is not null)
            {
                var srcKey = track.EffectiveSourceKey;
                srcIcon.SetSource(track.IsMissing ? null : srcKey, track.Origin, size: 13);
            }
            MarkMv(root, track);
            MarkFavorite(root, track);
        }
    }

    private static T? FindDescendant<T>(DependencyObject parent, string name) where T : FrameworkElement
    {
        var count = VisualTreeHelper.GetChildrenCount(parent);
        for (var i = 0; i < count; i++)
        {
            var child = VisualTreeHelper.GetChild(parent, i);
            if (child is T fe && fe.Name == name) return fe;
            var found = FindDescendant<T>(child, name);
            if (found is not null) return found;
        }
        return null;
    }

    private void OnViewSizeChanged(object sender, SizeChangedEventArgs e)
    {
        var compact = e.NewSize.Width < 760;
        AlbumHeaderCol.Width = compact ? new GridLength(0) : new GridLength(1.3, GridUnitType.Star);
        AlbumHeaderButton.Visibility = compact ? Visibility.Collapsed : Visibility.Visible;
    }

    private void OnSortTitleClick(object sender, RoutedEventArgs e) => ToggleSort(TrackSortColumn.Title);
    private void OnSortArtistClick(object sender, RoutedEventArgs e) => ToggleSort(TrackSortColumn.Artist);
    private void OnSortAlbumClick(object sender, RoutedEventArgs e) => ToggleSort(TrackSortColumn.Album);
    private void OnSortSpecClick(object sender, RoutedEventArgs e) => ToggleSort(TrackSortColumn.AudioSpec);
    private void OnSortDurationClick(object sender, RoutedEventArgs e) => ToggleSort(TrackSortColumn.Duration);

    private async void ToggleSort(TrackSortColumn col)
    {
        _opening?.Cancel();
        var task = ViewModel.ToggleSort(col);
        UpdateSortHeaders();
        await task;
        UpdateSortHeaders();
    }

    private void UpdateSortHeaders()
    {
        string Mark(TrackSortColumn col, string label)
        {
            if (ViewModel.SortColumn != col) return label;
            return ViewModel.SortDescending ? $"{label} ↓" : $"{label} ↑";
        }

        TitleHeaderText.Text = Mark(TrackSortColumn.Title, "曲名");
        ArtistHeaderText.Text = Mark(TrackSortColumn.Artist, "歌手");
        AlbumHeaderText.Text = Mark(TrackSortColumn.Album, "专辑");
        SpecHeaderText.Text = Mark(TrackSortColumn.AudioSpec, "音质");
        DurationHeaderText.Text = Mark(TrackSortColumn.Duration, "操作 / 时长");
    }

    private async Task<(List<PlaylistItem> Lists, bool AcquireReady)> WritablePlaylistsAsync(IReadOnlyList<TrackItem> tracks)
    {
        var repository = _services.ActiveRepository;
        var targets = await PlaylistTargets.ForAsync(repository, tracks);
        return ((await repository.GetPlaylistsAsync()).Where(targets.CanAdd).ToList(), targets.AcquireReady);
    }

    private async void OnRowAddToPlaylistClick(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement fe || fe.DataContext is not TrackItem { CanPlay: true } track || _services.MainWindow is not { } window) return;
        var searchRevision = _searchRevision;
        var (playlists, _) = await WritablePlaylistsAsync([track]);
        if (!IsLoaded || fe.XamlRoot is null || !ReferenceEquals(fe.DataContext, track) || searchRevision != _searchRevision) return;
        if (playlists.Count == 0)
        {
            await window.OpenAddToPlaylistSheetAsync(track);
            return;
        }
        var flyout = new MenuFlyout();
        foreach (var pl in playlists)
        {
            var target = pl;
            var item = new MenuFlyoutItem { Text = $"{target.Name}（{target.DisplayTrackCount} 首）" };
            item.Click += async (_, _) => await window.AddSelectedTracksAsync([track], target);
            flyout.Items.Add(item);
        }
        if (searchRevision != 0) _searchMenu = flyout;
        flyout.ShowAt(fe);
    }

    private async void OnRowPushSpeakerClick(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement fe || fe.DataContext is not TrackItem { CanPlay: true } track) return;
        var targets = await _services.ActiveRepository.GetOutputTargetsAsync();
        var flyout = new MenuFlyout();
        foreach (var target in targets)
        {
            var t = target;
            var item = new MenuFlyoutItem { Text = t.Kind == OutputTargetKind.LocalDesktop ? $"在本机播放" : $"推送到 {t.Name}" };
            item.Click += async (_, _) => await PlayRowAsync(track, t);
            flyout.Items.Add(item);
        }
        flyout.ShowAt(fe);
    }

    private async void OnListDoubleTapped(object sender, DoubleTappedRoutedEventArgs e)
    {
        if (MvMark.FromButton(e.OriginalSource, TracksListView)) return;
        // 禁用行不会改变旧选区，必须以实际双击的行决定播哪一首。
        if (e.OriginalSource is FrameworkElement { DataContext: TrackItem { CanPlay: true } selected })
            await PlayRowAsync(selected);
    }

    internal async Task PlayRowAsync(TrackItem? track, OutputTarget? target = null)
    {
        int at = -1;
        if (track != null)
            for (int i = 0; i < ViewModel.DisplayedTracks.Count; i++)
                if (ReferenceEquals(ViewModel.DisplayedTracks[i], track)) { at = i; break; }
        if (track != null && at < 0) return;
        var store = _services.PlaybackStore;
        if (_pagedRepository is { } repository)
        {
            var column = ViewModel.SortColumn;
            var descending = ViewModel.SortDescending;
            _opening?.Cancel();
            using var request = _opening = new CancellationTokenSource();
            try
            {
                var ok = await store.PlayLibraryAsync(repository, request.Token, track, at, target, _query,
                    column == TrackSortColumn.Default ? null : rows => LibraryViewModel.Sort(rows, column, descending));
                if (!request.IsCancellationRequested && (ok ? target != null : !store.ShowingOfflineHint))
                    _services.MainWindow?.ShowToast(ok ? $"已在「{target!.Name}」播放" : store.StatusBanner);
            }
            finally { if (ReferenceEquals(_opening, request)) _opening = null; }
            return;
        }
        var tracks = ViewModel.DisplayedTracks.ToList();
        var record = IsSearchResults ? _services.RecordSearchChoice() : null;
        if (target == null || target.Kind == OutputTargetKind.LocalDesktop)
        {
            if (target != null) await store.SelectOutputTargetAsync(target);
            await store.PlayQueueAsync(tracks, at, SourcePlaylistId, ordered: _sourceOrdered, onConfirmed: record);
        }
        else
        {
            var ok = await store.PushQueueToTargetAsync(target, tracks, at, null, SourcePlaylistId, ordered: _sourceOrdered);
            if (ok && track != null) record?.Invoke(track);
            if (target.Kind != OutputTargetKind.LocalDesktop)
                _services.MainWindow?.ShowToast(ok ? $"已推送至 {target.Name}" : store.StatusBanner);
        }
    }

    private void OnDragItemsStarting(object sender, DragItemsStartingEventArgs e)
    {
        var ids = e.Items.OfType<TrackItem>().Where(t => t.CanPlay).Select(t => t.Id).ToList();
        if (ids.Count != e.Items.Count) { e.Cancel = true; return; }
        if (ids.Count > 0)
        {
            e.Data.SetText(string.Join(",", ids));
            e.Data.Properties["TrackIds"] = ids;
        }
    }

    public Func<TrackItem, Task>? RemoveFromPlaylist { get; set; }

    private void AddRemoveCommand(MenuFlyout menu, TrackItem track)
    {
        if (RemoveFromPlaylist is not { } remove || string.IsNullOrEmpty(track.EntryRef)) return;
        var item = new MenuFlyoutItem { Text = "从歌单移除" };
        item.Click += async (_, _) => await remove(track);
        menu.Items.Add(item);
    }

    private async void OnListRightTapped(object sender, RightTappedRoutedEventArgs e)
    {
        if (e.OriginalSource is not FrameworkElement { DataContext: TrackItem clicked }) return;
        if (!clicked.CanPlay)
        {
            var only = new MenuFlyout();
            AddRemoveCommand(only, clicked);
            if (only.Items.Count > 0) only.ShowAt(TracksListView, e.GetPosition(TracksListView));
            return;
        }
        var searchRevision = _searchRevision;
        if (searchRevision != 0 && !ViewModel.DisplayedTracks.Contains(clicked, ReferenceEqualityComparer.Instance)) return;
        if (!TracksListView.SelectedItems.Contains(clicked))
        {
            TracksListView.SelectedItem = clicked;
        }

        var selected = TracksListView.SelectedRanges
            .SelectMany(range => Enumerable.Range(range.FirstIndex, (int)range.Length))
            .OrderBy(index => index).Select(index => ViewModel.DisplayedTracks[index]).Where(t => t.CanPlay).ToList();
        if (selected.Count == 0) return;

        var primary = selected[0];
        var flyout = new MenuFlyout();

        var playNow = new MenuFlyoutItem { Text = selected.Count > 1 ? $"立即播放已选 {selected.Count} 首" : "立即播放" };
        playNow.Click += async (_, _) =>
        {
            if (_pagedRepository != null && selected.Count == 1) await PlayRowAsync(primary);
            else await _services.PlaybackStore.PlayQueueAsync(selected, -1, SourcePlaylistId, ordered: _sourceOrdered,
                onConfirmed: IsSearchResults ? _services.RecordSearchChoice() : null);
        };
        flyout.Items.Add(playNow);

        if (selected.Count == 1)
        {
            MvMark.AddFavoriteMenuItem(flyout, primary, _services);
            MvMark.AddMenuItems(flyout, primary, _services, TracksListView.XamlRoot);
        }

        var playNext = new MenuFlyoutItem { Text = "下一首播放" };
        playNext.Click += async (_, _) =>
        {
            for (var i = selected.Count - 1; i >= 0; i--)
            {
                var result = await _services.PlaybackStore.InsertAsync(selected[i], true);
                if (!result.Ok || selected.Count == 1)
                {
                    _services.MainWindow?.ShowToast(result.Message);
                    return;
                }
            }
            _services.MainWindow?.ShowToast($"已将 {selected.Count} 首加入下一首播放");
        };
        flyout.Items.Add(playNext);
        var playLast = new MenuFlyoutItem { Text = "放到队尾" };
        playLast.Click += async (_, _) =>
        {
            foreach (var track in selected)
            {
                var result = await _services.PlaybackStore.InsertAsync(track, false);
                if (!result.Ok || selected.Count == 1)
                {
                    _services.MainWindow?.ShowToast(result.Message);
                    return;
                }
            }
            _services.MainWindow?.ShowToast($"已将 {selected.Count} 首放到队尾");
        };
        flyout.Items.Add(playLast);

        if (!_services.IsSandboxMode && _services.MainWindow is { } window &&
            selected.All(x => long.TryParse(x.Id, out var id) && id > 0))
        {
            var selectLoaded = new MenuFlyoutItem { Text = "全选已加载的歌曲（最多 2,000 首）" };
            selectLoaded.Click += (_, _) =>
            {
                // 按连续的一段一段选，几千首也只通知几次
                var rows = ViewModel.DisplayedTracks;
                if (rows.Count == 0) return;
                TracksListView.DeselectRange(new ItemIndexRange(0, (uint)rows.Count));
                var picked = 0;
                for (var i = 0; i < rows.Count && picked < 2000; i++)
                {
                    var from = i;
                    while (i < rows.Count && picked < 2000 && rows[i].CanPlay && long.TryParse(rows[i].Id, out var id) && id > 0) { i++; picked++; }
                    if (i > from) TracksListView.SelectRange(new ItemIndexRange(from, (uint)(i - from)));
                }
                window.ShowToast($"已选 {picked} 首");
            };
            flyout.Items.Add(selectLoaded);
            var choose = new MenuFlyoutItem { Text = $"加入或新建歌单（已选 {selected.Count} 首）" };
            choose.Click += async (_, _) => await window.ChoosePlaylistForTracksAsync(selected);
            flyout.Items.Add(choose);
        }
        var owner = _services.LiveApiClient;
        var account = _services.SearchScope;
        var (playlists, ready) = await WritablePlaylistsAsync(selected);
        bool Current() => IsLoaded && account == _services.SearchScope && owner == _services.LiveApiClient && searchRevision == _searchRevision;
        if (!Current()) return;
        if (searchRevision != _searchRevision || searchRevision != 0 && !SelectedSearchTracks().SetEquals(selected)) return;
        if (playlists.Count > 0 && _services.MainWindow is not null)
        {
            var addSub = new MenuFlyoutSubItem
            {
                Text = selected.Count > 1
                    ? $"加入歌单（已选 {selected.Count} 首）"
                    : "加入歌单"
            };
            foreach (var pl in playlists)
            {
                var target = pl;
                var plItem = new MenuFlyoutItem { Text = target.Name };
                plItem.Click += async (_, _) => await _services.MainWindow.AddSelectedTracksAsync(selected, target);
                addSub.Items.Add(plItem);
            }
            flyout.Items.Add(addSub);
        }

        if (selected.Count == 1 && primary.IsOnlineSource && ready && _services.CanSettings && owner != null)
        {
            var acquire = new MenuFlyoutItem { Text = "转存到曲库" };
            acquire.Click += async (_, _) =>
            {
                if (!Current() || !_services.CanSettings) return;
                var result = await owner.AcquireTrackToLibraryAsync(primary.Title, primary.ArtistName, primary.Id);
                if (Current()) _services.MainWindow?.ShowToast(result.Message);
            };
            flyout.Items.Add(acquire);
        }

        var commentsItem = new MenuFlyoutItem { Text = "查看热评" };
        commentsItem.Click += async (_, _) =>
        {
            if (_services.MainWindow is { } window) await window.OpenCommentsDrawerAsync(clicked);
        };
        flyout.Items.Add(commentsItem);
        if (selected.Count == 1) AddRemoveCommand(flyout, clicked);

        var downloadItem = new MenuFlyoutItem { Text = "下载到本机" };
        downloadItem.Click += async (_, _) =>
        {
            var result = await _services.ActiveRepository.DownloadSelectionAsync(selected);
            _services.MainWindow?.ShowToast(result);
        };
        flyout.Items.Add(downloadItem);
        if (selected.Count == 1 && !primary.IsOnlineSource && _services.ActiveRepository is CoreMusicRepository downloads)
        {
            var scope = _services.SearchScope;
            var original = new MenuFlyoutItem { Text = "下载原件" };
            original.Click += async (_, _) =>
            {
                if (scope != _services.SearchScope || downloads != _services.ActiveRepository) return;
                try
                {
                    var task = await downloads.EnqueueDownloadAsync(primary, AudioQuality.Original);
                    if (scope == _services.SearchScope)
                        _services.MainWindow?.ShowToast(task.Status == "Completed" ? task.StatusLabel : "未能下载，请在本机下载页查看并重试");
                }
                catch (Exception) { _services.MainWindow?.ShowToast("下载未完成，请重试"); }
            };
            flyout.Items.Add(original);
        }

        if (!IsLoaded || TracksListView.XamlRoot is null) return;
        if (searchRevision != 0) _searchMenu = flyout;
        flyout.ShowAt(TracksListView, e.GetPosition(TracksListView));
    }
}
