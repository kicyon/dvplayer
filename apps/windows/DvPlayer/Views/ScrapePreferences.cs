using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Controls.Primitives;
using DvPlayer.Services;
using static DvPlayer.Views.CloudCatalog;

namespace DvPlayer.Views;

internal static class ScrapePreferencesDialog
{
    internal static bool AutoNew => !AppServices.Instance.Settings.ScrapePreferences.TryGetValue("autoNew", out var value) || value.ValueKind == JsonValueKind.True;

    internal static void Global(FrameworkElement owner) => Edit(owner, null, default);

    internal static void GlobalForShot(FrameworkElement owner, string path) => Edit(owner, null, default, path);

    internal static async Task ShowLibraryForShotAsync(FrameworkElement owner, long id, string path)
    {
        var data = await Call(new { op = "preferences", id });
        if (owner.IsLoaded) Edit(owner, id, data, path);
    }

    internal static async Task EditLibrary(FrameworkElement owner, long id)
    {
        var data = await Call(new { op = "preferences", id });
        if (owner.IsLoaded) Edit(owner, id, data);
    }

    private static void Edit(FrameworkElement owner, long? id, JsonElement data, string? shotPath = null)
    {
        var settings = AppServices.Instance.Settings;
        // 内容分两块：分组卡区域进 ScrollViewer（端内既有长对话框口径，同
        // 云盘库对话框 Dialog()：垂直 Auto、水平 Disabled），动作行用 DockPanel
        // 钉底常显可达——旧形态整包进滚动区，小屏上五组卡后内容变高，保存按钮
        // 被顶出视口。
        var scroll = new ScrollViewer
        {
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            FocusVisualStyle = null,
        };
        var actions = new StackPanel { Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Right, Margin = new Thickness(0, 18, 0, 0) };
        var root = new DockPanel();
        DockPanel.SetDock(actions, Dock.Bottom);
        root.Children.Add(actions);
        root.Children.Add(scroll);
        // fill: true 让 body 行用 Star 高度（CloudMatchDialog 滚动对话框同口径）：
        // 窗口被 MaxHeight 压缩后 Star 行拿剩余高度，ScrollViewer 才会受约束出
        // 滚动条；Auto 行不收缩，滚动区会整体溢出视口（保存按钮被裁的根因）。
        var dialog = DialogWindow(owner, id == null ? "自动刮削与图片偏好" : "媒体库刮削设置", root, 660, fill: true);
        dialog.SizeToContent = SizeToContent.Height;
        var prefs = id == null ? JsonSerializer.SerializeToElement(settings.ScrapePreferences) : data.GetProperty("prefs");
        // 分组卡容器：每组一张 PanelCard（和设置页卡片同款式：圆角 14 + 内衬
        // cardPad + 描边），组题用 SectionText；分组语义跟手机端同型。
        var fields = new StackPanel();
        var values = new Dictionary<string, Func<object>>();
        (Border Card, StackPanel Rows) AddCard(string title)
        {
            var card = new Border();
            card.SetResourceReference(FrameworkElement.StyleProperty, "PanelCard");
            var rows = new StackPanel();
            var head = SectionText(title);
            head.Margin = new Thickness(0, 0, 0, 6);
            rows.Children.Add(head);
            card.Child = rows;
            return (card, rows);
        }
        // 开关类统一胶囊开关（和设置页 Switch 样式同源：轨 44×26、旋钮 20，
        // 三端口径一致）：左标签右开关，和 macOS DvSwitchStyle 同形态。
        ToggleButton SwitchRow(Panel target, string label, bool isChecked)
        {
            var row = new Grid { Margin = new Thickness(0, 5, 0, 5) };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            var text = Label(label, 14);
            text.TextWrapping = TextWrapping.Wrap;
            Grid.SetColumn(text, 0);
            var sw = new ToggleButton { IsChecked = isChecked, VerticalAlignment = VerticalAlignment.Center };
            sw.SetResourceReference(FrameworkElement.StyleProperty, "Switch");
            Grid.SetColumn(sw, 1);
            row.Children.Add(text);
            row.Children.Add(sw);
            target.Children.Add(row);
            return sw;
        }
        void Flag(Panel target, string key, string label)
        {
            var sw = SwitchRow(target, label, !prefs.TryGetProperty(key, out var v) || v.ValueKind == JsonValueKind.True);
            values[key] = () => sw.IsChecked == true;
        }
        void Select(Panel target, string key, string label, string initial, params (string Key, string Label)[] options)
        {
            var row = new Grid { Margin = new Thickness(0, 5, 0, 5) };
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(160) });
            row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            row.Children.Add(Label(label, 14));
            var current = prefs.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() ?? initial : initial;
            var combo = new ComboBox
            {
                ItemsSource = options.Select(o => o.Label).ToArray(),
                SelectedIndex = Math.Max(0, Array.FindIndex(options, o => o.Key == current)),
                Height = 34, MinWidth = 210, MaxWidth = 320, HorizontalAlignment = HorizontalAlignment.Left,
            };
            combo.SetResourceReference(FrameworkElement.StyleProperty, "Select");
            Grid.SetColumn(combo, 1);
            row.Children.Add(combo);
            target.Children.Add(row);
            values[key] = () => options[combo.SelectedIndex].Key;
        }

        ToggleButton? online = null, inherit = null;
        if (id != null)
        {
            var (scopeCard, scope) = AddCard("本库覆盖");
            online = SwitchRow(scope, "允许这个库自动联网刮削", data.GetProperty("online").GetBoolean());
            online.IsEnabled = !data.GetProperty("home").GetBoolean();
            inherit = SwitchRow(scope, "使用全局偏好", data.GetProperty("inherit").GetBoolean());
            fields.Children.Add(scopeCard);
            fields.Visibility = inherit.IsChecked == true ? Visibility.Collapsed : Visibility.Visible;
            inherit.Checked += (_, _) => fields.Visibility = Visibility.Collapsed;
            inherit.Unchecked += (_, _) => fields.Visibility = Visibility.Visible;
        }

        var (autoCard, autoRows) = AddCard("自动刮削");
        if (id == null) Flag(autoRows, "autoNew", "新建电影、剧集或混合库时默认勾选联网刮削");
        Flag(autoRows, "autoAdded", "扫描后自动补充新增资源的资料");
        fields.Children.Add(autoCard);

        var (prioCard, prioRows) = AddCard("刮削优先级");
        Select(prioRows, "read", "保存资料的范围", "low", ("low", "只记身份，打开时再取详情"), ("full", "扫描时取详情、海报和剧照"));
        Flag(prioRows, "nfo", "优先读取网盘同目录的 NFO");
        Flag(prioRows, "localPoster", "优先使用同目录的海报");
        Flag(prioRows, "skipLocked", "批量刮削时跳过已锁定的匹配");
        fields.Children.Add(prioCard);

        var (langCard, langRows) = AddCard("标题和语言");
        Select(langRows, "language", "标题和简介", "zh-CN", ("zh-CN", "简体中文"), ("zh-TW", "繁体中文"), ("en-US", "英语"), ("ja-JP", "日语"), ("ko-KR", "韩语"));
        (string, string)[] languages = [("zh", "中文"), ("en", "英语"), ("ja", "日语"), ("ko", "韩语"), ("original", "作品原语言"), ("any", "不限语言")];
        Select(langRows, "posterLanguage", "首选海报", "zh", languages);
        Select(langRows, "fallback", "备用海报", "en", languages);
        Select(langRows, "last", "均无匹配时", "original", ("original", "优先作品原语言"), ("any", "不限语言"));
        fields.Children.Add(langCard);

        var (imgCard, imgRows) = AddCard("图片质量");
        (string, string)[] sizes = [("w342", "省流 · 342 px"), ("w500", "标准 · 500 px"), ("w780", "高清 · 780 px"), ("original", "原图")];
        Select(imgRows, "movieSize", "电影海报", "w780", sizes);
        Select(imgRows, "tvSize", "剧集海报", "w780", sizes);
        Select(imgRows, "backdropSize", "背景图", "w1280", ("w780", "780 px"), ("w1280", "1280 px"), ("original", "原图"));
        Select(imgRows, "stillSize", "分集缩略图", "w300", ("w185", "185 px"), ("w300", "300 px"), ("original", "原图"));
        var note = Faint("图片宽度取决于原图。偏好在下次刮削时生效。", 12.5);
        note.Margin = new Thickness(0, 10, 0, 0);
        note.TextWrapping = TextWrapping.Wrap;
        note.TextTrimming = TextTrimming.None;
        imgRows.Children.Add(note);
        fields.Children.Add(imgCard);
        scroll.Content = fields;

        var cancel = ActionButton("取消", () => { dialog.Close(); return Task.CompletedTask; });
        cancel.Padding = new Thickness(14, 8, 14, 8);
        cancel.Margin = new Thickness(0, 0, 8, 0);
        actions.Children.Add(cancel);
        var save = ActionButton("保存", async () =>
        {
            var saved = values.ToDictionary(p => p.Key, p => JsonSerializer.SerializeToElement(p.Value()));
            if (id == null)
            {
                settings.ScrapePreferences = saved;
                settings.Save();
            }
            else
            {
                await Call(new { op = "savePreferences", id, online = online!.IsChecked == true, inherit = inherit!.IsChecked == true, prefs = saved });
            }
            dialog.DialogResult = true;
        }, true);
        save.Padding = new Thickness(16, 8, 16, 8);
        actions.Children.Add(save);
        if (shotPath != null)
        {
            dialog.Loaded += async (_, _) =>
            {
                await Task.Delay(600);
                if (dialog.Content is FrameworkElement content) UiCapture.Save(content, shotPath);
                dialog.Close();
            };
        }
        dialog.ShowDialog();
    }
}
