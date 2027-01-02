using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Design;
using TrackFerry.Desktop.Pages;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop;

public sealed partial class MainWindow
{
    public Task<bool> AddSelectedTracksAsync(IReadOnlyList<TrackItem> tracks, PlaylistItem target)
        => AddSelectedTracksAsync(tracks, [target]);

    internal async Task<bool> AddSelectedTracksAsync(IReadOnlyList<TrackItem> tracks,
        IReadOnlyList<PlaylistItem> lists, Action<int, int>? progress = null, Func<bool>? valid = null)
    {
        if (tracks.Count == 0 || lists.Count == 0) return false;
        if (progress == null && tracks.Count > 2000) { ShowToast("一次最多选 2,000 首，请分批加入"); return false; }
        var client = _services.ApiClient;
        var scope = _services.SearchScope;
        var localPlayer = _services.IsLocalPlayer;
        var write = new PlaylistWrite(lists, tracks.ToArray());
        bool Current() => valid?.Invoke() != false && client == _services.ApiClient && scope == _services.SearchScope && localPlayer == _services.IsLocalPlayer;

        async Task Submit(string? retry)
        {
            if (!Current()) return;
            if (_batchSaving) { ShowToast("上一批还在写入，请稍候"); return; }
            _batchSaving = true;
            try
            {
                var allowed = await PlaylistTargets.ForAsync(_services.ActiveRepository, write.Tracks);
                if (!Current()) return;
                if (retry != null || progress == null && tracks.Count > 1)
                    ShowToast(retry != null ? "正在重试…" : $"正在加入 {tracks.Count} 首…");
                await write.SubmitAsync(retry, async (ids, part) =>
                {
                    if (!Current()) throw new InvalidOperationException("服务器已切换，请重新选择");
                    if (!lists.Where(l => ids.Contains(l.Id)).All(allowed.CanAdd))
                        return PlaylistWriteResult.Unconfirmed(ids, "当前无法加入这张歌单，请重新选择");
                    try
                    {
                        if (_services.IsSandboxMode) return await WriteDemoPlaylistsAsync(ids, part);
                        if (part.Length == 1 && ids.Length == 1)
                            return await allowed.AddAsync(client, part[0], lists.First(l => l.Id == ids[0]));
                        if (part.Length == 1) return await client.AddTrackToServerPlaylistsAsync(ids, part[0]);
                        if (client is HttpTrackFerryApiClient api) return await api.AddTracksToPlaylistsAsync(ids, part);
                        return PlaylistWriteResult.Unconfirmed(ids, "未连接到服务端");
                    }
                    catch (Exception ex) { return PlaylistWriteResult.Unconfirmed(ids, ex.Message); }
                }, retry == null ? progress : null, async id =>
                {
                    if (!Current() || _services.ActiveRepository is not CoreMusicRepository core) return null;
                    var keys = await core.ReadPlaylistMembershipAsync(id);
                    return Current() ? keys : null;
                });
                if (!Current()) return;
                OnPlaylistsMutatedFromSheet(this, EventArgs.Empty);
                ShowPlaylistResult(write, allowed.AutoScan, async (id, action) =>
                {
                    if (!Current()) return;
                    switch (action)
                    {
                        case PlaylistAction.Retry:
                            await Submit(id);
                            break;
                        case PlaylistAction.Progress when _services.CanSettings:
                            NavigateToSection("console", "settings:acquire");
                            break;
                        default:
                            CloseImmersiveOverlay();
                            ContentFrame.Navigate(typeof(PlaylistDetailPage), lists.First(l => l.Id == id));
                            break;
                    }
                });
            }
            catch (Exception ex) { if (Current()) ShowToast(ex.Message, ToastKind.Error); }
            finally { _batchSaving = false; }
        }

        await Submit(null);
        return Current() && write.Complete;
    }

    private async Task<PlaylistWriteResult> WriteDemoPlaylistsAsync(string[] ids, TrackItem[] tracks)
    {
        var repo = _services.ActiveRepository;
        var results = new List<PlaylistWriteTarget>();
        foreach (var id in ids)
        {
            var list = await repo.GetPlaylistAsync(id);
            if (list == null) { results.Add(new(id, "failed", Message: "找不到这张歌单")); continue; }
            var songs = tracks.Select(t => t.Id).Distinct().ToList();
            var missing = songs.Except(list.TrackIds).ToList();
            foreach (var song in missing) await repo.AddTrackToPlaylistAsync(id, song);
            results.Add(new(id, missing.Count > 0 ? "changed" : "unchanged", Added: missing.Count, Unchanged: songs.Count - missing.Count));
        }
        return new(results);
    }

