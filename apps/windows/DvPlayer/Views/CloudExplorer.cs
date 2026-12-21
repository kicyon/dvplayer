using System.Text.Json;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using DvPlayer.Services;
using static DvPlayer.Views.CloudCatalog;

namespace DvPlayer.Views;

internal sealed class CloudExplorer : DockPanel
{
    private sealed class Level(JsonElement node)
    {
        public JsonElement Node { get; } = node;
        public List<JsonElement> Items { get; } = [];
        public long? Cursor { get; set; }
        public List<long> Pages { get; } = [0];
        public double Scroll { get; set; }
        public string Sort { get; set; } = "name";
        public bool Descending { get; set; }
    }

    private readonly List<Level> _path = [];
    private Level Current => _path[^1];
    private readonly WrapPanel _crumbs = new() { VerticalAlignment = VerticalAlignment.Center };
    private readonly ScrollViewer _scroll = new()
    {
        VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
        HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
    };
    private readonly TextBlock _status = Muted("", 12.5);
    private readonly Button _more;
    private readonly Button _previous;
    private readonly Action _back;
    private readonly Action<long> _open;
    private bool _grid = true;
    private readonly CatalogSearch _search = new("筛选当前文件夹", 240);
    private readonly Grid _searchRow = new() { Margin = new Thickness(0, 0, 0, 12) };
    private readonly Button _options;
    private readonly HashSet<string> _hidden = [];
    private readonly HashSet<string> _pinned = [], _bound = [];
    private bool _foldersFirst = true;
    private readonly Dictionary<string, JsonElement> _selection = [];
    private readonly Button _createSelection, _cancelSelection;
    private bool Selecting => _cancelSelection.Visibility == Visibility.Visible;
    private int _generation;

    public CloudExplorer(JsonElement node, Action back, Action<long> open)
    {
        _back = back;
        _open = open;
        _path.Add(new Level(node));

        // ── 顶部：返回 + 路径 + 工具 ────────────────────────────────
        var header = new Grid { Margin = new Thickness(0, 0, 0, 8) };
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var backButton = IconButton("\uE72B", "返回", () => Go(_path.Count - 2));
        backButton.Margin = new Thickness(0, 0, 6, 0);
        backButton.VerticalAlignment = VerticalAlignment.Center;
        var left = new DockPanel { VerticalAlignment = VerticalAlignment.Center };
        SetDock(backButton, Dock.Left);
        left.Children.Add(backButton);
        left.Children.Add(_crumbs);
        header.Children.Add(left);

        var tools = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
        _createSelection = ActionButton("创建媒体库", () =>
        {
            var roots = _selection.Values.ToArray();
            return roots.Length == 0 ? Task.CompletedTask : CloudLibraryView.Create(this, roots[0], _open, roots);
        }, true);
        _createSelection.Padding = new Thickness(13, 6, 13, 6);
        _createSelection.FontSize = 12.5;
        _createSelection.Margin = new Thickness(0, 0, 6, 0);
        _createSelection.Visibility = Visibility.Collapsed;
        tools.Children.Add(_createSelection);
        _cancelSelection = ActionButton("取消", () => { EndSelection(); Render(); return Task.CompletedTask; });
        _cancelSelection.Padding = new Thickness(11, 6, 11, 6);
        _cancelSelection.FontSize = 12.5;
        _cancelSelection.Margin = new Thickness(0, 0, 6, 0);
        _cancelSelection.Visibility = Visibility.Collapsed;
        tools.Children.Add(_cancelSelection);
        tools.Children.Add(IconButton("\uE72C", "刷新", () => Load(true)));
        _options = IconButton(MoreGlyph, "目录操作", () => Menu(Current.Node, true));
        _options.Margin = new Thickness(2, 0, 0, 0);
        tools.Children.Add(_options);
        Grid.SetColumn(tools, 1);
        header.Children.Add(tools);
        SetDock(header, Dock.Top);
        Children.Add(header);

        // 本地筛选独立成行，避免和顶栏全局搜索挤在一起。
        _search.Root.Visibility = Visibility.Visible;
        _search.Input.TextChanged += (_, _) => Render();
        _searchRow.Children.Add(_search.Root);
        SetDock(_searchRow, Dock.Top);
        Children.Add(_searchRow);

        _status.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        _scroll.ScrollChanged += (_, e) =>
        {
            if (e.ViewportWidthChange != 0 && _scroll.Content is UniformGrid tiles)
                tiles.Columns = Columns();
        };
        var footer = new DockPanel { Margin = new Thickness(0, 10, 0, 0) };
        _more = ActionButton("下一页", () => Load(false));
        _more.Padding = new Thickness(11, 5, 11, 5);
        _more.FontSize = 12.5;
        SetDock(_more, Dock.Right);
        footer.Children.Add(_more);
        _previous = ActionButton("上一页", () => Load(false, previous: true));
        _previous.Padding = new Thickness(11, 5, 11, 5);
        _previous.FontSize = 12.5;
        _previous.Margin = new Thickness(0, 0, 6, 0);
        SetDock(_previous, Dock.Right);
        footer.Children.Add(_previous);
        footer.Children.Add(_status);
        SetDock(footer, Dock.Bottom);
        Children.Add(footer);
        _scroll.Margin = new Thickness(0, 2, 0, 0);
        Children.Add(_scroll);

        Loaded += async (_, _) =>
        {
            if (_generation == 0) await Load(true);
            if (IsLoaded) await RefreshMarks();
        };
        PreviewKeyDown += async (_, e) =>
        {
            if (e.Key == Key.Back && !_search.Input.IsKeyboardFocusWithin) { e.Handled = true; await Go(_path.Count - 2); }
            if (e.Key == Key.F5) { e.Handled = true; await Load(true); }
            if (e.Key == Key.Escape && Selecting) { e.Handled = true; EndSelection(); Render(); }
        };
    }

