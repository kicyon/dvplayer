using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Effects;
using DvPlayer.Dialogs;
using DvPlayer.Services;
using static DvPlayer.Views.CloudCatalog;

namespace DvPlayer.Views;

internal sealed class CatalogSearch
{
    internal Border Root { get; }
    internal TextBox Input { get; }

    internal CatalogSearch(string placeholder, double width = double.NaN)
    {
        Root = new Border();
        Root.SetResourceReference(FrameworkElement.StyleProperty, "SearchBoxBorder");
        Root.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
        Root.Width = width;
        Root.HorizontalAlignment = double.IsNaN(width) ? HorizontalAlignment.Stretch : HorizontalAlignment.Left;

        var grid = new Grid();
        var icon = new TextBlock { Text = "\uE721", FontSize = 12.5, Margin = new Thickness(12, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center, HorizontalAlignment = HorizontalAlignment.Left, IsHitTestVisible = false };
        icon.SetResourceReference(TextBlock.FontFamilyProperty, "IconFont");
        icon.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
        grid.Children.Add(icon);

        var hint = new TextBlock { Text = placeholder, FontSize = 13.5, Margin = new Thickness(34, 0, 32, 0), VerticalAlignment = VerticalAlignment.Center, IsHitTestVisible = false };
        hint.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
        grid.Children.Add(hint);

        Input = new TextBox { Padding = new Thickness(34, 8, 32, 8) };
        Input.SetResourceReference(FrameworkElement.StyleProperty, "SearchBoxInput");
        grid.Children.Add(Input);

        var clear = new Button { Content = CloudCatalog.Symbol("\uE711", 10), Width = 24, Height = 24, HorizontalAlignment = HorizontalAlignment.Right, VerticalAlignment = VerticalAlignment.Center, Margin = new Thickness(0, 0, 4, 0), ToolTip = "清除", Visibility = Visibility.Collapsed };
        clear.SetResourceReference(FrameworkElement.StyleProperty, "ToolButton");
        AutomationProperties.SetName(clear, "清除搜索");
        clear.Click += (_, _) => { Input.Clear(); Input.Focus(); };
        grid.Children.Add(clear);

        Input.TextChanged += (_, _) =>
        {
            hint.Visibility = Input.Text.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
            clear.Visibility = Input.Text.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
        };
        Root.Child = grid;
    }

    internal void Clear() => Input.Clear();
}

internal static class CloudCatalog
{
    internal const string CheckGlyph = "\uE73E";
    internal const string ChevronDownGlyph = "\uE70D";
    internal const string ChevronRightGlyph = "\uE76C";
    internal const string MoreGlyph = "\uE712";
    internal const string SearchGlyph = "\uE721";
    internal const string CloseGlyph = "\uE711";
    internal const string CopyGlyph = "\uE8C8";
    internal const string FolderGlyph = "\uE8B7";
    internal const string LockGlyph = "\uE72E";
    internal const string FilterGlyph = "\uE71C";

    internal static string Text(this JsonElement e, string key) => e.GetProperty(key).GetString() ?? "";
    internal static long Id(this JsonElement e) => e.GetProperty("id").GetInt64();
    internal static JsonElement.ArrayEnumerator Rows(this JsonElement e, string key) => e.GetProperty(key).EnumerateArray();
    internal static bool Same(JsonElement a, JsonElement b) => a.Text("source") == b.Text("source") && a.Text("raw") == b.Text("raw");
    internal static JsonElement Root(SourceConfig s) => JsonSerializer.SerializeToElement(new
    {
        source = s.Id, raw = string.IsNullOrWhiteSpace(s.RootId) ? "0" : s.RootId,
        name = s.Name, kind = "folder", itemId = s.Id + ":root", size = 0, modified = 0
    });

    private static readonly JsonSerializerOptions Options = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull
    };