    private void ShowPlaylistResult(PlaylistWrite write, bool? autoScan, Func<string, PlaylistAction, Task> run)
    {
        var art = write.Tracks.FirstOrDefault(t => !string.IsNullOrWhiteSpace(t.CoverUri));
        PlaylistToastRows.Children.Clear();
        PlaylistToastScroll.MaxHeight = RootShell.ActualHeight * .45;
        foreach (var list in write.Lists)
        {
            var target = write[list.Id];
            var source = string.IsNullOrWhiteSpace(target.Name) ? PlaylistChoice.Source(list) : target.Name;
            foreach (var result in target.Rows(autoScan))
            {
                var progress = result.Action == PlaylistAction.Progress && _services.CanSettings;
                var retry = result.Action == PlaylistAction.Retry;
                var glyph = retry ? "\uE7BA" : result.Action == PlaylistAction.Progress ? "\uE896" : "\uE73E";
                var tone = retry ? "TfBadBrush" : result.Action == PlaylistAction.Progress ? "TfStoneHiBrush" : "TfOkBrush";
                var detail = string.Join(" · ", new[] { list.Name, source, result.Detail }.Where(s => !string.IsNullOrWhiteSpace(s)).Distinct());
                var action = result.Action;
                AddToastResultRow(
                    BrandAssets.CoverFor(list.CoverUri ?? art?.CoverUri, list.Name, playlist: true),
                    glyph, tone, result.Title, detail,
                    retry ? "重试" : progress ? "看进度" : "看歌单",
                    retry ? "TfBadBrush" : "TfStoneHiBrush",
                    () => run(list.Id, action));
            }
        }
        // 断线可能比成功提示停留得久。保留未完成的批量回执，直到用户点掉或有新操作。
        DisplayToast(write.Complete || write.Tracks.Count == 1 ? 12000 : Timeout.Infinite, playlist: true);
        PlaylistToastScroll.ChangeView(null, 0, null, true);
    }

    private void AddToastResultRow(
        ImageSource? coverSource, string glyph, string badgeBrush, string title, string detail,
        string? buttonText = null, string buttonBrush = "TfBadBrush", Func<Task>? onClick = null)
    {
        var resources = Application.Current.Resources;
        var gap = DesignTokens.Gutter / 2;
        var grid = new Grid { ColumnSpacing = gap, Padding = new Thickness(0, gap, 0, gap) };
        grid.ColumnDefinitions.Add(new() { Width = GridLength.Auto });
        grid.ColumnDefinitions.Add(new() { Width = new GridLength(1, GridUnitType.Star) });
        grid.ColumnDefinitions.Add(new() { Width = GridLength.Auto });
        var cover = new Grid { Width = DesignTokens.Gutter * 2, Height = DesignTokens.Gutter * 2 };
        cover.Children.Add(new Border
        {
            CornerRadius = new CornerRadius(gap),
            Child = new Image { Source = coverSource, Stretch = Stretch.UniformToFill }
        });
        cover.Children.Add(new Border
        {
            Width = DesignTokens.Gutter, Height = DesignTokens.Gutter, CornerRadius = new CornerRadius(gap),
            VerticalAlignment = VerticalAlignment.Bottom, HorizontalAlignment = HorizontalAlignment.Right,
            Background = (Brush)resources["TfSheetSolidBrush"],
            Child = new FontIcon { Glyph = glyph, FontSize = gap, Foreground = (Brush)resources[badgeBrush] }
        });
        grid.Children.Add(cover);
        var copy = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        copy.Children.Add(new TextBlock
        {
            Text = title, TextWrapping = TextWrapping.Wrap,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold, Foreground = (Brush)resources["TfInkBrush"]
        });
        copy.Children.Add(new TextBlock
        {
            Text = detail, FontSize = FloatingToastText.FontSize,
            TextWrapping = TextWrapping.Wrap, Foreground = (Brush)resources["TfInk2Brush"]
        });
        copy.Tapped += (_, _) => DismissToast();
        Grid.SetColumn(copy, 1);
        grid.Children.Add(copy);
        if (!string.IsNullOrEmpty(buttonText) && onClick is not null)
        {
            var button = new Button
            {
                Content = buttonText, Foreground = (Brush)resources[buttonBrush],
                CornerRadius = new CornerRadius(DesignTokens.Gutter), VerticalAlignment = VerticalAlignment.Center
            };
            button.Click += async (_, _) => { DismissToast(); await onClick(); };
            Grid.SetColumn(button, 2);
            grid.Children.Add(button);
        }
        PlaylistToastRows.Children.Add(grid);
    }
}
