using System.ComponentModel;
using System.Globalization;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Shapes;
using DvPlayer.Player;
using DvPlayer.Services;

namespace DvPlayer.Views;

/// <summary>
/// 设置页。顶栏下面是分段（通用 / 列表 / 播放 / 关于），
/// 每一项是分组卡片里的一行「标题 + 说明 + 右侧控件」。
/// 媒体源不再混在这里，单独的「媒体源」页管。
/// </summary>
public partial class SettingsPage : Page
{
    private bool _ready;

    /// <summary>字幕样式滑杆正在按设置回填：别把回填当成用户改动。</summary>
    private bool _syncingSubtitleStyle;
    private bool _updateAutoChecked;
    private bool _checkingUpdate;
    private bool _installingUpdate;
    /// <summary>这次更新下载拿得到总字节数吗？拿不到就别画死的 0% 进度条。</summary>
    private bool _updateTotalKnown;
    private UpdateCheckResult? _updateResult;
    private CancellationTokenSource? _traktLogin;

    /// <summary>自定义取色：滑块在程序里赋初值时别当成用户改动。</summary>
    private bool _accentReady;

    /// <summary>取色面板里正在预览的颜色。</summary>
    private Color _accentDraft;

    /// <summary>这次打开面板有没有拖过滑块：没拖过就关掉，不该悄悄改成自定义色。</summary>
    private bool _accentCustomTouched;

    /// <summary>取色面板的宽度，和 XAML 里 Border 的 Width 一致（右对齐时要用）。</summary>
    private const double AccentPopupWidth = 238;

    /// <summary>
    /// 打开设置页时显卡下拉里那一项的值。保存时只有和它不同才写回，
    /// 否则枚举失败（session 0 / 远程会话）时会把已选显卡悄悄清掉。
    /// </summary>
    private string _loadedVideoAdapter = "";

    private readonly System.Windows.Threading.DispatcherTimer _saveTimer = new()
    {
        Interval = TimeSpan.FromMilliseconds(500),
    };

    public SettingsPage()
    {
        InitializeComponent();
        _saveTimer.Tick += (_, _) =>
        {
            _saveTimer.Stop();
            SaveExtras();
        };
        Loaded += OnLoaded;
        Unloaded += OnUnloaded;
    }

    private void OnLoaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;
        AppServices.Instance.ConnectionChanged += OnConnectionChanged;

        // 播放窗是独立窗口：用户可能先在这页停着，再去播放窗改字幕样式。
        // 回到主窗口时重读一次，避免设置页还显示旧值。
        if (Window.GetWindow(this) is { } window)
        {
            window.Activated -= OnWindowActivated;
            window.Activated += OnWindowActivated;
        }

        LoadValues();
        RefreshSourceSummary();
        RefreshTraktState();

