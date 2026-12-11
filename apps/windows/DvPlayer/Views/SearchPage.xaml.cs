using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Threading;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 聚合搜索页。空态：一个放大镜加「搜索所有媒体库中的内容」；
/// 输入后跨所有已连上的源找片名。
///
/// 去重、选主源、失败源都由核心的 `MediaHub::search` 做完，这里只负责显示：
/// 同一部片只出现一次，左上角标出有几个来源，点开先让用户选一个。
/// </summary>
public partial class SearchPage : Page
{

    /// <summary>多个源同时连上时，每次都重搜一遍会把同一个查询打 4 次；合并成一次。</summary>
    private readonly DispatcherTimer _reconnectDebounce = new() { Interval = TimeSpan.FromMilliseconds(500) };

    /// <summary>当前查询词：唯一来源是顶栏全局搜索框（页内不再有输入框）。</summary>
    private string _query = "";

    /// <summary>连点输入时只认最后一次查询的结果。</summary>
    private int _version;

    /// <summary>最近搜索最多保留多少条。</summary>
    private const int HistoryLimit = 10;

    public SearchPage()
    {
        InitializeComponent();

        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
        _reconnectDebounce.Tick += OnReconnectDebounceTick;

        // 上次的查询词：切页回来还在（重启不带，见 AppServices），OnLoaded 会接着搜一次。
        var saved = AppServices.Instance.Settings.SearchKeyword;
        if (!string.IsNullOrWhiteSpace(saved))
        {
            _query = saved;
        }

        // 截图回归：--search-text <关键词> 直接带一个查询进来。
        var args = Environment.GetCommandLineArgs();
        var index = Array.IndexOf(args, "--search-text");
        if (index >= 0 && index + 1 < args.Length)
        {
            _query = args[index + 1];
            // 顶栏框是唯一入口：截图路径也要让框里显示同一个词。
            AppServices.Instance.Settings.SearchKeyword = _query;
        }

        // 截图回归：--search-history-pick <词> 走「点历史标签」同一条路径；
        // --search-history-clear 走「清空」同一条路径。
        var pickIndex = Array.IndexOf(args, "--search-history-pick");
        if (pickIndex >= 0 && pickIndex + 1 < args.Length)
        {
            ApplyHistoryWord(args[pickIndex + 1]);
        }

        if (args.Contains("--search-history-clear"))
        {
            ClearHistory();
        }
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        AppServices.Instance.ConnectionChanged += OnConnectionChanged;

        RefreshHistory();
        if (!string.IsNullOrWhiteSpace(_query))
        {
            _ = RunSearchAsync(_query);
        }
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        _reconnectDebounce.Stop();

        // 还没等到防抖就切页：把输入框里现在的词也留下。
        SaveKeyword(_query.Trim());
    }

    /// <summary>源重连后索引整个作废，下一次搜索重新拉。</summary>
    private void OnConnectionChanged(object? sender, EventArgs e) =>
        Dispatcher.BeginInvoke(() =>
        {
            // 启动时每个源连上都会触发一次；合并成一轮，只重搜最后一次。
            _reconnectDebounce.Stop();
            _reconnectDebounce.Start();
        });

    private void OnReconnectDebounceTick(object? sender, EventArgs e)
    {
        _reconnectDebounce.Stop();
        if (!string.IsNullOrWhiteSpace(_query))
        {
            _ = RunSearchAsync(_query);
        }
    }

    /// <summary>查询词落盘：切页 / 重启后搜索框和结果都能接着上次。</summary>
    private static void SaveKeyword(string query)
    {
        var settings = AppServices.Instance.Settings;
        if ((settings.SearchKeyword ?? "") == query)
        {
            return;
        }

        settings.SearchKeyword = query;
        settings.Save();
    }

    /// <summary>状态行：空文本时整行收起，别把下面的「最近搜索」推远。</summary>
    private void SetStatus(string text)
    {
        StatusText.Text = text;
        StatusText.Visibility = string.IsNullOrEmpty(text)
            ? Visibility.Collapsed
            : Visibility.Visible;
    }

