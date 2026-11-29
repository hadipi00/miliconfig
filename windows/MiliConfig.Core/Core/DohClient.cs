using System.Collections.Concurrent;
using System.Net;
using System.Net.Http.Headers;

namespace MiliConfig.Core;

public sealed class DohException : Exception
{
    public DohException(string message, Exception? inner = null) : base(message, inner) { }
}

/// <summary>
/// RFC 8484 DNS-over-HTTPS client pinned to the AdGuard endpoint (owner policy: AdGuard only —
/// no Cloudflare, no Google, no other resolver is ever contacted). Used exclusively by the local
/// proxy to resolve approved hosts, so the (possibly poisoned) system resolver is bypassed.
///
/// NOTE (documented bootstrap, mirrors architecture §3): the endpoint's own hostname
/// (d.adguard-dns.com) is resolved once via the OS resolver inside HttpClient/SocketsHttpHandler;
/// its TLS certificate is always validated by the OS. There is NO fallback to the system resolver
/// for the hosts being looked up — a failed lookup fails closed (DohException).
/// </summary>
public class DohClient : IDisposable
{
    public const string DefaultEndpoint = AppInfo.DoHEndpointDefault;

    private static readonly TimeSpan RequestTimeout = TimeSpan.FromSeconds(4);
    private static readonly TimeSpan MaxCacheTtl = TimeSpan.FromSeconds(300);
    private static readonly TimeSpan NegativeCacheTtl = TimeSpan.FromSeconds(5);

    private readonly HttpClient _http;
    private readonly string _endpoint;
    private readonly SemaphoreSlim _gate = new(4, 4); // max 4 concurrent DoH requests
    private readonly ConcurrentDictionary<string, CacheEntry> _cache = new();
    private int _nextId;

    private sealed record CacheEntry(IPAddress[]? Addresses, DateTime ExpiresAt);

    public DohClient(string? endpoint = null)
    {
        _endpoint = string.IsNullOrWhiteSpace(endpoint) ? DefaultEndpoint : endpoint.Trim();
        var handler = new SocketsHttpHandler
        {
            // Honor the system proxy (browser parity): when outbound traffic only flows through
            // the user's system proxy, direct DoH sockets fail everywhere and protected-host
            // resolution would fail closed even though the browser keeps working.
            PooledConnectionLifetime = TimeSpan.FromMinutes(10),
            AutomaticDecompression = System.Net.DecompressionMethods.None,
        };
        _http = new HttpClient(handler) { Timeout = RequestTimeout };
    }

    /// <summary>Resolve a hostname to IPv4 addresses via DoH. Cached per host for
    /// min(answerTtl, 300s); empty answers are negatively cached for 5s. Throws
    /// <see cref="DohException"/> on any failure — never falls back to system DNS.</summary>
    public virtual async Task<IPAddress[]> ResolveAsync(string host, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(host)) throw new DohException("empty hostname");
        var key = host.Trim().TrimEnd('.').ToLowerInvariant();

        if (_cache.TryGetValue(key, out var hit) && hit.ExpiresAt > DateTime.UtcNow)
            return ValidOrThrow(key, hit.Addresses);

        await _gate.WaitAsync(ct);
        try
        {
            if (_cache.TryGetValue(key, out hit) && hit.ExpiresAt > DateTime.UtcNow)
                return ValidOrThrow(key, hit.Addresses);

            var (ips, ttl) = await QueryAsync(key, ct);
            _cache[key] = new CacheEntry(ips.Length > 0 ? ips : null, DateTime.UtcNow + ttl);
            if (ips.Length == 0) throw new DohException($"DoH: no A records for '{host}' (rcode 0)");
            return ips;
        }
        finally
        {
            _gate.Release();
        }
    }

    private static IPAddress[] ValidOrThrow(string key, IPAddress[]? addresses)
    {
        if (addresses is { Length: > 0 }) return addresses;
        throw new DohException($"DoH: no A records cached for '{key}' (negative entry)");
    }

    private async Task<(IPAddress[] Ips, TimeSpan Ttl)> QueryAsync(string host, CancellationToken ct)
    {
        ushort id = (ushort)Interlocked.Increment(ref _nextId);
        byte[] query = DnsWire.BuildQueryA(host, id);

        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(RequestTimeout);

        using var req = new HttpRequestMessage(HttpMethod.Post, _endpoint);
        req.Content = new ByteArrayContent(query);
        req.Content.Headers.ContentType = new MediaTypeHeaderValue("application/dns-message");

        using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, timeout.Token);
        if ((int)resp.StatusCode / 100 != 2)
            throw new DohException($"DoH endpoint returned HTTP {(int)resp.StatusCode} for '{host}'");

        using var bodyMs = new MemoryStream();
        await resp.Content.CopyToAsync(bodyMs, timeout.Token);
        var body = bodyMs.ToArray();

        if (body.Length < DnsWire.HeaderSize) throw new DohException("DoH response truncated");
        var rcode = DnsWire.ResponseCode(body);
        if (rcode != 0) throw new DohException($"DoH response rcode={rcode} for '{host}'");

        var records = DnsWire.ParseARecords(body);
        var seen = new HashSet<string>();
        var ips = new List<IPAddress>();
        foreach (var r in records)
        {
            if (!IPAddress.TryParse(r.Ip, out var ip) || !seen.Add(r.Ip)) continue;
            ips.Add(ip);
        }

        var ttl = records.Count > 0
            ? TimeSpan.FromSeconds(Math.Min(records.Min(r => r.Ttl), MaxCacheTtl.TotalSeconds))
            : NegativeCacheTtl;
        return (ips.ToArray(), ttl);
    }

    /// <summary>Test hook: drop all cached entries.</summary>
    public void ClearCache() => _cache.Clear();

    public void Dispose()
    {
        _http.Dispose();
        _gate.Dispose();
    }
}
