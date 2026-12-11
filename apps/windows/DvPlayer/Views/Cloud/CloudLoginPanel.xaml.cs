using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using DvPlayer.Services;

namespace DvPlayer.Views.Cloud;

/// <summary>
/// 115 / 夸克登录区。
///
/// 扫码、轮询与 Cookie 兑换都在共享核心；这里只画二维码、切 115 登录端、
/// 粘贴 Cookie。凭据留在内存里，由 SourcesPage 写进 SourceConfig，存盘时走 DPAPI。
/// </summary>
public partial class CloudLoginPanel : UserControl
{
    private string _kind = "";
    private string _credential = "";
    private string _account = "";
    private string _session = "";
    private string _proxy = "";
    private CancellationTokenSource? _polling;
    private bool _busy;
    private bool _fillingApps;
    /// <summary>启动代际：SetSource / BeginAsync 都加一。回包时代际对不上
    /// （期间换过类型 / 重新登录过）的结果整个作废，不留到面板上。</summary>
    private int _startGeneration;

    public string Credential => _credential;
    public string Account => _account;

    public CloudLoginPanel()
    {
        InitializeComponent();
    }

    /// <summary>切类型 / 编辑源时调用。凭据为空时自动开始扫码。</summary>
    public void SetSource(string kind, string? credential, string? account, string? proxy = null)
    {
        // 换源 / 换类型：作废还在路上的启动结果，别画到这次的面板上。
        _startGeneration++;
        _kind = kind;
        _proxy = proxy ?? "";
        _credential = credential ?? "";
        _account = account ?? "";
        ApplyCopy();
        if (string.IsNullOrEmpty(_credential))
        {
            _ = BeginAsync();
        }
        else
        {
            EndSession();
            QrBox.Visibility = Visibility.Collapsed;
            SetStatus(_account.Length > 0 ? $"已登录：{_account}" : "已登录", error: false);
            ReloginButton.Visibility = Visibility.Visible;
        }
    }

    /// <summary>离开表单时释放会话与轮询；幂等。</summary>
    public void Reset()
    {
        EndSession();
        _credential = "";
        _account = "";
        _kind = "";
        _session = "";
        _busy = false;
        _fillingApps = false;
        AppBox.Items.Clear();
        AppPanel.Visibility = Visibility.Collapsed;
        QrBox.Visibility = Visibility.Collapsed;
        QrImage.Source = null;
        HintText.Visibility = Visibility.Collapsed;
        StatusText.Visibility = Visibility.Collapsed;
        CookiePanel.Visibility = Visibility.Collapsed;
        CookieBox.Password = string.Empty;
        ReloginButton.Visibility = Visibility.Collapsed;
        CancelButton.Visibility = Visibility.Collapsed;
    }

    private void ApplyCopy()
    {
        var isP115 = _kind.Equals("p115", StringComparison.OrdinalIgnoreCase);
        AccountTitle.Text = isP115 ? "115 账号" : "夸克账号";
        AccountHint.Text = _credential.Length > 0
            ? (_account.Length > 0 ? $"已登录：{_account}" : "已登录")
            : isP115
                ? "用 115 App 扫码；默认支付宝小程序，不影响网页端"
                : "用夸克 App 扫码，或粘贴 Cookie";
        AppPanel.Visibility = isP115 ? Visibility.Visible : Visibility.Collapsed;
    }

