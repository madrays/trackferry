using Microsoft.UI.Input;
using Microsoft.UI.System;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Data;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using TrackFerry.CoreBridge.Models;
using TrackFerry.CoreBridge.Mv;
using TrackFerry.Desktop.Services;
using Windows.Foundation;
using Windows.System;
using Windows.UI;
using Windows.UI.Core;
using Windows.UI.ViewManagement;

namespace TrackFerry.Desktop.Controls;

/// <summary>
/// 播放页里看 MV 的一层：画面、按钮和放不了时的说明。背景、标题栏和全屏用播放页原有的。
/// 放什么、停不停歌都由 <see cref="MvController"/> 定，这里只管画和收操作。
/// </summary>
public sealed class MvView : UserControl
{
    private static readonly TimeSpan IdleAfter = TimeSpan.FromSeconds(3);

    private readonly AppServices _services = AppServices.Instance;
    private readonly DispatcherTimer _idle = new() { Interval = IdleAfter };
    private readonly DispatcherTimer _clock = new() { Interval = TimeSpan.FromMilliseconds(200) };
    private readonly DispatcherTimer _tap = new() { Interval = TimeSpan.FromMilliseconds(240) };
    private readonly UISettings _ui = new();

    private readonly Grid _layout = new() { RowSpacing = 14 };
    private readonly Border _shadeTop = new(), _shadeBottom = new();
    private readonly Grid _top = new();
    private readonly Grid _stage = new() { Background = new SolidColorBrush(Microsoft.UI.Colors.Transparent) };
    private readonly Grid _frame = new() { HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
    private readonly MediaPlayerElement _screen = new() { AreTransportControlsEnabled = false, AutoPlay = false, Stretch = Stretch.Uniform, IsTabStop = false, IsHitTestVisible = false };
    private readonly Image _cover = new() { Stretch = Stretch.Uniform };
    private readonly ProgressRing _busy = new() { Width = 44, Height = 44, IsActive = false };
    private readonly TextBlock _hushing = new() { FontSize = 14, TextAlignment = TextAlignment.Center, TextWrapping = TextWrapping.Wrap };
    private readonly Border _hushingBox = new() { CornerRadius = new(10), Padding = new(14, 8, 14, 8), HorizontalAlignment = HorizontalAlignment.Center };
    private readonly StackPanel _message = new() { Spacing = 12, MaxWidth = 460, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
    private readonly TextBlock _messageTitle = new() { FontSize = 22, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold, TextAlignment = TextAlignment.Center, TextWrapping = TextWrapping.Wrap };
    private readonly TextBlock _messageText = new() { FontSize = 14.5, LineHeight = 23, TextAlignment = TextAlignment.Center, TextWrapping = TextWrapping.Wrap };
    private readonly StackPanel _bottom = new() { Spacing = 8, MaxWidth = 1100 };
    private readonly TextBlock _title = new() { FontSize = 22, FontWeight = Microsoft.UI.Text.FontWeights.SemiBold, TextTrimming = TextTrimming.CharacterEllipsis };
    private readonly TextBlock _facts = new() { FontSize = 13, TextTrimming = TextTrimming.CharacterEllipsis };
    private readonly TextBlock _time = new() { FontSize = 13, VerticalAlignment = VerticalAlignment.Center };
    private readonly Slider _progress = new() { Minimum = 0, Maximum = 1, StepFrequency = 0.1, SmallChange = 5, LargeChange = 10, ThumbToolTipValueConverter = new ClockText() };
    private readonly Slider _volume = new() { Width = 96, Minimum = 0, Maximum = 100, VerticalAlignment = VerticalAlignment.Center };
    private readonly PlayOrb _playIcon = new();
    private readonly MorphIcon _muteIcon = new() { Kind = IconKind.Volume, Size = 14 };
    private readonly Button _close, _swap, _play, _back, _forward, _mute, _full, _retry, _leave;

    private ThemeSettings? _contrast;
    private MenuFlyout? _menu;
    private MvShow? _drawn;
    private string? _track;
    private bool _isFull;
    private bool _awake = true;
    private bool _dragging;
    private bool _syncing;
    private Point _pointer;
    private Color _ink, _ink2;

    /// <summary>MV 那首歌的封面有了，播放页拿去给背景取色。</summary>
    internal event Action<Image>? CoverOpened;

    public MvView()
    {
        IsTabStop = true;
        UseSystemFocusVisuals = false;
        // 底下的播放页和主界面都看不见，Tab 只在这一层里转
        TabFocusNavigation = KeyboardNavigationMode.Cycle;
        AutomationProperties.SetLandmarkType(this, AutomationLandmarkType.Main);
        AutomationProperties.SetLiveSetting(_messageText, AutomationLiveSetting.Assertive);
        AutomationProperties.SetLiveSetting(_hushing, AutomationLiveSetting.Polite);
        AutomationProperties.SetAccessibilityView(_screen, AccessibilityView.Raw);
        AutomationProperties.SetAccessibilityView(_cover, AccessibilityView.Raw);
        AutomationProperties.SetAccessibilityView(_busy, AccessibilityView.Raw);

        _close = MakeButton("TfIconButtonStyle", Labelled(IconKind.Close, "关闭"), "关闭 MV", "关闭 MV (Esc)", _services.Mv.Close, new(10, 7, 10, 7));
        _close.HorizontalAlignment = HorizontalAlignment.Left;
        _swap = MakeButton("TfIconButtonStyle", new TextBlock { Text = "换一个", FontSize = 13 }, "换一个视频", "换一个视频", ShowMenu, new(12, 7, 12, 7));
        _swap.HorizontalAlignment = HorizontalAlignment.Right;
        _play = MakeButton("TfPlayButtonStyle", _playIcon, "播放", null, _services.Mv.Toggle, new(0));
        AutomationProperties.SetAcceleratorKey(_play, "空格");
        _play.Width = _play.Height = 50;
        _back = MakeButton("TfIconButtonStyle", Labelled(IconKind.Left, "10"), "后退 10 秒", "后退 10 秒", () => _services.Mv.Jump(-10), new(10, 8, 10, 8));
        _forward = MakeButton("TfIconButtonStyle", Labelled(IconKind.Right, "10", after: true), "前进 10 秒", "前进 10 秒", () => _services.Mv.Jump(10), new(10, 8, 10, 8));
        _mute = MakeButton("TfIconButtonStyle", _muteIcon, "静音", "静音", _services.ToggleMute, new(8));
        _full = MakeButton("TfIconButtonStyle", new MorphIcon { Kind = IconKind.Expand, Size = 15 }, "全屏", "全屏 (F)", ToggleFull, new(9, 8, 9, 8));
        _retry = MakeButton("TfPrimaryButtonStyle", new TextBlock { Text = "重试", FontSize = 14 }, "重试", null, _services.Mv.Retry, new(22, 9, 22, 9));
        _leave = MakeButton("TfPrimaryButtonStyle", new TextBlock { Text = "回到歌曲", FontSize = 14 }, "回到歌曲", null, _services.Mv.Close, new(22, 9, 22, 9));
        AutomationProperties.SetName(_progress, "MV 进度");
        AutomationProperties.SetName(_volume, "音量");
        SliderWheel.SetStep(_volume, 5);

        Build();

        _idle.Tick += (_, _) => Rest();
        _clock.Tick += (_, _) => SyncClock();
        _tap.Tick += (_, _) =>
        {
            _tap.Stop();
            _services.Mv.Toggle();
        };
        _cover.ImageOpened += (_, _) => CoverOpened?.Invoke(_cover);
        _stage.SizeChanged += (_, _) => FitFrame();
        _stage.Tapped += OnTapped;
        _stage.DoubleTapped += OnDoubleTapped;
        _progress.ValueChanged += OnProgress;
        _progress.AddHandler(PointerPressedEvent, new PointerEventHandler((_, _) => _dragging = true), true);
        _progress.AddHandler(PointerReleasedEvent, new PointerEventHandler((_, _) => DropThumb()), true);
        _progress.AddHandler(PointerCanceledEvent, new PointerEventHandler((_, _) => DropThumb()), true);
        _progress.AddHandler(PointerCaptureLostEvent, new PointerEventHandler((_, _) => DropThumb()), true);
        _volume.ValueChanged += (_, args) =>
        {
            if (!_syncing) _services.PlaybackStore.LocalVolume = (float)(args.NewValue / 100);
        };
        AddHandler(PointerMovedEvent, new PointerEventHandler(OnPointerMoved), true);
        AddHandler(PointerPressedEvent, new PointerEventHandler((_, _) => Wake()), true);
        AddHandler(PointerWheelChangedEvent, new PointerEventHandler((_, _) => Wake()), true);
        AddHandler(PreviewKeyDownEvent, new KeyEventHandler((_, _) => Wake()), true);
        KeyDown += OnKeyDown;
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private static Button MakeButton(string style, UIElement content, string name, string? tip, Action act, Thickness padding)
    {
        var button = new Button { Style = (Style)Application.Current.Resources[style], Content = content, Padding = padding };
        AutomationProperties.SetName(button, name);
        if (tip is not null) ToolTipService.SetToolTip(button, tip);
        button.Click += (_, _) => act();
        return button;
    }

    private static StackPanel Labelled(IconKind icon, string text, bool after = false)
    {
        var label = new TextBlock { Text = text, FontSize = 12.5, VerticalAlignment = VerticalAlignment.Center };
        var image = new MorphIcon { Kind = icon, Size = 14 };
        return new StackPanel { Orientation = Orientation.Horizontal, Spacing = 5, Children = { after ? label : image, after ? image : label } };
    }

    private void Build()
    {
        foreach (var height in new[] { GridLength.Auto, new GridLength(1, GridUnitType.Star), GridLength.Auto })
            _layout.RowDefinitions.Add(new RowDefinition { Height = height });

        _top.Children.Add(_close);
        _top.Children.Add(_swap);

        _hushingBox.Child = _hushing;
        var waiting = new StackPanel { Spacing = 14, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center, IsHitTestVisible = false, Children = { _busy, _hushingBox } };
        _frame.Children.Add(_screen);
        _frame.Children.Add(_cover);
        _frame.Children.Add(waiting);
        _message.Children.Add(_messageTitle);
        _message.Children.Add(_messageText);
        _message.Children.Add(new StackPanel { Orientation = Orientation.Horizontal, Spacing = 10, HorizontalAlignment = HorizontalAlignment.Center, Margin = new(0, 8, 0, 0), Children = { _retry, _leave } });
        _stage.Children.Add(_frame);
        _stage.Children.Add(_message);

        var keys = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 16, HorizontalAlignment = HorizontalAlignment.Center, Children = { _back, _play, _forward } };
        var tools = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6, HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Center, Children = { _mute, _volume, _full } };
        var row = new Grid { Children = { _time, keys, tools } };
        _bottom.Children.Add(new StackPanel { Spacing = 2, Children = { _title, _facts } });
        _bottom.Children.Add(_progress);
        _bottom.Children.Add(row);

        Grid.SetRowSpan(_shadeTop, 3);
        Grid.SetRowSpan(_shadeBottom, 3);
        _shadeTop.VerticalAlignment = VerticalAlignment.Top;
        _shadeBottom.VerticalAlignment = VerticalAlignment.Bottom;
        _shadeTop.Height = 130;
        _shadeBottom.Height = 250;
        _shadeTop.IsHitTestVisible = _shadeBottom.IsHitTestVisible = false;
        Grid.SetRow(_stage, 1);
        Grid.SetRow(_bottom, 2);
        _layout.Children.Add(_stage);
        _layout.Children.Add(_shadeTop);
        _layout.Children.Add(_shadeBottom);
        _layout.Children.Add(_top);
        _layout.Children.Add(_bottom);
        Content = _layout;
        SetFullScreen(false);
    }

    private void OnLoaded(object sender, RoutedEventArgs args)
    {
        _services.MvPlayerChanged += OnPlayerChanged;
        try
        {
            _contrast = ThemeSettings.CreateForWindowId(XamlRoot.ContentIslandEnvironment.AppWindowId);
            _contrast.Changed += OnContrastChanged;
        }
        catch (Exception) { _contrast = null; }
        Restyle();
    }

    private void OnUnloaded(object sender, RoutedEventArgs args)
    {
        _services.MvPlayerChanged -= OnPlayerChanged;
        if (_contrast is not null) _contrast.Changed -= OnContrastChanged;
        _contrast = null;
        _drawn = null;
        OnPlayerChanged(null);
        _idle.Stop();
        _clock.Stop();
        _tap.Stop();
    }

    private void OnContrastChanged(ThemeSettings sender, object args) => DispatcherQueue.TryEnqueue(Restyle);

    /// <summary>
    /// 播放器释放之前先松手，不然画面会拿着一个关掉的播放器。
    /// 副屏的歌词页里也有这个控件，没在用就不接，免得把画面抢走。
    /// </summary>
    private void OnPlayerChanged(MvPlayer? player) => _screen.SetMediaPlayer(_drawn is null ? null : player?.Media);

    /// <summary>跟着主题走；系统开了高对比度就全用系统的颜色，背景也不透。</summary>
    public void Restyle()
    {
        var p = _services.ThemeManager.CurrentPalette;
        var high = _contrast?.HighContrast == true;
        Color Sys(UIElementType type) => _ui.UIElementColor(type);
        _ink = high ? Sys(UIElementType.WindowText) : _isFull ? Color.FromArgb(255, 246, 243, 236) : p.Ink;
        _ink2 = high ? _ink : _isFull ? Color.FromArgb(205, 246, 243, 236) : p.Ink2;
        var window = high ? Sys(UIElementType.Window) : p.Bg;
        _layout.Background = high ? new SolidColorBrush(window) : _isFull ? new SolidColorBrush(Microsoft.UI.Colors.Black) : null;
        _frame.Background = new SolidColorBrush(Microsoft.UI.Colors.Black);
        _title.Foreground = _messageTitle.Foreground = new SolidColorBrush(_ink);
        _facts.Foreground = _time.Foreground = _messageText.Foreground = new SolidColorBrush(_ink2);
        _hushing.Foreground = new SolidColorBrush(high ? _ink : Microsoft.UI.Colors.White);
        _hushingBox.Background = new SolidColorBrush(high ? window : Color.FromArgb(170, 0, 0, 0));
        _busy.Foreground = new SolidColorBrush(high ? _ink : Microsoft.UI.Colors.White);
        foreach (var button in new[] { _close, _swap, _back, _forward, _mute, _full })
        {
            button.Foreground = new SolidColorBrush(high ? Sys(UIElementType.ButtonText) : _ink);
            Edge(button);
        }
        foreach (var button in new[] { _play, _retry, _leave })
        {
            if (high)
            {
                button.Background = new SolidColorBrush(Sys(UIElementType.Highlight));
                button.Foreground = new SolidColorBrush(Sys(UIElementType.HighlightText));
            }
            else
            {
                button.ClearValue(BackgroundProperty);
                button.ClearValue(ForegroundProperty);
            }
            Edge(button);
        }
        foreach (var slider in new[] { _progress, _volume })
        {
            if (high)
            {
                slider.Foreground = new SolidColorBrush(Sys(UIElementType.Highlight));
                slider.Background = new SolidColorBrush(Sys(UIElementType.GrayText));
            }
            else
            {
                slider.ClearValue(ForegroundProperty);
                if (_isFull) slider.Background = new SolidColorBrush(Color.FromArgb(90, 255, 255, 255));
                else slider.ClearValue(BackgroundProperty);
            }
        }
        _shadeTop.Background = _isFull && !high ? Fade(up: false) : null;
        _shadeBottom.Background = _isFull && !high ? Fade(up: true) : null;

        void Edge(Button button)
        {
            if (high)
            {
                button.BorderBrush = new SolidColorBrush(Sys(UIElementType.ButtonText));
                button.BorderThickness = new(1);
            }
            else
            {
                button.ClearValue(BorderBrushProperty);
                button.ClearValue(BorderThicknessProperty);
            }
        }
    }

    private static LinearGradientBrush Fade(bool up) => new()
    {
        StartPoint = new(0, up ? 1 : 0),
        EndPoint = new(0, up ? 0 : 1),
        GradientStops =
        {
            new GradientStop { Offset = 0, Color = Color.FromArgb(190, 0, 0, 0) },
            new GradientStop { Offset = 1, Color = Color.FromArgb(0, 0, 0, 0) },
        },
    };

    /// <summary>全屏时画面占满，按钮浮在上面；平时画面在中间，上下留给按钮。</summary>
    public void SetFullScreen(bool full)
    {
        _isFull = full;
        Grid.SetRow(_stage, full ? 0 : 1);
        Grid.SetRowSpan(_stage, full ? 3 : 1);
        _layout.Padding = full ? new(0) : new(36, 40, 36, 20);
        _top.Margin = full ? new(30, 22, 30, 0) : new(0);
        _bottom.Margin = full ? new(36, 0, 36, 24) : new(0);
        _frame.CornerRadius = new(full ? 0 : 16);
        AutomationProperties.SetName(_full, full ? "退出全屏" : "全屏");
        ToolTipService.SetToolTip(_full, full ? "退出全屏 (F 或 Esc)" : "全屏 (F)");
        Restyle();
        FitFrame();
        Wake();
    }

    /// <summary>画框按视频的比例来，不裁也不拉。</summary>
    private void FitFrame()
    {
        double width = _stage.ActualWidth, height = _stage.ActualHeight;
        if (width <= 0 || height <= 0) return;
        var (w, h) = _services.Mv.Show?.Item is { Width: > 0, Height: > 0 } item ? (item.Width, item.Height) : (16, 9);
        var scale = Math.Min(width / w, height / h);
        _frame.Width = _isFull ? width : w * scale;
        _frame.Height = _isFull ? height : h * scale;
    }

    /// <summary>MV 有变化就重画一遍；没有 MV 时由播放页收起这一层。</summary>
    public void Refresh()
    {
        if (_services.Mv.Show is not { } show)
        {
            _drawn = null;
            _track = null;
            _cover.Source = null;
            _menu?.Hide();
            _idle.Stop();
            _clock.Stop();
            _tap.Stop();
            OnPlayerChanged(null);
            return;
        }
        var opening = _drawn is null;
        var phase = show.Phase;
        var stuck = phase is MvPhase.Held or MvPhase.Blocked or MvPhase.Failed;
        if (_track != show.Track.Id)
        {
            _track = show.Track.Id;
            _title.Text = show.Track.Title;
            _cover.Source = BrandAssets.CoverFor(show.Track.CoverUri, show.Track.AlbumTitle ?? show.Track.Title);
        }
        if (!ReferenceEquals(_drawn, show))
        {
            var changed = _drawn?.Phase != phase;
            _drawn = show;
            var sharp = show.Item is { } item ? MvRules.Sharpness(item.Width, item.Height) : "";
            _facts.Text = $"{show.Track.ArtistName} · MV{(sharp.Length > 0 ? " " + sharp : "")}";
            _swap.Visibility = show.Items.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
            _frame.Visibility = stuck ? Visibility.Collapsed : Visibility.Visible;
            _message.Visibility = stuck ? Visibility.Visible : Visibility.Collapsed;
            _cover.Visibility = show.Seen ? Visibility.Collapsed : Visibility.Visible;
            _cover.Opacity = phase == MvPhase.On ? 1 : 0.6;
            _bottom.Visibility = stuck ? Visibility.Collapsed : Visibility.Visible;
            _retry.Visibility = phase is MvPhase.Held or MvPhase.Failed ? Visibility.Visible : Visibility.Collapsed;
            _leave.Style = (Style)Application.Current.Resources[phase == MvPhase.Blocked ? "TfPrimaryButtonStyle" : "TfSecondaryButtonStyle"];
            _messageTitle.Text = phase switch { MvPhase.Held => "MV 还没开始放", MvPhase.Failed => "MV 停下了", _ => "这里放不了这个 MV" };
            _hushing.Text = phase == MvPhase.Hushing ? $"正在请{show.Far}停下…" : "";
            _hushingBox.Visibility = phase == MvPhase.Hushing ? Visibility.Visible : Visibility.Collapsed;
            _messageText.Text = phase == MvPhase.Blocked && _services.PlaybackStore.Mv.Song()?.On == true
                ? show.Why + "歌接着放，不受影响。" : show.Why;
            AutomationProperties.SetName(this, stuck ? $"《{show.Track.Title}》的 MV，{_messageTitle.Text}" : $"《{show.Track.Title}》的 MV");
            FitFrame();
            if (changed)
            {
                if (stuck)
                {
                    _menu?.Hide(); // 开着菜单时键盘归菜单，播放键就管不到歌了
                    Restyle();
                    Speak(_messageText);
                }
                else if (phase == MvPhase.Hushing) Speak(_hushing);
                Wake();
            }
            // 焦点留在这一层自己身上：空格就能播放、暂停，也不会落到已经收起的按钮上
            if (opening || changed && (stuck || !HoldsFocus())) DispatcherQueue.TryEnqueue(() => { if (_drawn is not null) Focus(FocusState.Programmatic); });
        }
        if (opening) OnPlayerChanged(_services.MvScreen);
        _clock.Start();
        SyncClock();
    }

    private static void Speak(TextBlock text) =>
        FrameworkElementAutomationPeer.CreatePeerForElement(text)?.RaiseAutomationEvent(AutomationEvents.LiveRegionChanged);

    private bool HoldsFocus()
    {
        if (XamlRoot is null) return false;
        for (var node = FocusManager.GetFocusedElement(XamlRoot) as DependencyObject; node is not null; node = VisualTreeHelper.GetParent(node))
            if (ReferenceEquals(node, this)) return true;
        return false;
    }

    private void SyncClock()
    {
        var mv = _services.Mv;
        if (mv.Show is not { } show) return;
        var total = mv.Duration;
        var at = _dragging ? _progress.Value : mv.Position;
        _syncing = true;
        if (total > 0 && Math.Abs(_progress.Maximum - total) > 0.05) _progress.Maximum = total;
        if (!_dragging) _progress.Value = Math.Clamp(at, 0, _progress.Maximum);
        var volume = _services.PlaybackStore.LocalVolume * 100.0;
        if (Math.Abs(_volume.Value - volume) > 0.5) _volume.Value = volume;
        _syncing = false;
        _progress.IsEnabled = _back.IsEnabled = _forward.IsEnabled = show.Phase == MvPhase.On;
        _play.IsEnabled = mv.OwnsKeys;
        var text = $"{MvRules.Clock(at)} / {MvRules.Clock(total)}";
        if (_time.Text != text) _time.Text = text;
        _playIcon.SetActive(mv.Playing);
        _muteIcon.SetActive(volume <= 0.01);
        var waits = show.Phase is MvPhase.Opening or MvPhase.Hushing || show.Phase == MvPhase.On && mv.Waiting && (mv.Playing || !show.Seen);
        if (_busy.IsActive != waits) _busy.IsActive = waits;
        if (!MayRest() && !_awake) Wake();
        else if (MayRest() && _awake && !_idle.IsEnabled) _idle.Start();
    }

    // ---- 按钮的显示和淡出

    /// <summary>有画面、正在放、没在操作时才淡出；出画面前和暂停时一直显示。</summary>
    private bool MayRest() => _services.Mv is { Playing: true, Show: { Phase: MvPhase.On, Seen: true } } && !_dragging && _menu is null;

    private void Wake()
    {
        _idle.Stop();
        if (!_awake) Show(true);
        if (MayRest()) _idle.Start();
    }

    private void Rest()
    {
        _idle.Stop();
        if (!MayRest()) return;
        // 焦点不能留在看不见的按钮上
        if (HoldsFocus()) Focus(FocusState.Programmatic);
        Show(false);
    }

    private void Show(bool on)
    {
        _awake = on;
        foreach (var part in new UIElement[] { _top, _bottom, _shadeTop, _shadeBottom })
        {
            part.OpacityTransition = _ui.AnimationsEnabled ? new ScalarTransition { Duration = TimeSpan.FromMilliseconds(220) } : null;
            part.Opacity = on ? 1 : 0;
        }
        _top.IsHitTestVisible = _bottom.IsHitTestVisible = on;
    }

    // ---- 操作

    private void OnPointerMoved(object sender, PointerRoutedEventArgs args)
    {
        // 布局一变，没动鼠标也会来一次
        var at = args.GetCurrentPoint(this).Position;
        if (Math.Abs(at.X - _pointer.X) + Math.Abs(at.Y - _pointer.Y) < 2) return;
        _pointer = at;
        Wake();
    }

    private void OnTapped(object sender, TappedRoutedEventArgs args)
    {
        if (!_services.Mv.OwnsKeys) return;
        args.Handled = true;
        Focus(FocusState.Programmatic);
        _tap.Stop();
        _tap.Start(); // 等一下，双击是全屏
    }

    private void OnDoubleTapped(object sender, DoubleTappedRoutedEventArgs args)
    {
        if (!_services.Mv.OwnsKeys) return;
        args.Handled = true;
        _tap.Stop();
        ToggleFull();
    }

    private void ToggleFull() => _services.MainWindow?.ToggleImmersiveFullScreen();

    /// <summary>空格暂停、左右键跳 5 秒、F 全屏。Esc 在主窗口那里按先后处理。</summary>
    private void OnKeyDown(object sender, KeyRoutedEventArgs args)
    {
        if (!_services.Mv.OwnsKeys || Held(VirtualKey.Control) || Held(VirtualKey.Menu) || Held(VirtualKey.Shift)) return;
        Action? act = args.Key switch
        {
            VirtualKey.Space => _services.Mv.Toggle,
            VirtualKey.Left => () => _services.Mv.Jump(-5),
            VirtualKey.Right => () => _services.Mv.Jump(5),
            VirtualKey.F => ToggleFull,
            _ => null,
        };
        if (act is null) return;
        args.Handled = true;
        if (args.KeyStatus.WasKeyDown && (args.Key is VirtualKey.Space or VirtualKey.F)) return; // 按住不放只算一次
        act();

        static bool Held(VirtualKey key) => InputKeyboardSource.GetKeyStateForCurrentThread(key).HasFlag(CoreVirtualKeyStates.Down);
    }

    private void OnProgress(object sender, Microsoft.UI.Xaml.Controls.Primitives.RangeBaseValueChangedEventArgs args)
    {
        if (_syncing) return;
        if (_dragging) SyncClock(); // 拖的时候只改数字，松手才跳
        else _services.Mv.SeekTo(args.NewValue);
    }

    private void DropThumb()
    {
        if (!_dragging) return;
        _dragging = false;
        _services.Mv.SeekTo(_progress.Value);
        Wake();
    }

    private void ShowMenu()
    {
        if (_services.Mv.Show is not { Items.Count: > 1 } show) return;
        var menu = new MenuFlyout();
        foreach (var item in show.Items)
        {
            var cannot = _services.MvVerdictOf(item).Fit == MvFit.No;
            var facts = MvRules.Facts(item);
            var row = new ToggleMenuFlyoutItem
            {
                Text = item.Name + (facts.Length > 0 ? $"　{facts}" : "") + (cannot ? "　这台电脑放不了" : ""),
                IsChecked = item.Id == show.Item?.Id,
                IsEnabled = !cannot,
            };
            row.Click += (_, _) => _services.Mv.Swap(item);
            menu.Items.Add(row);
        }
        menu.Closed += (_, _) =>
        {
            if (ReferenceEquals(_menu, menu)) _menu = null;
            Wake();
        };
        _menu = menu;
        Wake();
        menu.ShowAt(_swap);
    }

    private sealed class ClockText : IValueConverter
    {
        public object Convert(object value, Type targetType, object parameter, string language) => MvRules.Clock(value is double at ? at : 0);
        public object ConvertBack(object value, Type targetType, object parameter, string language) => throw new NotSupportedException();
    }
}
