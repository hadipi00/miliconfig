using System.Text.Json;
using System.Text.Json.Serialization;

namespace MiliConfig.Core;

/// <summary>Persisted application settings (settings.json in %APPDATA%\MiliConfig).</summary>
public sealed class Settings
{
    public const string DistributionInstaller = "installer";
    public const string DistributionPortable = "portable";

    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        WriteIndented = true,
    };

    /// <summary>Random UUID generated on first launch, stable per device-installation (spec §6B).</summary>
    public Guid InstallationId { get; set; } = Guid.NewGuid();

    /// <summary>Random anonymous UUID stable across installations of the same person — no PII (spec §6C).</summary>
    public Guid UserId { get; set; } = Guid.NewGuid();

    /// <summary>API base URL — configuration, never hardcoded per environment.</summary>
    public string ApiBase { get; set; } = AppInfo.ApiBaseDefault;

    /// <summary>"installer" or "portable" — detected from portable.marker next to the executable.</summary>
    public string DistributionType { get; set; } = DetectDistribution();

    /// <summary>Client secret returned by /installations/register. Stored locally only; never logged.</summary>
    public string ClientKey { get; set; } = "";

    /// <summary>Optional free-text device label set by the user (≤64 chars).</summary>
    public string DeviceLabel { get; set; } = "";

    public string LastOfferedVersion { get; set; } = "";

    public string LastInstalledVersion { get; set; } = "";

    /// <summary>"granted" | "denied" | "unknown" (Windows toasts are granted unless the OS blocks them).</summary>
    public string NotificationPermission { get; set; } = "unknown";

    /// <summary>Distribution detection: portable.marker next to AppContext.BaseDirectory → portable.
    /// v1.0.10: a .NET single-file bundle (the one-exe build) has no loose files beside it and no
    /// marker, yet it IS a portable distribution (updates stage+swap through %APPDATA%, never an
    /// installer) — bundled assemblies report an empty <c>Assembly.Location</c>.</summary>
    public static string DetectDistribution()
    {
        if (string.IsNullOrEmpty(typeof(Settings).Assembly.Location)) return DistributionPortable;
        return File.Exists(AppPaths.PortableMarkerPath) ? DistributionPortable : DistributionInstaller;
    }

    /// <summary>Load settings.json (creating a fresh model when missing/corrupt) and re-detect the
    /// distribution type from the environment. <paramref name="dir"/> overrides the settings dir (tests).</summary>
    public static Settings Load(string? dir = null)
    {
        dir ??= AppPaths.SettingsDir;
        Directory.CreateDirectory(dir);
        var path = Path.Combine(dir, "settings.json");
        Settings settings;
        try
        {
            settings = File.Exists(path)
                ? JsonSerializer.Deserialize<Settings>(File.ReadAllText(path), JsonOpts) ?? new Settings()
                : new Settings();
        }
        catch (Exception ex) when (ex is JsonException or IOException)
        {
            settings = new Settings();
        }

        settings.DistributionType = DetectDistribution();
        settings.Normalize();
        return settings;
    }

    /// <summary>Atomic save: write to a temp file in the same directory, then move over the target.</summary>
    public void Save(string? dir = null)
    {
        dir ??= AppPaths.SettingsDir;
        Directory.CreateDirectory(dir);
        var path = Path.Combine(dir, "settings.json");
        var tmp = path + ".tmp";
        File.WriteAllText(tmp, JsonSerializer.Serialize(this, JsonOpts));
        File.Move(tmp, path, overwrite: true);
    }

    private void Normalize()
    {
        // v1.0.9: v1.0.8 shipped with the NOT-SET-YET placeholder as the API base and it
        // was PERSISTED into settings.json on first launch — heal it here so existing
        // installs reach the live backend without hand-editing. A real configured URL is
        // never touched.
        if (string.IsNullOrWhiteSpace(ApiBase) || ApiBase.Contains("NOT-SET-YET", StringComparison.OrdinalIgnoreCase))
            ApiBase = AppInfo.ApiBaseDefault;
        else
            ApiBase = ApiBase.TrimEnd('/');
        DeviceLabel = DeviceLabel?.Trim() ?? "";
        if (DeviceLabel.Length > 64) DeviceLabel = DeviceLabel[..64];
        DistributionType = DistributionType == DistributionPortable ? DistributionPortable : DistributionInstaller;
        if (NotificationPermission is not ("granted" or "denied" or "unknown")) NotificationPermission = "unknown";
    }
}