    private int Columns() => Math.Max(1, (int)(_scroll.ViewportWidth / 206));

    internal void ShowSelectionForShot()
    {
        var first = Current.Items.FirstOrDefault(n => n.Text("kind") == "folder");
        if (first.ValueKind == JsonValueKind.Undefined) return;
        EndSelection();
        _createSelection.Visibility = _cancelSelection.Visibility = Visibility.Visible;
        _selection[first.Text("raw")] = first;
        Render();
    }

    private ContextMenu Popup()
    {
        var menu = CloudCatalog.Menu();
        menu.PlacementTarget = this;
        menu.Placement = PlacementMode.MousePoint;
        return menu;
    }

    private void ViewOptions(ItemsControl menu)
    {
        Divide(menu);
        var layout = MenuSubmenu(menu, "布局");
        foreach (var grid in new[] { false, true })
            MenuCommand(layout, grid ? "网格" : "列表", () => { _grid = grid; Render(); return Task.CompletedTask; }, _grid == grid ? CheckGlyph : null);
        var sort = MenuSubmenu(menu, "排序");
        void Choice(string key, string label)
        {
            bool active = Current.Sort == key;
            var arrow = !active ? "" : Current.Descending ? " ↓" : " ↑";
            MenuCommand(sort, label + arrow, () => Load(true, sort: key), active ? CheckGlyph : null);
        }
        Choice("name", "名称");
        if (AppServices.Instance.Settings.Sources.Any(s => s.Id == Current.Node.Text("source") && s.Kind == "p115"))
            Choice("size", "大小");
        Choice("modified", "日期");
        var types = MenuSubmenu(menu, "类型筛选");
        foreach (var (key, label) in new[] { ("video", "视频"), ("audio", "音乐"), ("image", "图片"), ("subtitle", "字幕"), ("other", "其他") })
        {
            var item = MenuCommand(types, label, null, _hidden.Contains(key) ? null : CheckGlyph);
            item.StaysOpenOnClick = true;
            item.Click += (_, _) =>
            {
                if (!_hidden.Add(key)) _hidden.Remove(key);
                item.Icon = _hidden.Contains(key) ? null : Symbol(CheckGlyph, 13);
                Render();
            };
        }
        Divide(menu);
        MenuCommand(menu, "显示搜索栏", () =>
        {
            var visible = _searchRow.Visibility != Visibility.Visible;
            _searchRow.Visibility = visible ? Visibility.Visible : Visibility.Collapsed;
            _search.Root.Visibility = _searchRow.Visibility;
            _search.Clear();
            return Task.CompletedTask;
        }, _searchRow.Visibility == Visibility.Visible ? CheckGlyph : null);
        MenuCommand(menu, "文件夹置顶", () =>
        {
            _foldersFirst = !_foldersFirst;
            Render();
            return Task.CompletedTask;
        }, _foldersFirst ? CheckGlyph : null);
    }

