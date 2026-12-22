using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;
using DvPlayer.Controls;
using DvPlayer.Services;
using static DvPlayer.Views.CloudCatalog;

namespace DvPlayer.Views;

/// <summary>
/// 网盘媒体库的标准海报墙：复用应用现有卡片比例与详情页，不把刮削管理动作
/// 混进普通浏览。管理媒体库 / 刮削仍通过右上角入口进入原有工作台。
/// </summary>
internal sealed class CatalogBrowseView : DockPanel
{
    private readonly long _id;
    private readonly Action _back;
    private readonly Action<long> _manage;
    private readonly Action<string> _openDetail;
    private readonly PosterGrid _wall = new() { MinCardWidth = 175 };
    private readonly TextBlock _title = Label("媒体库", 21, "TextBrush", true);
    private readonly TextBlock _status = Faint("正在读取…", 12.5);
    private readonly TextBlock _scanStatus = Faint("", 12.5);
    private readonly IndeterminateBar _scanProgress = new() { Margin = new Thickness(0, 8, 0, 0) };
    private readonly StackPanel _scanPanel = new() { Visibility = Visibility.Collapsed };
    private readonly DispatcherTimer _scanTimer = new() { Interval = TimeSpan.FromMilliseconds(1200) };
    private readonly Button _more;
    private int _version;
    private int _offset;
    private bool _loading;
    private bool _moreAvailable;
    private bool _scanning;
    private bool _scanInitialized;
    private string _scanKey = "";

    public CatalogBrowseView(long id, Action back, Action<long> manage, Action<string> openDetail, string? title = null)
    {
        _id = id;
        if (!string.IsNullOrWhiteSpace(title)) _title.Text = title;
        _back = back;
        _manage = manage;
        _openDetail = openDetail;
        Background = Brushes.Transparent;

        var header = new Grid { Margin = new Thickness(0, 0, 0, 14) };
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var backButton = IconButton("\uE72B", "返回", () => { _back(); return Task.CompletedTask; });
        header.Children.Add(backButton);
        _title.Margin = new Thickness(10, 0, 0, 0);
        _title.VerticalAlignment = VerticalAlignment.Center;
        _title.SetResourceReference(TextBlock.FontFamilyProperty, "DisplayFont");
        Grid.SetColumn(_title, 1);
        header.Children.Add(_title);
        var manageButton = ActionButton("管理媒体库", () => { _manage(_id); return Task.CompletedTask; });
        manageButton.VerticalAlignment = VerticalAlignment.Center;
        Grid.SetColumn(manageButton, 2);
        header.Children.Add(manageButton);
        SetDock(header, Dock.Top);
        Children.Add(header);

        _scanPanel.Children.Add(_scanStatus);
        _scanPanel.Children.Add(_scanProgress);
        var statusArea = new StackPanel { Margin = new Thickness(0, 0, 0, 10) };
        statusArea.Children.Add(_status);
        statusArea.Children.Add(_scanPanel);
        SetDock(statusArea, Dock.Top);
        Children.Add(statusArea);

        _more = ActionButton("加载更多", () => Load(false), true);
        _more.HorizontalAlignment = HorizontalAlignment.Center;
        _more.Margin = new Thickness(0, 12, 0, 24);
        _more.Visibility = Visibility.Collapsed;
        var scroll = new ScrollViewer
        {
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            Content = new StackPanel { Children = { _wall, _more } },
        };
        Children.Add(scroll);

        Loaded += async (_, _) =>
        {
            await Load(true);
            await RefreshScanStatus();
        };
        _scanTimer.Tick += async (_, _) => await RefreshScanStatus();
        Unloaded += (_, _) =>
        {
            _scanTimer.Stop();
            _scanProgress.Active = false;
        };
    }

    private async Task RefreshScanStatus()
    {
        try
        {
            var info = await Call(new { op = "status", id = _id });
            if (!IsLoaded) return;
            var running = info.GetProperty("running").GetBoolean();
            var message = info.Text("message");
            var files = info.GetProperty("files").GetInt32();
            var scraped = info.TryGetProperty("scraped", out var sv) && sv.ValueKind == JsonValueKind.Number ? sv.GetInt64() : 0;

            var first = !_scanInitialized;
            var key = running + "|" + message + "|" + files + "|" + scraped;
            var changed = !first && key != _scanKey;
            var stopped = !first && _scanning && !running;
            _scanInitialized = true;
            _scanKey = key;
            _scanning = running;

            if (running)
            {
                _status.Visibility = Visibility.Collapsed;
                _scanPanel.Visibility = Visibility.Visible;
                _scanStatus.Text = ScanText(true, message, files, scraped);
                _scanProgress.Active = true;
                if (!_scanTimer.IsEnabled) _scanTimer.Start();
            }
            else
            {
                _scanProgress.Active = false;
                _scanPanel.Visibility = Visibility.Collapsed;
                _status.Visibility = Visibility.Visible;
                _scanTimer.Stop();
            }

            if (changed || stopped)
            {
                await Load(true);
                if (stopped && _wall.Items.Count == 0 && !string.IsNullOrWhiteSpace(message) && message != "扫描完成")
                {
                    _status.Text = message;
                }
            }
        }
        catch
        {
            _scanTimer.Stop();
            _scanProgress.Active = false;
            _scanPanel.Visibility = Visibility.Collapsed;
            _status.Visibility = Visibility.Visible;
        }
    }

