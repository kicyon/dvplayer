using System.IO;
using System.Text.Json;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using DvPlayer.Controls;
using DvPlayer.Dialogs;
using DvPlayer.Services;
using static DvPlayer.Views.CloudCatalog;

namespace DvPlayer.Views;

internal sealed class CloudLibraryView : DockPanel
{
    private const double CardWidth = 160;
    private const double PosterHeight = 240;
    private const double EpisodeCardWidth = 220;
    private const double EpisodeHeight = 124;
    private const int Limit = 60;
    private static readonly string[] Modes = ["auto", "movie", "tv", "anime", "home"];
    private static readonly (string Key, string Label)[] TypeOptions =
    [
        ("all", "全部类型"), ("movie", "电影"), ("tv", "剧集"), ("home", "家庭视频"), ("unknown", "未识别"),
    ];

    private static ComboBox ModePicker(bool inherit = false)
    {
        var labels = new[] { "自动识别", "电影", "电视剧", "动漫", "家庭视频（不联网）" };
        var picker = new ComboBox
        {
            ItemsSource = inherit ? labels.Prepend("继承上级").ToArray() : labels,
            SelectedIndex = 0, Padding = new Thickness(8), MinWidth = 130,
        };
        picker.SetResourceReference(StyleProperty, "Select");
        return picker;
    }

    private static void AddDisclosure(Panel owner, string title, Panel content)
    {
        content.Visibility = Visibility.Collapsed;
        var chevron = Symbol(ChevronRightGlyph, 10);
        chevron.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        var row = new StackPanel { Orientation = Orientation.Horizontal };
        row.Children.Add(chevron);
        var text = Label(title, 13.5);
        text.Margin = new Thickness(8, 0, 0, 0);
        row.Children.Add(text);
        Button? toggle = null;
        toggle = DriveButton(row, () =>
        {
            var show = content.Visibility != Visibility.Visible;
            content.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
            chevron.Text = show ? "\uE70E" : ChevronRightGlyph;
            return Task.CompletedTask;
        });
        toggle.HorizontalAlignment = HorizontalAlignment.Left;
        toggle.Padding = new Thickness(6, 4, 6, 4);
        toggle.ToolTip = title;
        AutomationProperties.SetName(toggle, title);
        owner.Children.Add(toggle);
        owner.Children.Add(content);
    }