    internal static Task<JsonElement> Call(object query)
    {
        var settings = AppServices.Instance.Settings;
        var payload = new
        {
            query, dir = Path.GetDirectoryName(AppSettings.FilePath),
            sources = settings.Sources.Where(s => s.Kind is "p115" or "quark")
                .Select(s => new { s.Id, s.Kind, s.Name, s.Base, s.Proxy, s.Credential }).ToArray(),
            tmdbKey = settings.TmdbApiKey, proxy = settings.TmdbProxy, prefs = settings.ScrapePreferences
        };
        return Task.Run(() =>
        {
            using var doc = JsonDocument.Parse(MediaCore.CatalogCall(JsonSerializer.Serialize(payload, Options)));
            var root = doc.RootElement;
            if (!root.GetProperty("ok").GetBoolean()) throw new InvalidOperationException(root.Text("error"));
            var queryJson = JsonSerializer.SerializeToElement(query, Options);
            var op = queryJson.TryGetProperty("op", out var opElement) ? opElement.GetString() : null;
            if (op is "create" or "remove" or "bind" or "unbind" or "match" or "unlock"
                or "pin" or "shortcut" or "savePreferences" or "applyMatch" or "applyPoster"
                or "scan" or "scrape")
            {
                SyncAutoRunner.ScheduleLocalChange();
            }
            return root.GetProperty("data").Clone();
        });
    }

    internal static TextBlock Label(string text, double size = 14, string brush = "TextBrush", bool semibold = false)
    {
        var label = new TextBlock
        {
            Text = text, FontSize = size, VerticalAlignment = VerticalAlignment.Center,
            TextTrimming = TextTrimming.CharacterEllipsis,
        };
        if (semibold) label.FontWeight = FontWeights.SemiBold;
        label.SetResourceReference(TextBlock.ForegroundProperty, brush);
        return label;
    }

    internal static TextBlock Muted(string text, double size = 12.5) => Label(text, size, "MutedBrush");
    internal static TextBlock Faint(string text, double size = 12) => Label(text, size, "FaintBrush");

    internal static string ScanText(bool running, string message, int files, long scraped)
    {
        if (!running)
        {
            return string.IsNullOrWhiteSpace(message) ? "就绪" : message;
        }
        if (message == "正在停止")
        {
            return message;
        }
        if (message == "正在刮削" || scraped > 0)
        {
            return $"正在刮削… · 已处理 {scraped:N0} 项";
        }
        var line = string.IsNullOrWhiteSpace(message) || message == "等待或扫描中" ? "正在扫描目录…" : message;
        return files > 0 ? $"{line} · 已发现 {files:N0} 个视频" : line;
    }

    internal static TextBlock SectionText(string text)
    {
        // 区块标题走 type.section 16（15 是禁用档，见 UI-DESIGN §2）。
        var label = Label(text, 16, "TextBrush", true);
        label.Margin = new Thickness(0, 16, 0, 8);
        return label;
    }

    internal static Button ActionButton(object content, Func<Task> action, bool primary = false)
    {
        var button = new Button { Content = content, Margin = new Thickness(0) };
        button.SetResourceReference(FrameworkElement.StyleProperty, primary ? "AccentButton" : "GhostButton");
        button.Click += async (_, _) =>
        {
            button.IsEnabled = false;
            try { await action(); }
            catch (Exception ex) { ShowError(button, ex); }
            finally { button.IsEnabled = true; }
        };
        return button;
    }

    internal static Button IconButton(string glyph, string name, Func<Task> action)
    {
        var symbol = Symbol(glyph, 14);
        symbol.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        var button = new Button { Content = symbol, Width = 36, Height = 36, Padding = new Thickness(0), ToolTip = name };
        button.SetResourceReference(FrameworkElement.StyleProperty, "ToolButton");
        AutomationProperties.SetName(button, name);
        button.Click += async (_, _) =>
        {
            try { await action(); }
            catch (Exception ex) { ShowError(button, ex); }
        };
        return button;
    }

    internal static Button DriveButton(object content, Func<Task> action)
    {
        var button = ActionButton(content, action);
        button.SetResourceReference(FrameworkElement.StyleProperty, "DriveButton");
        button.Margin = new Thickness(0);
        return button;
    }

    internal static Button CardButton(object content, Func<Task> action)
    {
        var button = ActionButton(content, action);
        button.SetResourceReference(FrameworkElement.StyleProperty, "CatalogCardButton");
        button.Margin = new Thickness(0);
        button.HorizontalContentAlignment = HorizontalAlignment.Stretch;
        return button;
    }

    internal static CheckBox Check(string label, bool isChecked = false)
    {
        var check = new CheckBox { Content = label, IsChecked = isChecked };
        check.SetResourceReference(FrameworkElement.StyleProperty, "CatalogCheck");
        return check;
    }