    private void Divide(ItemsControl menu) => MenuSeparator(menu);

    private async Task RefreshMarks()
    {
        try
        {
            var home = await Call(new { op = "home" });
            if (!IsLoaded) return;
            var source = Current.Node.Text("source");
            _pinned.Clear();
            _bound.Clear();
            foreach (var s in home.Rows("shortcuts"))
            {
                var n = s.GetProperty("node");
                if (n.Text("source") == source) _pinned.Add(n.Text("raw"));
            }
            foreach (var lib in home.Rows("libraries"))
                foreach (var n in lib.Rows("roots"))
                    if (n.Text("source") == source) _bound.Add(n.Text("raw"));
            if (Current.Items.Count != 0) Render();
        }
        catch (Exception ex) { _status.Text = ex.Message; }
    }

    private Task Go(int depth)
    {
        if (Selecting) { EndSelection(); Render(); return Task.CompletedTask; }
        ++_generation;
        if (depth < 0) { _back(); return Task.CompletedTask; }
        _path.RemoveRange(depth + 1, _path.Count - depth - 1);
        _search.Clear();
        Render();
        _scroll.ScrollToVerticalOffset(Current.Scroll);
        return Task.CompletedTask;
    }

    private void EndSelection()
    {
        _selection.Clear();
        _createSelection.Visibility = _cancelSelection.Visibility = Visibility.Collapsed;
    }

    private Task StartSelection()
    {
        _selection.Clear();
        _createSelection.Visibility = _cancelSelection.Visibility = Visibility.Visible;
        Render();
        return Task.CompletedTask;
    }

    private async Task Enter(JsonElement node)
    {
        Current.Scroll = _scroll.VerticalOffset;
        _path.Add(new Level(node));
        _search.Clear();
        _scroll.ScrollToTop();
        await Load(true);
    }

    private async Task Load(bool refresh, bool previous = false, string? sort = null)
    {
        var level = Current;
        var cursor = refresh ? 0 : previous ? level.Pages[^2] : level.Cursor;
        if (cursor == null) return;
        bool descending = sort == null ? level.Descending : level.Sort == sort && !level.Descending;
        sort ??= level.Sort;
        var generation = ++_generation;
        if (level.Items.Count == 0) Render();
        _more.Visibility = _previous.Visibility = Visibility.Collapsed;
        _status.Text = "正在读取目录…";
        try
        {
            var page = await Call(new { op = "page", node = level.Node, cursor, limit = 100, sort, descending });
            if (generation != _generation) return;
            if (refresh) level.Pages.RemoveRange(1, level.Pages.Count - 1);
            else if (previous) level.Pages.RemoveAt(level.Pages.Count - 1);
            else level.Pages.Add(cursor.Value);
            level.Sort = sort;
            level.Descending = descending;
            // 只保留每层当前页及页游标，避免大目录把所有控件留在可视树中。
            level.Items.Clear();
            _scroll.ScrollToTop();
            level.Items.AddRange(page.Rows("nodes"));
            var next = page.GetProperty("next");
            level.Cursor = next.ValueKind == JsonValueKind.Null ? null : next.GetInt64();
            Render();
        }
        catch (Exception ex)
        {
            if (generation != _generation) return;
            Render();
            _status.Text = ex.Message + (refresh ? " · 请刷新重试" : " · 可重试翻页");
        }
    }

