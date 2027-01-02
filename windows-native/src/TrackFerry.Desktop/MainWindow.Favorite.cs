using System.Runtime.InteropServices;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Controls;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop;

public sealed partial class MainWindow
{
    private readonly HashSet<string> _favoritePending = new(StringComparer.Ordinal);
    private bool _favoriteDialogOpen;

    private readonly record struct FavoriteSession(
        ITrackFerryApiClient Client, string Scope, bool LocalPlayer, IMusicRepository Repository, string Key);

    private FavoriteSession CaptureFavoriteSession() => new(
        _services.ApiClient, _services.SearchScope, _services.IsLocalPlayer,
        _services.ActiveRepository, _services.ActiveRepository.SessionKey);

    private bool IsCurrentSession(FavoriteSession s) =>
        ReferenceEquals(s.Client, _services.ApiClient) && s.Scope == _services.SearchScope &&
        s.LocalPlayer == _services.IsLocalPlayer && ReferenceEquals(s.Repository, _services.ActiveRepository) &&
        s.Key == _services.ActiveRepository.SessionKey;

    /// <summary>统一处理歌曲收藏与取消收藏：单处直接移除，多处或旧服缺位置先确认，部分失败复用底部结果条定点重试。</summary>
    public async Task HandleFavoriteAsync(TrackItem track, bool fromMiniPlayer = false)
    {
        if (FavoriteRules.BlockReason(track) is { } blocked) { ShowToast(blocked, ToastKind.Error); return; }
        if (!_favoritePending.Add(track.Id)) return;
        var session = CaptureFavoriteSession();
        try
        {
            var step = await _services.PlaybackStore.ToggleTrackFavoriteAsync(track);
            if (IsCurrentSession(session)) await PresentFavoriteStepAsync(track, session, step, fromMiniPlayer);
        }
        catch (Exception) { if (IsCurrentSession(session)) ShowToast("收藏没改成，再试一次", ToastKind.Error); }
        finally { _favoritePending.Remove(track.Id); }
    }

    private async Task PresentFavoriteStepAsync(TrackItem track, FavoriteSession session, FavoriteStepResult step, bool fromMiniPlayer)
    {
        if (step.Kind is FavoriteStepKind.Completed or FavoriteStepKind.Queued or FavoriteStepKind.Failed)
        {
            ShowToast(step.Message, step.Kind switch
            {
                FavoriteStepKind.Completed => ToastKind.Success,
                FavoriteStepKind.Queued => ToastKind.Info,
                _ => ToastKind.Error
            });
            return;
        }
        if (fromMiniPlayer) _services.ShowMainWindow();
        if (step.Kind == FavoriteStepKind.NeedsRetry) ShowFavoriteResult(track, session, step);
        else if (step.Kind == FavoriteStepKind.NeedsChoice) await ShowFavoritePickDialogAsync(track, session, step);
    }