    private async Task Load(bool reset)
    {
        if (!reset && (_loading || !_moreAvailable)) return;
        var version = ++_version;
        _loading = true;
        if (reset)
        {
            _offset = 0;
            _more.Visibility = Visibility.Collapsed;
            if (_wall.Items.Count == 0) RenderSkeleton();
        }
        try
        {
            var core = AppServices.Instance.Core;
            if (core is null) { _status.Text = "核心未连接"; return; }
            const int limit = 60;
            var result = await Task.Run(() => core.Discover(
                "",
                Array.Empty<string>(),
                new[] { "catalog:" + _id },
                reset ? 0 : _offset,
                limit));
            if (version != _version) return;
            if (!result.Ok || result.Data is null)
            {
                _status.Text = result.Error ?? "媒体库读取失败";
                return;
            }
            if (reset) _wall.Items.Clear();
            foreach (var item in result.Data.Items) _wall.Items.Add(BuildCard(item));
            _offset += result.Data.Items.Count;
            _moreAvailable = result.Data.More;
            _status.Text = result.Data.Errors.Count > 0
                ? string.Join(" · ", result.Data.Errors)
                : result.Data.Items.Count == 0 && _wall.Items.Count == 0
                    ? "这个库里还没有作品"
                    : $"{_wall.Items.Count} 个作品";
            _more.Visibility = _moreAvailable ? Visibility.Visible : Visibility.Collapsed;
        }
        catch (Exception ex)
        {
            if (version == _version) _status.Text = "媒体库读取失败：" + ex.Message;
        }
        finally
        {
            if (version == _version) _loading = false;
        }
    }

    private static Binding GridBinding(string path) => new(path)
    {
        RelativeSource = new RelativeSource(RelativeSourceMode.FindAncestor, typeof(PosterGrid), 1),
    };

    private void RenderSkeleton()
    {
        _wall.Items.Clear();
        for (var i = 0; i < 8; i++)
        {
            var panel = new StackPanel { Margin = new Thickness(0, 0, 0, 22) };
            panel.SetBinding(FrameworkElement.WidthProperty, GridBinding("CardSlot"));
            var cover = new Border { CornerRadius = new CornerRadius(12) };
            cover.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
            cover.SetBinding(FrameworkElement.WidthProperty, GridBinding("CardWidth"));
            cover.SetBinding(FrameworkElement.HeightProperty, GridBinding("CardHeight"));
            panel.Children.Add(cover);
            var line = new Border { Height = 12, Margin = new Thickness(1, 9, 0, 0), CornerRadius = new CornerRadius(6), HorizontalAlignment = HorizontalAlignment.Left };
            line.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
            line.SetBinding(FrameworkElement.WidthProperty, GridBinding("CardWidth"));
            panel.Children.Add(line);
            _wall.Items.Add(panel);
        }
    }

