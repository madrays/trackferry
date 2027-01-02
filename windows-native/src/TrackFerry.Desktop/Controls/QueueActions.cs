using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.State;
using TrackFerry.Desktop.Services;
using Hit = TrackFerry.CoreBridge.State.PlaybackStore.QueueHit;

namespace TrackFerry.Desktop.Controls;

// 主抽屉和独立窗口用同一组操作。对话框跟随发起窗口，避免副窗的焦点跑到主窗后面。
internal static class QueueActions
{
    public static void Open(Button button)
    {
        var services = AppServices.Instance;
        var store = services.PlaybackStore;
        var menu = new MenuFlyout();
        void Add(string label, Func<CancellationToken, Task> run)
        {
            var item = new MenuFlyoutItem { Text = label };
            item.Click += async (_, _) =>
            {
                using var cancel = new CancellationTokenSource();
                void Left(object sender, RoutedEventArgs e) => cancel.Cancel();
                button.Unloaded += Left;
                try { await run(cancel.Token); }
                catch (OperationCanceledException) { }
                catch (Exception e) { services.MainWindow?.ShowToast(e.Message); }
                finally
                {
                    button.Unloaded -= Left;
                    if (button.IsLoaded) button.Focus(FocusState.Keyboard);
                }
            };
            menu.Items.Add(item);
        }

        bool local = store.ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop;
        Add(local ? "搜索队列与批量移出" : "搜索设备列表", ct => SearchAsync(button, store, ct));
        if (!services.IsSandboxMode) Add("完整列表存为歌单", async ct =>
        {
            var scope = services.SearchScope;
            var current = store.CaptureQueue();
            var plan = new QueuePlaylists(await store.PlaylistQueueAsync(ct));
            if (scope == services.SearchScope && current() && services.MainWindow is { } window)
                await window.ChoosePlaylistForTracksAsync(plan.Songs, button.XamlRoot, plan,
                    () => current() && scope == services.SearchScope && !ct.IsCancellationRequested);
        });
        if (local)
        {
            if (!services.IsSandboxMode && store.QueueTotalCount > 0)
                Add("下载到本机", async ct =>
                {
                    var current = store.CaptureQueue();
                    var rows = await store.PlaylistQueueAsync(ct);
                    await DownloadDialog.ShowAsync(button, rows, "完整队列", current, ct);
                });
            Add("保存本机播放存档", async _ =>
            {
                await services.SaveArchiveAsync();
                services.MainWindow?.ShowToast("已保存播放位置和完整列表");
            });
            Add("恢复或删除存档", ct => ArchivesAsync(button, services, ct));
        }
        menu.ShowAt(button);
    }