    private async Task BeginAsync(string cookie = "")
    {
        if (_busy || string.IsNullOrEmpty(_kind))
        {
            return;
        }
        EndSession();
        _busy = true;
        // 本次启动的批次号：回包时对不上（期间换过类型 / 重新登录 / 换过源）
        // 就整个作废，并把它创建的会话撤掉，不留孤儿。
        var generation = ++_startGeneration;
        SetStatus(string.Empty);
        QrBox.Visibility = Visibility.Collapsed;
        var kind = _kind;
        var app = (AppBox.SelectedItem as ComboBoxItem)?.Tag as string ?? "alipaymini";
        var result = await Task.Run(() => MediaCore.CloudLoginStart(kind, app, cookie, _proxy));
        _busy = false;
        if (generation != _startGeneration || !string.Equals(kind, _kind, StringComparison.Ordinal))
        {
            if (result.Ok && result.Data is not null && !string.IsNullOrEmpty(result.Data.Session))
            {
                MediaCore.CloudLoginCancel(result.Data.Session);
            }
            // 请求期间换过类型 / 重开过表单：新类型的启动当时被 _busy 挡掉
            // 没跑起来（SetSource 里的 BeginAsync 早退），这里补一发，
            // 否则切完类型面板空空如也。已带凭据（编辑路径）或已离开网盘
            // 类型时不补。
            if (_credential.Length == 0 && !string.IsNullOrEmpty(_kind))
            {
                _ = BeginAsync();
            }
            return;
        }
        if (!result.Ok || result.Data is null)
        {
            SetStatus(result.Error ?? "无法开始登录", error: true);
            return;
        }

        var start = result.Data;
        FillApps(start);
        if (start.IsAuthorized)
        {
            AcceptCredential(start.Credential, start.Account);
            return;
        }
        _session = start.Session;
        QrImage.Source = RenderQr(start.Qr);
        QrBox.Visibility = start.Qr is null ? Visibility.Collapsed : Visibility.Visible;
        HintText.Text = start.Hint;
        HintText.Visibility = string.IsNullOrEmpty(start.Hint) ? Visibility.Collapsed : Visibility.Visible;
        CancelButton.Visibility = Visibility.Visible;
        ReloginButton.Visibility = Visibility.Collapsed;
        _ = PollAsync(start.Session, Math.Max(start.PollAfterMs, 1000));
    }

    private void FillApps(CloudLoginStartDto start)
    {
        if (start.Apps is null || start.Apps.Count == 0 || AppBox.Items.Count == start.Apps.Count)
        {
            return;
        }
        _fillingApps = true;
        AppBox.Items.Clear();
        var selected = 0;
        for (var i = 0; i < start.Apps.Count; i++)
        {
            var app = start.Apps[i];
            AppBox.Items.Add(new ComboBoxItem
            {
                Content = app.Label.Replace("（推荐）", ""),
                Tag = app.Id,
            });
            if (app.Id == start.App)
            {
                selected = i;
            }
        }
        AppBox.SelectedIndex = selected;
        _fillingApps = false;
    }

