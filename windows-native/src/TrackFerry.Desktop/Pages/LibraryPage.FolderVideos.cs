using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Services;
using TrackFerry.Desktop.ViewModels;

namespace TrackFerry.Desktop.Pages;

public sealed partial class LibraryPage
{
    private IReadOnlyList<FolderVideoItem> _shownVideos = [];

    private void RenderFolderFiles(FolderDetailPayload detail)
    {
        var songs = detail.Tracks.Count > 0;
        var videos = detail.Videos.Count > 0;
        var matches = FolderMatches.Filter(detail, FolderTracksFilterBox.Text);
        FolderTracksFilterBox.Visibility = songs || videos ? Visibility.Visible : Visibility.Collapsed;
        FolderTracksFilterBox.PlaceholderText = videos
            ? songs ? "筛选本层歌曲和 MV" : "筛选本层 MV"
            : "定位歌曲，按本层顺序连播";
        AutomationProperties.SetName(FolderTracksFilterBox, FolderTracksFilterBox.PlaceholderText);

        _shownVideos = matches.Videos;
        FolderVideosHeader.Text = $"本层 MV（{_shownVideos.Count:N0}）";
        FolderVideosSection.Visibility = _shownVideos.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        FolderVideosList.ItemsSource = _shownVideos;

        SetFolderPicking(false);
        FolderPickBtn.Visibility = _services.IsSandboxMode || _folderPreview ? Visibility.Collapsed : Visibility.Visible;
        FolderTracksHeader.Text = $"本层歌曲（{matches.Tracks.Count:N0}）";
        FolderTracksSection.Visibility = matches.Tracks.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        FolderTracksList.IsEnabled = !_folderPreview;
        FolderTracksList.ItemsSource = matches.Tracks;

        var noMatch = (songs || videos) && matches.Tracks.Count == 0 && _shownVideos.Count == 0;
        var empty = !songs && !videos && detail.Children.Count == 0;
        FolderEmptyPanel.Visibility = empty || noMatch ? Visibility.Visible : Visibility.Collapsed;
        FolderResetRootBtn.Visibility = Visibility.Collapsed;
        if (empty) FolderEmptyHint.Text = "这个文件夹是空的。";
        else if (noMatch)
        {
            var kind = videos ? songs ? "歌曲或 MV" : "MV" : "歌曲";
            FolderEmptyHint.Text = _folderPreview ? "正在读取其余歌曲…" : $"本层没有匹配的{kind}。";
        }
    }

    private void OnFolderVideoChanging(ListViewBase sender, ContainerContentChangingEventArgs args)
    {
        if (args.ItemContainer?.ContentTemplateRoot is not FrameworkElement root) return;
        var video = args.InRecycleQueue ? null : args.Item as FolderVideoItem;
        if (FindDescendant<Image>(root, "FolderVideoCover") is { } image)
            image.Source = video?.CoverUri is { } uri
                ? BrandAssets.CoverFor(uri, video.Name, decodePixelWidth: 164) : null;
        if (video != null) AutomationProperties.SetName(args.ItemContainer, $"播放 MV，{video.Name}，{video.Facts}");
    }

    private void OnFolderVideoClicked(object sender, ItemClickEventArgs args)
    {
        if (_folderDetail is not { } detail || _folderClient != _services.LiveApiClient ||
            args.ClickedItem is not FolderVideoItem video || !_shownVideos.Contains(video)) return;
        _folderPlayRequest++; // 此前点过的目录连播即使现在才读完，也不打断视频。
        var folder = detail.Folder;
        var client = _folderClient;
        _services.MainWindow?.OpenFolderVideo(folder.Name, _shownVideos, video, () =>
        {
            if (!IsLoaded || _mode != "folders" || _folderDetail?.Folder.Id != folder.Id ||
                client != _services.LiveApiClient || _compactTreeOpen) return;
            // 播放期间首批预览可能已经换成完整列表。按编号找回原行，不持有回收过的容器。
            var target = _shownVideos.FirstOrDefault(v => v.Id == video.Id);
            if (target == null) { FolderTracksFilterBox.Focus(FocusState.Programmatic); return; }
            FolderVideosList.ScrollIntoView(target);
            if (FolderVideosList.ContainerFromItem(target) == null) FolderVideosList.UpdateLayout();
            if (FolderVideosList.ContainerFromItem(target) is ListViewItem row)
            {
                row.Focus(FocusState.Programmatic);
                row.StartBringIntoView();
            }
        });
    }
}
