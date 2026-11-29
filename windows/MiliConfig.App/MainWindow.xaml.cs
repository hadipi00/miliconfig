using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Threading;
using Microsoft.Toolkit.Uwp.Notifications;
using Microsoft.Web.WebView2.Core;
using MiliConfig.Core;
using MiliConfig.Core.Notifications;
using MiliConfig.Core.Proxy;
using MiliConfig.Core.Updater;

namespace MiliConfig.App;

public partial class MainWindow : Window
{
    private readonly SplashWindow _splash;
    private Settings _settings = new();
    private ApiClient? _api;
    private DohClient? _doh;
    private LocalProxy? _proxy;
    private int _proxyPort;
    private bool _directTlsOk; // diagnostic: direct TLS (system DNS + plain SNI) to the API host worked
    private string? _directTlsError;
    private string _netMode = "unknown";
    private string _websiteUrl = AppInfo.WebsiteUrlDefault;
    private HashSet<string> _approvedDomains = new() { AppInfo.ApprovedDomainDefault };
    private ConfigResponse? _config;
    private DispatcherTimer? _notificationTimer;
    private bool _lastNavWasSite;
    private bool _siteLoadReported;
    private bool _initRunning;

    public MainWindow(SplashWindow splash)
    {
        InitializeComponent();
        _splash = splash;
        TryLoadBranding();

        PreviewKeyDown += OnPreviewKeyDown;
        PreviewMouseUp += OnPreviewMouseUp;
        Closed += OnWindowClosed;

        SubscribeToastActivation();
    }

    /// <summary>
    /// Set the window icon and logo images from embedded resources. Deliberately NOT in XAML:
    /// an asset-loading failure here must degrade to a plain window, never to a startup
    /// XamlParseException (the v1.0.10 startup crash class).
    /// </summary>
    private void TryLoadBranding()
    {
        try
        {
            Icon = new System.Windows.Media.Imaging.BitmapImage(
                new Uri("pack://application:,,,/MiliConfig;component/Assets/app.ico"));
        }
        catch (Exception ex)
        {
            Log.Warn($"window icon not loaded: {ex.Message}");
        }

        try
        {
            var logo = new System.Windows.Media.Imaging.BitmapImage(
                new Uri("pack://application:,,,/MiliConfig;component/Assets/logo-192.png"));
            LogoIcon.Source = logo;
            LogoBig.Source = logo;
        }
        catch (Exception ex)
        {
            Log.Warn($"logo image not loaded: {ex.Message}");
        }
    }

    /// <summary>Kick off the async initialization sequence (stages drive the splash window).</summary>
    public void RunInitAsync()
    {
        if (_initRunning) return;
        _initRunning = true;
        InitializeAsync().ContinueWith(_ => _initRunning = false, TaskScheduler.Default);
    }

