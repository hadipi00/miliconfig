namespace MiliConfig.Core;

/// <summary>MAJOR.MINOR.PATCH version parsing/comparison for release channels.</summary>
public static class Semver
{
    /// <summary>Compare two version strings. Returns -1, 0 or 1. Unparsable input sorts lowest
    /// (null/invalid &lt; any valid version); two invalid strings compare equal.</summary>
    public static int Compare(string? a, string? b)
    {
        var okA = TryParse(a, out var va);
        var okB = TryParse(b, out var vb);
        if (!okA && !okB) return 0;
        if (!okA) return -1;
        if (!okB) return 1;
        if (va.Major != vb.Major) return va.Major < vb.Major ? -1 : 1;
        if (va.Minor != vb.Minor) return va.Minor < vb.Minor ? -1 : 1;
        if (va.Patch != vb.Patch) return va.Patch < vb.Patch ? -1 : 1;
        return 0;
    }

    /// <summary>Parse "1.2.3" (optional leading "v", optional "-prerelease" suffix ignored).
    /// Extra numeric components beyond the third are ignored, missing ones are zero.</summary>
    public static bool TryParse(string? version, out (int Major, int Minor, int Patch) parsed)
    {
        parsed = (0, 0, 0);
        if (string.IsNullOrWhiteSpace(version)) return false;
        var s = version.Trim();
        if (s.Length > 1 && (s[0] == 'v' || s[0] == 'V') && char.IsDigit(s[1])) s = s[1..];
        var dash = s.IndexOf('-');
        if (dash >= 0) s = s[..dash]; // strip pre-release / metadata suffix
        var parts = s.Split('.');
        if (parts.Length == 0 || parts.Length > 3) return false;
        var nums = new int[3];
        for (var i = 0; i < parts.Length; i++)
        {
            if (parts[i].Length == 0 || !parts[i].All(char.IsDigit)) return false;
            if (!int.TryParse(parts[i], out var n) || n < 0) return false;
            nums[i] = n;
        }
        parsed = (nums[0], nums[1], nums[2]);
        return true;
    }
}
