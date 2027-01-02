using System.Runtime.InteropServices;
using Microsoft.UI.Text;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Controls;

namespace TrackFerry.Desktop;

public sealed partial class MainWindow
{
    private readonly HashSet<string> _favoritePending = new(StringComparer.Ordinal);
    private bool _favoriteDialogOpen;

    /// <summary>
    /// 统一处理歌曲收藏与取消收藏：单处一键取消，多处先选移除位置，部分失败时仅重试失败项。
    /// 迷你窗等无法展示选位界面的入口遇到多处或需重试时，会切回主窗口打开选择弹窗。
    /// </summary>
    public async Task<bool?> HandleFavoriteAsync(TrackItem track, bool fromMiniPlayer = false)
    {
        if (!track.CanPlay)
        {
            ShowToast("这首歌暂不可播", ToastKind.Error);
            return null;
        }
        if (track.Id.StartsWith("remote:", StringComparison.Ordinal))
        {
            ShowToast("这首是音箱自己在放的，不在曲库里，收藏不了", ToastKind.Error);
            return null;
        }
        if (!_favoritePending.Add(track.Id)) return null;

        var repository = _services.ActiveRepository;
        try
        {
            var current = track with { IsFavorite = _services.IsTrackFavorited(track) };
            var step = await _services.PlaybackStore.ToggleTrackFavoriteAsync(current);
            if (!ReferenceEquals(repository, _services.ActiveRepository)) return null;

            switch (step.Kind)
            {
                case FavoriteStepKind.Completed:
                    _services.NotifyFavoriteChanged(track.Id, step.IsFavorite);
                    ShowToast(step.Message, ToastKind.Success);
                    return step.IsFavorite;

                case FavoriteStepKind.Failed:
                    ShowToast(step.Message, ToastKind.Error);
                    return null;

                case FavoriteStepKind.NeedsChoice:
                case FavoriteStepKind.NeedsRetry:
                    if (step.Kind == FavoriteStepKind.NeedsRetry)
                        _services.NotifyFavoriteChanged(track.Id, step.IsFavorite);
                    if (fromMiniPlayer)
                        _services.ShowMainWindow();
                    return await ShowFavoriteDialogAsync(track, repository, step);

                default:
                    return null;
            }
        }
        catch (Exception)
        {
            ShowToast("收藏没改成，再试一次", ToastKind.Error);
            return null;
        }
        finally
        {
            _favoritePending.Remove(track.Id);
        }
    }