    private async Task InitializeAsync()
    {
        try
        {
            SetSplash(0, "در حال آماده‌سازی…");
            _settings = Settings.Load();
            _api = new ApiClient(_settings);

            SetSplash(1, "بررسی اتصال…");
            try
            {
                _config = await _api.GetConfigAsync();
            }
            catch (Exception ex)
            {
                Log.Warn($"config fetch failed — using safe defaults: {ex.Message}");
                _config = null;
            }
            ApplyConfig(_config);

            SetSplash(2, "بررسی شبکهٔ شما…");
            var dohEnabled = _config?.Doh?.Enabled ?? true;
            var dohEndpoint = _config?.Doh?.Endpoint;
            _doh?.Dispose();
            _doh = new DohClient(dohEndpoint); // Android parity: ONE pinned endpoint (config or AdGuard default)

            // sanity probe on the LIVE API host (build-injected) — answers "does the DoH path
            // work on this machine at all" BEFORE we choose the site-loading mode
            var probeHost = ApprovedDomains.NormalizeHost(new Uri(AppInfo.ApiBaseDefault).Host);
            var sw = Stopwatch.StartNew();
            var retried = false;
            var dohOk = false;
            if (dohEnabled)
            {
                try { await _doh.ResolveAsync(probeHost); dohOk = true; }
                catch (DohException) { }
                catch (Exception ex) { Log.Warn($"DoH sanity probe crashed: {ex.Message}"); }
                if (!dohOk)
                {
                    retried = true; // one retry round — slow/lossy networks often answer on pass two
                    try { await _doh.ResolveAsync(probeHost); dohOk = true; }
                    catch { /* stays false */ }
                }
            }

            // direct-TLS diagnostic: mirrors exactly what a plain browser connection faces
            // (system DNS resolution + plain SNI) — tells us whether direct mode is a real option
            (_directTlsOk, _directTlsError) = await ProbeDirectTlsAsync(probeHost);

            bool proxyMode = false;
            if (dohOk)
            {
                try
                {
                    var proxy = new LocalProxy { UnapprovedDirect = true };
                    _proxyPort = proxy.Start(_approvedDomains.ToHashSet(), _doh);
                    _proxy = proxy;
                    proxyMode = true;
                }
                catch (Exception ex)
                {
                    Log.Error("local proxy failed to start", ex);
                    _proxy = null;
                    _proxyPort = 0;
                }
            }

            // mode ladder (Android parity first, browser parity as fallback — never a dead end):
            //  proxy_doh           DoH verified → loopback proxy dials the real IP (poison-proof)
            //  direct_verified     DoH dead but direct TLS proven → plain WebView2
            //  direct_last_resort  nothing verified → plain WebView2 anyway — exactly what the
            //                      user's own browser does; we never silently give up
            _netMode = proxyMode ? "proxy_doh" : (_directTlsOk ? "direct_verified" : "direct_last_resort");
            Log.Info($"net diag: doh_ok={dohOk} direct_tls={_directTlsOk} mode={_netMode} ({sw.ElapsedMilliseconds} ms, retry={retried})");
            _api?.EnqueueEvent("net_diag", new Dictionary<string, string>
            {
                ["config_ok"] = (_config is not null).ToString(),
                ["doh"] = dohOk ? "ok" : "none",
                ["direct"] = _directTlsOk.ToString(),
                ["direct_err"] = _directTlsError ?? "",
                ["mode"] = _netMode,
                ["ms"] = sw.ElapsedMilliseconds.ToString(),
                ["retry"] = retried.ToString(),
            });

            SetSplash(3, "بررسی نسخه…");
            _ = RunBackgroundTelemetryAsync(); // register/heartbeat/events/update-check — never blocks the site

            SetSplash(4, "بارگذاری MiliConfig…");
            var env = await CreateEnvironmentAsync(proxyMode ? _proxyPort : 0);
            await Wv.EnsureCoreWebView2Async(env);
            ConfigureWebView();
            Wv.CoreWebView2.Navigate(_websiteUrl);
        }
        catch (Exception ex)
        {
            Log.Error("initialization failed", ex);
            ShowOfflinePanel(BuildOfflineDetail(ex));
            _splash.FinishAndClose();
        }
    }