    /// <summary>把落盘的最近搜索刷到标题下方（只在空态显示）。</summary>
    private void RefreshHistory()
    {
        var settings = AppServices.Instance.Settings;
        var history = settings.SearchHistory ??= new List<string>();
        HistoryItems.ItemsSource = null;
        if (history.Count == 0 || EmptyState.Visibility != Visibility.Visible)
        {
            HistoryPanel.Visibility = Visibility.Collapsed;
            return;
        }

        HistoryItems.ItemsSource = history.ToList();
        HistoryPanel.Visibility = Visibility.Visible;
    }

    /// <summary>记住这次查询：最新在前、忽略大小写去重、最多 10 条。</summary>
    private void RememberKeyword(string query)
    {
        if (string.IsNullOrWhiteSpace(query))
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        var history = settings.SearchHistory ??= new List<string>();
        if (history.Count > 0 &&
            string.Equals(history[0], query, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }

        history.RemoveAll(item =>
            string.Equals(item, query, StringComparison.OrdinalIgnoreCase));
        history.Insert(0, query);
        if (history.Count > HistoryLimit)
        {
            history.RemoveRange(HistoryLimit, history.Count - HistoryLimit);
        }

        settings.Save();
        RefreshHistory();
    }

    /// <summary>点历史标签：填回搜索框并立刻搜，不再等防抖。</summary>
    private void OnHistoryClick(object sender, MouseButtonEventArgs e)
    {
        if (sender is FrameworkElement { Tag: string word })
        {
            ApplyHistoryWord(word);
        }
    }

    /// <summary>历史标签与 `--search-history-pick` 共用的一条路径。</summary>
    private void ApplyHistoryWord(string word)
    {
        if (string.IsNullOrWhiteSpace(word))
        {
            return;
        }

        _query = word;
        // 查询词只有顶栏搜索框一个入口：点历史标签也要把它回填过去。
        if (Window.GetWindow(this) is MainWindow main)
        {
            main.SetGlobalSearchText(word);
        }
        _ = RunSearchAsync(word);
    }

    /// <summary>顶栏全局搜索在本页已打开时转来的词：直接搜（空词也要清结果）。</summary>
    public void ApplyExternalQuery(string query)
    {
        _query = query ?? "";
        _ = RunSearchAsync(_query);
    }

    private void OnClearHistory(object sender, MouseButtonEventArgs e) => ClearHistory();

    /// <summary>「清空」与 `--search-history-clear` 共用的一条路径。</summary>
    private void ClearHistory()
    {
        var settings = AppServices.Instance.Settings;
        if (settings.SearchHistory is not { Count: > 0 })
        {
            return;
        }

        settings.SearchHistory.Clear();
        settings.Save();
        RefreshHistory();
    }

    private async Task RunSearchAsync(string raw)
    {
        var query = raw.Trim();
        var version = ++_version;

        SaveKeyword(query);

        if (query.Length == 0)
        {
            ShowEmpty("搜索「所有媒体库」中的内容", "输入片名、剧名或关键词");
            SetStatus("");
            return;
        }

        RememberKeyword(query);

        var services = AppServices.Instance;
        if (!services.IsConnected)
        {
            ShowEmpty("还没有连接媒体源", "先去「媒体源」添加一个");
            SetStatus("");
            return;
        }

        SetStatus("正在搜索…");

        try
        {
            // 核心已经把跨源结果去重、按主源排好；这里只负责显示。
            var outcome = await SearchMediaAsync(query);
            var cards = outcome.Cards;
            var failed = outcome.Failed;
            var searchError = outcome.Error;

            if (version != _version)
            {
                return;
            }

            if (searchError is not null)
            {
                // 整次搜索失败：直接把原因说清楚（源全挂 / 核心没返回）。
                ShowEmpty("搜索失败", searchError);
                SetStatus("搜索失败：" + searchError);
                StatusText.ToolTip = null;
                return;
            }

            if (cards.Count == 0)
            {
                ShowEmpty($"没有找到「{query}」", "试试剧名或更短的关键词");
                StatusText.ToolTip = null;

                if (failed.Count == 0)
                {
                    SetStatus("0 个结果");
                }
                else
                {
                    var names = string.Join("、", failed.Select(f => f.SourceName));
                    SetStatus($"0 个结果 · {failed.Count} 个源没响应（{names}）");
                    StatusText.ToolTip = string.Join("\n",
                        failed.Select(f => $"{f.SourceName}：{f.Error}"));
                }
                return;
            }

            ResultGrid.ItemsSource = cards;
            EmptyState.Visibility = Visibility.Collapsed;
            ResultScroll.Visibility = Visibility.Visible;
            RefreshHistory();

            if (failed.Count == 0)
            {
                SetStatus($"{cards.Count} 个结果");
                StatusText.ToolTip = null;
            }
            else
            {
                // 某个源挂了不影响其它源，但要让用户知道结果不全。
                var names = string.Join("、", failed.Select(f => f.SourceName));
                SetStatus($"{cards.Count} 个结果 · {failed.Count} 个源没响应（{names}）");
                StatusText.ToolTip = string.Join("\n",
                    failed.Select(f => $"{f.SourceName}：{f.Error}"));
            }

            await Task.WhenAll(cards.Select(c => c.ApplyPosterAsync(c.PosterPath)));
        }
        catch (Exception ex)
        {
            if (version == _version)
            {
                SetStatus("搜索失败：" + ex.Message);
            }
        }
    }

    /// <summary>跨源搜索，交给核心（去重、选主源、失败源都已在核心里做完）。</summary>
    private async Task<(List<SearchCard> Cards, List<SourceFailureDto> Failed, string? Error)>
        SearchMediaAsync(string query)
    {
        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return (new List<SearchCard>(), new List<SourceFailureDto>(), "还没有连接媒体源");
        }

        var result = await Task.Run(() => core.Search(query)).ConfigureAwait(true);
        if (!result.Ok || result.Data is null)
        {
            // 整次搜索失败（不是单个源挂了）：错误要显示出来，不能装作「0 个结果」。
            return (new List<SearchCard>(), new List<SourceFailureDto>(),
                result.Error ?? "共享核心没有返回结果");
        }

        var showResolution = AppServices.Instance.Settings.ShowResolution;
        var failed = result.Data.Failed ?? new List<SourceFailureDto>();

        var cards = result.Data.Items
            .Select(item =>
            {
                var title = item.Title;
                var sources = item.Sources ?? new List<ItemSourceDto>();

                var card = new SearchCard
                {
                    Id = item.Id,
                    Kind = item.Kind,
                    Title = MediaText.Clean(title),
                    Sub = MediaText.Describe(item),
                    Badge = showResolution && !string.IsNullOrEmpty(item.Resolution)
                        ? item.Resolution!
                        : "",
                    PosterPath = item.PosterPath,
                    Initial = Palette.InitialOf(title),
                    BadgeVisibility = showResolution && !string.IsNullOrEmpty(item.Resolution)
                        ? Visibility.Visible
                        : Visibility.Collapsed,
                    Sources = sources,
                };
                card.UseGradient(item.Id + title);
                return card;
            })
            .Take(120)
            .ToList();

        return (cards, failed, null);
    }