    internal static TextBlock Symbol(string glyph, double size = 16)
    {
        var icon = new TextBlock
        {
            FontFamily = new FontFamily("Segoe Fluent Icons, Segoe MDL2 Assets"),
            FontSize = size, Text = glyph, HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
        };
        icon.SetResourceReference(TextBlock.ForegroundProperty, "TextBrush");
        return icon;
    }

    private const string MoviePath = "M4 2h16a2 2 0 0 1 2 2v16a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2z M7 2v20 M17 2v20 M2 12h20 M2 7h5 M2 17h5 M17 17h5 M17 7h5";
    private const string TvPath = "M4 3h16a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z M8 21h8 M12 17v4";
    private const string HomePath = "M3 10.5 12 3l9 7.5 M5 9.5V21h14V9.5";
    private const string QuestionPath = "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18z M9.5 9.5a2.5 2.5 0 1 1 3.6 2.2c-.7.4-1.1.9-1.1 1.8 M12 16.5h.01";
    private const string AlertPath = "M12 21a9 9 0 1 0 0-18 9 9 0 0 0 0 18z M12 8v5 M12 16.5h.01";
    private const string FolderPath = "M3 6a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6z";

    internal static System.Windows.Shapes.Path GlyphPath(string kind, double size, string brush = "FaintBrush", bool error = false)
    {
        var data = error ? AlertPath : kind switch
        {
            "movie" => MoviePath,
            "tv" => TvPath,
            "home" => HomePath,
            "folder" => FolderPath,
            _ => QuestionPath,
        };
        var icon = new System.Windows.Shapes.Path
        {
            Data = Geometry.Parse(data), Width = size, Height = size, Stretch = Stretch.Uniform,
            StrokeThickness = 1.6, StrokeStartLineCap = PenLineCap.Round,
            StrokeEndLineCap = PenLineCap.Round, StrokeLineJoin = PenLineJoin.Round,
            HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center,
            IsHitTestVisible = false,
        };
        icon.SetResourceReference(System.Windows.Shapes.Shape.StrokeProperty, brush);
        return icon;
    }

    internal static StackPanel Placeholder(string kind, string? caption = null, bool error = false, double iconSize = 38, bool dim = false)
    {
        var panel = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
        var icon = GlyphPath(kind, iconSize, error ? "MutedBrush" : "FaintBrush", error);
        if (dim) icon.Opacity = 0.35;
        panel.Children.Add(icon);
        if (!string.IsNullOrEmpty(caption))
        {
            var text = Label(caption, 12, error ? "MutedBrush" : "FaintBrush");
            text.HorizontalAlignment = HorizontalAlignment.Center;
            text.TextAlignment = TextAlignment.Center;
            text.TextWrapping = TextWrapping.Wrap;
            text.TextTrimming = TextTrimming.None;
            text.Margin = new Thickness(0, 8, 0, 0);
            panel.Children.Add(text);
        }
        return panel;
    }

    internal static void ClipRounded(FrameworkElement element, double radius)
    {
        void Apply()
        {
            if (element.ActualWidth <= 0 || element.ActualHeight <= 0) return;
            element.Clip = new RectangleGeometry(new Rect(0, 0, element.ActualWidth, element.ActualHeight), radius, radius);
        }
        element.SizeChanged += (_, _) => Apply();
        Apply();
    }

    internal static ContextMenu Menu()
    {
        var menu = new ContextMenu();
        menu.SetResourceReference(FrameworkElement.StyleProperty, "DarkContextMenu");
        return menu;
    }

    internal static MenuItem MenuCommand(ItemsControl menu, string text, Func<Task>? action, string? glyph = null, bool danger = false)
    {
        var item = new MenuItem { Header = text };
        item.SetResourceReference(FrameworkElement.StyleProperty, "DarkMenuItem");
        if (glyph != null) item.Icon = Symbol(glyph, 13);
        if (danger) item.SetResourceReference(Control.ForegroundProperty, "DangerBrush");
        if (action != null)
            item.Click += async (_, _) => { try { await action(); } catch (Exception ex) { ShowError(item, ex); } };
        menu.Items.Add(item);
        return item;
    }