    private async Task PollAsync(string session, int firstDelayMs)
    {
        _polling?.Cancel();
        _polling?.Dispose();
        var cancellation = new CancellationTokenSource();
        _polling = cancellation;
        var delay = firstDelayMs;
        while (!cancellation.IsCancellationRequested && _session == session)
        {
            try
            {
                await Task.Delay(delay, cancellation.Token);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            if (cancellation.IsCancellationRequested || _session != session)
            {
                return;
            }

            var result = await Task.Run(() => MediaCore.CloudLoginPoll(session));
            if (cancellation.IsCancellationRequested || _session != session)
            {
                return;
            }
            if (!result.Ok || result.Data is null)
            {
                var error = result.Error ?? "";
                if (error.Contains("AUTH_EXPIRED") || error.Contains("不存在"))
                {
                    EndSession();
                    SetStatus(error, error: true);
                    return;
                }
                SetStatus("网络暂时不可用，正在重试…", error: false);
                delay = Math.Min(Math.Max(delay * 2, 1500), 5000);
                continue;
            }

            var poll = result.Data;
            if (poll.IsAuthorized)
            {
                AcceptCredential(poll.Credential, poll.Account);
                return;
            }
            if (poll.IsTerminal)
            {
                EndSession();
                SetStatus(string.IsNullOrEmpty(poll.Message) ? "登录会话已结束" : poll.Message, error: true);
                return;
            }
            SetStatus(string.IsNullOrEmpty(poll.Message) ? "" : poll.Message, error: false);
            delay = Math.Clamp(poll.PollAfterMs, 800, 30_000);
        }
    }

    private void AcceptCredential(string? credential, CloudAccountDto? account)
    {
        if (string.IsNullOrEmpty(credential))
        {
            EndSession();
            SetStatus("核心没有返回登录凭据", error: true);
            return;
        }
        _credential = credential;
        if (account is not null)
        {
            var display = string.IsNullOrEmpty(account.UserName) ? account.UserId : account.UserName;
            if (!string.IsNullOrEmpty(display))
            {
                _account = display;
            }
        }
        // 登录成功：粘贴框里的 Cookie 是凭据，立刻从输入框清掉。
        CookieBox.Password = string.Empty;
        EndSession();
        QrBox.Visibility = Visibility.Collapsed;
        HintText.Visibility = Visibility.Collapsed;
        CancelButton.Visibility = Visibility.Collapsed;
        ReloginButton.Visibility = Visibility.Visible;
        ApplyCopy();
        SetStatus(_account.Length > 0 ? $"已登录：{_account}" : "已登录", error: false);
    }

    private void EndSession()
    {
        _polling?.Cancel();
        _polling?.Dispose();
        _polling = null;
        if (!string.IsNullOrEmpty(_session))
        {
            MediaCore.CloudLoginCancel(_session);
        }
        _session = "";
        CancelButton.Visibility = Visibility.Collapsed;
    }

    private void SetStatus(string message, bool error = false)
    {
        StatusText.Text = message;
        StatusText.Visibility = string.IsNullOrEmpty(message)
            ? Visibility.Collapsed : Visibility.Visible;
        StatusText.Foreground = error
            ? (Brush)(TryFindResource("DangerBrush") ?? Brushes.OrangeRed)
            : (Brush)(TryFindResource("MutedBrush") ?? Brushes.Gray);
    }

    private static BitmapSource? RenderQr(CloudQrDto? qr)
    {
        if (qr is null || qr.Size <= 0 || qr.Rows.Count == 0)
        {
            return null;
        }
        var size = qr.Size;
        var pixels = new byte[size * size];
        for (var y = 0; y < size && y < qr.Rows.Count; y++)
        {
            var row = qr.Rows[y];
            for (var x = 0; x < size && x < row.Length; x++)
            {
                pixels[y * size + x] = row[x] == '1' ? (byte)0 : (byte)255;
            }
        }
        return BitmapSource.Create(size, size, 96, 96, PixelFormats.Gray8, null, pixels, size);
    }

    private async void OnAppChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_fillingApps || _busy || string.IsNullOrEmpty(_kind))
        {
            return;
        }
        if (AppBox.SelectedItem is not ComboBoxItem { Tag: string app })
        {
            return;
        }
        await BeginAsync();
    }

    private async void OnReloginClick(object sender, RoutedEventArgs e)
    {
        _credential = "";
        _account = "";
        ReloginButton.Visibility = Visibility.Collapsed;
        await BeginAsync();
    }

    private void OnCancelClick(object sender, RoutedEventArgs e)
    {
        EndSession();
        QrBox.Visibility = Visibility.Collapsed;
        HintText.Visibility = Visibility.Collapsed;
        SetStatus("已取消登录", error: false);
    }

    private void OnCookieToggle(object sender, RoutedEventArgs e)
    {
        CookiePanel.Visibility = CookiePanel.Visibility == Visibility.Visible
            ? Visibility.Collapsed : Visibility.Visible;
    }

    /// <summary>截图巡检用：展开 Cookie 粘贴区并填一段示例凭据，核对掩码显示（M-6 回归）。</summary>
    public void ShowMaskedCookieForShot()
    {
        CookiePanel.Visibility = Visibility.Visible;
        CookieBox.Password = "UID=demo; CID=demo; SEID=demo-not-a-real-cookie";
    }

    private async void OnCookieLogin(object sender, RoutedEventArgs e)
    {
        var cookie = CookieBox.Password.Trim();
        if (cookie.Length == 0)
        {
            return;
        }
        CookieButton.IsEnabled = false;
        await BeginAsync(cookie);
        CookieButton.IsEnabled = true;
    }
}