    internal static Task Create(FrameworkElement owner, JsonElement root, Action<long> open, JsonElement[]? selectedRoots = null, bool scrape = false, string? shotPath = null)
    {
        var panel = new StackPanel();
        var dialog = Dialog(owner, "创建媒体库", panel, 640);
        if (scrape)
        {
            var note = Muted("先建立本地索引，再刮削海报。不修改网盘文件。", 13);
            note.TextWrapping = TextWrapping.Wrap;
            note.TextTrimming = TextTrimming.None;
            note.Margin = new Thickness(0, 0, 0, 8);
            panel.Children.Add(note);
        }
        var name = new TextBox { Text = root.Text("name") };
        name.SetResourceReference(StyleProperty, "Input");
        var mode = ModePicker();
        var online = Check("联网刮削（将片名、年份或作品 ID 发送到 TMDB）", scrape || ScrapePreferencesDialog.AutoNew);
        online.Margin = new Thickness(0, 12, 0, 0);
        mode.SelectionChanged += (_, _) =>
        {
            online.IsEnabled = mode.SelectedIndex != 4;
            if (!online.IsEnabled) online.IsChecked = false;
        };
        void Field(string caption, FrameworkElement control)
        {
            var label = Label(caption, 12.5, "MutedBrush");
            label.Margin = new Thickness(0, 14, 0, 6);
            panel.Children.Add(label);
            panel.Children.Add(control);
        }
        Field("媒体库名称", name);
        Field("内容类型", mode);
        var rootsLabel = Label("来源目录", 12.5, "MutedBrush");
        rootsLabel.Margin = new Thickness(0, 14, 0, 6);
        panel.Children.Add(rootsLabel);
        var roots = selectedRoots?.ToList() ?? [root];
        var sources = new StackPanel();
        panel.Children.Add(sources);
        void RenderSources()
        {
            sources.Children.Clear();
            foreach (var source in roots)
            {
                var row = new Grid { Margin = new Thickness(0, 0, 0, 4) };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                var account = AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == source.Text("source"));
                var icon = Symbol(FolderGlyph, 14);
                icon.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
                var label = Label(source.Text("itemId") == source.Text("source") + ":root"
                    ? $"{account?.Name} / 根目录" : $"{account?.Name} / {source.Text("name")}", 13);
                label.Margin = new Thickness(8, 0, 0, 0);
                var left = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
                left.Children.Add(icon);
                left.Children.Add(label);
                row.Children.Add(left);
                if (!Same(root, source))
                {
                    var remove = ActionButton("移除", () => { roots.Remove(source); RenderSources(); return Task.CompletedTask; });
                    remove.Padding = new Thickness(10, 4, 10, 4);
                    remove.FontSize = 12.5;
                    Grid.SetColumn(remove, 1);
                    row.Children.Add(remove);
                }
                sources.Children.Add(row);
            }
        }
        RenderSources();
        var add = ActionButton("添加其他目录", () =>
        {
            PickDirectory(dialog, n =>
            {
                if (!roots.Any(r => Same(n, r))) roots.Add(n);
                RenderSources();
            });
            return Task.CompletedTask;
        });
        add.Padding = new Thickness(12, 6, 12, 6);
        add.HorizontalAlignment = HorizontalAlignment.Left;
        add.Margin = new Thickness(0, 4, 0, 0);
        panel.Children.Add(add);
        panel.Children.Add(online);
        var advanced = new StackPanel();
        var recursive = Check("包含子目录", true);
        recursive.Margin = new Thickness(0, 8, 0, 8);
        var split = Check("按选中的一级子目录分别建库");
        split.Margin = new Thickness(0, 0, 0, 8);
        advanced.Children.Add(recursive);
        advanced.Children.Add(split);
        var rulesPanel = new StackPanel();
        var rules = new List<(JsonElement Node, CheckBox Include, ComboBox Mode, CheckBox Private)>();
        long? cursor = 0;
        Button? load = null;
        load = ActionButton("选择子目录 / 设置识别规则", async () =>
        {
            if (cursor == null) return;
            var page = await Call(new { op = "page", node = root, cursor, limit = 100, sort = "name" });
            foreach (var n in page.Rows("nodes").Where(n => n.Text("kind") == "folder"))
            {
                var row = new Grid { Margin = new Thickness(0, 4, 0, 4) };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
                var enabled = Check(n.Text("name"), true);
                enabled.ToolTip = n.Text("name");
                enabled.VerticalAlignment = VerticalAlignment.Center;
                var picker = ModePicker(true);
                var local = Check("不联网");
                local.VerticalAlignment = VerticalAlignment.Center;
                local.Margin = new Thickness(10, 0, 0, 0);
                rules.Add((n, enabled, picker, local));
                Grid.SetColumn(local, 2);
                row.Children.Add(local);
                picker.Margin = new Thickness(10, 0, 0, 0);
                Grid.SetColumn(picker, 1);
                row.Children.Add(picker);
                row.Children.Add(enabled);
                rulesPanel.Children.Add(row);
            }
            var next = page.GetProperty("next");
            cursor = next.ValueKind == JsonValueKind.Null ? null : next.GetInt64();
            if (cursor == null && rules.Count == 0)
            {
                var empty = Faint("此目录下没有子文件夹", 12);
                empty.Margin = new Thickness(0, 6, 0, 0);
                rulesPanel.Children.Add(empty);
            }
            if (cursor == null) load!.Visibility = Visibility.Collapsed;
            else load!.Content = "继续读取子目录";
        });
        split.Checked += (_, _) => { add.IsEnabled = false; name.IsEnabled = false; };
        split.Unchecked += (_, _) => { add.IsEnabled = true; name.IsEnabled = true; };
        var ruleNote = Faint("取消勾选可排除目录。拆库时仅为勾选项建库。", 12);
        ruleNote.TextWrapping = TextWrapping.Wrap;
        ruleNote.TextTrimming = TextTrimming.None;
        ruleNote.Margin = new Thickness(0, 8, 0, 4);
        advanced.Children.Add(ruleNote);
        advanced.Children.Add(rulesPanel);
        advanced.Children.Add(load);
        var disclosure = new StackPanel { Margin = new Thickness(0, 8, 0, 0) };
        AddDisclosure(disclosure, "高级选项", advanced);
        panel.Children.Add(disclosure);
        var buttons = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 18, 0, 0) };
        var cancel = ActionButton("取消", () => { dialog.Close(); return Task.CompletedTask; });
        cancel.Margin = new Thickness(0, 0, 8, 0);
        buttons.Children.Add(cancel);
        long first = 0;
        buttons.Children.Add(ActionButton("创建并扫描", async () =>
        {
            var separate = split.IsChecked == true;
            if (separate && (roots.Count != 1 || !rules.Any(r => r.Include.IsChecked == true)))
                throw new InvalidOperationException("拆库时请保留一个来源目录，并读取、勾选要建库的子目录。");
            var selected = Modes[mode.SelectedIndex];
            var allow = online.IsChecked == true;
            var overrides = rules.Select(r => new { node = r.Node, excluded = r.Include.IsChecked != true,
                mode = r.Mode.SelectedIndex <= 0 ? selected : Modes[r.Mode.SelectedIndex - 1], online = r.Private.IsChecked != true, @private = r.Private.IsChecked == true,
                recursive = separate ? recursive.IsChecked == true : true }).ToList();
            if (!separate) overrides.AddRange(roots.Select(n => new { node = n, excluded = false, mode = selected, online = true, @private = false, recursive = recursive.IsChecked == true }));
            var groups = separate ? overrides.Where(r => !r.excluded).Select(r => new[] { r.node }) : new[] { roots.ToArray() };
            foreach (var group in groups)
            {
                var result = await Call(new { op = "create", name = separate ? group[0].Text("name") : name.Text.Trim(), mode = selected,
                    roots = group, online = allow, rules = separate ? overrides.Where(r => Same(r.node, group[0])).ToArray() : overrides.ToArray() });
                if (first == 0) first = result.Id();
                await Call(new { op = "scan", id = result.Id(), initial = true });
            }
            dialog.DialogResult = true;
        }, true));
        panel.Children.Add(buttons);
        if (shotPath != null)
        {
            dialog.Loaded += async (_, _) =>
            {
                await Task.Delay(600);
                if (dialog.Content is FrameworkElement content) UiCapture.Save(content, shotPath);
                dialog.Close();
            };
        }
        if (dialog.ShowDialog() == true) open(first);
        return Task.CompletedTask;
    }

    internal static async Task<bool> Scrape(FrameworkElement owner, long id, JsonElement? node = null, string? shotPath = null)
    {
        var config = await Call(new { op = "preferences", id });
        if (!owner.IsLoaded) return false;
        if (config.GetProperty("home").GetBoolean()) throw new InvalidOperationException("家庭视频不参与整库联网刮削。");
        var panel = new StackPanel();
        var dialog = Dialog(owner, node == null ? "刮削媒体库" : "刮削目录", panel, 620);
        var heading = Label(node == null ? "整个媒体库" : node.Value.Text("name"), 19, "TextBrush", true);
        heading.Margin = new Thickness(0, 0, 0, 6);
        panel.Children.Add(heading);
        var note = Muted("仅处理已索引的视频，不重新扫描目录。联网时会向 TMDB 发送片名、年份或作品 ID；按偏好读取网盘 NFO 和海报，不读取视频。", 13);
        note.TextWrapping = TextWrapping.Wrap;
        note.TextTrimming = TextTrimming.None;
        note.Margin = new Thickness(0, 0, 0, 14);
        panel.Children.Add(note);
        foreach (var (mode, text, description) in new[]
        {
            ("missing", "补充缺失的资料和海报", "只处理还没有资料或海报的作品"),
            ("retry", "仅重试失败项", "重新尝试上次刮削失败的项目"),
            ("update", "更新全部资料", "重新获取所有作品的资料和海报"),
            ("posters", "仅刷新海报", "只更新海报，不修改文字资料"),
            ("force", "强制重新识别并刮削", "重新匹配未锁定作品；保留锁定的匹配和海报"),
        })
        {
            var content = new StackPanel();
            content.Children.Add(Label(text, 14, "TextBrush", true));
            var detail = Muted(description, 12.5);
            detail.Margin = new Thickness(0, 3, 0, 0);
            content.Children.Add(detail);
            var choice = CardButton(content, async () =>
            {
                if (mode == "force" && !ConfirmDialog.Ask(dialog, "强制刮削", "将重新匹配未锁定的作品，保留锁定的匹配和海报。继续吗？", "继续")) return;
                await Call(new { op = "scrape", id, node, mode });
                dialog.DialogResult = true;
            });
            choice.Padding = new Thickness(14, 10, 14, 10);
            choice.Margin = new Thickness(0, 0, 0, 8);
            panel.Children.Add(choice);
        }
        var footer = new Grid { Margin = new Thickness(0, 8, 0, 0) };
        footer.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        footer.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var settings = ActionButton("刮削设置", async () => { await ScrapePreferencesDialog.EditLibrary(dialog, id); });
        settings.Padding = new Thickness(12, 6, 12, 6);
        settings.HorizontalAlignment = HorizontalAlignment.Left;
        footer.Children.Add(settings);
        var cancel = ActionButton("取消", () => { dialog.Close(); return Task.CompletedTask; });
        cancel.Padding = new Thickness(14, 6, 14, 6);
        Grid.SetColumn(cancel, 1);
        footer.Children.Add(cancel);
        panel.Children.Add(footer);
        if (shotPath != null)
        {
            dialog.Loaded += async (_, _) =>
            {
                await Task.Delay(600);
                if (dialog.Content is FrameworkElement content) UiCapture.Save(content, shotPath);
                dialog.Close();
            };
        }
        return dialog.ShowDialog() == true;
    }

    internal Task OpenScrapeForShotAsync(string path) => Scrape(this, _id, null, path);

    internal static void PickDirectory(Window owner, Action<JsonElement> choose, string? onlySource = null)
    {
        var panel = new StackPanel();
        var dialog = Dialog(owner, "选择来源目录", panel, 600);
        var stack = new List<JsonElement>();
        var entries = new StackPanel();
        var path = Label("", 13, "MutedBrush");
        path.TextWrapping = TextWrapping.Wrap;
        path.TextTrimming = TextTrimming.None;
        path.Margin = new Thickness(0, 0, 0, 10);
        var error = Label("", 12.5, "DangerBrush");
        error.TextWrapping = TextWrapping.Wrap;
        error.TextTrimming = TextTrimming.None;
        error.Margin = new Thickness(0, 6, 0, 0);
        int generation = 0;
        Button? select = null;
        async Task Show(long cursor = 0)
        {
            var token = ++generation;
            if (cursor == 0) entries.Children.Clear();
            path.Text = stack.Count == 0 ? "选择要浏览的网盘账号" : string.Join(" / ", stack.Select(n => n.Text("name")));
            if (select != null) select.IsEnabled = stack.Count > 0;
            error.Text = "";
            if (stack.Count == 0)
            {
                foreach (var s in AppServices.Instance.Settings.Sources.Where(s =>
                    (s.Kind is "p115" or "quark") && (onlySource is null || s.Id == onlySource)))
                {
                    var content = new StackPanel { Orientation = Orientation.Horizontal };
                    var icon = Symbol(FolderGlyph, 14);
                    icon.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
                    content.Children.Add(icon);
                    var label = Label(s.Name, 13.5);
                    label.Margin = new Thickness(8, 0, 0, 0);
                    content.Children.Add(label);
                    var button = DriveButton(content, () => { stack.Add(Root(s)); return Show(); });
                    button.HorizontalAlignment = HorizontalAlignment.Stretch;
                    button.Padding = new Thickness(10, 6, 10, 6);
                    entries.Children.Add(button);
                }
                return;
            }
            try
            {
                var page = await Call(new { op = "page", node = stack[^1], cursor, limit = 100, sort = "name" });
                if (generation != token) return;
                if (cursor > 0 && entries.Children.Count > 0) entries.Children.RemoveAt(entries.Children.Count - 1);
                foreach (var n in page.Rows("nodes").Where(n => n.Text("kind") == "folder"))
                {
                    var content = new StackPanel { Orientation = Orientation.Horizontal };
                    var icon = Symbol(FolderGlyph, 14);
                    icon.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
                    content.Children.Add(icon);
                    var label = Label(n.Text("name"), 13.5);
                    label.Margin = new Thickness(8, 0, 0, 0);
                    label.ToolTip = n.Text("name");
                    content.Children.Add(label);
                    var button = DriveButton(content, () => { stack.Add(n); return Show(); });
                    button.HorizontalAlignment = HorizontalAlignment.Stretch;
                    button.Padding = new Thickness(10, 6, 10, 6);
                    entries.Children.Add(button);
                }
                var next = page.GetProperty("next");
                if (next.ValueKind == JsonValueKind.Number)
                {
                    var more = ActionButton("加载下一页", () => Show(next.GetInt64()));
                    more.HorizontalAlignment = HorizontalAlignment.Left;
                    more.Padding = new Thickness(10, 4, 10, 4);
                    more.FontSize = 12.5;
                    entries.Children.Add(more);
                }
                else if (entries.Children.Count == 0)
                {
                    var empty = Faint("此目录下没有子文件夹", 12);
                    empty.Margin = new Thickness(2, 8, 0, 0);
                    entries.Children.Add(empty);
                }
            }
            catch (Exception ex)
            {
                if (generation == token) error.Text = ex.Message;
            }
        }
        panel.Children.Add(path);
        var listScroll = new ScrollViewer { Content = entries, MaxHeight = 320, VerticalScrollBarVisibility = ScrollBarVisibility.Auto, HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled };
        panel.Children.Add(listScroll);
        panel.Children.Add(error);
        var tools = new Grid { Margin = new Thickness(0, 14, 0, 0) };
        tools.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        tools.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        tools.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var up = ActionButton("上一级", () => { if (stack.Count > 0) stack.RemoveAt(stack.Count - 1); return Show(); });
        up.HorizontalAlignment = HorizontalAlignment.Left;
        up.Padding = new Thickness(12, 6, 12, 6);
        tools.Children.Add(up);
        var cancel = ActionButton("取消", () => { dialog.Close(); return Task.CompletedTask; });
        cancel.Padding = new Thickness(12, 6, 12, 6);
        cancel.Margin = new Thickness(0, 0, 8, 0);
        Grid.SetColumn(cancel, 1);
        tools.Children.Add(cancel);
        select = ActionButton("选择此目录", () => { if (stack.Count > 0) { choose(stack[^1]); dialog.Close(); } return Task.CompletedTask; }, true);
        select.Padding = new Thickness(14, 6, 14, 6);
        select.IsEnabled = false;
        Grid.SetColumn(select, 2);
        tools.Children.Add(select);
        panel.Children.Add(tools);
        _ = Show();
        dialog.ShowDialog();
    }

    private readonly long _id;
    private readonly Action _back;
    private readonly Action<JsonElement> _browse;
    private readonly TextBlock _title = Label("自建媒体库", 25, "TextBrush", true);
    private readonly TextBlock _subtitle = Muted("", 13);
    private readonly StackPanel _header = new();
    private readonly TextBlock _scanIcon = Symbol("", 13);
    private readonly TextBlock _scanStatus = Muted("", 12.5);
    private readonly IndeterminateBar _scanProgress = new() { Margin = new Thickness(0, 8, 0, 0) };
    private readonly Button _cancel;
    private readonly Button _rootsButton;
    private readonly Border _rootsBox;
    private readonly TextBlock _rootsLabel = Muted("来源目录", 12.5);
    private readonly TextBlock _rootsChevron = Symbol(ChevronDownGlyph, 8);
    private readonly StackPanel _rootsPanel = new();
    private readonly CatalogSearch _search = new("搜索本媒体库", 220);
    private readonly WrapPanel _posters = new();
    private readonly WrapPanel _tabs = new();
    private readonly Dictionary<string, TextBlock> _tabCounts = new();
    private readonly Dictionary<string, RadioButton> _tabButtons = new();
    private readonly Grid _filterBar = new() { Margin = new Thickness(0, 12, 0, 10) };
    private readonly StackPanel _seriesBar = new() { Orientation = Orientation.Horizontal, Margin = new Thickness(0, 12, 0, 10), Visibility = Visibility.Collapsed };
    private readonly TextBlock _seriesTitle = Label("", 15, "TextBrush", true);
    private readonly ScrollViewer _scroll = new()
    {
        VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
        HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
    };
    private readonly TextBlock _page = Muted("", 12.5);
    private readonly Button _next;
    private readonly Button _previous;
    private readonly Button _typeButton;
    private readonly TextBlock _typeLabel = Muted("全部类型", 12.5);
    private readonly DispatcherTimer _timer = new() { Interval = TimeSpan.FromSeconds(1) };
    private readonly DispatcherTimer _searchTimer = new() { Interval = TimeSpan.FromMilliseconds(320) };
    private int _offset, _version, _libraryOffset;
    private double _libraryScroll;
    private string _statusFilter = "all";
    private string _type = "all";
    private string? _series;
    private JsonElement[] _roots = [];
    private bool _busy, _loaded, _suppressSearch, _resettingFilters, _wasRunning, _more;
    private bool _catalogDirty;
    private long _lastScraped = -1;
    private readonly HashSet<long> _pulled = [];
    private readonly List<long> _stubs = [];
    private JsonElement[] _rows = [];

    internal async Task SetFilterForShotAsync(string status, string type, string? search)
    {
        _statusFilter = status;
        _type = type;
        UpdateTypeLabel();
        _resettingFilters = true;
        foreach (var pair in _tabButtons) pair.Value.IsChecked = pair.Key == status;
        _resettingFilters = false;
        _suppressSearch = true;
        if (search == null) _search.Clear(); else _search.Input.Text = search;
        _suppressSearch = false;
        await LoadPage(0, true);
        await Task.Delay(900);
    }

    internal async Task OpenMatchForShotAsync(bool postersOnly, string path, bool search, string? query)
    {
        if (_rows.Length == 0) return;
        var row = _rows.FirstOrDefault(r => postersOnly
            ? !string.IsNullOrWhiteSpace(r.GetProperty("matchedId").ToString())
            : true);
        if (row.ValueKind == JsonValueKind.Undefined) row = _rows[0];
        await CloudMatchDialog.Show(this, _id, row, postersOnly, path, search, query);
        await Task.Delay(300);
    }

    public CloudLibraryView(long id, Action back, Action<JsonElement> browse)
    {
        _id = id;
        _back = back;
        _browse = browse;
        _title.SetResourceReference(TextBlock.FontFamilyProperty, "DisplayFont");
        _title.Margin = new Thickness(0);
        _rootsChevron.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        _rootsLabel.Margin = new Thickness(6, 0, 4, 0);
        _scanIcon.Visibility = Visibility.Collapsed;
        _scanStatus.Margin = new Thickness(0);

        // ── 顶部：返回 + 标题/统计 + 主要操作/更多 ───────────────────────
        var topRow = new Grid();
        topRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        topRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var heading = new StackPanel { Orientation = Orientation.Horizontal };
        var backButton = IconButton("\uE72B", "返回", async () =>
        {
            if (_series != null) { await ExitSeries(); return; }
            _back();
        });
        backButton.Margin = new Thickness(0, 0, 8, 0);
        backButton.VerticalAlignment = VerticalAlignment.Top;
        heading.Children.Add(backButton);
        var titles = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
        titles.Children.Add(_title);
        _subtitle.Margin = new Thickness(0, 4, 0, 0);
        titles.Children.Add(_subtitle);
        heading.Children.Add(titles);
        topRow.Children.Add(heading);

        var toolbar = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Top };
        var scrape = ActionButton("刮削", async () => { if (await Scrape(this, _id)) await Update(true); }, true);
        scrape.Padding = new Thickness(18, 8, 18, 8);
        scrape.Margin = new Thickness(0, 0, 6, 0);
        scrape.ToolTip = "选择刮削方式";
        toolbar.Children.Add(scrape);
        var refresh = IconButton("\uE72C", "重新扫描", async () => { await Call(new { op = "scan", id = _id }); await Update(true); });
        refresh.Margin = new Thickness(0, 0, 2, 0);
        toolbar.Children.Add(refresh);
        Button more = null!;
        more = IconButton(MoreGlyph, "更多操作", () => { OpenMoreMenu(more); return Task.CompletedTask; });
        toolbar.Children.Add(more);
        Grid.SetColumn(toolbar, 1);
        topRow.Children.Add(toolbar);
        _header.Children.Add(topRow);

        // ── 第二行：来源目录入口 + 扫描状态 ────────────────────────────
        _rootsBox = new Border { Visibility = Visibility.Collapsed, Margin = new Thickness(0, 8, 0, 0), Padding = new Thickness(12, 8, 12, 8), BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(9), Child = _rootsPanel };
        _rootsBox.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
        _rootsBox.SetResourceReference(Border.BorderBrushProperty, "LineBrush");
        var metaRow = new Grid { Margin = new Thickness(0, 10, 0, 0) };
        metaRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        metaRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var rootsContent = new StackPanel { Orientation = Orientation.Horizontal };
        var folderIcon = Symbol(FolderGlyph, 13);
        folderIcon.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        rootsContent.Children.Add(folderIcon);
        rootsContent.Children.Add(_rootsLabel);
        rootsContent.Children.Add(_rootsChevron);
        _rootsButton = DriveButton(rootsContent, () =>
        {
            var show = _rootsBox.Visibility != Visibility.Visible;
            _rootsBox.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
            _rootsChevron.Text = show ? "\uE70E" : ChevronDownGlyph;
            return Task.CompletedTask;
        });
        _rootsButton.Padding = new Thickness(6, 4, 6, 4);
        _rootsButton.HorizontalAlignment = HorizontalAlignment.Left;
        _rootsButton.ToolTip = "查看来源目录";
        AutomationProperties.SetName(_rootsButton, "来源目录");
        metaRow.Children.Add(_rootsButton);

        var statusRow = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center, HorizontalAlignment = HorizontalAlignment.Right };
        _scanIcon.Margin = new Thickness(0, 0, 5, 0);
        statusRow.Children.Add(_scanIcon);
        statusRow.Children.Add(_scanStatus);
        _cancel = ActionButton("停止", async () => { await Call(new { op = "cancel", id = _id }); await Update(false); });
        _cancel.Padding = new Thickness(9, 4, 9, 4);
        _cancel.FontSize = 12.5;
        _cancel.Margin = new Thickness(8, 0, 0, 0);
        _cancel.SetResourceReference(Control.ForegroundProperty, "DangerBrush");
        _cancel.ToolTip = "停止扫描或刮削";
        _cancel.Visibility = Visibility.Collapsed;
        statusRow.Children.Add(_cancel);
        Grid.SetColumn(statusRow, 1);
        metaRow.Children.Add(statusRow);
        _header.Children.Add(metaRow);
        _header.Children.Add(_scanProgress);

        _header.Children.Add(_rootsBox);

        var line = new Border { Height = 1, Margin = new Thickness(0, 12, 0, 0) };
        line.SetResourceReference(Border.BackgroundProperty, "HairlineBrush");
        _header.Children.Add(line);

        // ── 筛选 / 本库搜索 ──────────────────────────────────────────
        _filterBar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        _filterBar.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var tabGroup = "catalog-status-" + Guid.NewGuid().ToString("N");
        foreach (var (key, label) in new[] { ("all", "全部"), ("unmatched", "待匹配"), ("failed", "失败"), ("noPoster", "缺海报") })
        {
            var row = new StackPanel { Orientation = Orientation.Horizontal };
            row.Children.Add(new TextBlock { Text = label, VerticalAlignment = VerticalAlignment.Center });
            var count = new TextBlock { Text = "", FontSize = 11.5, Opacity = .7, Margin = new Thickness(6, 1, 0, 0), VerticalAlignment = VerticalAlignment.Center };
            row.Children.Add(count);
            var tab = new RadioButton
            {
                Content = row, GroupName = tabGroup, Tag = key,
                IsChecked = key == "all", ToolTip = label,
            };
            tab.SetResourceReference(FrameworkElement.StyleProperty, "CatalogChip");
            AutomationProperties.SetName(tab, label);
            tab.Checked += (_, _) =>
            {
                if (!_loaded || _resettingFilters) return;
                _statusFilter = key;
                _ = LoadPage(0, true);
            };
            _tabs.Children.Add(tab);
            _tabButtons[key] = tab;
            _tabCounts[key] = count;
        }
        var filterLeft = new StackPanel { Orientation = Orientation.Vertical, VerticalAlignment = VerticalAlignment.Center };
        filterLeft.Children.Add(_tabs);
        _filterBar.Children.Add(filterLeft);

        var filterTools = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
        _search.Root.Margin = new Thickness(0, 0, 8, 0);
        _search.Input.KeyDown += async (_, e) =>
        {
            if (e.Key != Key.Enter) return;
            e.Handled = true;
            _searchTimer.Stop();
            await LoadPage(0, true);
        };
        _search.Input.TextChanged += (_, _) =>
        {
            if (!_loaded || _suppressSearch) return;
            _searchTimer.Stop();
            _searchTimer.Start();
        };
        filterTools.Children.Add(_search.Root);

        var typeContent = new StackPanel { Orientation = Orientation.Horizontal };
        var filterIcon = Symbol(FilterGlyph, 13);
        filterIcon.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        typeContent.Children.Add(filterIcon);
        _typeLabel.Margin = new Thickness(6, 0, 4, 0);
        typeContent.Children.Add(_typeLabel);
        var typeChevron = Symbol(ChevronDownGlyph, 8);
        typeChevron.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        typeContent.Children.Add(typeChevron);
        Button typeButton = null!;
        typeButton = DriveButton(typeContent, () => { OpenTypeMenu(typeButton); return Task.CompletedTask; });
        typeButton.Padding = new Thickness(8, 6, 8, 6);
        typeButton.ToolTip = "筛选媒体类型";
        AutomationProperties.SetName(typeButton, "筛选媒体类型");
        _typeButton = typeButton;
        filterTools.Children.Add(_typeButton);
        Grid.SetColumn(filterTools, 1);
        _filterBar.Children.Add(filterTools);
        _header.Children.Add(_filterBar);

        // ── 剧集/版本子视图的返回栏 ─────────────────────────────────
        var seriesBackContent = new StackPanel { Orientation = Orientation.Horizontal };
        var seriesBackChevron = Symbol("\uE76B", 9);
        seriesBackChevron.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        seriesBackContent.Children.Add(seriesBackChevron);
        var seriesBackText = Label("返回媒体库", 13, "MutedBrush");
        seriesBackText.Margin = new Thickness(5, 0, 0, 0);
        seriesBackContent.Children.Add(seriesBackText);
        var seriesBack = DriveButton(seriesBackContent, ExitSeries);
        seriesBack.Padding = new Thickness(6, 4, 8, 4);
        _seriesBar.Children.Add(seriesBack);
        _seriesTitle.Margin = new Thickness(10, 0, 0, 0);
        _seriesBar.Children.Add(_seriesTitle);
        _header.Children.Add(_seriesBar);

        SetDock(_header, Dock.Top);
        Children.Add(_header);

        // ── 底部翻页 ────────────────────────────────────────────────
        var footer = new Grid { Margin = new Thickness(0, 10, 0, 0) };
        footer.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        footer.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        footer.Children.Add(_page);
        var pager = new StackPanel { Orientation = Orientation.Horizontal };
        _previous = ActionButton("上一页", () => LoadPage(Math.Max(0, _offset - Limit), true));
        _previous.Padding = new Thickness(11, 5, 11, 5);
        _previous.FontSize = 12.5;
        _previous.Margin = new Thickness(0, 0, 6, 0);
        _previous.Visibility = Visibility.Collapsed;
        pager.Children.Add(_previous);
        _next = ActionButton("下一页", () => LoadPage(_offset + Limit, true));
        _next.Padding = new Thickness(11, 5, 11, 5);
        _next.FontSize = 12.5;
        _next.Visibility = Visibility.Collapsed;
        pager.Children.Add(_next);
        Grid.SetColumn(pager, 1);
        footer.Children.Add(pager);
        SetDock(footer, Dock.Bottom);
        Children.Add(footer);

        _scroll.Margin = new Thickness(0, 4, 0, 0);
        _scroll.Content = _posters;
        Children.Add(_scroll);

        _timer.Tick += async (_, _) => await Update(false);
        _searchTimer.Tick += async (_, _) => { _searchTimer.Stop(); await LoadPage(0, true); };
        Loaded += async (_, _) =>
        {
            AppServices.Instance.CatalogChanged += OnCatalogChanged;
            try { await Reload(); }
            catch (Exception ex) { SetScanStatus("", ex.Message, "DangerBrush", "\uE783"); }
        };
        Unloaded += (_, _) =>
        {
            AppServices.Instance.CatalogChanged -= OnCatalogChanged;
            _timer.Stop(); _searchTimer.Stop(); _scanProgress.Active = false; _loaded = false;
        };
    }

    private bool Confirm(string prompt, string confirmText = "确定") => ConfirmDialog.Ask(Window.GetWindow(this), "媒体库", prompt, confirmText);

    private void OpenMoreMenu(FrameworkElement anchor)
    {
        var menu = Menu();
        MenuCommand(menu, "刮削设置", async () => { await ScrapePreferencesDialog.EditLibrary(this, _id); }, "\uE713");
        MenuCommand(menu, "重新扫描", async () => { await Call(new { op = "scan", id = _id }); await Update(true); }, "\uE72C");
        MenuSeparator(menu);
        MenuCommand(menu, "移除媒体库", async () =>
        {
            if (!Confirm("移除本地媒体库？网盘文件和观看记录不会被删除。", "移除")) return;
            await Call(new { op = "remove", id = _id });
            _back();
        }, null, danger: true);
        menu.PlacementTarget = anchor;
        menu.Placement = PlacementMode.Bottom;
        menu.IsOpen = true;
    }

    private void OpenTypeMenu(FrameworkElement anchor)
    {
        var menu = Menu();
        foreach (var (key, label) in TypeOptions)
        {
            var active = _type == key;
            MenuCommand(menu, label, () =>
            {
                if (_type == key) return Task.CompletedTask;
                _type = key;
                UpdateTypeLabel();
                return _loaded ? LoadPage(0, true) : Task.CompletedTask;
            }, active ? CheckGlyph : null);
        }
        menu.PlacementTarget = anchor;
        menu.Placement = PlacementMode.Bottom;
        menu.IsOpen = true;
    }

    private void UpdateTypeLabel()
    {
        var label = TypeOptions.FirstOrDefault(o => o.Key == _type).Label ?? "全部类型";
        _typeLabel.Text = label;
        _typeLabel.SetResourceReference(TextBlock.ForegroundProperty, _type == "all" ? "MutedBrush" : "AccentInkBrush");
    }

    private async Task Reload()
    {
        var data = await Call(new { op = "home" });
        var lib = data.Rows("libraries").FirstOrDefault(l => l.Id() == _id);
        if (lib.ValueKind == JsonValueKind.Undefined) throw new InvalidOperationException("媒体库不可用，请检查来源账号");
        _title.Text = lib.Text("name");
        _roots = lib.Rows("roots").ToArray();
        _rootsLabel.Text = _roots.Length > 0 ? $"{_roots.Length} 个来源目录" : "来源目录";
        _rootsBox.Visibility = Visibility.Collapsed;
        _rootsChevron.Text = ChevronDownGlyph;
        RenderRoots();
        _loaded = true;
        await Update(true);
    }

    private void RenderRoots()
    {
        _rootsPanel.Children.Clear();
        foreach (var n in _roots)
        {
            var account = AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == n.Text("source"));
            var name = n.Text("itemId") == n.Text("source") + ":root"
                ? $"{account?.Name} / 根目录" : $"{account?.Name} / {n.Text("name")}";
            var row = new Grid { Margin = new Thickness(0, 2, 0, 2) };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var icon = Symbol(FolderGlyph, 14);
            icon.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            var label = Label(name, 13);
            label.Margin = new Thickness(8, 0, 0, 0);
            label.ToolTip = name;
            var left = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
            left.Children.Add(icon);
            left.Children.Add(label);
            row.Children.Add(left);
            var open = ActionButton("打开文件夹", () => { _browse(n); return Task.CompletedTask; });
            open.Padding = new Thickness(10, 4, 10, 4);
            open.FontSize = 12.5;
            open.Margin = new Thickness(0, 0, 0, 0);
            Grid.SetColumn(open, 1);
            row.Children.Add(open);
            if (_roots.Length > 1)
            {
                var unbind = ActionButton("解绑", async () =>
                {
                    if (!Confirm("解除此目录的本地关联？不会删除网盘文件。", "解绑")) return;
                    await Call(new { op = "unbind", id = _id, node = n });
                    await Reload();
                });
                unbind.Padding = new Thickness(10, 4, 10, 4);
                unbind.FontSize = 12.5;
                unbind.Margin = new Thickness(6, 0, 0, 0);
                Grid.SetColumn(unbind, 2);
                row.Children.Add(unbind);
            }
            _rootsPanel.Children.Add(row);
        }
    }

    private void OnCatalogChanged(object? sender, EventArgs e)
    {
        if (!IsLoaded) return;
        if (_busy)
        {
            _catalogDirty = true;
            return;
        }
        _ = Update(true);
    }

    private async Task Update(bool forceReload)
    {
        if (_busy) return;
        _busy = true;
        try
        {
            var info = await Call(new { op = "status", id = _id });
            var running = info.GetProperty("running").GetBoolean();
            long scraped = info.TryGetProperty("scraped", out var sv) && sv.ValueKind == JsonValueKind.Number ? sv.GetInt64() : -1;
            var message = info.Text("message");
            RenderScanStatus(info, running, message, scraped);
            _cancel.Visibility = running ? Visibility.Visible : Visibility.Collapsed;
            var reload = forceReload || (running && scraped != _lastScraped) || (_wasRunning && !running);
            if (_wasRunning && !running) SyncAutoRunner.ScheduleLocalChange();
            _wasRunning = running;
            _lastScraped = scraped;
            if (reload) await LoadPage(_offset);
            if (running && IsLoaded) _timer.Start(); else _timer.Stop();
        }
        catch (Exception ex)
        {
            _timer.Stop();
            SetScanStatus("", ex.Message, "DangerBrush", "\uE783");
        }
        finally
        {
            _busy = false;
            if (_catalogDirty)
            {
                _catalogDirty = false;
                if (IsLoaded) _ = Update(true);
            }
        }
    }

    private void SetScanStatus(string glyph, string text, string brush, string fallbackGlyph)
    {
        _scanProgress.Active = false;
        _scanIcon.Visibility = Visibility.Visible;
        _scanIcon.Text = string.IsNullOrEmpty(glyph) ? fallbackGlyph : glyph;
        _scanIcon.SetResourceReference(TextBlock.ForegroundProperty, brush);
        _scanStatus.Text = text;
        _scanStatus.SetResourceReference(TextBlock.ForegroundProperty, brush == "DangerBrush" ? "DangerBrush" : "MutedBrush");
    }

    private void RenderScanStatus(JsonElement info, bool running, string message, long scraped)
    {
        var dirs = info.GetProperty("dirs").GetInt32();
        var files = info.GetProperty("files").GetInt32();
        var text = ScanText(running, message, files, scraped);
        var parts = new List<string> { text };
        if (dirs > 0) parts.Add($"{dirs} 个目录");
        if (files > 0) parts.Add($"{files} 个视频");
        _scanStatus.Text = text;
        _scanStatus.ToolTip = string.Join(" · ", parts);
        _scanStatus.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        _scanProgress.Active = running;

        string glyph;
        if (running)
        {
            glyph = "\uE895";
        }
        else if (string.IsNullOrWhiteSpace(message))
        {
            glyph = "";
        }
        else if (message.Contains("失败") || message.Contains("异常") || message.Contains("取消") || message.Contains("错误"))
        {
            glyph = "\uE783";
        }
        else
        {
            glyph = CheckGlyph;
        }
        _scanIcon.Text = glyph;
        _scanIcon.Visibility = glyph.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
        _scanIcon.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
    }

    private void UpdateCounts(JsonElement counts)
    {
        long Get(string key) => counts.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.Number ? v.GetInt64() : 0;
        var all = Get("all");
        var unmatched = Get("unmatched");
        _subtitle.Text = $"{all:N0} 部作品 · {unmatched:N0} 部待匹配";
        foreach (var pair in _tabCounts)
            pair.Value.Text = Get(pair.Key).ToString("N0");
    }

    private async Task ExitSeries()
    {
        _series = null;
        _seriesBar.Visibility = Visibility.Collapsed;
        _filterBar.Visibility = Visibility.Visible;
        await LoadPage(_libraryOffset);
        await Dispatcher.InvokeAsync(() => _scroll.ScrollToVerticalOffset(_libraryScroll), DispatcherPriority.Background);
    }

    private async Task ClearSearch()
    {
        _suppressSearch = true;
        _search.Clear();
        _suppressSearch = false;
        await LoadPage(0, true);
    }

    private async Task ResetAllFilters()
    {
        _statusFilter = "all";
        _type = "all";
        UpdateTypeLabel();
        _resettingFilters = true;
        if (_tabButtons.TryGetValue("all", out var tab)) tab.IsChecked = true;
        _resettingFilters = false;
        _suppressSearch = true;
        _search.Clear();
        _suppressSearch = false;
        await LoadPage(0, true);
    }

    private async Task CorrectMatch(JsonElement row)
    {
        var panel = new StackPanel();
        var dialog = Dialog(this, "本地修正", panel, 580);
        var node = row.GetProperty("node");
        var originalCaption = Muted("原始文件", 12.5);
        originalCaption.Margin = new Thickness(0, 0, 0, 4);
        panel.Children.Add(originalCaption);
        var original = Label(node.Text("name"), 13, "MutedBrush");
        original.TextWrapping = TextWrapping.Wrap;
        original.TextTrimming = TextTrimming.None;
        original.Margin = new Thickness(0, 0, 0, 10);
        panel.Children.Add(original);
        var kinds = new[] { "movie", "tv", "home", "unknown" };
        var type = new ComboBox
        {
            ItemsSource = new[] { "电影", "剧集", "家庭视频", "未识别" },
            SelectedIndex = Array.IndexOf(kinds, row.Text("kind")),
        };
        type.SetResourceReference(StyleProperty, "Select");
        var name = new TextBox { Text = row.Text("title"), MaxLength = 256 };
        name.SetResourceReference(StyleProperty, "Input");
        var tmdb = new TextBox { Text = row.GetProperty("tmdb").ToString(), MaxLength = 18 };
        tmdb.SetResourceReference(StyleProperty, "Input");
        tmdb.IsEnabled = type.SelectedIndex is 0 or 1;
        type.SelectionChanged += (_, _) => { tmdb.Clear(); tmdb.IsEnabled = type.SelectedIndex is 0 or 1; };
        void Field(string caption, FrameworkElement control)
        {
            var label = Label(caption, 12.5, "MutedBrush");
            label.Margin = new Thickness(0, 12, 0, 6);
            panel.Children.Add(label);
            panel.Children.Add(control);
        }
        Field("片名", name);
        Field("内容类型", type);
        Field("TMDB ID（可选，仅用于本库分组，不联网）", tmdb);
        var note = Faint("只修改本库的这个文件，不改网盘文件名。", 12);
        note.TextWrapping = TextWrapping.Wrap;
        note.TextTrimming = TextTrimming.None;
        note.Margin = new Thickness(0, 12, 0, 0);
        panel.Children.Add(note);
        var buttons = new Grid { Margin = new Thickness(0, 18, 0, 0) };
        buttons.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        buttons.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        buttons.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        async Task Save(bool unlock)
        {
            long? number = null;
            if (!unlock && !string.IsNullOrWhiteSpace(tmdb.Text))
            {
                if (!long.TryParse(tmdb.Text, out long value) || value < 1)
                    throw new InvalidOperationException("TMDB ID 必须是正整数");
                number = value;
            }
            await Call(new { op = unlock ? "unlock" : "match", id = _id,
                asset = row.GetProperty("asset"), revision = row.GetProperty("revision"),
                name = name.Text.Trim(), kind = kinds[type.SelectedIndex], tmdb = number });
            dialog.DialogResult = true;
        }
        if (row.GetProperty("locked").GetBoolean())
        {
            var unlock = ActionButton("恢复自动识别", () => Save(true));
            unlock.Padding = new Thickness(11, 6, 11, 6);
            unlock.HorizontalAlignment = HorizontalAlignment.Left;
            buttons.Children.Add(unlock);
        }
        var cancel = ActionButton("取消", () => { dialog.Close(); return Task.CompletedTask; });
        cancel.Padding = new Thickness(14, 6, 14, 6);
        cancel.Margin = new Thickness(0, 0, 8, 0);
        Grid.SetColumn(cancel, 1);
        buttons.Children.Add(cancel);
        var save = ActionButton("保存并锁定", () => Save(false), true);
        save.Padding = new Thickness(16, 6, 16, 6);
        Grid.SetColumn(save, 2);
        buttons.Children.Add(save);
        panel.Children.Add(buttons);
        if (dialog.ShowDialog() != true) return;
        _series = null;
        _seriesBar.Visibility = Visibility.Collapsed;
        _filterBar.Visibility = Visibility.Visible;
        await LoadPage(0, true);
    }

    private async Task LoadPage(int offset, bool resetScroll = false)
    {
        int version = ++_version;
        try
        {
            if (_posters.Children.Count == 0) RenderSkeleton();
            var result = await Call(new
            {
                op = "list", id = _id,
                kind = _series == null ? _type : "all",
                status = _series == null ? _statusFilter : "all",
                search = _series == null ? _search.Input.Text.Trim() : "",
                group = _series, offset, limit = Limit,
            });
            if (version != _version) return;
            if (result.TryGetProperty("counts", out var counts)) UpdateCounts(counts);
            var items = result.Rows("items").ToArray();
            _rows = items;
            if (resetScroll || _offset != offset) _scroll.ScrollToTop();
            _offset = offset;
            _posters.Children.Clear();
            foreach (var row in items) _posters.Children.Add(BuildCard(row, version));
            _more = result.GetProperty("more").GetBoolean();
            _previous.Visibility = offset > 0 ? Visibility.Visible : Visibility.Collapsed;
            _next.Visibility = _more ? Visibility.Visible : Visibility.Collapsed;
            _page.Text = items.Length == 0 ? "" : $"第 {offset / Limit + 1} 页";
            if (_stubs.Count > 0) _ = PullStubsAsync(version);
            if (items.Length == 0)
            {
                _scroll.Content = BuildEmptyState();
            }
            else if (!ReferenceEquals(_scroll.Content, _posters))
            {
                _scroll.Content = _posters;
            }
        }
        catch (Exception ex)
        {
            if (version == _version)
            {
                _timer.Stop();
                SetScanStatus("", ex.Message, "DangerBrush", "\uE783");
            }
        }
    }

    // 低读只存身份;卡片渲染后按需补详情与图片,失败保留占位并在下次进入时重试。
    private async Task PullStubsAsync(int version)
    {
        var pending = _stubs.ToArray();
        _stubs.Clear();
        var changed = false;
        foreach (var asset in pending)
        {
            if (version != _version) return;
            try
            {
                changed |= (await Call(new { op = "readWork", asset })).ValueKind == JsonValueKind.Object;
            }
            catch (Exception ex) when (ex is InvalidOperationException or IOException or JsonException)
            {
                _pulled.Remove(asset);
            }
        }
        if (changed && version == _version) await LoadPage(_offset);
    }

    private void RenderSkeleton()
    {
        _scroll.Content = _posters;
        _posters.Children.Clear();
        for (int i = 0; i < 10; i++)
        {
            var cardWidth = _series == null ? CardWidth : EpisodeCardWidth;
            var coverHeight = _series == null ? PosterHeight : EpisodeHeight;
            var card = new StackPanel { Width = cardWidth, Margin = new Thickness(0, 0, 18, 24) };
            var cover = new Border { Width = cardWidth, Height = coverHeight, CornerRadius = new CornerRadius(12), Child = Placeholder("movie", null, false, 36, dim: true) };
            cover.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
            ClipRounded(cover, 12);
            card.Children.Add(cover);
            var line1 = new Border { Width = 112, Height = 12, CornerRadius = new CornerRadius(6), Margin = new Thickness(0, 12, 0, 0), HorizontalAlignment = HorizontalAlignment.Left };
            line1.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
            card.Children.Add(line1);
            var line2 = new Border { Width = 64, Height = 10, CornerRadius = new CornerRadius(6), Margin = new Thickness(0, 8, 0, 0), HorizontalAlignment = HorizontalAlignment.Left };
            line2.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
            card.Children.Add(line2);
            _posters.Children.Add(card);
        }
    }

    private FrameworkElement BuildEmptyState()
    {
        var panel = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 80, 0, 0), MaxWidth = 420 };
        var searchText = _search.Input.Text.Trim();
        TextBlock icon;
        string title;
        string hint;
        if (_series != null)
        {
            icon = Symbol("\uE7F4", 30);
            title = "没有可显示的选集";
            hint = "返回媒体库换一个作品或重新扫描。";
        }
        else if (searchText.Length > 0)
        {
            icon = Symbol(SearchGlyph, 28);
            title = $"没有找到「{searchText}」";
            hint = "试试其他关键词，或清除搜索。";
        }
        else if (_statusFilter != "all" || _type != "all")
        {
            icon = Symbol(FilterGlyph, 28);
            title = "没有符合条件的内容";
            hint = "调整筛选条件，或查看全部作品。";
        }
        else
        {
            icon = Symbol(FolderGlyph, 30);
            title = "媒体库还没有内容";
            hint = "重新扫描来源目录后，作品会显示在这里。";
        }
        icon.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
        icon.HorizontalAlignment = HorizontalAlignment.Center;
        panel.Children.Add(icon);
        var titleText = Label(title, 16, "TextBrush", true);
        titleText.HorizontalAlignment = HorizontalAlignment.Center;
        titleText.TextAlignment = TextAlignment.Center;
        titleText.TextWrapping = TextWrapping.Wrap;
        titleText.TextTrimming = TextTrimming.None;
        titleText.Margin = new Thickness(0, 14, 0, 0);
        panel.Children.Add(titleText);
        var hintText = Muted(hint, 13);
        hintText.HorizontalAlignment = HorizontalAlignment.Center;
        hintText.TextAlignment = TextAlignment.Center;
        hintText.TextWrapping = TextWrapping.Wrap;
        hintText.TextTrimming = TextTrimming.None;
        hintText.Margin = new Thickness(0, 6, 0, 14);
        panel.Children.Add(hintText);
        Button? action = null;
        if (_series == null && searchText.Length > 0)
            action = ActionButton("清除搜索", ClearSearch);
        else if (_series == null && (_statusFilter != "all" || _type != "all"))
            action = ActionButton("查看全部", ResetAllFilters, true);
        else if (_series == null)
            action = ActionButton("重新扫描", async () => { await Call(new { op = "scan", id = _id }); await Update(true); }, true);
        if (action != null)
        {
            action.HorizontalAlignment = HorizontalAlignment.Center;
            action.Padding = new Thickness(16, 6, 16, 6);
            panel.Children.Add(action);
        }
        return panel;
    }

    private FrameworkElement BuildCard(JsonElement row, int version)
    {
        var node = row.GetProperty("node");
        var title = row.Text("title");
        if (string.IsNullOrWhiteSpace(title)) title = node.Text("name");
        var kind = row.Text("kind");
        var state = row.Text("state");
        var message = row.Text("message");
        var locked = row.GetProperty("locked").GetBoolean();
        var posterLocked = row.GetProperty("posterLocked").GetBoolean();
        var missing = row.GetProperty("missing").GetBoolean();
        var count = row.GetProperty("count").GetInt64();
        int? year = row.GetProperty("year").ValueKind == JsonValueKind.Number && row.GetProperty("year").TryGetInt32(out var y) ? y : null;
        var details = row.GetProperty("details");
        if (_series != null)
        {
            if (details.TryGetProperty("episodeTitle", out var episodeTitle) &&
                episodeTitle.ValueKind == JsonValueKind.String &&
                !string.IsNullOrWhiteSpace(episodeTitle.GetString()))
            {
                title = episodeTitle.GetString()!;
            }
            else if (row.TryGetProperty("episode", out var episodeNo) && episodeNo.ValueKind == JsonValueKind.Number)
            {
                title = $"第 {episodeNo.GetInt32()} 集";
            }
        }
        // 低读只存身份：先把卡片画出来，资料和图片在后台补。
        var asset = row.GetProperty("asset").GetInt64();
        if (!missing
            && details.ValueKind == JsonValueKind.Object
            && details.TryGetProperty("stub", out var stub)
            && stub.ValueKind == JsonValueKind.True
            && _stubs.Count < 12
            && _pulled.Add(asset))
        {
            _stubs.Add(asset);
        }
        var episode = row.GetProperty("episode");
        var season = row.GetProperty("season");
        bool movie = kind == "movie";
        var group = _series == null && (!movie || count > 1) ? row.GetProperty("group").GetString() : null;
        var actionText = movie ? "选择版本" : "选集";
        var pending = kind == "unknown" || state is "unmatched" or "ambiguous";
        var failed = state == "failed";
        var posterPath = "";
        if (_series != null && details.ValueKind == JsonValueKind.Object)
        {
            if (details.TryGetProperty("still", out var still) && still.ValueKind == JsonValueKind.String)
                posterPath = still.GetString() ?? "";
            if (string.IsNullOrWhiteSpace(posterPath) &&
                details.TryGetProperty("stillObject", out var stillObj) &&
                stillObj.ValueKind == JsonValueKind.Object &&
                stillObj.TryGetProperty("objectId", out var stillId) &&
                stillId.ValueKind == JsonValueKind.String)
            {
                var id = stillId.GetString();
                if (!string.IsNullOrWhiteSpace(id)) posterPath = "syncobj:" + id;
            }
        }
        if (string.IsNullOrWhiteSpace(posterPath))
        {
            posterPath = row.Text("poster");
            if (string.IsNullOrWhiteSpace(posterPath) && details.ValueKind == JsonValueKind.Object &&
                details.TryGetProperty("posterObject", out var posterObj) &&
                posterObj.ValueKind == JsonValueKind.Object &&
                posterObj.TryGetProperty("objectId", out var posterId) &&
                posterId.ValueKind == JsonValueKind.String)
            {
                var id = posterId.GetString();
                if (!string.IsNullOrWhiteSpace(id)) posterPath = "syncobj:" + id;
            }
        }
        var hasPoster = !string.IsNullOrWhiteSpace(posterPath);

        // 封面：固定 2:3 尺寸，占位/加载/失败状态不会让网格跳动。
        var cardWidth = _series == null ? CardWidth : EpisodeCardWidth;
        var coverHeight = _series == null ? PosterHeight : EpisodeHeight;
        var cover = new Border { Width = cardWidth, Height = coverHeight, CornerRadius = new CornerRadius(12) };
        cover.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
        ClipRounded(cover, 12);
        var coverGrid = new Grid();
        cover.Child = coverGrid;
        if (hasPoster)
        {
            var skeleton = Placeholder(kind, null, false, 36, dim: true);
            coverGrid.Children.Add(skeleton);
            var image = new Image { Stretch = Stretch.UniformToFill, Visibility = Visibility.Collapsed };
            coverGrid.Children.Add(image);
            _ = LoadPosterAsync(image, skeleton, coverGrid, kind, posterPath, version);
        }
        else
        {
            var caption = pending ? "待匹配" : "暂无海报";
            coverGrid.Children.Add(Placeholder(pending ? "unknown" : kind, caption, false, 40));
        }

        var body = new StackPanel { Width = cardWidth };
        body.Children.Add(cover);
        var titleText = Label(title, 14, "TextBrush", true);
        titleText.Margin = new Thickness(1, 10, 1, 0);
        titleText.ToolTip = title;
        body.Children.Add(titleText);

        var meta = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(1, 4, 1, 0) };
        var parts = new List<string>();
        if (year != null) parts.Add(year.Value.ToString());
        if (_series != null)
        {
            if (episode.ValueKind == JsonValueKind.Number)
                parts.Add(season.ValueKind == JsonValueKind.Number
                    ? $"S{season.GetInt32()} E{episode.GetInt32()}" : $"第 {episode.GetInt32()} 集");
        }
        else if (group != null)
        {
            parts.Add(movie ? $"{count} 个版本" : $"{count} 集");
        }
        if (missing) parts.Add("文件缺失");
        var statusText = failed ? "刮削失败" : pending ? "待匹配" : (!hasPoster ? "缺海报" : null);
        if (statusText != null) parts.Add(statusText);
        var metaText = Label(string.Join(" · ", parts), 12, "MutedBrush");
        metaText.Margin = new Thickness(0);
        if (failed && !string.IsNullOrWhiteSpace(message)) metaText.ToolTip = message;
        meta.Children.Add(metaText);
        if (locked || posterLocked)
        {
            var lockIcon = Symbol(LockGlyph, 10);
            lockIcon.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
            lockIcon.Margin = new Thickness(5, 0, 0, 0);
            lockIcon.ToolTip = locked && posterLocked ? "匹配和海报已锁定" : locked ? "匹配已锁定" : "海报已锁定";
            meta.Children.Add(lockIcon);
        }
        body.Children.Add(meta);
        if (_series != null)
        {
            var file = Label(node.Text("name"), 11.5, "MutedBrush");
            file.Margin = new Thickness(1, 3, 1, 0);
            file.TextWrapping = TextWrapping.Wrap;
            file.TextTrimming = TextTrimming.CharacterEllipsis;
            file.MaxHeight = 32;
            file.ToolTip = node.Text("name");
            body.Children.Add(file);
        }

        var menu = Menu();
        async Task Match(bool poster)
        {
            if (!await CloudMatchDialog.Show(this, _id, row, poster)) return;
            if (!poster && _series != null)
            {
                _series = null;
                _seriesBar.Visibility = Visibility.Collapsed;
                _filterBar.Visibility = Visibility.Visible;
            }
            await LoadPage(poster ? _offset : 0, !poster);
        }
        MenuCommand(menu, "匹配影片", () => Match(false), SearchGlyph);
        MenuCommand(menu, posterLocked ? "更换或解锁海报" : "更换海报", () => Match(true), "\uEB9F");
        if (group == null)
            MenuCommand(menu, "本地修正", () => CorrectMatch(row), null);

        Button main = null!;
        main = DriveButton(body, async () =>
        {
            if (group == null)
            {
                await PlayWindow.OpenAsync(Window.GetWindow(this), node.Text("itemId"));
                return;
            }
            _libraryOffset = _offset;
            _libraryScroll = _scroll.VerticalOffset;
            _series = group;
            _seriesTitle.Text = title + " · " + actionText;
            _seriesBar.Visibility = Visibility.Visible;
            _filterBar.Visibility = Visibility.Collapsed;
            await LoadPage(0, true);
        });
        main.Padding = new Thickness(0);
        var overview = details.TryGetProperty("overview", out var ov) && ov.ValueKind == JsonValueKind.String ? ov.GetString() : null;
        main.ToolTip = string.IsNullOrWhiteSpace(overview) ? node.Text("name") : new TextBlock
        {
            Text = overview, MaxWidth = 320, TextWrapping = TextWrapping.Wrap,
        };
        AutomationProperties.SetName(main, year != null ? $"{title} ({year})" : title);
        main.ContextMenu = menu;
        if (missing) main.Opacity = 0.55;
        main.IsEnabled = !missing;

        var moreIcon = Symbol(MoreGlyph, 13);
        moreIcon.SetResourceReference(TextBlock.ForegroundProperty, "OnImageTextBrush");
        var action = new Button { Content = moreIcon, Opacity = 0, ToolTip = "管理", HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Top, Margin = new Thickness(0, 6, 6, 0) };
        action.SetResourceReference(FrameworkElement.StyleProperty, "CoverActionButton");
        AutomationProperties.SetName(action, $"管理 {title}");
        action.Click += (_, _) =>
        {
            menu.PlacementTarget = action;
            menu.Placement = PlacementMode.Bottom;
            menu.IsOpen = true;
        };

        var root = new Grid { Width = cardWidth, Margin = new Thickness(0, 0, 18, 24) };
        root.Children.Add(main);
        root.Children.Add(action);
        void ShowAction() => action.Opacity = 1;
        void HideAction()
        {
            if (!root.IsMouseOver && !main.IsKeyboardFocusWithin && !action.IsKeyboardFocusWithin)
                action.Opacity = 0;
        }
        root.MouseEnter += (_, _) => ShowAction();
        root.MouseLeave += (_, _) => HideAction();
        main.GotKeyboardFocus += (_, _) => ShowAction();
        main.LostKeyboardFocus += (_, _) => HideAction();
        action.GotKeyboardFocus += (_, _) => ShowAction();
        action.LostKeyboardFocus += (_, _) => HideAction();
        return root;
    }

    private async Task LoadPosterAsync(Image image, FrameworkElement skeleton, Grid coverGrid, string kind, string path, int version)
    {
        try
        {
            var trimmed = path.Trim();
            var direct = trimmed.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
                         trimmed.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ||
                         trimmed.StartsWith("file://", StringComparison.OrdinalIgnoreCase) ||
                         Path.IsPathRooted(trimmed);
            BitmapSource? bitmap;
            if (direct)
            {
                bitmap = await Task.Run(() =>
                {
                    var b = new BitmapImage();
                    b.BeginInit();
                    b.DecodePixelWidth = 320;
                    b.CacheOption = BitmapCacheOption.OnLoad;
                    b.UriSource = new Uri(trimmed, UriKind.Absolute);
                    b.EndInit();
                    b.Freeze();
                    return b;
                });
            }
            else
            {
                // 目录管理与同步目录的图片键（syncobj:<id>、<source>:catalog/...）交给
                // 统一图片通道：对象缓存按需解密，和海报墙走同一套。
                bitmap = await PosterLoader.LoadAsync(trimmed, 320).ConfigureAwait(true);
            }
            if (version != _version) return;
            if (bitmap is null)
            {
                var error = Placeholder(kind, "海报加载失败", true, 34);
                error.ToolTip = "图片读取失败，可在管理操作中更换海报";
                coverGrid.Children.Clear();
                coverGrid.Children.Add(error);
                return;
            }
            image.Source = bitmap;
            image.Visibility = Visibility.Visible;
            skeleton.Visibility = Visibility.Collapsed;
        }
        catch (Exception ex) when (ex is IOException or NotSupportedException or FileFormatException or UriFormatException)
        {
            if (version != _version) return;
            var error = Placeholder(kind, "海报加载失败", true, 34);
            error.ToolTip = "图片读取失败，可在管理操作中更换海报";
            coverGrid.Children.Clear();
            coverGrid.Children.Add(error);
        }
    }
}