    internal static MenuItem MenuSubmenu(ItemsControl menu, string text, string? glyph = null)
    {
        var item = new MenuItem { Header = text };
        item.SetResourceReference(FrameworkElement.StyleProperty, "DarkMenuItem");
        if (glyph != null) item.Icon = Symbol(glyph, 13);
        menu.Items.Add(item);
        return item;
    }

    internal static void MenuSeparator(ItemsControl menu)
    {
        var line = new Separator();
        line.SetResourceReference(FrameworkElement.StyleProperty, "DarkMenuSeparator");
        menu.Items.Add(line);
    }

    internal static FrameworkElement FileIcon(string kind, double size)
    {
        if (kind is not ("folder" or "video"))
            return Symbol(kind switch { "audio" => "\uE8D6", "image" => "\uEB9F", "subtitle" => "\uE7F0", _ => "\uE8A5" }, size * .7);
        var image = new Image { Width = size, Height = size, HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center };
        image.SetResourceReference(Image.SourceProperty, kind == "folder" ? "DriveFolder" : "DriveVideo");
        return image;
    }

    internal static Border FileFace(string kind, double size, bool pinned, bool bound)
    {
        var face = new Border
        {
            CornerRadius = new CornerRadius(12), Background = null,
            BorderThickness = new Thickness(1), Child = FileIcon(kind, size),
            SnapsToDevicePixels = true,
        };
        face.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
        face.SetResourceReference(Border.BorderBrushProperty, "LineBrush");
        if (pinned || bound)
        {
            var content = new Grid();
            var icon = face.Child;
            face.Child = content;
            content.Children.Add(icon);
            var marks = new StackPanel
            {
                Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Top,
                HorizontalAlignment = HorizontalAlignment.Left, Margin = new Thickness(8),
            };
            void Badge(string glyph, string label)
            {
                var box = new Border
                {
                    CornerRadius = new CornerRadius(6), Padding = new Thickness(5, 2, 5, 2),
                    Margin = new Thickness(0, 0, 4, 0), ToolTip = label,
                    Background = null,
                };
                box.SetResourceReference(Border.BackgroundProperty, "SurfaceHoverBrush");
                var row = new StackPanel { Orientation = Orientation.Horizontal };
                var mark = Symbol(glyph, 10);
                mark.SetResourceReference(TextBlock.ForegroundProperty, "AccentInkBrush");
                row.Children.Add(mark);
                var text = Label(label, 10, "MutedBrush");
                text.Margin = new Thickness(3, 0, 0, 0);
                row.Children.Add(text);
                box.Child = row;
                marks.Children.Add(box);
            }
            if (pinned) Badge("\uE718", "已固定");
            if (bound) Badge("\uE8F1", "已入库");
            content.Children.Add(marks);
        }
        return face;
    }

    internal static Button FileTile(string kind, string title, Func<Task> open, string? subtitle = null,
        bool pinned = false, bool bound = false)
    {
        var body = new StackPanel();
        var face = FileFace(kind, 56, pinned, bound);
        face.HorizontalAlignment = HorizontalAlignment.Stretch;
        face.SizeChanged += (_, e) =>
        {
            if (e.WidthChanged) face.Height = Math.Max(76, e.NewSize.Width / 2);
        };
        body.Children.Add(face);
        var name = Label(title, 12.5, "TextBrush");
        name.Margin = new Thickness(2, 7, 0, 1);
        name.TextTrimming = TextTrimming.CharacterEllipsis;
        body.Children.Add(name);
        var detail = Label(subtitle ?? "", 10.5, "FaintBrush");
        detail.Margin = new Thickness(2, 1, 0, 0);
        detail.MinHeight = 14;
        detail.TextTrimming = TextTrimming.CharacterEllipsis;
        body.Children.Add(detail);
        var button = DriveButton(body, open);
        button.Margin = new Thickness(0, 0, 16, 4);
        button.ToolTip = title;
        AutomationProperties.SetName(button, title);
        return button;
    }

    internal static void ShowError(DependencyObject owner, Exception ex)
    {
        var window = Window.GetWindow(owner) ?? Application.Current.MainWindow;
        ConfirmDialog.Alert(window, "网盘媒体库", ex.Message);
    }