    private static string Info(JsonElement n)
    {
        var seconds = n.GetProperty("modified").GetInt64();
        string time = seconds is > 0 and <= 253402300799 ? DateTimeOffset.FromUnixTimeSeconds(seconds).ToLocalTime().ToString("yyyy-MM-dd HH:mm") : "";
        var bytes = n.GetProperty("size").GetUInt64();
        string size = bytes switch { >= 1073741824 => $"{bytes / 1073741824d:F2} GB", >= 1048576 => $"{bytes / 1048576d:F1} MB", > 0 => $"{bytes:N0} B", _ => "" };
        return string.Join(" · ", new[] { size, time }.Where(s => s.Length > 0));
    }

    private void Render()
    {
        _crumbs.Children.Clear();
        for (int i = 0; i < _path.Count; i++)
        {
            int depth = i;
            var text = _path[i].Node.Text("name");
            if (depth == _path.Count - 1)
            {
                var current = Label(text, 24, "TextBrush", true);
                current.SetResourceReference(TextBlock.FontFamilyProperty, "DisplayFont");
                current.Margin = new Thickness(4, 2, 0, 2);
                current.ToolTip = text;
                _crumbs.Children.Add(current);
                break;
            }
            var title = Label(text, 13, "MutedBrush");
            title.Margin = new Thickness(0);
            var crumb = DriveButton(title, () => Go(depth));
            crumb.Padding = new Thickness(6, 4, 6, 4);
            crumb.MaxWidth = 160;
            crumb.ToolTip = text;
            _crumbs.Children.Add(crumb);
            var sep = Symbol(ChevronRightGlyph, 9);
            sep.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
            sep.Margin = new Thickness(2, 0, 2, 0);
            _crumbs.Children.Add(sep);
        }
        Panel panel = _grid ? new UniformGrid { Columns = Columns() } : new StackPanel();
        var filter = _search.Input.Text.Trim();
        IEnumerable<JsonElement> nodes = Current.Items;
        if (_foldersFirst) nodes = nodes.OrderByDescending(n => n.Text("kind") == "folder");
        int shown = 0;
        foreach (var n in nodes)
        {
            var name = n.Text("name");
            if (!name.Contains(filter, StringComparison.OrdinalIgnoreCase)) continue;
            shown++;
            var kind = n.Text("kind");
            var folder = kind == "folder";
            if (!folder)
            {
                var category = kind switch
                {
                    "video" or "audio" or "image" or "subtitle" => kind,
                    _ => System.IO.Path.GetExtension(name).ToLowerInvariant() switch
                    {
                        ".mp3" or ".aac" or ".m4a" or ".wav" or ".flac" or ".ogg" or ".opus" or ".ape" => "audio",
                        ".bmp" or ".gif" or ".heic" or ".avif" => "image",
                        _ => "other",
                    },
                };
                if (_hidden.Contains(category)) { shown--; continue; }
                kind = category;
            }
            async Task Open()
            {
                if (Selecting)
                {
                    if (!_selection.Remove(n.Text("raw"))) _selection.Add(n.Text("raw"), n);
                    Render();
                }
                else if (folder) await Enter(n);
                else if (kind == "video") await PlayWindow.OpenAsync(Window.GetWindow(this), n.Text("itemId"));
            }
            bool pinned = folder && _pinned.Contains(n.Text("raw"));
            bool bound = folder && _bound.Contains(n.Text("raw"));
            bool selected = folder && _selection.ContainsKey(n.Text("raw"));
            FrameworkElement entry;
            Button item;
            if (_grid)
            {
                var body = new StackPanel();
                var face = FileFace(kind, 52, pinned, bound);
                face.HorizontalAlignment = HorizontalAlignment.Stretch;
                face.SizeChanged += (_, e) =>
                {
                    if (e.WidthChanged) face.Height = Math.Max(84, e.NewSize.Width * 9 / 16);
                };
                if (Selecting && folder && selected)
                {
                    face.SetResourceReference(Border.BorderBrushProperty, "AccentBrush");
                    face.BorderThickness = new Thickness(1.5);
                }
                body.Children.Add(face);
                var title = Label(name, 13.5, "TextBrush", true);
                title.TextAlignment = TextAlignment.Center;
                title.Margin = new Thickness(4, 9, 4, 2);
                body.Children.Add(title);
                var infoText = Info(n);
                if (infoText.Length > 0)
                {
                    var info = Label(infoText, 12, "MutedBrush");
                    info.TextAlignment = TextAlignment.Center;
                    info.Margin = new Thickness(4, 0, 4, 2);
                    body.Children.Add(info);
                }
                item = DriveButton(body, Open);
                item.Padding = new Thickness(8, 8, 8, 10);
                item.HorizontalContentAlignment = HorizontalAlignment.Stretch;
                item.ToolTip = (name + "\n" + Info(n)).Trim();
                AutomationProperties.SetName(item, name);
                var root = new Grid { Margin = new Thickness(0, 0, 16, 20) };
                root.Children.Add(item);
                if (folder && Selecting)
                {
                    var mark = Symbol(selected ? "\uE73A" : "\uE739", 18);
                    mark.SetResourceReference(TextBlock.ForegroundProperty, selected ? "AccentInkBrush" : "MutedBrush");
                    mark.HorizontalAlignment = HorizontalAlignment.Right;
                    mark.VerticalAlignment = VerticalAlignment.Top;
                    mark.Margin = new Thickness(0, 14, 14, 0);
                    mark.IsHitTestVisible = false;
                    root.Children.Add(mark);
                }
                else if (folder && !Selecting)
                {
                    var moreIcon = Symbol(MoreGlyph, 12);
                    moreIcon.SetResourceReference(TextBlock.ForegroundProperty, "OnImageTextBrush");
                    var action = new Button
                    {
                        Content = moreIcon, Opacity = 0, ToolTip = "管理",
                        HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Top,
                        Margin = new Thickness(0, 12, 12, 0),
                    };
                    action.SetResourceReference(FrameworkElement.StyleProperty, "CoverActionButton");
                    AutomationProperties.SetName(action, $"管理 {name}");
                    action.Click += (_, _) => _ = Menu(n, false, action);
                    root.Children.Add(action);
                    void ShowAction() => action.Opacity = 1;
                    void HideAction()
                    {
                        if (!root.IsMouseOver && !item.IsKeyboardFocusWithin && !action.IsKeyboardFocusWithin)
                            action.Opacity = 0;
                    }
                    root.MouseEnter += (_, _) => ShowAction();
                    root.MouseLeave += (_, _) => HideAction();
                    item.GotKeyboardFocus += (_, _) => ShowAction();
                    item.LostKeyboardFocus += (_, _) => HideAction();
                    action.GotKeyboardFocus += (_, _) => ShowAction();
                    action.LostKeyboardFocus += (_, _) => HideAction();
                }
                entry = root;
            }
            else
            {
                var row = new DockPanel { Margin = new Thickness(2, 0, 2, 0) };
                if (folder && Selecting)
                {
                    var mark = Symbol(selected ? "\uE73A" : "\uE739", 17);
                    mark.SetResourceReference(TextBlock.ForegroundProperty, selected ? "AccentInkBrush" : "MutedBrush");
                    mark.Margin = new Thickness(0, 0, 8, 0);
                    SetDock(mark, Dock.Left);
                    row.Children.Add(mark);
                }
                var icon = FileFace(kind, 42, pinned, bound);
                icon.Width = 96;
                icon.Height = 54;
                icon.Margin = new Thickness(0, 0, 14, 0);
                if (folder && Selecting && selected)
                {
                    icon.SetResourceReference(Border.BorderBrushProperty, "AccentBrush");
                    icon.BorderThickness = new Thickness(1.5);
                }
                SetDock(icon, Dock.Left);
                row.Children.Add(icon);
                var text = new StackPanel { VerticalAlignment = VerticalAlignment.Center };
                var title = Label(name, 14);
                title.Margin = new Thickness(0, 0, 0, 4);
                text.Children.Add(title);
                var info = Label(Info(n), 12.5, "MutedBrush");
                info.Margin = new Thickness(0);
                text.Children.Add(info);
                row.Children.Add(text);
                item = DriveButton(row, Open);
                item.Padding = new Thickness(10, 7, 10, 7);
                item.Margin = new Thickness(0, 0, 0, 4);
                item.ToolTip = (name + "\n" + Info(n)).Trim();
                AutomationProperties.SetName(item, name);
                entry = item;
            }
            if (folder)
            {
                if (!Selecting)
                {
                    item.ContextMenu = new ContextMenu();
                    item.ContextMenu.SetResourceReference(FrameworkElement.StyleProperty, "DarkContextMenu");
                    item.ContextMenuOpening += async (_, e) => { e.Handled = true; await Menu(n); };
                }
            }
            item.IsEnabled = folder || (!Selecting && kind == "video");
            panel.Children.Add(entry);
        }
        panel.VerticalAlignment = VerticalAlignment.Top;
        if (shown == 0)
        {
            _scroll.Content = EmptyState(filter);
        }
        else
        {
            _scroll.Content = panel;
        }
        _more.Visibility = Current.Cursor == null ? Visibility.Collapsed : Visibility.Visible;
        var field = Current.Sort switch { "modified" => "修改时间", "size" => "大小", _ => "名称" };
        _previous.Visibility = Current.Pages.Count > 1 ? Visibility.Visible : Visibility.Collapsed;
        var count = filter.Length > 0 || _hidden.Count != 0 ? $"本页匹配 {shown} 项" : $"{shown} 项";
        var page = Current.Pages.Count > 1 || Current.Cursor != null ? $"第 {Current.Pages.Count} 页 · " : "";
        _status.Text = $"{page}{count}  ·  按{field}{(Current.Descending ? "降序" : "升序")}";
        if (Selecting)
        {
            _createSelection.IsEnabled = _selection.Count > 0;
            _createSelection.Content = $"创建媒体库（{_selection.Count}）";
            _status.Text = $"已选 {_selection.Count} 个文件夹 · 点击文件夹切换选择";
        }
    }

