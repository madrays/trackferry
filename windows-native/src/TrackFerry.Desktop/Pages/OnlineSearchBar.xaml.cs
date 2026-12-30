using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using TrackFerry.CoreBridge.Data;
using TrackFerry.CoreBridge.Models;
using TrackFerry.Desktop.Services;

namespace TrackFerry.Desktop.Pages;

/// <summary>搜索页和闹钟选曲共用。每次换词或换账号都重新绑定，翻页只请求在线歌曲。</summary>
public sealed partial class OnlineSearchBar : UserControl
{
    private readonly AppServices _services = AppServices.Instance;
    private IMusicRepository? _repository;
    private string _scope = "";
    private CancellationTokenSource? _request;
    private OnlineSearchResults? _results;

    internal event Action<OnlineSearchResults, IReadOnlyList<TrackItem>>? ResultsChanged;
    internal CancellationToken Request => _request?.Token ?? new CancellationToken(canceled: true);
    internal bool SameOwner => ReferenceEquals(_repository, _services.ActiveRepository) && _scope == _services.SearchScope;
    internal bool IsCurrent(CancellationToken request) => request == Request && !request.IsCancellationRequested && SameOwner;

    public OnlineSearchBar() => InitializeComponent();

    internal CancellationToken BeginSearch()
    {
        Cancel();
        _results = null;
        _repository = _services.ActiveRepository;
        _scope = _services.SearchScope;
        ShowRestrictedSwitch.IsOn = _services.ShowRestrictedSearchSongs;
        Status.Text = "";
        MoreButton.Visibility = Visibility.Collapsed;
        _request = new CancellationTokenSource();
        return _request.Token;
    }

    internal void Cancel()
    {
        _request?.Cancel();
        _request?.Dispose();
        _request = null;
    }

    internal void Bind(SearchResultBundle result)
    {
        _results = new OnlineSearchResults(result);
        Refresh();
    }

    private void OnShowRestrictedToggled(object sender, RoutedEventArgs e)
    {
        if (_request is null || !SameOwner) return;
        _services.ShowRestrictedSearchSongs = ShowRestrictedSwitch.IsOn;
        Refresh();
    }

    private void Refresh()
    {
        if (_results is not { } results) return;
        var show = ShowRestrictedSwitch.IsOn;
        var hidden = results.HiddenCount(show);
        var notices = new List<string>();
        if (hidden > 0) notices.Add($"已隐藏 {hidden} 首会员歌曲");
        if (results.PageError is { } error) notices.Add(error);
        Status.Text = string.Join(" · ", notices);
        if (!results.NextPage.HasValue && MoreButton.FocusState == FocusState.Keyboard)
            ShowRestrictedSwitch.Focus(FocusState.Keyboard);
        MoreButton.Visibility = results.NextPage.HasValue ? Visibility.Visible : Visibility.Collapsed;
        MoreButton.IsEnabled = !results.Loading;
        MoreButton.Content = results.Loading ? "加载中…" : results.Retry ? "重试本页" : "加载更多";
        ResultsChanged?.Invoke(results, results.Visible(show));
    }

    private async void OnMoreClick(object sender, RoutedEventArgs e)
    {
        var request = Request;
        if (!IsCurrent(request) || _repository is not CoreMusicRepository core ||
            _results is not { Loading: false, NextPage: not null } results) return;
        MoreButton.IsEnabled = false;
        MoreButton.Content = "加载中…";
        await results.LoadMoreAsync(core.SearchOnlineSongsAsync, request);
        if (IsCurrent(request)) Refresh();
    }
}
