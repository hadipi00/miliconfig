namespace MiliConfig.Core;

/// <summary>
/// v1.0.9 URL guard (mirrors the Android v1.0.13 panel-URL guard): the WebView panel URL is
/// ALWAYS the baked canonical worker /panel address (<see cref="AppInfo.WebsiteUrlDefault"/>).
/// A server-config websiteUrl pointing anywhere else — e.g. the legacy SNI-filtered pages.dev
/// host, the retired first-account worker, or a bad admin row — is replaced, so a wrong server
/// value can no longer break the WebView.
/// </summary>
public static class PanelUrlGuard
{
    /// <summary>Lowercase hostname of an absolute http(s) URL; "" when unparseable.</summary>
    public static string HostOf(string? url)
    {
        if (string.IsNullOrWhiteSpace(url)) return "";
        try
        {
            if (!Uri.TryCreate(url.Trim(), UriKind.Absolute, out var u)) return "";
            if (u.Scheme is not ("http" or "https")) return "";
            return ApprovedDomains.NormalizeHost(u.Host);
        }
        catch
        {
            return "";
        }
    }

    /// <summary>
    /// Returns <paramref name="url"/> only when it is an absolute https URL on the baked
    /// canonical worker host; otherwise the baked panel URL is returned instead.
    /// </summary>
    public static string Guard(string? url, string bakedPanelUrl)
    {
        if (!string.IsNullOrWhiteSpace(url)
            && url!.Trim().StartsWith("https://", StringComparison.OrdinalIgnoreCase)
            && HostOf(url) == AppInfo.BakedPanelHost)
        {
            return url.Trim();
        }
        Log.Warn("config websiteUrl rejected (non-canonical host) — baked panel URL used");
        return bakedPanelUrl;
    }
}