    internal static Window Dialog(DependencyObject owner, string title, Panel panel, double width = 560)
    {
        var scroll = new ScrollViewer
        {
            Content = panel, VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            FocusVisualStyle = null,
        };
        var window = DialogWindow(owner, title, scroll, width);
        window.SizeToContent = SizeToContent.Height;
        return window;
    }

    private static bool InsideInteractive(DependencyObject? node)
    {
        while (node is not null)
        {
            if (node is ButtonBase or TextBoxBase or Selector or RangeBase or Thumb or ScrollBar)
                return true;
            node = VisualTreeHelper.GetParent(node);
        }
        return false;
    }

    internal static Window DialogWindow(DependencyObject owner, string title, UIElement content, double width, bool fill = false)
    {
        var window = new Window
        {
            Owner = Window.GetWindow(owner), Title = title, Width = width,
            WindowStyle = WindowStyle.None, AllowsTransparency = true, Background = Brushes.Transparent,
            ResizeMode = ResizeMode.NoResize, WindowStartupLocation = WindowStartupLocation.CenterOwner,
            ShowInTaskbar = false, SizeToContent = SizeToContent.Manual,
            MaxHeight = SystemParameters.WorkArea.Height * .92,
            UseLayoutRounding = true, SnapsToDevicePixels = true,
        };
        window.SetResourceReference(Control.ForegroundProperty, "TextBrush");
        window.SetResourceReference(Control.FontFamilyProperty, "AppFont");

        var card = new Border
        {
            BorderThickness = new Thickness(1), CornerRadius = new CornerRadius(14),
            Margin = new Thickness(24),
            Effect = new DropShadowEffect { BlurRadius = 26, ShadowDepth = 0, Opacity = .35, Color = Colors.Black },
        };
        card.SetResourceReference(Border.BackgroundProperty, "SurfaceBrush");
        card.SetResourceReference(Border.BorderBrushProperty, "LineBrush");

        var inner = new Grid();
        inner.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        inner.RowDefinitions.Add(new RowDefinition { Height = fill ? new GridLength(1, GridUnitType.Star) : GridLength.Auto });
        var header = new Grid { Margin = new Thickness(24, 16, 14, 8) };
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        header.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        var heading = new TextBlock
        {
            Text = title, FontSize = 18, FontWeight = FontWeights.SemiBold,
            VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis,
        };
        heading.SetResourceReference(TextBlock.FontFamilyProperty, "DisplayFont");
        heading.SetResourceReference(TextBlock.ForegroundProperty, "TextBrush");
        header.Children.Add(heading);
        var closeIcon = Symbol(CloseGlyph, 11);
        closeIcon.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
        var close = new Button { Content = closeIcon, Width = 32, Height = 32, ToolTip = "关闭" };
        close.SetResourceReference(FrameworkElement.StyleProperty, "ToolButton");
        AutomationProperties.SetName(close, "关闭");
        close.Click += (_, _) => window.Close();
        Grid.SetColumn(close, 1);
        header.Children.Add(close);
        inner.Children.Add(header);
        var body = new Border { Padding = new Thickness(24, 4, 24, 22), Child = content };
        Grid.SetRow(body, 1);
        inner.Children.Add(body);
        card.Child = inner;
        var outer = new Grid();
        outer.Children.Add(card);
        window.Content = outer;

        window.PreviewMouseLeftButtonDown += (_, e) =>
        {
            if (e.ChangedButton != MouseButton.Left) return;
            if (e.OriginalSource is DependencyObject source && InsideInteractive(source)) return;
            try { window.DragMove(); }
            catch (InvalidOperationException) { }
        };
        window.KeyDown += (_, e) =>
        {
            if (e.Key == Key.Escape && !e.Handled)
            {
                e.Handled = true;
                window.Close();
            }
        };
        return window;
    }
}

public partial class LibrariesPage
{
    private int _catalogGeneration;
    private bool _catalogFromWall;

    private bool _initialScopeOpened;

