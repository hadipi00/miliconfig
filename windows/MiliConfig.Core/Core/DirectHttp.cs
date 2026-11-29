using System.Net;
using System.Net.Sockets;
using System.Security;

namespace MiliConfig.Core;

/// <summary>
/// v1.0.9 direct-render fallback transport (mirrors the Android v1.0.13 TlsHttp direct
/// render): when the WebView2 main frame dies, the page is fetched with the app's OWN
/// strict-TLS client — TCP connects to the DoH-resolved IP only (no system DNS is ever
/// consulted), TLS/SNI/certificate stay on the real hostname and are never relaxed — and
/// the HTML is rendered via NavigateToString with an injected <c>&lt;base href&gt;</c> so
/// relative assets still resolve against the original origin.
/// </summary>
public static class DirectHttp
{
    private static readonly TimeSpan ConnectTimeout = TimeSpan.FromSeconds(8);
    private static readonly TimeSpan RequestTimeout = TimeSpan.FromSeconds(10);
    private const int MaxBodyBytes = 2 * 1024 * 1024; // WebView2 NavigateToString hard limit is 2MB

    /// <summary>GET <paramref name="url"/> over strict TLS to a DoH-resolved IP. Throws on
    /// resolve failure, TCP failure, non-2xx or oversized body — the caller falls back to
    /// the offline page. <paramref name="doh"/> is the pinned AdGuard DoH client.</summary>
    public static async Task<(int Status, byte[] Body)> GetAsync(string url, DohClient doh, CancellationToken ct = default)
    {
        var uri = new Uri(url);
        var handler = new SocketsHttpHandler
        {
            UseProxy = false,
            AutomaticDecompression = System.Net.DecompressionMethods.All,
            ConnectTimeout = ConnectTimeout,
            // TCP goes to the DoH-resolved IP; SNI + certificate validation stay on the
            // request hostname (handled by SslStream inside the handler — never relaxed).
            ConnectCallback = async (ctx, token) =>
            {
                var host = ctx.DnsEndPoint.Host;
                var ips = await doh.ResolveAsync(host, token).ConfigureAwait(false);
                Exception? last = null;
                foreach (var ip in ips)
                {
                    var socket = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
                    try
                    {
                        await socket.ConnectAsync(new IPEndPoint(ip, ctx.DnsEndPoint.Port), token).ConfigureAwait(false);
                        return new NetworkStream(socket, ownsSocket: true);
                    }
                    catch (Exception ex)
                    {
                        last = ex;
                        socket.Dispose();
                    }
                }
                throw last ?? new DohException($"no usable IP for '{host}'");
            },
        };

        using var http = new HttpClient(handler) { Timeout = RequestTimeout };
        http.DefaultRequestHeaders.UserAgent.ParseAdd($"MiliConfig/{AppInfo.AppVersion} (Windows)");
        http.DefaultRequestHeaders.Accept.ParseAdd("text/html,application/xhtml+xml,*/*");

        using var resp = await http.GetAsync(uri, HttpCompletionOption.ResponseContentRead, ct).ConfigureAwait(false);
        var body = await resp.Content.ReadAsByteArrayAsync(ct).ConfigureAwait(false);
        if (body.Length > MaxBodyBytes)
            throw new DohException($"direct render body too large: {body.Length}");
        return ((int)resp.StatusCode, body);
    }

    /// <summary>
    /// Injects <c>&lt;base href="…"&gt;</c> so a NavigateToString document resolves relative
    /// assets against the original origin. An existing <c>&lt;base&gt;</c> tag is respected;
    /// otherwise the tag goes right after <c>&lt;head…&gt;</c>, then after <c>&lt;html…&gt;</c>,
    /// then prepended. Pure string surgery — self-tested.
    /// </summary>
    public static string EnsureBaseHref(string html, string pageUrl)
    {
        if (string.IsNullOrEmpty(html)) return html;
        // already has a <base …> — respect it
        var idx = html.IndexOf("<base", StringComparison.OrdinalIgnoreCase);
        if (idx >= 0)
        {
            // reject only when it looks like a real tag ("<base " or "<base>"), not e.g. "<baseline>"
            var after = idx + 5;
            if (after >= html.Length || html[after] is '>' or ' ' or '\t' or '\r' or '\n') return html;
        }

        var tag = $"<base href=\"{EscapeAttr(pageUrl)}\">";
        var head = IndexOfTag(html, "head");
        if (head >= 0)
        {
            var gt = html.IndexOf('>', head);
            if (gt >= 0) return html[..(gt + 1)] + tag + html[(gt + 1)..];
        }
        var htmlTag = IndexOfTag(html, "html");
        if (htmlTag >= 0)
        {
            var gt = html.IndexOf('>', htmlTag);
            if (gt >= 0) return html[..(gt + 1)] + tag + html[(gt + 1)..];
        }
        return tag + html;
    }

    /// <summary>Case-insensitive first "&lt;tag" occurrence that starts a real tag (word boundary).</summary>
    private static int IndexOfTag(string html, string tag)
    {
        var needle = "<" + tag;
        var idx = html.IndexOf(needle, StringComparison.OrdinalIgnoreCase);
        while (idx >= 0)
        {
            var after = idx + needle.Length;
            if (after >= html.Length || html[after] is '>' or ' ' or '\t' or '\r' or '\n' or '/') return idx;
            idx = html.IndexOf(needle, idx + 1, StringComparison.OrdinalIgnoreCase);
        }
        return -1;
    }

    private static string EscapeAttr(string value)
        => SecurityElement.Escape(value).Replace("\"", "&quot;");
}