    private FrameworkElement BuildCard(MediaItemDto item)
    {
        var title = MediaText.Clean(item.Title);
        var resolution = DisplayResolution.Readable(item.Resolution);
        var showBadge = AppServices.Instance.Settings.ShowResolution &&
                        !string.IsNullOrWhiteSpace(resolution);
        var card = new CatalogPosterCard
        {
            Id = item.Id,
            Title = string.IsNullOrWhiteSpace(title) ? "未命名" : title,
            Sub = MediaText.Describe(item),
            Initial = Palette.InitialOf(item.Title),
            Badge = showBadge ? resolution! : "",
            BadgeVisibility = showBadge ? Visibility.Visible : Visibility.Collapsed,
            WatchedVisibility = item.IsWatched == true ? Visibility.Visible : Visibility.Collapsed,
            PosterPath = item.PosterPath,
        };
        card.UseGradient(item.Id + item.Title);
        var panel = new StackPanel { Tag = card, DataContext = card, Margin = new Thickness(0, 0, 0, 22) };
        panel.SetBinding(FrameworkElement.WidthProperty, GridBinding("CardSlot"));

        var cover = new Border
        {
            CornerRadius = new CornerRadius(12),
            SnapsToDevicePixels = true,
            Tag = card.Id,
            Cursor = Cursors.Hand,
            ToolTip = string.IsNullOrWhiteSpace(item.Overview) ? card.Title : item.Overview,
        };
        cover.SetBinding(FrameworkElement.WidthProperty, GridBinding("CardWidth"));
        cover.SetBinding(FrameworkElement.HeightProperty, GridBinding("CardHeight"));
        cover.SetBinding(Border.BackgroundProperty, new Binding(nameof(CardVisual.Background)));
        cover.MouseLeftButtonUp += (_, _) => _openDetail(card.Id);

        var layers = new Grid();
        cover.Child = layers;
        var placeholder = new TextBlock
        {
            Text = card.Initial, FontSize = 38, FontWeight = FontWeights.SemiBold,
            Foreground = new SolidColorBrush(Color.FromArgb(0x2A, 0xFF, 0xFF, 0xFF)),
            HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center,
            IsHitTestVisible = false,
        };
        placeholder.SetBinding(UIElement.VisibilityProperty, new Binding(nameof(CardVisual.PlaceholderVisibility)));
        layers.Children.Add(placeholder);
        var badgeBorder = new Border
        {
            VerticalAlignment = VerticalAlignment.Top, HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(8), Background = new SolidColorBrush(Color.FromArgb(0x59, 0, 0, 0)),
            CornerRadius = new CornerRadius(6), Padding = new Thickness(6, 2, 6, 2),
        };
        badgeBorder.SetBinding(UIElement.VisibilityProperty, new Binding(nameof(CatalogPosterCard.BadgeVisibility)));
        badgeBorder.Child = new TextBlock
        {
            Text = card.Badge, FontSize = 11.5,
            Foreground = new SolidColorBrush(Color.FromArgb(0xCC, 0xFF, 0xFF, 0xFF)),
        };
        layers.Children.Add(badgeBorder);
        var watchedBorder = new Border
        {
            HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Top,
            Margin = new Thickness(6), Padding = new Thickness(6, 3, 6, 3),
            CornerRadius = new CornerRadius(6),
            Background = new SolidColorBrush(Color.FromArgb(0xA8, 0, 0, 0)),
        };
        watchedBorder.SetBinding(UIElement.VisibilityProperty, new Binding(nameof(CatalogPosterCard.WatchedVisibility)));
        var watched = new StackPanel { Orientation = Orientation.Horizontal };
        var tick = new TextBlock
        {
            Text = "\uE73E", FontFamily = (FontFamily)Application.Current.FindResource("IconFont"),
            FontSize = 11, Foreground = new SolidColorBrush(Color.FromRgb(0x4A, 0xDE, 0x80)),
            VerticalAlignment = VerticalAlignment.Center,
        };
        watched.Children.Add(tick);
        watched.Children.Add(new TextBlock
        {
            Text = "已看", FontSize = 10.5, FontWeight = FontWeights.SemiBold,
            Foreground = new SolidColorBrush(Color.FromRgb(0x4A, 0xDE, 0x80)),
            Margin = new Thickness(3, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center,
        });
        watchedBorder.Child = watched;
        layers.Children.Add(watchedBorder);
        panel.Children.Add(cover);

        var titleText = new TextBlock
        {
            Text = card.Title, FontSize = 14, Margin = new Thickness(1, 9, 0, 0),
            TextTrimming = TextTrimming.CharacterEllipsis,
            ToolTip = card.Title,
        };
        titleText.SetResourceReference(TextBlock.ForegroundProperty, "TextBrush");
        titleText.SetBinding(FrameworkElement.WidthProperty, GridBinding("CardWidth"));
        panel.Children.Add(titleText);
        var subText = new TextBlock
        {
            Text = card.Sub, FontSize = 12.5, Margin = new Thickness(1, 2, 0, 0),
            TextTrimming = TextTrimming.CharacterEllipsis,
        };
        subText.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
        subText.SetBinding(FrameworkElement.WidthProperty, GridBinding("CardWidth"));
        panel.Children.Add(subText);
        System.Windows.Automation.AutomationProperties.SetName(cover, card.Title);

        if (!string.IsNullOrWhiteSpace(card.PosterPath))
            _ = card.ApplyPosterAsync(card.PosterPath);
        return panel;
    }

    private sealed class CatalogPosterCard : CardVisual
    {
        public string Id { get; init; } = "";
        public string Title { get; init; } = "";
        public string Sub { get; init; } = "";
        public string Initial { get; init; } = "";
        public string Badge { get; init; } = "";
        public string? PosterPath { get; init; }
        public Visibility BadgeVisibility { get; init; } = Visibility.Collapsed;
        public Visibility WatchedVisibility { get; init; } = Visibility.Collapsed;
    }
}