    private async Task<bool?> ShowFavoriteDialogAsync(TrackItem track, IMusicRepository repository, FavoriteStepResult initial)
    {
        if (_favoriteDialogOpen || RootShell.XamlRoot is null)
        {
            var fallback = initial.Kind == FavoriteStepKind.NeedsChoice
                ? $"《{track.Title}》收藏在多个位置，请先关闭当前弹窗再选"
                : initial.Message;
            ShowToast(fallback, ToastKind.Error);
            return initial.IsFavorite;
        }

        _favoriteDialogOpen = true;
        try
        {
            var palette = _services.ThemeManager.CurrentPalette;
            var body = new StackPanel { Spacing = 8, MinWidth = 340 };
            var dialog = new ContentDialog
            {
                RequestedTheme = DialogLook.Theme,
                Foreground = DialogLook.Ink,
                BorderBrush = DialogLook.Line,
                CornerRadius = DialogLook.Corner,
                XamlRoot = RootShell.XamlRoot,
                Content = new ScrollViewer { Content = body, MaxHeight = 420 }
            };

            var busy = false;
            var latestFavorite = initial.IsFavorite;
            var desired = initial.Desired;
            var choices = initial.Choices;
            var outcome = initial.Outcome;
            var errorText = "";

            dialog.Closing += (_, args) => { if (busy) args.Cancel = true; };

            void Render()
            {
                body.Children.Clear();
                if (outcome is null && choices is not null)
                {
                    dialog.Title = "从哪里移除收藏";
                    dialog.PrimaryButtonText = "";
                    dialog.CloseButtonText = "取消";
                    dialog.DefaultButton = ContentDialogButton.None;
                    body.Children.Add(new TextBlock
                    {
                        Text = $"《{track.Title}》",
                        FontSize = 12.5,
                        Foreground = new SolidColorBrush(palette.Ink2),
                        TextWrapping = TextWrapping.Wrap,
                        Margin = new Thickness(0, 0, 0, 2)
                    });

                    void AddPick(string label, IReadOnlyList<string>? targets, string? pickedName)
                    {
                        var btn = new Button
                        {
                            Content = label,
                            HorizontalAlignment = HorizontalAlignment.Stretch,
                            HorizontalContentAlignment = HorizontalAlignment.Left,
                            MinHeight = 38,
                            Padding = new Thickness(14, 9, 14, 9),
                            CornerRadius = new CornerRadius(10),
                            BorderThickness = new Thickness(0),
                            IsEnabled = !busy
                        };
                        btn.Click += async (_, _) =>
                        {
                            if (await SubmitInDialogAsync(nextDesired: false, targets: targets, pickedName: pickedName, previous: null))
                                dialog.Hide();
                        };
                        body.Children.Add(btn);
                    }

                    AddPick("从所有收藏位置移除", null, null);
                    foreach (var location in choices) AddPick(location.Name, new[] { location.Id }, location.Name);
                }
                else if (outcome is not null)
                {
                    dialog.Title = desired ? "收藏结果" : "取消收藏结果";
                    dialog.CloseButtonText = "关闭";
                    var failedIds = outcome.FailedIds;
                    dialog.PrimaryButtonText = failedIds.Count > 0 ? (busy ? "正在重试…" : "重试失败的位置") : "";
                    dialog.IsPrimaryButtonEnabled = !busy && failedIds.Count > 0;
                    dialog.DefaultButton = failedIds.Count > 0 ? ContentDialogButton.Primary : ContentDialogButton.Close;

                    foreach (var target in outcome.Targets)
                    {
                        var row = new StackPanel { Spacing = 2 };
                        row.Children.Add(new TextBlock
                        {
                            Text = target.Name,
                            FontSize = 13.5,
                            FontWeight = FontWeights.SemiBold,
                            Foreground = new SolidColorBrush(palette.Ink),
                            TextWrapping = TextWrapping.Wrap
                        });
                        row.Children.Add(new TextBlock
                        {
                            Text = target.Detail,
                            FontSize = 12,
                            Foreground = new SolidColorBrush(target.Retryable ? palette.Bad : palette.Ink2),
                            TextWrapping = TextWrapping.Wrap
                        });
                        body.Children.Add(new Border
                        {
                            CornerRadius = new CornerRadius(10),
                            Padding = new Thickness(12, 9, 12, 9),
                            Background = new SolidColorBrush(palette.Elevated),
                            BorderBrush = new SolidColorBrush(target.Retryable ? palette.Bad : palette.Line),
                            BorderThickness = new Thickness(target.Retryable ? 1 : 0),
                            Child = row
                        });
                    }
                }

                if (!string.IsNullOrWhiteSpace(errorText))
                {
                    body.Children.Add(new TextBlock
                    {
                        Text = errorText,
                        FontSize = 12,
                        Foreground = new SolidColorBrush(palette.Bad),
                        TextWrapping = TextWrapping.Wrap
                    });
                }
            }

            async Task<bool> SubmitInDialogAsync(bool nextDesired, IReadOnlyList<string>? targets, string? pickedName, FavoriteWriteOutcome? previous)
            {
                if (busy) return false;
                if (!ReferenceEquals(repository, _services.ActiveRepository))
                {
                    errorText = "服务器已切换，请关闭后重新操作";
                    Render();
                    return false;
                }

                busy = true;
                errorText = "";
                Render();
                try
                {
                    var next = await _services.PlaybackStore.SubmitFavoriteWriteAsync(
                        track,
                        nextDesired,
                        targets,
                        pickedName: pickedName,
                        previous: previous);
                    if (!ReferenceEquals(repository, _services.ActiveRepository))
                    {
                        errorText = "服务器已切换，请关闭后重新操作";
                        return false;
                    }

                    switch (next.Kind)
                    {
                        case FavoriteStepKind.Completed:
                            latestFavorite = next.IsFavorite;
                            _services.NotifyFavoriteChanged(track.Id, next.IsFavorite);
                            ShowToast(next.Message, ToastKind.Success);
                            busy = false;
                            return true;

                        case FavoriteStepKind.NeedsRetry:
                            latestFavorite = next.IsFavorite;
                            _services.NotifyFavoriteChanged(track.Id, next.IsFavorite);
                            desired = nextDesired;
                            choices = null;
                            outcome = next.Outcome;
                            break;

                        case FavoriteStepKind.Failed:
                            errorText = next.Message;
                            break;
                    }
                    return false;
                }
                catch (Exception)
                {
                    errorText = "收藏没改成，再试一次";
                    return false;
                }
                finally
                {
                    if (busy)
                    {
                        busy = false;
                        Render();
                    }
                }
            }

            dialog.PrimaryButtonClick += async (_, args) =>
            {
                args.Cancel = true;
                if (busy || outcome is null || outcome.FailedIds.Count == 0) return;
                var deferral = args.GetDeferral();
                try
                {
                    if (await SubmitInDialogAsync(desired, outcome.FailedIds, null, outcome))
                        args.Cancel = false;
                }
                finally
                {
                    deferral.Complete();
                }
            };

            Render();
            try
            {
                await dialog.ShowAsync();
            }
            catch (COMException)
            {
                ShowToast(initial.Message, ToastKind.Error);
            }
            return latestFavorite;
        }
        finally
        {
            _favoriteDialogOpen = false;
        }
    }
}
