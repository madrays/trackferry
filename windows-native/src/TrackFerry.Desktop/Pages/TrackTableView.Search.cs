using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Data;
using Microsoft.UI.Xaml.Input;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.ViewModels;
using Windows.System;

namespace TrackFerry.Desktop.Pages;

public sealed partial class TrackTableView
{
    private int _searchRevision;
    private MenuFlyout? _searchMenu;

    private HashSet<TrackItem> SelectedSearchTracks() => TracksListView.SelectedItems.OfType<TrackItem>()
        .Where(t => t.CanPlay).ToHashSet<TrackItem>(ReferenceEqualityComparer.Instance);

    internal async void BindSearchTracks(IReadOnlyList<TrackItem> tracks)
    {
        if (_searchRevision == 0) TracksListView.PreviewKeyDown += OnSearchRowKeyDown;
        var revision = ++_searchRevision;
        _searchMenu?.Hide();
        _searchMenu = null;

        // 普通翻页只追加，保留虚拟列表的滚动位置和选区。
        var rows = ViewModel.DisplayedTracks;
        if (ViewModel.SortColumn == TrackSortColumn.Default && rows.Count > 0 && tracks.Count >= rows.Count &&
            rows.SequenceEqual(tracks.Take(rows.Count), ReferenceEqualityComparer.Instance))
        {
            if (tracks.Count > rows.Count) await ViewModel.AppendTracks(tracks.Skip(rows.Count).ToArray());
            return;
        }

        // 整表重排后旧下标可能已是另一首歌。只找回仍在这次结果中的可播对象。
        var selected = SelectedSearchTracks();
        var focused = XamlRoot is { } root && FocusManager.GetFocusedElement(root) is ListViewItem { FocusState: FocusState.Keyboard } row
            ? ViewModel.PlayableSearchRow(TracksListView.IndexFromContainer(row), row.Content) : null;
        if (rows.Count > 0) TracksListView.DeselectRange(new ItemIndexRange(0, (uint)rows.Count));
        await ViewModel.LoadExplicitTracks(tracks);
        if (revision != _searchRevision) return;
        for (var i = 0; selected.Count > 0 && i < rows.Count; i++)
        {
            if (!selected.Contains(rows[i])) continue;
            var start = i;
            while (i + 1 < rows.Count && selected.Contains(rows[i + 1])) i++;
            TracksListView.SelectRange(new ItemIndexRange(start, (uint)(i - start + 1)));
        }
        if (focused is null || !rows.Contains(focused, ReferenceEqualityComparer.Instance) || !CanRestoreFocus()) return;
        TracksListView.ScrollIntoView(focused);
        DispatcherQueue.TryEnqueue(() =>
        {
            if (revision == _searchRevision && CanRestoreFocus() && TracksListView.ContainerFromItem(focused) is ListViewItem item &&
                ReferenceEquals(item.Content, focused))
                item.Focus(FocusState.Keyboard);
        });
    }

    private bool CanRestoreFocus() => IsLoaded && XamlRoot is { } root &&
        (FocusManager.GetFocusedElement(root) is not DependencyObject target ||
         target == TracksListView || target is ListViewItem row && TracksListView.IndexFromContainer(row) >= 0);

    private async void OnSearchRowKeyDown(object sender, KeyRoutedEventArgs e)
    {
        // 行内按钮自己处理回车。禁用或回收的行不能借用上一次选择。
        if (e.Key != VirtualKey.Enter || e.OriginalSource is not ListViewItem row) return;
        e.Handled = true;
        if (e.KeyStatus.WasKeyDown || !row.IsEnabled) return;
        var index = TracksListView.IndexFromContainer(row);
        if (ViewModel.PlayableSearchRow(index, row.Content) is null) return;
        await _services.PlaybackStore.PlayQueueAsync(ViewModel.DisplayedTracks.ToList(), index);
    }
}