    private void ApplyConfig(ConfigResponse? config)
    {
        if (!string.IsNullOrWhiteSpace(config?.WebsiteUrl) && Uri.TryCreate(config.WebsiteUrl, UriKind.Absolute, out var site) && site.Scheme == "https")
            _websiteUrl = site.ToString();

        _approvedDomains = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var d in config?.ApprovedDomains ?? new List<string>())
        {
            var n = ApprovedDomains.NormalizeHost(d);
            if (n.Length > 0) _approvedDomains.Add(n);
        }
        var siteHost = ApprovedDomains.NormalizeHost(new Uri(_websiteUrl).Host);
        _approvedDomains.Add(siteHost);
        if (_approvedDomains.Count == 1 && _approvedDomains.First() == "")
            _approvedDomains.Add(AppInfo.ApprovedDomainDefault);
    }

    private async Task<CoreWebView2Environment> CreateEnvironmentAsync(int proxyPort)
    {
        var options = new CoreWebView2EnvironmentOptions();
        if (proxyPort > 0)
            options.AdditionalBrowserArguments = $"--proxy-server=http://127.0.0.1:{proxyPort}";
        Directory.CreateDirectory(AppPaths.WebView2UserDataDir);
        return await CoreWebView2Environment.CreateAsync(null, AppPaths.WebView2UserDataDir, options);
    }

    /// <summary>Diagnostic: resolve <paramref name="host"/> via the system resolver, dial port 443
    /// and complete a TLS handshake with the real SNI. This is exactly the connection a browser
    /// WITHOUT secure DNS would attempt — success means plain direct mode is genuinely available,
    /// failure (e.g. RST on the ClientHello) means the host is DNS-poisoned or SNI-blocked.</summary>
    private static async Task<(bool Ok, string? Error)> ProbeDirectTlsAsync(string host)
    {
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
            var ips = await Dns.GetHostAddressesAsync(host, timeout.Token);
            var ip = ips.FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork);
            if (ip is null) return (false, "no-a-record");

            using var tcp = new TcpClient();
            await tcp.ConnectAsync(ip, 443, timeout.Token);
            await using var stream = tcp.GetStream();
            using var ssl = new SslStream(stream, leaveInnerStreamOpen: false);
            await ssl.AuthenticateAsClientAsync(new SslClientAuthenticationOptions
            {
                TargetHost = host,
            }, timeout.Token);
            return (true, null);
        }
        catch (Exception ex)
        {
            return (false, ex.GetType().Name);
        }
    }

    private void ConfigureWebView()
    {
        var core = Wv.CoreWebView2;
        core.Settings.IsScriptEnabled = true;
        core.Settings.AreDefaultContextMenusEnabled = true;
        core.Settings.AreHostObjectsAllowed = false; // no host-object bridge — spec §13
        core.Settings.IsBuiltInErrorPageEnabled = false;

        try { core.Profile.PreferredColorScheme = CoreWebView2PreferredColorScheme.Dark; }
        catch { /* older runtimes may not expose the profile API */ }

        core.DocumentTitleChanged += (_, _) => { Title = $"{core.DocumentTitle} — MiliConfig Pro"; };
        core.NavigationStarting += OnNavigationStarting;
        core.NavigationCompleted += OnNavigationCompleted;
        core.WebMessageReceived += OnWebMessageReceived;
        core.NewWindowRequested += OnNewWindowRequested;
        core.ProcessFailed += (_, e) => Log.Error($"webview process failed: {e.ProcessFailedKind}");
    }

    // ---------- navigation policy ----------

    private void OnNavigationStarting(object? sender, CoreWebView2NavigationStartingEventArgs e)
    {
        if (!Uri.TryCreate(e.Uri, UriKind.Absolute, out var uri)) return;
        if (uri.Scheme is not ("http" or "https")) return; // about:, data:, javascript: … stay in-app

        var host = ApprovedDomains.NormalizeHost(uri.Host);
        if (ApprovedDomains.IsApproved(host, _approvedDomains))
        {
            _lastNavWasSite = host == ApprovedDomains.NormalizeHost(new Uri(_websiteUrl).Host);
            return;
        }

        // non-approved origin: cancel and open in the user's browser (https only)
        e.Cancel = true;
        if (uri.Scheme == "https")
        {
            try
            {
                Process.Start(new ProcessStartInfo(uri.ToString()) { UseShellExecute = true });
            }
            catch (Exception ex)
            {
                Log.Warn($"failed to open external url in browser: {ex.Message}");
            }
        }
    }

    private void OnNavigationCompleted(object? sender, CoreWebView2NavigationCompletedEventArgs e)
    {
        if (!_lastNavWasSite) return;
        _lastNavWasSite = false;

        if (e.IsSuccess)
        {
            _splash.FinishAndClose();
            if (!_siteLoadReported)
            {
                _siteLoadReported = true;
                _api?.EnqueueEvent("website_load_ok", new Dictionary<string, string> { ["url"] = _websiteUrl });
                _ = FlushEventsQuietlyAsync();
            }
            return;
        }

        // navigation failed (WebView2 reports failures through NavigationCompleted with
        // IsSuccess=false + WebErrorStatus — there is no separate NavigationFailed event)
        Log.Warn($"main site navigation failed: {e.WebErrorStatus}");
        _api?.EnqueueEvent("website_load_fail", new Dictionary<string, string> { ["url"] = _websiteUrl, ["error"] = e.WebErrorStatus.ToString() });
        _ = FlushEventsQuietlyAsync();
        try
        {
            Wv.CoreWebView2.NavigateToString(BuildOfflineHtml());
        }
        catch (Exception ex)
        {
            Log.Error("failed to render offline page", ex);
        }
        _splash.FinishAndClose();
    }

    private void OnWebMessageReceived(object? sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        try
        {
            var msg = e.TryGetWebMessageAsString();
            if (msg == "miliconfig-retry" && !string.IsNullOrEmpty(_websiteUrl))
            {
                OfflinePanel.Visibility = Visibility.Collapsed;
                Wv.CoreWebView2.Navigate(_websiteUrl);
            }
            else if (msg == "miliconfig-open-browser" && !string.IsNullOrEmpty(_websiteUrl))
            {
                // last-resort exit: the site in the user's own browser, where their VPN/proxy
                // or browser-level settings apply
                Process.Start(new ProcessStartInfo(_websiteUrl) { UseShellExecute = true });
            }
        }
        catch (Exception ex)
        {
            Log.Warn($"web message handling failed: {ex.Message}");
        }
    }

    private void OnNewWindowRequested(object? sender, CoreWebView2NewWindowRequestedEventArgs e)
    {
        // popups never open inside the shell window
        if (Uri.TryCreate(e.Uri, UriKind.Absolute, out var uri) && uri.Scheme == "https")
        {
            try { Process.Start(new ProcessStartInfo(uri.ToString()) { UseShellExecute = true }); }
            catch { /* ignore */ }
        }
        e.Handled = true;
    }

    // ---------- custom caption buttons (native Aero buttons are invisible on the dark strip) ----------

    private void MinimizeButton_Click(object sender, RoutedEventArgs e) => WindowState = WindowState.Minimized;

    private void MaximizeButton_Click(object sender, RoutedEventArgs e)
        => WindowState = WindowState == WindowState.Maximized ? WindowState.Normal : WindowState.Maximized;

    private void CloseButton_Click(object sender, RoutedEventArgs e) => Close();

    // ---------- keyboard / mouse navigation ----------

    private void OnPreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.F5)
        {
            Wv.CoreWebView2?.Reload();
            e.Handled = true;
        }
        else if (e.Key == Key.Left && Keyboard.Modifiers == ModifierKeys.Alt)
        {
            if (Wv.CoreWebView2?.CanGoBack == true) Wv.CoreWebView2.GoBack();
            e.Handled = true;
        }
    }

    private void OnPreviewMouseUp(object sender, MouseButtonEventArgs e)
    {
        if (e.ChangedButton == MouseButton.XButton1 && Wv.CoreWebView2?.CanGoBack == true)
        {
            Wv.CoreWebView2.GoBack();
            e.Handled = true;
        }
    }

    // ---------- telemetry / updates (fire-and-forget, retried on next launch) ----------

    private async Task RunBackgroundTelemetryAsync()
    {
        try
        {
            var firstLaunch = string.IsNullOrEmpty(_settings.LastInstalledVersion);
            _api?.EnqueueEvent(firstLaunch ? "first_launch" : "launch");

            try
            {
                await _api!.RegisterAsync();
                _settings.Save();
            }
            catch (Exception ex)
            {
                Log.Warn($"register deferred to next launch: {ex.Message}");
            }

            try
            {
                await _api!.HeartbeatAsync();
            }
            catch (Exception ex)
            {
                Log.Warn($"heartbeat failed: {ex.Message}");
            }

            if (!firstLaunch && _settings.LastInstalledVersion != AppInfo.AppVersion)
            {
                _api?.EnqueueEvent("version_changed", new Dictionary<string, string>
                {
                    ["from"] = _settings.LastInstalledVersion,
                    ["to"] = AppInfo.AppVersion,
                });
            }
            _settings.LastInstalledVersion = AppInfo.AppVersion;
            _settings.Save();

            await _api!.FlushEventsAsync();

            await RunUpdateCheckAsync();

            // notification pull polling (interval from config, minimum 15 minutes)
            StartNotificationPolling(_config?.UpdateCheckIntervalMin ?? AppInfo.UpdateCheckIntervalMinDefault);
        }
        catch (Exception ex)
        {
            Log.Error("background telemetry failed", ex);
        }
    }

    private async Task FlushEventsQuietlyAsync()
    {
        try { await _api!.FlushEventsAsync(); }
        catch { /* offline queue keeps the events */ }
    }

    private async Task RunUpdateCheckAsync()
    {
        try
        {
            var service = new UpdateService(_api!, _settings);
            var check = await service.CheckAsync();
            _api?.EnqueueEvent("update_check");
            if (!check.UpdateAvailable || string.IsNullOrWhiteSpace(check.Version)) return;
            if (Semver.Compare(check.Version, AppInfo.AppVersion) <= 0) return;
            if (_settings.LastOfferedVersion == check.Version && !check.Mandatory) return;

            var dialog = new UpdateOfferDialog(check) { Owner = this };
            dialog.ShowDialog();
            if (!dialog.Accepted)
            {
                _settings.LastOfferedVersion = check.Version;
                _settings.Save();
                return;
            }

            await ReportReleaseQuietlyAsync("download_started", check.ReleaseId, null);

            StagedUpdate staged;
            try
            {
                staged = await service.DownloadAndStageAsync(check, new Progress<double>(p =>
                    Dispatcher.BeginInvoke(() => dialog.SetProgress(p))));
            }
            catch (ChecksumMismatchException ex)
            {
                Log.Error("update checksum mismatch", ex);
                await ReportReleaseQuietlyAsync("install_failed", check.ReleaseId, ex.Message);
                dialog.ShowDownloadError("بررسی سلامت فایل به‌روزرسانی ناموفق بود؛ دانلود لغو شد. لطفاً بعداً دوباره تلاش کنید.");
                return;
            }
            catch (Exception ex)
            {
                Log.Error("update download/stage failed", ex);
                await ReportReleaseQuietlyAsync("install_failed", check.ReleaseId, ex.Message);
                dialog.ShowDownloadError("دانلود یا آماده‌سازی به‌روزرسانی ناموفق بود. لطفاً بعداً دوباره تلاش کنید.");
                return;
            }

            await ReportReleaseQuietlyAsync("download_completed", check.ReleaseId, null);
            dialog.SetPreparing();

            if (_settings.DistributionType == Settings.DistributionPortable)
            {
                // portable: spawn self with --apply-update; the child swaps files after we exit
                if (!service.SpawnApplyUpdate(staged.StagedDir!))
                {
                    dialog.ShowDownloadError("اجرای فرآیند به‌روزرسانی ناموفق بود؛ لطفاً برنامه را دستی به‌روزرسانی کنید.");
                    return;
                }
                Application.Current.Shutdown();
            }
            else
            {
                // installer channel: run the NSIS setup silently and verify its exit code
                var exitOk = await RunInstallerSilentlyAsync(staged.SetupExePath!);
                await ReportReleaseQuietlyAsync(exitOk ? "install_verified" : "install_failed",
                    check.ReleaseId, exitOk ? "installer exit 0" : "installer failed");
                Application.Current.Shutdown();
            }
        }
        catch (Exception ex)
        {
            Log.Error("update check failed", ex);
        }
    }

    private async Task ReportReleaseQuietlyAsync(string @event, long releaseId, string? detail)
    {
        try { await _api!.ReportReleaseAsync(@event, releaseId, detail); }
        catch (Exception ex) { Log.Warn($"release report '{@event}' failed: {ex.Message}"); }
    }

    private static async Task<bool> RunInstallerSilentlyAsync(string setupExePath)
    {
        try
        {
            var psi = new ProcessStartInfo(setupExePath, "/S") { UseShellExecute = true };
            using var p = Process.Start(psi);
            if (p is null) return false;
            return await Task.Run(() => p.WaitForExit(TimeSpan.FromMinutes(10))) && p.ExitCode == 0;
        }
        catch (Exception ex)
        {
            Log.Error("silent installer run failed", ex);
            return false;
        }
    }

    // ---------- notifications (pull polling + Windows toast) ----------

    private void SubscribeToastActivation()
    {
        try
        {
            ToastNotificationManagerCompat.OnActivated += OnToastActivated;
        }
        catch (Exception ex)
        {
            Log.Warn($"toast activation unavailable (feature-guard): {ex.Message}");
        }
    }

    private async void OnToastActivated(ToastNotificationActivatedEventArgsCompat e)
    {
        try
        {
            var (url, nid) = ParseToastArguments(e.Argument);
            if (!string.IsNullOrWhiteSpace(url) && Uri.TryCreate(url, UriKind.Absolute, out var u) && u.Scheme == "https")
            {
                Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
            }
            if (nid > 0)
            {
                try { await _api!.ReportNotificationAsync(nid, "clicked"); }
                catch { /* retried implicitly next poll cycle is not needed for click reports */ }
            }
        }
        catch (Exception ex)
        {
            Log.Warn($"toast activation handling failed: {ex.Message}");
        }
    }

    private static (string Url, long Nid) ParseToastArguments(string? argument)
    {
        var url = "";
        long nid = 0;
        if (string.IsNullOrWhiteSpace(argument)) return (url, nid);
        foreach (var pair in argument.Split('&'))
        {
            var kv = pair.Split('=', 2);
            if (kv.Length != 2) continue;
            var key = Uri.UnescapeDataString(kv[0]);
            var value = Uri.UnescapeDataString(kv[1]);
            if (key == "url") url = value;
            else if (key == "nid" && long.TryParse(value, out var n)) nid = n;
        }
        return (url, nid);
    }

    private void StartNotificationPolling(int intervalMinutes)
    {
        if (_notificationTimer is not null) return;
        var minutes = Math.Max(15, intervalMinutes); // minimum 15 minutes
        _notificationTimer = new DispatcherTimer { Interval = TimeSpan.FromMinutes(minutes) };
        _notificationTimer.Tick += async (_, _) => await PollAndShowNotificationsAsync();
        _notificationTimer.Start();
    }

    private async Task PollAndShowNotificationsAsync()
    {
        if (_api is null) return;
        var service = new NotificationService(_api);
        var items = await service.PollAsync();
        foreach (var item in items)
        {
            try
            {
                var builder = new ToastContentBuilder()
                    .AddText(item.DisplayTitle)
                    .AddText(item.DisplayMessage);
                if (!string.IsNullOrWhiteSpace(item.DestinationUrl))
                    builder.AddArgument("url", item.DestinationUrl!);
                if (item.Id > 0)
                    builder.AddArgument("nid", item.Id.ToString());
                builder.Show(); // feature-guard: throws when toasts are unsupported → logged, app continues

                _api.EnqueueEvent("notification_received", new Dictionary<string, string> { ["id"] = item.Id.ToString() });
                _ = ReportDeliveredQuietlyAsync(item.Id);
            }
            catch (Exception ex)
            {
                Log.Warn($"toast display failed (feature-guard): {ex.Message}");
            }
        }
    }

    private async Task ReportDeliveredQuietlyAsync(long notificationId)
    {
        try { await _api!.ReportNotificationAsync(notificationId, "delivered"); }
        catch (Exception ex) { Log.Warn($"notification delivered-report failed: {ex.Message}"); }
    }

    // ---------- offline / lifecycle ----------

    private void ShowOfflinePanel(string detail)
    {
        Dispatcher.Invoke(() =>
        {
            OfflineDetail.Text = detail;
            OfflinePanel.Visibility = Visibility.Visible;
        });
    }

    private static string BuildOfflineDetail(Exception ex)
        => ex.Message.Contains("WebView2", StringComparison.OrdinalIgnoreCase)
            ? "اجزای نمایش وب (Microsoft Edge WebView2 Runtime) روی این ویندوز نصب نیست؛ لطفاً آن را نصب کنید و دوباره تلاش کنید."
            : "برنامه نتوانست به‌صورت امن به سایت MiliConfig متصل شود؛ اتصال اینترنت را بررسی کنید و دوباره تلاش کنید.";

    private void RetryButton_Click(object sender, RoutedEventArgs e)
    {
        OfflinePanel.Visibility = Visibility.Collapsed;
        if (Wv.CoreWebView2 is null)
        {
            RunInitAsync();
        }
        else
        {
            // environment already healthy — just navigate again
            Wv.CoreWebView2.Navigate(_websiteUrl);
        }
    }

    private async void OnWindowClosed(object? sender, EventArgs e)
    {
        _notificationTimer?.Stop();
        try
        {
            if (_proxy is not null) await _proxy.StopAsync();
        }
        catch (Exception ex)
        {
            Log.Error("proxy stop failed", ex);
        }
        _doh?.Dispose();
        _api?.Dispose();
    }

    private void SetSplash(int stage, string label)
    {
        try { _splash?.SetStage(stage, label); }
        catch { /* splash may already be gone */ }
    }

    // ---------- offline HTML page (NavigationFailed safe-failure) ----------

    private string BuildOfflineHtml()
    {
        // The retry button posts 'miliconfig-retry' to the host (real re-navigation). A plain
        // location.reload() cannot recover a NavigateToString document — it would only reload
        // the static offline HTML — so the message channel is the actual recovery path.
        var hint = BuildOfflineHint();
        var diag = "تشخیص خودکار: " +
                   $"دریافت کانفیگ {(_config is not null ? "✓" : "✗")} · " +
                   $"DNS امن {(string.Equals(_netMode, "proxy_doh", StringComparison.Ordinal) ? "✓" : "✗")} · " +
                   $"اتصال مستقیم {(_directTlsOk ? "✓" : "✗")} · " +
                   $"مود {_netMode}";
        return
            "<!doctype html><html lang=\"fa\" dir=\"rtl\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style>" +
            "body{margin:0;min-height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;" +
            "background:#080F0B;color:#F5F8F1;font-family:'Segoe UI',Tahoma,sans-serif;gap:14px;padding:24px;text-align:center}" +
            "h1{font-size:20px;font-weight:800;margin:0}" +
            "p{color:#A6B3A2;font-size:14px;line-height:1.9;margin:0;max-width:440px}" +
            ".hint{color:#B7E34A}" +
            ".diag{color:#5B6B58;font-size:12px}" +
            ".row{display:flex;gap:12px;flex-wrap:wrap;justify-content:center}" +
            "button{margin-top:10px;background:#B7E34A;color:#0A120C;border:0;border-radius:12px;padding:13px 44px;" +
            "font-size:15px;font-family:inherit;font-weight:700;cursor:pointer}" +
            "button.ghost{background:transparent;color:#B7E34A;border:1px solid #3AB7E34A;padding:12px 28px}" +
            "button:active{opacity:.85}" +
            "</style></head><body>" +
            "<h1>اتصال برقرار نشد</h1>" +
            "<p>سایت MiliConfig از این شبکه در دسترس نیست؛ اتصال اینترنت را بررسی کنید یا چند لحظه بعد دوباره تلاش کنید.</p>" +
            $"<p class=\"hint\">{hint}</p>" +
            $"<p class=\"diag\">{diag}</p>" +
            "<div class=\"row\">" +
            "<button onclick=\"retry()\">تلاش دوباره</button>" +
            "<button class=\"ghost\" onclick=\"openBrowser()\">باز کردن در مرورگر</button>" +
            "</div>" +
            "<script>function retry(){ try { location.reload(); } catch (e) {} " +
            "try { window.chrome.webview.postMessage('miliconfig-retry'); } catch (e) {} }" +
            "function openBrowser(){ try { window.chrome.webview.postMessage('miliconfig-open-browser'); } catch (e) {} }</script>" +
            "</body></html>";
    }

    /// <summary>Accurate, diagnostics-aware Persian hint — the app knows which paths it already
    /// verified, so the hint must match reality instead of guessing.</summary>
    private string BuildOfflineHint()
    {
        if (string.Equals(_netMode, "proxy_doh", StringComparison.Ordinal))
            return "نکته: اتصال امن DoH برنامه روی شبکهٔ شما مسدود شده است؛ اگر پروکسی یا فیلترشکن دارید روشن کنید و دوباره تلاش کنید.";
        return _directTlsOk
            ? "نکته: اتصال مستقیم سالم است ولی بارگذاری سایت ناموفق بود؛ چند لحظه بعد دوباره تلاش کنید."
            : "نکته: نه سرویس DNS امن در دسترس بود و نه اتصال مستقیم؛ اگر پروکسی یا فیلترشکن دارید آن را روشن کنید و «تلاش دوباره» را بزنید.";
    }

    // ---------- dark title bar ----------

    protected override void OnSourceInitialized(EventArgs e)
    {
        base.OnSourceInitialized(e);
        try
        {
            var hwnd = new WindowInteropHelper(this).Handle;
            var dark = 1;
            _ = DwmSetWindowAttribute(hwnd, DwmUseImmersiveDarkMode, ref dark, sizeof(int));
        }
        catch
        {
            // pre-1809 Windows: standard light title bar is acceptable
        }
    }

    private const int DwmUseImmersiveDarkMode = 20;

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);
}
