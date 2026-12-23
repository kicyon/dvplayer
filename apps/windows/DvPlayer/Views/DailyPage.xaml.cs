using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 「每日推荐」页：TMDB / 豆瓣热门。媒体源里有的点开进详情，
/// 没有的推到 MoviePilot 订阅。分栏和 mac / 手机端「发现」页同一套。
/// </summary>
public partial class DailyPage : Page
{
    private bool _subscribed;
    private bool _renderQueued;
    private string? _notice;

    /// <summary>栏目 Key → tab 按钮；渲染时按内容显隐、写计数。</summary>
    private readonly Dictionary<string, RadioButton> _tabs = new();

    /// <summary>栏目 Key → 该栏条目。</summary>
    private readonly Dictionary<string, List<DailyItem>> _sectionItems = new();

    /// <summary>当前栏；为空时自动落到第一个有内容的栏。</summary>
    private string _active = "hotMovie";

    private List<DailyItem> _gridItems = new();

    /// <summary>ApplyTab 同步勾选状态时别反过来触发滚动。</summary>
    private bool _suppressTabEvents;

    public DailyPage()
    {
        InitializeComponent();
        _tabs["hotMovie"] = HotMovieTab;
        _tabs["hotTv"] = HotTvTab;
        _tabs["anime"] = AnimeTab;
        _tabs["bangumi"] = BangumiTab;
        _tabs["upcoming"] = UpcomingTab;
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private async void OnLoaded(object sender, RoutedEventArgs e)
    {
        if (!_subscribed)
        {
            DailyService.Changed += OnServiceChanged;
            _subscribed = true;
        }

        Render();
        _ = DailyService.EnsurePostersAsync();
        await DailyService.RefreshIfNeededAsync();
        Render();
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        if (_subscribed)
        {
            DailyService.Changed -= OnServiceChanged;
            _subscribed = false;
        }
    }

    /// <summary>服务可能在后台线程改状态：合并成一次 UI 重画。</summary>
    private void OnServiceChanged()
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.BeginInvoke(QueueRender);
            return;
        }

