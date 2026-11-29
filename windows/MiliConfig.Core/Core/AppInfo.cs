namespace MiliConfig.Core;

/// <summary>Build-time constants. Mirrors the constants used by the other MiliConfig clients.</summary>
public static class AppInfo
{
    public const string AppVersion = "1.0.0";
    public const string Platform = "windows";

    /// <summary>
    /// Default API base. This placeholder is replaced with the real Worker URL by the release
    /// build pipeline (same convention as <c>API_BASE_DEFAULT</c> on Android). Overridable at
    /// runtime through settings.json (<see cref="Settings.ApiBase"/>), never hardcoded elsewhere.
    /// </summary>
    public const string ApiBaseDefault = "https://miliconfig-api.NOT-SET-YET.workers.dev";

    /// <summary>Website fallback used when the backend config is unreachable. Points at the
    /// live panel path on the current worker (the /config endpoint advertises exactly this
    /// URL) — a stale fallback here poisons BOTH the DoH sanity probe and the first navigation.</summary>
    public const string WebsiteUrlDefault = "https://mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev/panel";

    /// <summary>Approved-domain fallback used when the backend config is unreachable.</summary>
    public const string ApprovedDomainDefault = "mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev";

    public const string DoHEndpointDefault = "https://d.adguard-dns.com/dns-query";

    public const int UpdateCheckIntervalMinDefault = 360;
}

/// <summary>Filesystem locations. All user data lives under %APPDATA%\MiliConfig (outside the
/// replaceable application directory — required by the portable self-update flow, spec §8).</summary>
public static class AppPaths
{
    private static string? _overrideDir;

    /// <summary>Directory for settings, event queue and update staging.</summary>
    public static string SettingsDir
    {
        get
        {
            if (_overrideDir is not null) return _overrideDir;
            var appData = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);
            return Path.Combine(string.IsNullOrWhiteSpace(appData) ? "." : appData, "MiliConfig");
        }
    }

    /// <summary>Test hook: redirect all paths to a scratch directory. Pass null to restore the default.</summary>
    public static void OverrideForTests(string? dir) => _overrideDir = dir;

    public static string SettingsFilePath => Path.Combine(SettingsDir, "settings.json");
    public static string EventsQueuePath => Path.Combine(SettingsDir, "events.queue.jsonl");

    public static string UpdateRootDir => Path.Combine(SettingsDir, "update");
    public static string UpdateDownloadDir => Path.Combine(UpdateRootDir, "download");
    public static string UpdateInstallDir => Path.Combine(UpdateRootDir, "install");
    public static string UpdateStagedDir => Path.Combine(UpdateRootDir, "staged");
    public static string UpdateBackupDir => Path.Combine(UpdateRootDir, "backup");
    public static string UpdatePendingPath => Path.Combine(UpdateRootDir, "update.pending");
    public static string UpdateDonePath => Path.Combine(UpdateRootDir, "update.done");

    /// <summary>Marker file enabling the portable distribution type (next to the exe).</summary>
    public static string PortableMarkerPath => Path.Combine(AppContext.BaseDirectory, "portable.marker");

    public static string WebView2UserDataDir
    {
        get
        {
            var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            return Path.Combine(string.IsNullOrWhiteSpace(local) ? "." : local, "MiliConfig", "WebView2");
        }
    }
}
