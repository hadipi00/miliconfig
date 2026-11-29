namespace MiliConfig.Core;

/// <summary>Exact-or-subdomain matcher for the approved-domain allowlist. Pure, testable.</summary>
public static class ApprovedDomains
{
    /// <summary>True when <paramref name="host"/> equals an approved entry or is a subdomain of one
    /// ("evil.com" does NOT match "xevil.com"; case and trailing dots are normalized).</summary>
    public static bool IsApproved(string? host, IEnumerable<string>? approved)
    {
        var h = NormalizeHost(host);
        if (h.Length == 0 || approved is null) return false;
        foreach (var raw in approved)
        {
            var a = NormalizeHost(raw);
            if (a.Length == 0) continue;
            if (h == a) return true;
            if (h.EndsWith("." + a, StringComparison.Ordinal)) return true;
        }
        return false;
    }

    /// <summary>Lowercase, trim, strip one trailing dot and any :port suffix.</summary>
    public static string NormalizeHost(string? host)
    {
        if (string.IsNullOrWhiteSpace(host)) return "";
        var h = host.Trim().TrimEnd('.');
        var colon = h.LastIndexOf(':');
        if (colon > 0 && h.IndexOf(':') == colon) h = h[..colon]; // strip :port (leave IPv6 literals alone)
        return h.ToLowerInvariant();
    }
}