    internal void OpenSourceHome(string? id)
    {
        _initialScopeOpened = true;
        var source = AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Id == id);
        var cloud = source?.Kind is "p115" or "quark";
        _catalogScope = cloud ? source!.Id : null;
        SetCloudHomeChrome(cloud);
        EnsureHomeScope(id);
        if (!cloud)
        {
            SelectMediaTab();
            if (id is null || id == "all")
                _ = RefreshCatalogHomeAsync();
            else
            {
                CatalogHome.Children.Clear();
                ClearCloudLibraryCards();
            }
            return;
        }
        _ = RouteSourceHomeAsync(source!);
    }

    /// <summary>云盘账号首页只保留账号自己的继续观看、媒体库、文件和快捷目录。</summary>
    private void SetCloudHomeChrome(bool cloud)
    {
        HeroShell.Visibility = cloud ? Visibility.Collapsed : Visibility.Visible;
        HeroPlaceholder.Visibility = cloud ? Visibility.Collapsed : Visibility.Visible;
        MyMediaHeader.Visibility = Visibility.Visible;
        MyMediaRow.Visibility = Visibility.Visible;
        OverviewContent.Margin = new Thickness(32, cloud ? 78 : 26, 32, 44);
    }
    private long? _catalogLibraryId;
    private string? _catalogLibraryTitle;

    private void OpenCloudBrowser(JsonElement root) => ShowCatalog(new CloudExplorer(root, CloseCatalog, id => OpenCatalogLibrary(id)));
    private void OpenCatalogLibrary(long id, string? title = null)
    {
        _catalogLibraryTitle = title ?? _catalogLibraryTitle;
        ShowCatalog(new CatalogBrowseView(
            id, CloseCatalog, libraryId => OpenCatalogManager(libraryId),
            itemId => NavigationService?.Navigate(new SeriesPage(itemId)), title));
    }
    private void OpenCatalogManager(long id, string? title = null)
    {
        _catalogLibraryId = id;
        _catalogLibraryTitle = title ?? _catalogLibraryTitle;
        ShowCatalog(new CloudLibraryView(
            id, () => OpenCatalogLibrary(id, _catalogLibraryTitle), OpenCloudBrowser));
    }

    internal CloudExplorer? CurrentCloudExplorer => CatalogHost.Content as CloudExplorer;
    internal CloudLibraryView? CurrentCloudLibrary => CatalogHost.Content as CloudLibraryView;

    internal bool OpenCloudBrowserForShot()
    {
        var source = AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Kind is "p115" or "quark");
        if (source is null) return false;
        OpenCloudBrowser(CloudCatalog.Root(source));
        return true;
    }

    internal async Task<bool> OpenFirstCloudLibraryForShotAsync()
    {
        var data = await CloudCatalog.Call(new { op = "home" });
        var lib = data.Rows("libraries").FirstOrDefault();
        if (lib.ValueKind == JsonValueKind.Undefined) return false;
        OpenCatalogLibrary(lib.Id(), lib.Text("name"));
        await Task.Delay(3500);
        return true;
    }

    internal async Task<bool> OpenFirstCloudLibraryManagerForShotAsync()
    {
        var data = await CloudCatalog.Call(new { op = "home" });
        var lib = data.Rows("libraries").FirstOrDefault();
        if (lib.ValueKind == JsonValueKind.Undefined) return false;
        OpenCatalogManager(lib.Id(), lib.Text("name"));
        await Task.Delay(3000);
        return true;
    }

    internal async Task<bool> OpenFirstCloudDetailForShotAsync()
    {
        var data = await CloudCatalog.Call(new { op = "home" });
        var lib = data.Rows("libraries").FirstOrDefault();
        if (lib.ValueKind == JsonValueKind.Undefined) return false;
        var libId = lib.Id();
        var result = await Task.Run(() => AppServices.Instance.Core?.Discover(
            "", Array.Empty<string>(), new[] { "catalog:" + libId }, 0, 1));
        var item = result?.Data?.Items.FirstOrDefault();
        if (item is null) return false;
        NavigationService?.Navigate(new SeriesPage(item.Id));
        await Task.Delay(3000);
        return true;
    }

    internal Task ShowScrapePrefsForShotAsync(string path) =>
        _catalogLibraryId is long id ? ScrapePreferencesDialog.ShowLibraryForShotAsync(this, id, path) : Task.CompletedTask;

    internal Task ShowCreateDialogForShotAsync(string path)
    {
        var source = AppServices.Instance.Settings.Sources.FirstOrDefault(s => s.Kind is "p115" or "quark");
        return source is null ? Task.CompletedTask : CloudLibraryView.Create(this, CloudCatalog.Root(source), _ => { }, null, false, path);
    }

    private void ShowCatalog(FrameworkElement view)
    {
        if (CatalogHost.Content == null) _catalogFromWall = MyMediaRoot.Visibility == Visibility.Visible;
        _heroTimer.Stop();
        OverviewPanel.Visibility = MyMediaRoot.Visibility = BrowseRoot.Visibility = Visibility.Collapsed;
        CatalogHost.Content = view;
        CatalogHost.Visibility = Visibility.Visible;
        UpdateTopBar();
    }

    private void CloseCatalog()
    {
        SelectMediaTab();
        if (_catalogFromWall) ShowMyMedia(true);
        _ = RefreshCatalogHomeAsync();
    }

    private async Task RefreshCatalogHomeAsync()
    {
        int generation = ++_catalogGeneration;
        CatalogHome.Children.Clear();
        CatalogWall.Children.Clear();
        var last = AppServices.Instance.Settings.LastSourceId;
        if (_catalogScope is null && last != "all" && last != MainWindow.ScopeAll)
        {
            ClearCloudLibraryCards();
            return;
        }
        if (!AppServices.Instance.Settings.Sources.Any(s => s.Kind is "p115" or "quark"))
        {
            ClearCloudLibraryCards();
            return;
        }
        try
        {
            var data = await Call(new { op = "home" });
            if (generation != _catalogGeneration) return;
            RenderCatalogHome(data, ScopedLibraries(data).ToArray());
        }
        catch (Exception ex)
        {
            if (generation == _catalogGeneration)
            {
                var error = Label("无法读取自建库：" + ex.Message, 13, "MutedBrush");
                error.Margin = new Thickness(0, 8, 0, 0);
                CatalogHome.Children.Add(error);
            }
        }
    }

    private void ManageShortcuts(JsonElement[] shortcuts)
    {
        var panel = new StackPanel();
        var dialog = Dialog(this, "管理快捷文件夹", panel, 620);
        void Render(JsonElement[] entries)
        {
            panel.Children.Clear();
            foreach (var s in entries)
            {
                var card = new StackPanel { Margin = new Thickness(0, 0, 0, 12) };
                var name = new TextBox { Text = s.Text("name"), Margin = new Thickness(0, 0, 0, 8) };
                name.SetResourceReference(FrameworkElement.StyleProperty, "Input");
                card.Children.Add(name);
                var actions = new WrapPanel();
                void Add(string label, string action) => actions.Children.Add(ActionButton(label, async () =>
                {
                    await Call(new { op = "shortcut", id = s.Id(), action, name = name.Text });
                    Render((await Call(new { op = "home" })).Rows("shortcuts").ToArray());
                }));
                Add("改名", "rename"); Add("上移", "up"); Add("下移", "down");
                if (s.GetProperty("hidden").GetBoolean()) Add("显示", "show"); else Add("隐藏", "hide");
                var shortcut = s;
                var rebind = ActionButton("重新绑定…", () =>
                {
                    CloudLibraryView.PickDirectory(dialog, chosen =>
                    {
                        _ = Task.Run(async () =>
                        {
                            try
                            {
                                await Call(new { op = "shortcut", id = shortcut.Id(), action = "rebind", node = chosen });
                                var home = await Call(new { op = "home" });
                                await Dispatcher.InvokeAsync(() => Render(home.Rows("shortcuts").ToArray()));
                            }
                            catch (Exception ex)
                            {
                                await Dispatcher.InvokeAsync(() => ShowError(dialog, ex));
                            }
                        });
                    }, shortcut.GetProperty("node").Text("source"));
                    return Task.CompletedTask;
                });
                rebind.Padding = new Thickness(11, 5, 11, 5);
                rebind.FontSize = 12.5;
                rebind.Margin = new Thickness(0, 0, 6, 0);
                actions.Children.Add(rebind);
                Add("取消固定", "remove");
                foreach (FrameworkElement button in actions.Children)
                {
                    if (button is Button b)
                    {
                        b.Padding = new Thickness(11, 5, 11, 5);
                        b.FontSize = 12.5;
                        b.Margin = new Thickness(0, 0, 6, 0);
                    }
                }
                card.Children.Add(actions);
                panel.Children.Add(card);
            }
            if (entries.Length == 0) dialog.Close();
        }
        Render(shortcuts);
        dialog.ShowDialog();
    }
}