    private static async Task SearchAsync(Button button, PlaybackStore store, CancellationToken ct)
    {
        var input = new TextBox { PlaceholderText = "搜索歌名、歌手或专辑", MaxLength = 100 };
        var rows = new ListView { SelectionMode = ListViewSelectionMode.Multiple, DisplayMemberPath = nameof(Hit.Label),
            Height = Math.Clamp(button.XamlRoot.Size.Height - 335, 96, 350) };
        var hint = new TextBlock { TextWrapping = TextWrapping.Wrap };
        var local = store.ActiveOutputTarget.Kind == OutputTargetKind.LocalDesktop;
        var dialog = new ContentDialog
        {
            Title = "播放队列", XamlRoot = button.XamlRoot, PrimaryButtonText = "播放", CloseButtonText = "关闭",
            SecondaryButtonText = local ? "移出所选" : "", IsPrimaryButtonEnabled = false, IsSecondaryButtonEnabled = false,
            Content = new StackPanel { Spacing = 6, Children = { input, hint, rows } }
        };
        CancellationTokenSource? pending = null;
        async Task Search()
        {
            pending?.Cancel();
            using var next = pending = CancellationTokenSource.CreateLinkedTokenSource(ct);
            rows.ItemsSource = null;
            hint.Text = "正在查询…";
            try
            {
                var query = input.Text;
                if (query.Length > 0) await Task.Delay(200, next.Token);
                var hits = await store.SearchQueueAsync(query, next.Token);
                if (next.IsCancellationRequested) return;
                rows.ItemsSource = hits;
                hint.Text = $"{hits.Count} 首" + (local ? " · 选一首播放，或多选移出" :
                    " · 只可跳到设备已返回的位置，移出请用行尾按钮");
                if (query.Length == 0 && hits.FirstOrDefault(x => x.Playing) is { } playing) rows.ScrollIntoView(playing);
            }
            catch (OperationCanceledException) { }
            catch (Exception e) { if (!next.IsCancellationRequested) hint.Text = e.Message; }
            finally { if (pending == next) pending = null; }
        }
        Hit[] Selected() => rows.SelectedItems.OfType<Hit>().ToArray();
        rows.SelectionChanged += (_, _) =>
        {
            var selected = Selected();
            dialog.IsPrimaryButtonEnabled = selected.Length == 1 && selected[0].Song.CanPlay && !selected[0].Playing;
            dialog.IsSecondaryButtonEnabled = local && selected.Length > 0 && selected.All(x => !x.Playing);
        };
        input.TextChanged += (_, _) => _ = Search();
        dialog.Opened += (_, _) => { input.Focus(FocusState.Keyboard); _ = Search(); };
        dialog.Closed += (_, _) => pending?.Cancel();
        using var close = ct.Register(() => button.DispatcherQueue.TryEnqueue(dialog.Hide));
        var action = await dialog.ShowAsync();
        ct.ThrowIfCancellationRequested();
        if (action == ContentDialogResult.Primary && Selected() is [var row]) await store.JumpAsync(row, ct);
        else if (action == ContentDialogResult.Secondary)
        {
            var result = await store.RemoveSelectedAsync(Selected(), ct);
            AppServices.Instance.MainWindow?.ShowToast(result.Message);
        }
    }

    private static async Task ArchivesAsync(Button button, AppServices services, CancellationToken ct)
    {
        var rows = new ListView { DisplayMemberPath = nameof(AppServices.QueueArchive.Title),
            Height = Math.Clamp(button.XamlRoot.Size.Height - 300, 100, 320) };
        var hint = new TextBlock { Text = "正在读取存档…", TextWrapping = TextWrapping.Wrap };
        var dialog = new ContentDialog
        {
            Title = "播放存档", XamlRoot = button.XamlRoot, PrimaryButtonText = "恢复", SecondaryButtonText = "删除",
            IsPrimaryButtonEnabled = false, IsSecondaryButtonEnabled = false, CloseButtonText = "关闭",
            Content = new StackPanel { Spacing = 8, Children = { hint, rows } }
        };
        using var pending = CancellationTokenSource.CreateLinkedTokenSource(ct);
        using var close = ct.Register(() => button.DispatcherQueue.TryEnqueue(dialog.Hide));
        rows.SelectionChanged += (_, _) => dialog.IsPrimaryButtonEnabled = dialog.IsSecondaryButtonEnabled = rows.SelectedItem != null;
        dialog.Opened += async (_, _) =>
        {
            try
            {
                var archives = await services.ArchivesAsync(pending.Token);
                if (pending.IsCancellationRequested) return;
                rows.ItemsSource = archives;
                hint.Text = archives.Count == 0 ? "还没有可用的播放存档" : "恢复后停在原位置，按播放继续。";
                rows.Focus(FocusState.Keyboard);
            }
            catch (Exception e) { if (!pending.IsCancellationRequested) hint.Text = e.Message; }
        };
        var action = await dialog.ShowAsync();
        pending.Cancel();
        if (rows.SelectedItem is not AppServices.QueueArchive archive || ct.IsCancellationRequested) return;
        if (action == ContentDialogResult.Primary) await services.RestoreArchiveAsync(archive, ct);
        if (action != ContentDialogResult.Secondary) return;
        var confirm = new ContentDialog { XamlRoot = button.XamlRoot, Title = "删除这份播放存档？",
            Content = archive.Title, PrimaryButtonText = "删除", CloseButtonText = "取消" };
        if (await confirm.ShowAsync() == ContentDialogResult.Primary) await services.DeleteArchiveAsync(archive, ct);
    }
}