    private async Task ShowFavoritePickDialogAsync(TrackItem track, FavoriteSession session, FavoriteStepResult initial)
    {
        if (_favoriteDialogOpen || RootShell.XamlRoot is null) { ShowToast(initial.Message, ToastKind.Error); return; }
        _favoriteDialogOpen = true;
        FavoriteStepResult? followUp = null;
        try
        {
            var res = Application.Current.Resources;
            var body = new StackPanel { Spacing = 8, MinWidth = 340 };
            TextBlock Note(string text, string brush, double size = 12.5) => new()
            {
                Text = text, FontSize = size, Foreground = (Brush)res[brush], TextWrapping = TextWrapping.Wrap
            };
            var choices = initial.Choices ?? [];
            var confirm = choices.Count == 0;
            if (!confirm) body.Children.Add(Note($"《{track.Title}》", "TfInk2Brush"));
            var errorBlock = Note("", "TfBadBrush", 12);
            errorBlock.Visibility = Visibility.Collapsed;
            var busy = false;
            var dialog = new ContentDialog
            {
                Title = confirm ? $"要在所有位置取消《{track.Title}》的收藏吗？" : "从哪里移除收藏",
                CloseButtonText = confirm ? "保留" : "取消", PrimaryButtonText = confirm ? "全部移除" : "",
                DefaultButton = confirm ? ContentDialogButton.Close : ContentDialogButton.None,
                RequestedTheme = DialogLook.Theme, Foreground = DialogLook.Ink, BorderBrush = DialogLook.Line,
                CornerRadius = DialogLook.Corner, XamlRoot = RootShell.XamlRoot,
                Content = new ScrollViewer { Content = body, MaxHeight = 420 }
            };
            dialog.Closing += (_, args) => { if (busy) args.Cancel = true; };

            async Task RemoveAsync(FavoriteLocation? location)
            {
                if (busy) return;
                busy = true;
                errorBlock.Visibility = Visibility.Collapsed;
                try
                {
                    if (IsCurrentSession(session))
                        followUp = await _services.PlaybackStore.SubmitFavoriteWriteAsync(
                            track, false, location == null ? null : [location.Id], location?.Name, expectedSession: session.Key);
                    if (!IsCurrentSession(session)) followUp = null;
                    if (followUp == null || followUp.Kind == FavoriteStepKind.Failed)
                    {
                        errorBlock.Text = followUp?.Message ?? "服务器已切换，请关闭后重新操作";
                        errorBlock.Visibility = Visibility.Visible;
                        followUp = null;
                    }
                }
                finally { busy = false; }
                if (followUp != null) dialog.Hide();
            }

            if (confirm)
                dialog.PrimaryButtonClick += async (_, args) => { args.Cancel = true; await RemoveAsync(null); };
            else
            {
                foreach (var location in choices.Prepend<FavoriteLocation?>(null))
                {
                    var btn = new Button
                    {
                        Content = location?.Name ?? "从所有收藏位置移除",
                        HorizontalAlignment = HorizontalAlignment.Stretch, HorizontalContentAlignment = HorizontalAlignment.Left,
                        MinHeight = 38, Padding = new Thickness(14, 9, 14, 9), CornerRadius = new CornerRadius(10), BorderThickness = new Thickness(0)
                    };
                    btn.Click += async (_, _) => await RemoveAsync(location);
                    body.Children.Add(btn);
                }
            }
            body.Children.Add(errorBlock);
            try { await dialog.ShowAsync(); }
            catch (COMException) { ShowToast(initial.Message, ToastKind.Error); }
        }
        finally { _favoriteDialogOpen = false; }

        if (followUp is not null && IsCurrentSession(session))
            await PresentFavoriteStepAsync(track, session, followUp, fromMiniPlayer: false);
    }

    private void ShowFavoriteResult(TrackItem track, FavoriteSession session, FavoriteStepResult step)
    {
        if (step.Outcome is not { } outcome) { ShowToast(step.Message, ToastKind.Error); return; }
        var failed = outcome.Targets.Where(t => !t.Ok).ToArray();
        var failedIds = outcome.FailedIds;
        var cover = BrandAssets.CoverFor(track.CoverUri, track.Title);
        PlaylistToastRows.Children.Clear();
        PlaylistToastScroll.MaxHeight = RootShell.ActualHeight * .45;

        async Task RetryAsync()
        {
            if (!IsCurrentSession(session)) { ShowToast("服务器已切换，请重新操作", ToastKind.Error); return; }
            if (!_favoritePending.Add(track.Id)) return;
            try
            {
                var next = await _services.PlaybackStore.SubmitFavoriteWriteAsync(
                    track, step.Desired, failedIds, step.PickedName, outcome, session.Key);
                if (IsCurrentSession(session)) await PresentFavoriteStepAsync(track, session, next, fromMiniPlayer: false);
            }
            catch (Exception) { if (IsCurrentSession(session)) ShowToast("收藏没改成，再试一次", ToastKind.Error); }
            finally { _favoritePending.Remove(track.Id); }
        }

        var retryPlaced = false;
        foreach (var target in failed)
        {
            var canRetry = !retryPlaced && target.Retryable && failedIds.Count > 0;
            if (canRetry) retryPlaced = true;
            AddToastResultRow(cover, "\uE7BA", "TfBadBrush", target.Name, target.FailureDetail,
                canRetry ? "重试失败的位置" : null, "TfBadBrush", canRetry ? RetryAsync : null);
        }
        DisplayToast(12000, playlist: true);
        PlaylistToastScroll.ChangeView(null, 0, null, true);
    }
}