        AppVersionText.Text = AppServices.AppVersion;
        CoreVersionText.Text = AppServices.Instance.CoreVersion ?? "未加载";
    }

    private void OnSettingsScrollSizeChanged(object sender, SizeChangedEventArgs e)
    {
        // 内容列最多 880：宽屏居中、窄屏占满。列上的 MaxWidth 只限制上限，
        // 不会把整列居中，所以宽度按视口算，外层 Grid 用 Center 对齐。
        SettingsContent.Width = Math.Min(880, Math.Max(0, e.NewSize.Width));
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        AppServices.Instance.ConnectionChanged -= OnConnectionChanged;

        if (Window.GetWindow(this) is { } window)
        {
            window.Activated -= OnWindowActivated;
        }

        // 还有没来得及写盘的输入：离开页面前补一次。
        if (_saveTimer.IsEnabled)
        {
            _saveTimer.Stop();
            SaveExtras();
        }
    }

    private void OnConnectionChanged(object? sender, EventArgs e) =>
        Dispatcher.BeginInvoke(RefreshSourceSummary);

    private void OnWindowActivated(object? sender, EventArgs e)
    {
        RefreshSubtitleStyleFromSettings();
        LoadDanmakuArea(AppServices.Instance.Settings.DanmakuAreaPercent);
        LoadDanmakuFontSpeed(
            AppServices.Instance.Settings.DanmakuFontScalePercent,
            AppServices.Instance.Settings.DanmakuSpeedPercent);
    }

    private void LoadValues()
    {
        var settings = AppServices.Instance.Settings;

        _ready = false;

        AutoConnectSwitch.IsChecked = settings.AutoConnect;
        TraySwitch.IsChecked = settings.CloseToTray;
        ResolutionSwitch.IsChecked = settings.ShowResolution;
        ResumeSwitch.IsChecked = settings.ResumePlayback;
        PrefetchSwitch.IsChecked = settings.PrefetchNextEpisode;
        ShuffleSwitch.IsChecked = settings.LibraryShuffle;

        switch ((settings.Appearance ?? "system").ToLowerInvariant())
        {
            case "light":
                AppearanceLight.IsChecked = true;
                break;
            case "dark":
                AppearanceDark.IsChecked = true;
                break;
            default:
                AppearanceSystem.IsChecked = true;
                break;
        }

        SelectTag(StartPageBox, settings.StartPage);
        SelectContent(PageSizeBox, settings.PageSize.ToString());
        SelectTag(BufferSizeBox, settings.BufferSizeMb.ToString());
        SelectTag(HdrPeakBox, settings.HdrPeakNits.ToString());
        PlaybackVolumeSlider.Value = Math.Clamp(settings.PlaybackVolume, 0, 100);
        PlaybackVolumeText.Text = $"{(int)Math.Round(PlaybackVolumeSlider.Value)}%";
        RefreshSubtitleStyleFromSettings();
        LoadVideoAdapters();

        DanmakuSwitch.IsChecked = settings.DanmakuEnabled ?? false;
        LoadDanmakuArea(settings.DanmakuAreaPercent);
        LoadDanmakuFontSpeed(
            settings.DanmakuFontScalePercent, settings.DanmakuSpeedPercent);
        TraktEnabledSwitch.IsChecked = settings.TraktEnabled ?? true;
        TraktIdBox.Text = settings.TraktClientId ?? "";
        TraktSecretBox.Password = settings.TraktClientSecret ?? "";
        SubtitleKeyBox.Password = settings.OpenSubtitlesApiKey ?? "";
        SubtitleUserBox.Text = settings.OpenSubtitlesUsername ?? "";
        SubtitlePassBox.Password = settings.OpenSubtitlesPassword ?? "";
        SubtitleLangBox.Text = settings.SubtitleLanguages ?? "";
        TmdbKeyBox.Password = settings.TmdbApiKey ?? "";
        TmdbProxyBox.Text = settings.TmdbProxy ?? "";
        GithubProxyBox.Text = settings.GithubProxy ?? "";
        MoviePilotUrlBox.Text = settings.MoviePilotUrl ?? "";
        MoviePilotTokenBox.Password = settings.MoviePilotToken ?? "";
        SubtitleLangBox.ToolTip = "默认 zh-cn,zh-tw,en";

        BuildAccentRow();

        _ready = true;
        RefreshExtrasHints();
    }

    private static void SelectTag(ComboBox box, string tag)
    {
        foreach (var item in box.Items.OfType<ComboBoxItem>())
        {
            if ((item.Tag as string) == tag)
            {
                box.SelectedItem = item;
                return;
            }
        }

        box.SelectedIndex = 0;
    }

    /// <summary>回填弹幕区域：命中 B 站四档就选预设，否则落到自定义百分比。</summary>
    private void LoadDanmakuArea(int percent)
    {
        var value = Math.Clamp(percent, 10, 100);
        DanmakuAreaSlider.Value = value;
        DanmakuAreaText.Text = $"{value}%";

        var preset = value is 100 or 75 or 50 or 25;
        SelectTag(DanmakuAreaBox, preset
            ? value.ToString(CultureInfo.InvariantCulture)
            : "custom");
        // 预设档位不让拖滑杆：要改就先切到「自定义」。
        DanmakuAreaSlider.IsEnabled = !preset;
    }

    /// <summary>回填弹幕字号 / 速度（都在各自滑杆范围内夹紧）。</summary>
    private void LoadDanmakuFontSpeed(int fontPercent, int speedPercent)
    {
        var font = Math.Clamp(fontPercent, 70, 150);
        var speed = Math.Clamp(speedPercent, 50, 200);
        DanmakuFontSlider.Value = font;
        DanmakuFontText.Text = $"{font}%";
        DanmakuSpeedSlider.Value = speed;
        DanmakuSpeedText.Text = $"{speed}%";
    }

    private void OnDanmakuAreaComboChanged(object sender, SelectionChangedEventArgs e)
    {
        // XAML 初始化期间控件字段可能还没赋值，先挡住。
        if (!_ready || DanmakuAreaBox is null)
        {
            return;
        }

        var tag = (DanmakuAreaBox.SelectedItem as ComboBoxItem)?.Tag as string;
        if (tag is null)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        if (tag == "custom")
        {
            DanmakuAreaSlider.IsEnabled = true;
            settings.DanmakuAreaPercent = (int)Math.Round(DanmakuAreaSlider.Value / 5) * 5;
        }
        else if (int.TryParse(tag, NumberStyles.Integer, CultureInfo.InvariantCulture, out var preset))
        {
            DanmakuAreaSlider.IsEnabled = false;
            DanmakuAreaSlider.Value = preset;
            settings.DanmakuAreaPercent = preset;
        }
        else
        {
            return;
        }

        DanmakuAreaText.Text = $"{settings.DanmakuAreaPercent}%";
        settings.Save();
        StatusText.Text = "已保存";
        NotifyDanmakuChanged();
    }

    private void OnDanmakuAreaSliderValueChanged(
        object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        // XAML 加载时 Slider 首次赋值就会触发 ValueChanged，此时 TextBlock 还没生成；
        // 不挡住会在设置页构造阶段空引用崩溃。
        if (!_ready || DanmakuAreaText is null || DanmakuAreaSlider is null)
        {
            return;
        }

        UpdateDanmakuAreaText();
        if (!DanmakuAreaSlider.IsEnabled)
        {
            return;
        }

        var value = (int)Math.Round(DanmakuAreaSlider.Value / 5) * 5;
        var settings = AppServices.Instance.Settings;
        if (settings.DanmakuAreaPercent == value)
        {
            return;
        }

        // 拖滑块时每帧都写盘太频繁：走已有的 500ms 去抖保存。
        settings.DanmakuAreaPercent = value;
        ScheduleExtraSave();
        NotifyDanmakuChanged();
    }

    private void UpdateDanmakuAreaText() =>
        DanmakuAreaText.Text = $"{(int)Math.Round(DanmakuAreaSlider.Value / 5) * 5}%";

    private void OnDanmakuFontSliderValueChanged(
        object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (!_ready || DanmakuFontText is null || DanmakuFontSlider is null)
        {
            return;
        }

        var value = (int)Math.Round(DanmakuFontSlider.Value / 5) * 5;
        DanmakuFontText.Text = $"{value}%";

        var settings = AppServices.Instance.Settings;
        if (settings.DanmakuFontScalePercent == value)
        {
            return;
        }

        settings.DanmakuFontScalePercent = value;
        ScheduleExtraSave();
        NotifyDanmakuChanged();
    }

    private void OnDanmakuSpeedSliderValueChanged(
        object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (!_ready || DanmakuSpeedText is null || DanmakuSpeedSlider is null)
        {
            return;
        }

        var value = (int)Math.Round(DanmakuSpeedSlider.Value / 10) * 10;
        DanmakuSpeedText.Text = $"{value}%";

        var settings = AppServices.Instance.Settings;
        if (settings.DanmakuSpeedPercent == value)
        {
            return;
        }

        settings.DanmakuSpeedPercent = value;
        ScheduleExtraSave();
        NotifyDanmakuChanged();
    }

    /// <summary>设置页改了任一项弹幕外观：复用音量 / 字幕那套同步，让开着的播放窗立刻重载。</summary>
    private static void NotifyDanmakuChanged()
    {
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplyDanmakuSettings();
        }
    }

    private static void SelectContent(ComboBox box, string content)
    {
        foreach (var item in box.Items.OfType<ComboBoxItem>())
        {
            if ((item.Content as string) == content)
            {
                box.SelectedItem = item;
                return;
            }
        }

        box.SelectedIndex = 1;
    }

    /// <summary>
    /// 显卡下拉：第一项永远是「自动」，后面接 DXGI 枚举到的真实显卡。
    /// 枚举失败（没有 DXGI / 远程会话）时就只剩「自动」。
    /// </summary>
    private void LoadVideoAdapters()
    {
        VideoAdapterBox.Items.Clear();

        // 显卡描述可能很长（NVIDIA GeForce RTX … Laptop GPU），用带省略号的
        // TextBlock 撑住，悬停显示完整名字，避免在 240 宽的下拉里被硬切。
        static ComboBoxItem Option(string text, string tag) => new()
        {
            Content = new TextBlock
            {
                Text = text,
                TextTrimming = TextTrimming.CharacterEllipsis,
                MaxWidth = 196,
                ToolTip = text,
            },
            Tag = tag,
        };

        VideoAdapterBox.Items.Add(Option("自动（系统默认）", ""));

        var all = VideoAdapters.All();
        foreach (var name in all)
        {
            VideoAdapterBox.Items.Add(Option(name, name));
        }

        // 和播放侧用同一套规则回显（完全相等 → 单向前缀）；解析不到就停在
        // 「自动」，但保存时不会覆盖原值（见 _loadedVideoAdapter）。
        var stored = AppServices.Instance.Settings.VideoAdapter ?? "";
        var target = VideoAdapters.Match(stored, all);
        VideoAdapterBox.SelectedIndex = 0;
        if (target is not null)
        {
            foreach (var item in VideoAdapterBox.Items.OfType<ComboBoxItem>())
            {
                if (string.Equals(item.Tag as string, target, StringComparison.OrdinalIgnoreCase))
                {
                    VideoAdapterBox.SelectedItem = item;
                    break;
                }
            }
        }

        _loadedVideoAdapter = (VideoAdapterBox.SelectedItem as ComboBoxItem)?.Tag as string ?? "";
    }

    private void RefreshSourceSummary()
    {
        var services = AppServices.Instance;
        var total = services.Settings.Sources.Count;
        var ok = services.Connections.Count(c => c.Ok);

        SourceSummaryText.Text = total == 0
            ? "还没有配置媒体源"
            : ok == total
                ? $"{total} 个源，全部已连接"
                : $"{total} 个源，{ok} 个已连接";
    }

    /// <summary>自检用：不用点分段按钮，直接切到某个设置分组。</summary>
    public void ShowTabForShot(string key)
    {
        switch (key)
        {
            case "list":
                ListSegment.IsChecked = true;
                break;
            case "play":
                PlaySegment.IsChecked = true;
                break;
            case "extras":
                ExtrasSegment.IsChecked = true;
                break;
            case "trakt":
                TraktSegment.IsChecked = true;
                break;
            case "about":
                AboutSegment.IsChecked = true;
                break;
            default:
                GeneralSegment.IsChecked = true;
                break;
        }
    }

    private void OnTabChanged(object sender, RoutedEventArgs e)
    {
        if (GeneralPanel is null)
        {
            return;
        }

        GeneralPanel.Visibility = Visible(GeneralSegment);
        ListPanel.Visibility = Visible(ListSegment);
        PlayPanel.Visibility = Visible(PlaySegment);
        ExtrasPanel.Visibility = Visible(ExtrasSegment);
        TraktPanel.Visibility = Visible(TraktSegment);
        AboutPanel.Visibility = Visible(AboutSegment);

        // 第一次打开「关于」自动查一次；服务层有 10 分钟缓存，切分段不会反复打接口。
        if (AboutSegment.IsChecked == true && !_updateAutoChecked)
        {
            _updateAutoChecked = true;
            _ = CheckUpdatesAsync(force: false);
        }

        static Visibility Visible(RadioButton button) =>
            button.IsChecked == true ? Visibility.Visible : Visibility.Collapsed;
    }

    // —— 关于：项目地址 / 更新检查 ——

    private void OnProjectLinkClick(object sender, System.Windows.Input.MouseButtonEventArgs e) =>
        OpenUrl(UpdateService.RepoUrl);

    private async void OnCheckUpdateClick(object sender, RoutedEventArgs e)
    {
        // 已经发现新版本：有安装包就在应用内更新，没有就开浏览器的发布页。
        if (_updateResult is
            {
                Status: UpdateCheckStatus.Available,
                AssetUrl: { Length: > 0 } asset,
                Version: { Length: > 0 } version,
            })
        {
            await InstallUpdateAsync(asset, version,
                _updateResult.AssetSha256, _updateResult.AssetSize);
            return;
        }

        if (_updateResult is { Status: UpdateCheckStatus.Available, Url: { Length: > 0 } url })
        {
            OpenUrl(url);
            return;
        }

        await CheckUpdatesAsync(force: true);
    }

    /// <summary>设置页里直接更新：下载安装包 → 静默安装并退出（安装器会重开）。</summary>
    private async Task InstallUpdateAsync(string assetUrl, string version,
                                         string? sha256, long? size)
    {
        if (_installingUpdate)
        {
            return;
        }

        _installingUpdate = true;
        _updateTotalKnown = false;
        RenderUpdateState();
        UpdateStatusText.Text = $"正在下载 v{version}…";

        // UI 线程创建 Progress<T>，回调也在 UI 线程，直接更新关于区。
        var progress = new Progress<UpdateDownloadProgress>(p =>
        {
            UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            if (p.Verifying)
            {
                UpdateStatusText.Text = "正在校验安装包…";
                return;
            }
            UpdateStatusText.Text = UpdateInstaller.FormatProgressText(version, p);
            if (p.TotalBytes <= 0)
            {
                // 没有总量：只保留文字（已下载 + 速度），不显示卡在 0% 的进度条。
                _updateTotalKnown = false;
                UpdateProgress.Value = 0;
                UpdateProgress.Visibility = Visibility.Collapsed;
                return;
            }

            _updateTotalKnown = true;
            UpdateProgress.Value = UpdateInstaller.ProgressPercent(p);
            UpdateProgress.Visibility = Visibility.Visible;
        });

        string setup;
        try
        {
            var proxy = AppServices.Instance.Settings.GithubProxy;
            setup = await UpdateInstaller.DownloadAsync(
                assetUrl, proxy, version, sha256, size, CancellationToken.None, progress);
        }
        catch (Exception ex)
        {
            FinishUpdateWithError("下载失败：" + ex.Message);
            return;
        }

        UpdateStatusText.Text = "正在启动安装程序，完成后会自动重新打开…";
        try
        {
            UpdateInstaller.RunAndExit(setup);
        }
        catch (Win32Exception ex) when (ex.NativeErrorCode == 1223)
        {
            FinishUpdateWithError("已取消安装（需要管理员权限）。");
        }
        catch (Exception ex)
        {
            FinishUpdateWithError("无法启动安装程序：" + ex.Message);
        }
    }

    private void FinishUpdateWithError(string message)
    {
        _installingUpdate = false;
        RenderUpdateState();
        UpdateStatusText.Text = message;
        UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty,
            "DangerBrush");
    }

    private async Task CheckUpdatesAsync(bool force)
    {
        if (_checkingUpdate)
        {
            return;
        }

        _checkingUpdate = true;
        RenderUpdateState();

        try
        {
            _updateResult = await UpdateService.CheckAsync(
                    AppServices.AppVersion,
                    AppServices.Instance.Settings.GithubProxy,
                    force)
                .ConfigureAwait(true);
        }
        finally
        {
            _checkingUpdate = false;
            RenderUpdateState();
        }
    }

    private void RenderUpdateState()
    {
        UpdateButton.IsEnabled = !_checkingUpdate && !_installingUpdate;

        // 只有真正下载且拿得到总字节数时才显示确定进度条；否则归零隐藏（转圈由文字区域承担）。
        UpdateProgress.Visibility = (_installingUpdate && _updateTotalKnown)
            ? Visibility.Visible
            : Visibility.Collapsed;
        if (!_installingUpdate)
        {
            UpdateProgress.Value = 0;
        }

        if (_installingUpdate)
        {
            UpdateButton.Content = "更新中…";
            UpdateStatusText.Text = "正在下载安装包…";
            UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            return;
        }

        if (_checkingUpdate)
        {
            UpdateButton.Content = "检查中…";
            UpdateStatusText.Text = "正在检查…";
            UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "MutedBrush");
            return;
        }

        switch (_updateResult?.Status)
        {
            case UpdateCheckStatus.Available:
                UpdateButton.Content = string.IsNullOrEmpty(_updateResult.AssetUrl)
                    ? "自己下载"
                    : "立即更新";
                UpdateStatusText.Text = _updateResult.Message;
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "AccentInkBrush");
                break;
            case UpdateCheckStatus.UpToDate:
                UpdateButton.Content = "重新检查";
                UpdateStatusText.Text = _updateResult.Message;
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "SuccessBrush");
                break;
            case UpdateCheckStatus.NoRelease:
                UpdateButton.Content = "重新检查";
                UpdateStatusText.Text = _updateResult.Message;
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
                break;
            case UpdateCheckStatus.Failed:
                UpdateButton.Content = "重新检查";
                UpdateStatusText.Text = _updateResult!.Message;
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "DangerBrush");
                break;
            default:
                UpdateButton.Content = "检查更新";
                UpdateStatusText.Text = "还没有检查过";
                UpdateStatusText.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
                break;
        }
    }

    /// <summary>外观分段：跟随系统 / 深色 / 浅色，当场生效并写回设置。</summary>
    private void OnAppearanceChanged(object sender, RoutedEventArgs e)
    {
        if (!_ready)
        {
            return;
        }

        var mode = AppearanceLight.IsChecked == true
            ? "light"
            : AppearanceDark.IsChecked == true
                ? "dark"
                : "system";

        var settings = AppServices.Instance.Settings;
        settings.Appearance = mode;
        settings.Save();
        ThemeService.Apply(mode);
        StatusText.Text = "已保存";
    }

    // —— 主题色 ——

    /// <summary>
    /// 预设色块：一行圆点，当前色打勾 + 外圈。写在代码里而不是 XAML，
    /// 是因为选中态要跟着 <see cref="ThemeService.Accent"/>（含 --accent 自检）走。
    /// </summary>
    private void BuildAccentRow()
    {
        AccentRow.Children.Clear();

        var stored = ThemeService.Accent;
        var selectedId = AccentTheme.Preset(stored)?.Id;
        var customColor = AccentTheme.Custom(stored);

        foreach (var preset in AccentTheme.Presets)
        {
            var selected = preset.Id == selectedId;
            var cell = new Grid { Width = 28, Height = 28 };

            cell.Children.Add(new Ellipse
            {
                Width = 20,
                Height = 20,
                Fill = new SolidColorBrush(preset.Fill),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            });

            if (selected)
            {
                cell.Children.Add(new Ellipse
                {
                    Width = 24,
                    Height = 24,
                    Stroke = (Brush)FindResource("TextBrush"),
                    StrokeThickness = 1,
                    Opacity = 0.45,
                });
                cell.Children.Add(new TextBlock
                {
                    Text = "\uE73E",
                    FontFamily = (FontFamily)FindResource("IconFont"),
                    FontSize = 9.5,
                    Foreground = new SolidColorBrush(AccentTheme.OnFill(preset.Fill)),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                });
            }

            var button = new Button
            {
                Content = cell,
                Style = (Style)FindResource("SwatchButton"),
                Tag = preset.Id,
                ToolTip = preset.Title,
            };
            button.Click += OnAccentPresetClick;
            AccentRow.Children.Add(button);
        }

        // 自定义：当前就是自定义色时，按钮前面带一个小圆点显示它。
        if (customColor is { } custom)
        {
            var panel = new StackPanel { Orientation = Orientation.Horizontal };
            panel.Children.Add(new Ellipse
            {
                Width = 11,
                Height = 11,
                Fill = new SolidColorBrush(custom),
                Margin = new Thickness(0, 0, 5, 0),
                VerticalAlignment = VerticalAlignment.Center,
            });
            panel.Children.Add(new TextBlock
            {
                Text = "自定义",
                VerticalAlignment = VerticalAlignment.Center,
            });
            AccentCustomButton.Content = panel;
            AccentCustomButton.FontWeight = FontWeights.SemiBold;
            AccentCustomButton.SetResourceReference(Control.ForegroundProperty, "AccentInkBrush");
        }
        else
        {
            AccentCustomButton.Content = "自定义";
            AccentCustomButton.FontWeight = FontWeights.Normal;
            AccentCustomButton.SetResourceReference(Control.ForegroundProperty, "TextBrush");
        }
    }

    private void OnAccentPresetClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: string id })
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        settings.AccentColor = id;
        settings.Save();
        ThemeService.ApplyAccent(id);
        BuildAccentRow();
        StatusText.Text = "已保存";
    }

    /// <summary>自定义取色：从当前主色起步，拖动滑块即时生效。</summary>
    private void OnAccentCustomClick(object sender, RoutedEventArgs e)
    {
        var fill = AccentTheme.Custom(AppServices.Instance.Settings.AccentColor)
                   ?? ThemeService.AccentFill;

        _accentCustomTouched = false;
        _accentReady = false;
        AccentRed.Value = fill.R;
        AccentGreen.Value = fill.G;
        AccentBlue.Value = fill.B;
        _accentReady = true;

        UpdateAccentDraft(apply: false);

        // 右对齐到按钮：默认 Placement=Bottom 是左对齐，按钮本来就靠卡片右边，
        // 弹层再往右就出窗口了（窄屏 / 窗口贴边时右边一整列点不到）。
        AccentPopup.HorizontalOffset = AccentCustomButton.ActualWidth - AccentPopupWidth;
        AccentPopup.IsOpen = true;
    }

    private void OnAccentSliderChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (!_accentReady)
        {
            return;
        }

        _accentCustomTouched = true;
        UpdateAccentDraft(apply: true);
    }

    private void UpdateAccentDraft(bool apply)
    {
        _accentDraft = Color.FromRgb(
            (byte)Math.Round(AccentRed.Value),
            (byte)Math.Round(AccentGreen.Value),
            (byte)Math.Round(AccentBlue.Value));

        AccentPreview.Background = new SolidColorBrush(_accentDraft);
        AccentHexText.Text = AccentTheme.HexText(_accentDraft);

        if (apply)
        {
            ThemeService.ApplyAccent(AccentTheme.CustomValue(_accentDraft));
        }
    }

    private void OnAccentDoneClick(object sender, RoutedEventArgs e) => AccentPopup.IsOpen = false;

    /// <summary>
    /// 取色面板收起时写回设置（点外面关掉也算选好了——面板里是即时预览，
    /// 没有「取消」这一说）。
    /// </summary>
    private void OnAccentPopupClosed(object? sender, EventArgs e)
    {
        if (!_accentReady)
        {
            return;
        }

        // 只打开看了一眼、没拖滑块：回到原来的设置（可能还是预设），
        // 别因为「点过自定义」就把预设悄悄改成一个同色的自定义色。
        if (!_accentCustomTouched)
        {
            ThemeService.ApplyAccent(AppServices.Instance.Settings.AccentColor);
            BuildAccentRow();
            return;
        }

        var value = AccentTheme.CustomValue(_accentDraft);
        var settings = AppServices.Instance.Settings;
        if (AccentTheme.Normalize(settings.AccentColor) != value)
        {
            settings.AccentColor = value;
            settings.Save();
            StatusText.Text = "已保存";
        }

        ThemeService.ApplyAccent(value);
        BuildAccentRow();
    }

    private void OnSettingChanged(object sender, RoutedEventArgs e)
    {
        if (!_ready)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        settings.AutoConnect = AutoConnectSwitch.IsChecked == true;
        settings.CloseToTray = TraySwitch.IsChecked == true;
        settings.ShowResolution = ResolutionSwitch.IsChecked == true;
        settings.ResumePlayback = ResumeSwitch.IsChecked == true;
        settings.PrefetchNextEpisode = PrefetchSwitch.IsChecked == true;
        settings.LibraryShuffle = ShuffleSwitch.IsChecked == true;
        settings.DanmakuEnabled = DanmakuSwitch.IsChecked == true;
        settings.TraktEnabled = TraktEnabledSwitch.IsChecked == true;
        settings.StartPage = (StartPageBox.SelectedItem as ComboBoxItem)?.Tag as string ?? "libraries";

        if (PageSizeBox.SelectedItem is ComboBoxItem { Content: string size } && int.TryParse(size, out var pageSize))
        {
            settings.PageSize = pageSize;
        }

        if (BufferSizeBox.SelectedItem is ComboBoxItem { Tag: string buffer }
            && int.TryParse(buffer, out var bufferMb))
        {
            settings.BufferSizeMb = bufferMb;
        }

        if (HdrPeakBox.SelectedItem is ComboBoxItem { Tag: string hdrPeak }
            && int.TryParse(hdrPeak, out var hdrPeakNits))
        {
            settings.HdrPeakNits = hdrPeakNits;
        }

        // 显卡选择：空串 = 自动。换卡 / 拔卡后由 VideoAdapters.Match 回退自动。
        // 下拉不可用（枚举为空 / 存的卡不在列表里）时它停在「自动」，
        // 这时不要覆盖原值，免得保存别的设置顺手把已选卡清掉。
        var adapter = (VideoAdapterBox.SelectedItem as ComboBoxItem)?.Tag as string ?? "";
        if (!string.Equals(adapter, _loadedVideoAdapter, StringComparison.Ordinal))
        {
            settings.VideoAdapter = string.IsNullOrWhiteSpace(adapter) ? null : adapter;
            _loadedVideoAdapter = adapter;
        }

        settings.Save();
        StatusText.Text = "已保存";

        // 「关闭时最小化到托盘」开关：立刻让托盘图标跟着出现 / 消失。
        (Window.GetWindow(this) as MainWindow)?.SyncTrayIcon();

        // 播放窗还开着的话，亮度参考立刻生效，不用等下一次播放。
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplyHdrPeakFromSettings();
        }
    }

    private void OnPlaybackVolumeChanged(
        object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        var value = (int)Math.Round(e.NewValue);
        PlaybackVolumeText.Text = $"{value}%";
        if (!_ready)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        if (settings.PlaybackVolume == value)
        {
            return;
        }

        settings.PlaybackVolume = value;
        ScheduleExtraSave();

        // 播放窗还开着就立刻跟着变，不用等下一次播放。
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplyVolumeFromSettings();
        }
    }

    /// <summary>
    /// 字幕样式：拖滑块时立刻同步给正在播的窗口，停手再写盘。
    /// 一次只改触发事件的那个字段——设置页不监听播放窗的按影片覆盖，
    /// 把整组值一起写回会拿旧值盖掉别处刚改好的项。
    /// </summary>
    private void OnSubtitleStyleSettingChanged(
        object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        UpdateSubtitleStyleSettingLabels();
        if (!_ready || _syncingSubtitleStyle)
        {
            return;
        }

        Func<SubtitleStyle, SubtitleStyle>? mutate = null;
        if (ReferenceEquals(sender, SubtitleScaleSettingSlider))
        {
            mutate = style => { style.Size = SubtitleScaleSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitleOpacitySettingSlider))
        {
            mutate = style => { style.Opacity = SubtitleOpacitySettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitlePositionSettingSlider))
        {
            mutate = style => { style.Position = SubtitlePositionSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitleOutlineSizeSettingSlider))
        {
            mutate = style => { style.OutlineSize = SubtitleOutlineSizeSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitleShadowOffsetSettingSlider))
        {
            mutate = style => { style.ShadowOffset = SubtitleShadowOffsetSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SubtitleShadowSizeSettingSlider))
        {
            mutate = style => { style.ShadowSize = SubtitleShadowSizeSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SecondarySubtitleRatioSettingSlider))
        {
            mutate = style => { style.SecondaryRatio = SecondarySubtitleRatioSettingSlider.Value; return style; };
        }
        else if (ReferenceEquals(sender, SecondarySubtitlePositionSettingSlider))
        {
            mutate = style => { style.SecondaryPosition = SecondarySubtitlePositionSettingSlider.Value; return style; };
        }

        if (mutate is not null)
        {
            ApplySubtitleStyleChange(mutate);
        }
    }

    private void OnSubtitlePresetChanged(object sender, RoutedEventArgs e)
    {
        if (!_ready || _syncingSubtitleStyle)
        {
            return;
        }

        var preset = ReferenceEquals(sender, SubtitlePresetOutline)
            ? SubtitlePreset.Outline
            : ReferenceEquals(sender, SubtitlePresetShadow)
                ? SubtitlePreset.Shadow
                : SubtitlePreset.Default;
        ApplySubtitleStyleChange(style => style.Applying(preset));
        RefreshSubtitleStyleFromSettings();
    }

    private void OnSubtitleFontChanged(object sender, SelectionChangedEventArgs e)
    {
        if (!_ready || _syncingSubtitleStyle ||
            SubtitleFontBox.SelectedItem is not ComboBoxItem { Tag: string id })
        {
            return;
        }

        ApplySubtitleStyleChange(style => { style.Font = id; return style; });
    }

    private void OnSubtitleSwitchChanged(object sender, RoutedEventArgs e)
    {
        if (!_ready || _syncingSubtitleStyle)
        {
            return;
        }

        if (ReferenceEquals(sender, SubtitleBoldSwitch))
        {
            ApplySubtitleStyleChange(style =>
            {
                style.Bold = SubtitleBoldSwitch.IsChecked == true;
                return style;
            });
        }
        else if (ReferenceEquals(sender, SubtitleAssOverrideSwitch))
        {
            ApplySubtitleStyleChange(style =>
            {
                style.AssOverride = SubtitleAssOverrideSwitch.IsChecked == true;
                return style;
            });
        }
    }

    private void OnSubtitleColorClick(object sender, RoutedEventArgs e)
    {
        if (!_ready || _syncingSubtitleStyle ||
            sender is not Button { Tag: string tag })
        {
            return;
        }

        // Tag = "outline:#FF000000" / "shadow:#99000000"。
        var parts = tag.Split(':', 2);
        if (parts.Length != 2)
        {
            return;
        }

        var hex = parts[1];
        ApplySubtitleStyleChange(style =>
        {
            if (parts[0] == "outline")
            {
                style.OutlineColor = hex;
            }
            else
            {
                style.ShadowColor = hex;
            }

            return style;
        });
        RefreshSubtitleStyleFromSettings();
    }

    private void ApplySubtitleStyleChange(Func<SubtitleStyle, SubtitleStyle> mutate)
    {
        var settings = AppServices.Instance.Settings;
        settings.SubtitleStyle = mutate(settings.EffectiveSubtitleStyle).Normalized();
        ScheduleExtraSave();
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplySubtitleStyleFromSettings();
        }
    }

    /// <summary>用共享设置回填字幕样式（窗口重新激活时也走这里）。</summary>
    private void RefreshSubtitleStyleFromSettings()
    {
        if (SubtitleScaleSettingSlider is null)
        {
            return;
        }

        var style = AppServices.Instance.Settings.EffectiveSubtitleStyle;

        _syncingSubtitleStyle = true;
        try
        {
            SubtitleScaleSettingSlider.Value = style.Size;
            SubtitleOpacitySettingSlider.Value = style.Opacity;
            SubtitlePositionSettingSlider.Value = style.Position;
            SubtitleOutlineSizeSettingSlider.Value = style.OutlineSize;
            SubtitleShadowOffsetSettingSlider.Value = style.ShadowOffset;
            SubtitleShadowSizeSettingSlider.Value = style.ShadowSize;
            SecondarySubtitleRatioSettingSlider.Value = style.SecondaryRatio;
            SecondarySubtitlePositionSettingSlider.Value = style.SecondaryPosition;
            SubtitleBoldSwitch.IsChecked = style.Bold;
            SubtitleAssOverrideSwitch.IsChecked = style.AssOverride;
            SelectTag(SubtitleFontBox, style.Font);
            SubtitlePresetDefault.IsChecked = style.Preset == SubtitlePreset.Default;
            SubtitlePresetOutline.IsChecked = style.Preset == SubtitlePreset.Outline;
            SubtitlePresetShadow.IsChecked = style.Preset == SubtitlePreset.Shadow;
            RebuildSubtitleColorRow(SubtitleOutlineColorRow, SubtitleStyle.OutlinePalette,
                                    style.OutlineColor, "outline");
            RebuildSubtitleColorRow(SubtitleShadowColorRow, SubtitleStyle.ShadowPalette,
                                    style.ShadowColor, "shadow");
        }
        finally
        {
            _syncingSubtitleStyle = false;
        }

        UpdateSubtitleStyleSettingLabels();
    }

    private void RebuildSubtitleColorRow(StackPanel panel, IReadOnlyList<string> colors,
                                         string selected, string target)
    {
        panel.Children.Clear();
        foreach (var hex in colors)
        {
            if (!SubtitleStyle.TryParseColor(hex, out var argb))
            {
                continue;
            }

            var color = Color.FromArgb((byte)(argb >> 24), (byte)(argb >> 16),
                                       (byte)(argb >> 8), (byte)argb);
            var cell = new Grid { Width = 28, Height = 28 };
            cell.Children.Add(new Ellipse
            {
                Width = 20,
                Height = 20,
                Fill = new SolidColorBrush(color),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            });

            if (hex == selected)
            {
                cell.Children.Add(new Ellipse
                {
                    Width = 24,
                    Height = 24,
                    Stroke = (Brush)FindResource("TextBrush"),
                    StrokeThickness = 1,
                    Opacity = 0.45,
                });
                var luminance = 0.299 * color.R + 0.587 * color.G + 0.114 * color.B;
                cell.Children.Add(new TextBlock
                {
                    Text = "\uE73E",
                    FontFamily = (FontFamily)FindResource("IconFont"),
                    FontSize = 9.5,
                    Foreground = new SolidColorBrush(luminance > 150 ? Colors.Black : Colors.White),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center,
                });
            }

            var button = new Button
            {
                Content = cell,
                Style = (Style)FindResource("SwatchButton"),
                Tag = $"{target}:{hex}",
                ToolTip = hex,
            };
            button.Click += OnSubtitleColorClick;
            panel.Children.Add(button);
        }
    }

    private void UpdateSubtitleStyleSettingLabels()
    {
        if (SubtitleScaleSettingText is null || SubtitlePositionSettingText is null ||
            SubtitleOpacitySettingText is null || SubtitleOutlineSizeSettingText is null ||
            SubtitleShadowOffsetSettingText is null || SubtitleShadowSizeSettingText is null ||
            SecondarySubtitleRatioSettingText is null ||
            SecondarySubtitlePositionSettingText is null)
        {
            return;
        }

        SubtitleScaleSettingText.Text =
            $"{Math.Round(SubtitleScaleSettingSlider.Value * 100)}%";
        SubtitleOpacitySettingText.Text =
            $"{Math.Round(SubtitleOpacitySettingSlider.Value * 100)}%";
        SubtitlePositionSettingText.Text =
            $"{Math.Round(SubtitlePositionSettingSlider.Value)}";
        SubtitleOutlineSizeSettingText.Text =
            $"{SubtitleOutlineSizeSettingSlider.Value:0.#}";
        SubtitleShadowOffsetSettingText.Text =
            $"{SubtitleShadowOffsetSettingSlider.Value:0.#}";
        SubtitleShadowSizeSettingText.Text =
            $"{SubtitleShadowSizeSettingSlider.Value:0.#}";
        SecondarySubtitleRatioSettingText.Text =
            $"{Math.Round(SecondarySubtitleRatioSettingSlider.Value * 100)}%";
        SecondarySubtitlePositionSettingText.Text =
            $"{Math.Round(SecondarySubtitlePositionSettingSlider.Value)}";
    }

    /// <summary>恢复默认：预设默认、字号 100%、位置 100，辅字幕 80% / 90。</summary>
    private void OnResetSubtitleStyleSettingClick(object sender, RoutedEventArgs e)
    {
        var settings = AppServices.Instance.Settings;
        settings.SubtitleStyle = SubtitleStyle.Default;
        settings.SubtitleScale = 1;
        settings.SubtitlePosition = 100;
        settings.SecondarySubtitleRatio = 0.8;
        settings.SecondarySubtitlePosition = 90;
        settings.Save();

        RefreshSubtitleStyleFromSettings();
        foreach (var window in Application.Current.Windows.OfType<PlayWindow>())
        {
            window.ApplySubtitleStyleFromSettings();
        }

        StatusText.Text = "已保存";
    }

    /// <summary>弹幕 / 字幕的文本框：边输入边写回 settings.json，不依赖配色或分段切换。</summary>
    private void OnSettingTextChanged(object sender, TextChangedEventArgs e) => ScheduleExtraSave();

    private void OnSettingPasswordChanged(object sender, RoutedEventArgs e) => ScheduleExtraSave();

    /// <summary>
    /// 输入时每个字符都写盘太频繁（而且写的是明文密码）：
    /// 停 500ms 再存一次，离开页面时补存。
    /// </summary>
    private void ScheduleExtraSave()
    {
        if (!_ready)
        {
            return;
        }

        _saveTimer.Stop();
        _saveTimer.Start();
    }

    private void SaveExtras()
    {
        if (!_ready)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        var oldTmdbKey = settings.TmdbApiKey ?? "";
        settings.OpenSubtitlesApiKey = NullIfEmpty(SubtitleKeyBox.Password);
        settings.OpenSubtitlesUsername = NullIfEmpty(SubtitleUserBox.Text);
        settings.OpenSubtitlesPassword = NullIfEmpty(SubtitlePassBox.Password);
        settings.SubtitleLanguages = NullIfEmpty(SubtitleLangBox.Text);
        settings.TraktClientId = NullIfEmpty(TraktIdBox.Text);
        settings.TraktClientSecret = NullIfEmpty(TraktSecretBox.Password);
        settings.TmdbApiKey = NullIfEmpty(TmdbKeyBox.Password);
        settings.TmdbProxy = NullIfEmpty(TmdbProxyBox.Text);
        // 代理清空 = 直连，要存空串；存 null 下次加载会被默认代理补回来。
        settings.GithubProxy = GithubProxyBox.Text.Trim();
        settings.MoviePilotUrl = NullIfEmpty(MoviePilotUrlBox.Text);
        settings.MoviePilotToken = NullIfEmpty(MoviePilotTokenBox.Password);
        settings.Save();

        // Key 填上 / 清空后重抓一次：当天缓存里可能只有豆瓣，
        // 不重抓的话回到推荐页会以为 Key 没生效。
        if (string.IsNullOrEmpty(oldTmdbKey) != string.IsNullOrEmpty(settings.TmdbApiKey))
        {
            _ = DailyService.RefreshAsync(force: true);
        }

        RefreshExtrasHints();
        RefreshTraktState();
        StatusText.Text = "已保存";
    }

    /// <summary>MoviePilot 连通性自检：只发一个只读请求，不会真的订阅。</summary>
    private async void OnTestPilotClick(object sender, RoutedEventArgs e)
    {
        PilotStatusText.SetResourceReference(TextBlock.ForegroundProperty, "FaintBrush");
        PilotStatusText.Text = "正在连接…";

        try
        {
            var message = await DailyService.CheckPilotAsync(
                MoviePilotUrlBox.Text, MoviePilotTokenBox.Password);
            PilotStatusText.SetResourceReference(TextBlock.ForegroundProperty, "SuccessBrush");
            PilotStatusText.Text = message;
        }
        catch (Exception ex)
        {
            PilotStatusText.SetResourceReference(TextBlock.ForegroundProperty, "DangerBrush");
            PilotStatusText.Text = ex.Message;
        }
    }

    private void RefreshExtrasHints()
    {
        if (DanmakuHint is null || SubtitleHint is null)
        {
            return;
        }

        var settings = AppServices.Instance.Settings;
        DanmakuHint.Text = DanmakuCredential.IsConfigured
            ? "已内置：播放页打开弹幕时会按「剧名 + 集号」自动匹配。"
            : "这个构建没有内置弹幕凭据（开发版）：打开弹幕不会联网。";

        var hasSubtitle = !string.IsNullOrWhiteSpace(settings.OpenSubtitlesApiKey);
        SubtitleHint.Text = hasSubtitle
            ? "已配置：播放页「更多 → 搜索字幕」会按当前剧集与语言去搜。"
            : "还没填 API Key：字幕搜索会提示缺什么，不会联网。";
    }

    // —— Trakt ——

    private void RefreshTraktState()
    {
        if (TraktStatusText is null)
        {
            return;
        }

        var client = TraktClient.Shared;
        var settings = AppServices.Instance.Settings;
        var loggedIn = client.IsLoggedIn;

        TraktCredentialPanel.Visibility = client.IsConfigured
            ? Visibility.Collapsed
            : Visibility.Visible;
        TraktConnectButton.IsEnabled = client.IsConfigured;
        TraktConnectButton.Visibility = loggedIn ? Visibility.Collapsed : Visibility.Visible;
        TraktLogoutButton.Visibility = loggedIn ? Visibility.Visible : Visibility.Collapsed;

        TraktStatusText.Text = loggedIn
            ? (string.IsNullOrWhiteSpace(settings.TraktUsername)
                ? "已连接"
                : $"已连接：{settings.TraktUsername}")
            : "未连接";

        TraktStatusHint.Text = loggedIn
            ? "播放时会按「剧名 + 集号」自动上报；电影按片名匹配。"
            : client.IsConfigured
                ? "点「连接 Trakt」，用设备码在网页上授权。"
                : "这个构建没有内置凭据：填了上面的 Client ID / Secret 才能连接。";

        TraktHint.Text = loggedIn
            ? "评分 / 收藏 / 待看也在详情页的「Trakt」按钮里。"
            : "";
    }

    private async void OnTraktConnectClick(object sender, RoutedEventArgs e)
    {
        var client = TraktClient.Shared;
        if (!client.IsConfigured)
        {
            RefreshTraktState();
            return;
        }

        _traktLogin?.Cancel();
        _traktLogin = new CancellationTokenSource();
        var token = _traktLogin.Token;

        try
        {
            var device = await client.StartDeviceLoginAsync(token);
            TraktDevicePanel.Visibility = Visibility.Visible;
            TraktDeviceCode.Text = device.UserCode;
            TraktStatusHint.Text = "等待在网页上确认…";
            TraktConnectButton.Visibility = Visibility.Collapsed;
            OpenUrl(device.VerificationUrl);

            var deadline = DateTime.UtcNow.AddSeconds(device.ExpiresIn);
            while (DateTime.UtcNow < deadline)
            {
                await Task.Delay(TimeSpan.FromSeconds(device.Interval), token);
                try
                {
                    await client.PollDeviceTokenAsync(device, token);
                    await client.FetchUsernameAsync(token);
                    TraktDevicePanel.Visibility = Visibility.Collapsed;
                    RefreshTraktState();
                    StatusText.Text = "已连接 Trakt";
                    return;
                }
                catch (TraktPendingException)
                {
                    // 还没确认，继续等。
                }
            }

            TraktDevicePanel.Visibility = Visibility.Collapsed;
            RefreshTraktState();
            TraktStatusHint.Text = "设备码过期了，重新连接一次";
        }
        catch (OperationCanceledException)
        {
            // 用户取消或离开页面。
        }
        catch (Exception ex)
        {
            TraktDevicePanel.Visibility = Visibility.Collapsed;
            RefreshTraktState();
            TraktStatusHint.Text = ex.Message;
        }
    }

    private async void OnTraktLogoutClick(object sender, RoutedEventArgs e)
    {
        _traktLogin?.Cancel();
        await TraktClient.Shared.LogoutAsync();
        TraktDevicePanel.Visibility = Visibility.Collapsed;
        RefreshTraktState();
        StatusText.Text = "已断开 Trakt";
    }

    private void OnTraktOpenActivateClick(object sender, RoutedEventArgs e) =>
        OpenUrl("https://trakt.tv/activate");

    private void OnTraktCancelClick(object sender, RoutedEventArgs e)
    {
        _traktLogin?.Cancel();
        TraktDevicePanel.Visibility = Visibility.Collapsed;
        RefreshTraktState();
    }

    private static void OpenUrl(string url)
    {
        try
        {
            System.Diagnostics.Process.Start(
                new System.Diagnostics.ProcessStartInfo(url) { UseShellExecute = true });
        }
        catch (Exception)
        {
            // 打不开浏览器不影响流程：码还在界面上。
        }
    }

    private static string? NullIfEmpty(string text)
    {
        var value = text.Trim();
        return value.Length == 0 ? null : value;
    }

    private void OnManageSourcesClick(object sender, RoutedEventArgs e) =>
        (Window.GetWindow(this) as MainWindow)?.NavigateTo("sources");
}