    private FrameworkElement EmptyState(string filter)
    {
        var panel = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 70, 0, 0), MaxWidth = 420 };
        var filtering = filter.Length > 0 || _hidden.Count != 0;
        var icon = Symbol(filtering ? SearchGlyph : FolderGlyph, 28);
        icon.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
        icon.HorizontalAlignment = HorizontalAlignment.Center;
        panel.Children.Add(icon);
        var title = Label(filtering ? "没有找到匹配的文件" : "这个文件夹是空的", 15.5, "TextBrush", true);
        title.HorizontalAlignment = HorizontalAlignment.Center;
        title.TextAlignment = TextAlignment.Center;
        title.Margin = new Thickness(0, 12, 0, 0);
        panel.Children.Add(title);
        var hint = Muted(filtering ? "试试其他关键词，或清除当前筛选。" : "这个目录里没有可显示的文件。", 13);
        hint.HorizontalAlignment = HorizontalAlignment.Center;
        hint.TextAlignment = TextAlignment.Center;
        hint.TextWrapping = TextWrapping.Wrap;
        hint.TextTrimming = TextTrimming.None;
        hint.Margin = new Thickness(0, 6, 0, 12);
        panel.Children.Add(hint);
        if (filtering)
        {
            var clear = ActionButton("清除筛选", () =>
            {
                _hidden.Clear();
                _search.Clear();
                Render();
                return Task.CompletedTask;
            });
            clear.HorizontalAlignment = HorizontalAlignment.Center;
            clear.Padding = new Thickness(14, 5, 14, 5);
            clear.FontSize = 12.5;
            panel.Children.Add(clear);
        }
        return panel;
    }

    private async Task Menu(JsonElement node, bool toolbar = false, FrameworkElement? anchor = null)
    {
        try
        {
            var home = await Call(new { op = "home" });
            if (!IsLoaded) return;
            var menu = Popup();
            if (toolbar)
            {
                menu.PlacementTarget = _options;
                menu.Placement = PlacementMode.Bottom;
                _options.ContextMenu = menu;
                menu.Closed += (_, _) => _options.ContextMenu = null;
            }
            else if (anchor != null)
            {
                menu.PlacementTarget = anchor;
                menu.Placement = PlacementMode.Bottom;
            }
            if (!Same(node, Current.Node))
                MenuCommand(menu, "打开文件夹", () => Enter(node), FolderGlyph);
            else if (!Selecting)
                MenuCommand(menu, "选择文件夹", StartSelection, "\uE762");
            var pin = home.Rows("shortcuts").FirstOrDefault(s => Same(s.GetProperty("node"), node));
            if (pin.ValueKind == JsonValueKind.Undefined)
                MenuCommand(menu, "固定到首页", async () => { await Call(new { op = "pin", node }); await RefreshMarks(); }, "\uE718");
            else
                MenuCommand(menu, "取消固定", async () => { await Call(new { op = "shortcut", id = pin.Id(), action = "remove" }); await RefreshMarks(); }, "\uE77A");
            Divide(menu);
            var bound = home.Rows("libraries").Where(lib => lib.Rows("roots").Any(n => Same(n, node))).ToArray();
            if (bound.Length == 0)
                MenuCommand(menu, "刮削此目录 · 先建库", () => CloudLibraryView.Create(this, node, _open, scrape: true), "\uEB9F");
            foreach (var lib in bound)
                MenuCommand(menu, bound.Length == 1 ? "刮削此目录" : "刮削此目录 · " + lib.Text("name"), async () =>
                {
                    if (await CloudLibraryView.Scrape(this, lib.Id(), node)) _open(lib.Id());
                }, "\uEB9F");
            MenuCommand(menu, "创建媒体库", () => CloudLibraryView.Create(this, node, _open), "\uE710");
            foreach (var lib in home.Rows("libraries"))
            {
                if (lib.Rows("roots").Any(n => Same(n, node)))
                {
                    MenuCommand(menu, "打开媒体库 · " + lib.Text("name"), () => { _open(lib.Id()); return Task.CompletedTask; }, null);
                    MenuCommand(menu, "扫描此目录 · " + lib.Text("name"), async () => { await Call(new { op = "scan", id = lib.Id(), node }); _open(lib.Id()); }, "\uE72C");
                }
                else
                {
                    MenuCommand(menu, "添加到 · " + lib.Text("name"), async () =>
                    {
                        await Call(new { op = "bind", id = lib.Id(), node });
                        await Call(new { op = "scan", id = lib.Id(), node });
                        _open(lib.Id());
                    }, null);
                }
            }
            if (toolbar) ViewOptions(menu);
            menu.IsOpen = true;
        }
        catch (Exception ex) { ShowError(this, ex); }
    }
}
