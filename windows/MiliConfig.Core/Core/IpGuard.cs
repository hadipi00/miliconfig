using System.Net;

namespace MiliConfig.Core;

/// <summary>
/// DNS-rebinding / SSRF guard for resolved IP addresses. Every address the local proxy is about
/// to tunnel to must pass <see cref="IsForbidden"/> — forbidden classes:
/// loopback, unspecified ("any"), link-local (incl. the cloud-metadata address 169.254.169.254),
/// site-local/private ranges, CGNAT 100.64/10, benchmark 198.18/15, multicast/reserved,
/// IPv6 ULA fc00::/7, IPv6 loopback/link-local.
/// </summary>
public static class IpGuard
{
    public static bool IsForbidden(IPAddress ip)
    {
        if (ip is null) return true;

        // IPv4-mapped IPv6 (::ffff:a.b.c.d) must be judged by its IPv4 form.
        if (ip.IsIPv4MappedToIPv6) ip = ip.MapToIPv4();

        if (ip.AddressFamily == System.Net.Sockets.AddressFamily.InterNetwork) return IsForbiddenV4(ip.GetAddressBytes());
        if (ip.AddressFamily == System.Net.Sockets.AddressFamily.InterNetworkV6) return IsForbiddenV6(ip.GetAddressBytes());
        return true; // unknown address family → fail closed
    }

    /// <summary>Parse a host string as an IP literal and check it. Non-IP strings (hostnames) return false —
    /// hostname policy is enforced separately by the allowlist.</summary>
    public static bool IsForbiddenLiteral(string? host)
    {
        if (string.IsNullOrWhiteSpace(host)) return true;
        var s = host.Trim().TrimEnd('.');
        return IPAddress.TryParse(s, out var ip) && IsForbidden(ip);
    }

    private static bool IsForbiddenV4(byte[] b)
    {
        if (b.Length != 4) return true;
        var b0 = b[0];

        if (b0 == 127) return true;                       // loopback 127/8
        if (b0 == 0) return true;                         // "this network" / unspecified 0.0.0.0
        if (b0 == 169 && b[1] == 254) return true;        // link-local 169.254/16 (incl. metadata 169.254.169.254)
        if (b0 == 10) return true;                        // private 10/8
        if (b0 == 172 && b[1] >= 16 && b[1] <= 31) return true;  // private 172.16/12
        if (b0 == 192 && b[1] == 168) return true;        // private 192.168/16
        if (b0 == 100 && b[1] >= 64 && b[1] <= 127) return true; // CGNAT 100.64/10
        if (b0 == 198 && (b[1] == 18 || b[1] == 19)) return true; // benchmark 198.18/15
        if (b0 == 192 && b[1] == 0 && b[2] == 2) return true;     // TEST-NET-1 documentation 192.0.2/24
        if (b0 >= 224) return true;                       // multicast 224/4, reserved 240/4, broadcast

        return false;
    }

    private static bool IsForbiddenV6(byte[] b)
    {
        if (b.Length != 16) return true;
        var b0 = b[0];
        var b1 = b[1];

        if (b.All(x => x == 0)) return true;                           // :: (unspecified)
        if (b[..15].All(x => x == 0) && b[15] == 1) return true;       // ::1 (loopback)
        if (b0 == 0xfc || b0 == 0xfd) return true;                     // ULA fc00::/7
        if (b0 == 0xfe && (b1 & 0xC0) == 0x80) return true;            // link-local fe80::/10
        if (b0 == 0xfe && (b1 & 0xC0) == 0xC0) return true;            // deprecated site-local fec0::/10
        if (b0 == 0xff) return true;                                   // multicast ff00::/8
        if (b0 == 0x20 && b1 == 0x01 && b[2] == 0x0d && b[3] == 0xb8) return true; // documentation 2001:db8::/32

        return false;
    }
}