        QueueRender();
    }

    private void QueueRender()
    {
        if (_renderQueued)
        {
            return;
        }

        _renderQueued = true;
        Dispatcher.BeginInvoke(new Action(() =>
        {
            _renderQueued = false;
            Render();
        }), DispatcherPriority.Background);
    }

    /// <summary>只显示当前栏的网格；当前栏为空时自动落到第一个有内容的栏。</summary>
    private void ApplyTab()
    {
        if (_sectionItems.TryGetValue(_active, out var current) && current.Count == 0)
        {
            foreach (var section in DailySections.All)
            {
                if (_sectionItems[section.Key].Count > 0)
                {
                    _active = section.Key;
                    break;
                }
            }
        }

        var items = _sectionItems.TryGetValue(_active, out var list)
            ? list
            : new List<DailyItem>();
        if (!SameItems(_gridItems, items))
        {
            _gridItems = items;
            FeedGrid.ItemsSource = items;
        }

        // tab 勾选状态跟着当前栏走；空栏的按钮隐藏但保留勾选同步逻辑。
        _suppressTabEvents = true;
        foreach (var (key, button) in _tabs)
        {
            button.IsChecked = key == _active;
        }

        _suppressTabEvents = false;
    }

    /// <summary>截图巡检用：切到某一栏；旧值 movie / series 兼容映射。</summary>
    public void ShowTabForShot(string tab)
    {
        var key = tab.ToLowerInvariant() switch
        {
            "movie" => "hotMovie",
            "series" => "hotTv",
            _ => tab,
        };

        if (_tabs.TryGetValue(key, out var button))
        {
            button.IsChecked = true;
        }

        ApplyTab();
    }

    private void OnTabChanged(object sender, RoutedEventArgs e)
    {
        if (_suppressTabEvents || !IsLoaded || sender is not RadioButton tab)
        {
            return;
        }

        foreach (var (key, button) in _tabs)
        {
            if (ReferenceEquals(button, tab))
            {
                _active = key;
                break;
            }
        }

        ApplyTab();
        FeedScroll.ScrollToTop();
    }

    // MARK: - 渲染

    private void Render()
    {
        var items = DailyService.Items;

        foreach (var section in DailySections.All)
        {
            var list = items.Where(item => item.Sections.Contains(section.Key)).ToList();
            _sectionItems[section.Key] = list;

            var tab = _tabs[section.Key];
            tab.Content = list.Count > 0 ? $"{section.Label} {list.Count}" : section.Label;
            tab.Visibility = list.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        }

        // 电影 / 剧集分 tab 的教训：一类有内容就直接铺，两栏以上才出切换条。
        var nonEmpty = DailySections.All.Count(section => _sectionItems[section.Key].Count > 0);
        CategoryTabs.Visibility = nonEmpty > 1 ? Visibility.Visible : Visibility.Collapsed;

        ApplyTab();

        var hasItems = items.Count > 0;
        FeedScroll.Visibility = hasItems ? Visibility.Visible : Visibility.Collapsed;
        EmptyState.Visibility = hasItems ? Visibility.Collapsed : Visibility.Visible;

        if (!hasItems)
        {
            var loading = DailyService.Loading;
            EmptyTitle.Text = loading ? "正在获取今日热门…" : "今天还没有推荐";
            EmptyHint.Text = loading ? "稍等几秒" : "刷新一下试试，或者检查网络。";
        }

        if (DailyService.Feed is { } feed && hasItems)
        {
            CountText.Text = $"{feed.FetchedAt:M 月 d 日} · {items.Count} 条";
        }
        else
        {
            CountText.Text = "";
        }

        StatusText.Text = _notice
                          ?? (DailyService.Matching ? "正在匹配媒体源…"
                              : DailyService.Loading ? "正在获取…"
                              : "");
        RefreshButton.IsEnabled = !DailyService.Loading;

        RenderNotes();
    }

    private static bool SameItems(List<DailyItem> current, List<DailyItem> next) =>
        current.Count == next.Count && current.Zip(next).All(pair => ReferenceEquals(pair.First, pair.Second));

    private void RenderNotes()
    {
        var settings = AppServices.Instance.Settings;
        var lines = new List<string>();

        if (string.IsNullOrWhiteSpace(settings.TmdbApiKey))
        {
            lines.Add("没填 TMDB API Key，现在只显示豆瓣热门。填上之后会一起显示 TMDB 的趋势榜。");
        }

        if (DailyService.Error is { Length: > 0 } error)
        {
            lines.Add(error);
        }
        else if (!string.IsNullOrWhiteSpace(settings.TmdbApiKey)
                 && DailyService.Feed?.TmdbError is { Length: > 0 } tmdbError)
        {
            lines.Add(tmdbError);
        }

        if (string.IsNullOrWhiteSpace(settings.MoviePilotUrl))
        {
            lines.Add("没配 MoviePilot：资料页里的「添加订阅」会提示先配置。"
                      + "在「设置 → 内容与同步 → 每日推荐」里填地址和 API Token。");
        }

        NotesText.Text = string.Join("\n", lines);
        NotesText.Visibility = lines.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        NotesText.SetResourceReference(
            TextBlock.ForegroundProperty,
            DailyService.Error is { Length: > 0 } ? "DangerBrush" : "FaintBrush");
    }

    // MARK: - 动作

    private async void OnRefreshClick(object sender, RoutedEventArgs e)
    {
        _notice = null;
        await DailyService.RefreshAsync(force: true);
    }

    private void OnCardClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: DailyItem item })
        {
            return;
        }

        // 媒体源里有：直接进详情。
        if (item.InLibrary)
        {
            NavigationService?.Navigate(new SeriesPage(item.MatchedItemId!));
            return;
        }

        // 媒体源里没有：先看豆瓣 / TMDB 的资料，订阅放进资料页里。
        NavigationService?.Navigate(new DailyDetailPage(item));
    }
}