    private void ShowEmpty(string title, string hint)
    {
        EmptyTitle.Text = title;
        EmptyHint.Text = hint;
        EmptyState.Visibility = Visibility.Visible;
        ResultScroll.Visibility = Visibility.Collapsed;
        ResultGrid.ItemsSource = null;
        RefreshHistory();
    }

    /// <summary>
    /// 搜索结果一律进详情：单集 / 电影也在详情页里播，
    /// 只有「继续观看」这类带进度的地方才直接续播。
    /// </summary>
    private void OnCardClick(object sender, System.Windows.Input.MouseButtonEventArgs e)
    {
        if (sender is not FrameworkElement { DataContext: SearchCard card } ||
            string.IsNullOrEmpty(card.Id))
        {
            return;
        }

        // 多来源不在这里选：进详情页的「资源」里切。
        NavigationService?.Navigate(new SeriesPage(card.Id));
    }

    private sealed class SearchCard : CardVisual
    {
        private List<ItemSourceDto> _sources = new();

        public string Id { get; init; } = "";
        public string Kind { get; init; } = "";
        public string Title { get; init; } = "";
        public string Sub { get; init; } = "";
        public string Badge { get; init; } = "";
        public string Initial { get; init; } = "";
        public string? PosterPath { get; init; }
        public Visibility BadgeVisibility { get; init; } = Visibility.Collapsed;

        /// <summary>同一部片的所有来源；只有聚合搜索会填。</summary>
        public List<ItemSourceDto> Sources
        {
            get => _sources;
            init => _sources = value ?? new List<ItemSourceDto>();
        }

        public string SourcesBadge => $"{Sources.Count} 源";

        public Visibility SourcesVisibility =>
            Sources.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
    }
}
