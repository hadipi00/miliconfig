using System.Net;
using System.Net.Sockets;
using System.Text;

namespace MiliConfig.Core.Proxy;

/// <summary>
/// Local loopback HTTP CONNECT proxy (127.0.0.1, random port) used by the WebView2 environment.
/// For every CONNECT host:443 it: (1) checks the host against the approved-domain allowlist,
/// (2) resolves via the pinned DoH client (no system-DNS fallback → no leak), (3) applies the
/// IP guard (DNS-rebinding protection), then (4) opens a blind TCP tunnel — TLS stays end-to-end.
/// Fails closed: non-approved hosts and non-CONNECT requests are rejected with 403, resolution
/// or connection failures with 502. Pure System.Net so it is testable on Linux (self-tests).
/// </summary>
public sealed class LocalProxy : IDisposable
{
    private const int MaxConcurrentConnections = 32;
    private const int MaxHeaderBytes = 16 * 1024;
    private static readonly TimeSpan HeaderTimeout = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan ConnectTimeout = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan IdleTimeout = TimeSpan.FromSeconds(30);
    private static readonly byte[] TunnelEstablished = "HTTP/1.1 200 Connection established\r\n\r\n"u8.ToArray();

    private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
    private readonly SemaphoreSlim _slots = new(MaxConcurrentConnections, MaxConcurrentConnections);
    private readonly CancellationTokenSource _stop = new();

    /// <summary>Ports a CONNECT tunnel may target. Injectable for tests; production default is 443 only.</summary>
    public HashSet<int> AllowedPorts { get; } = new() { 443 };

    /// <summary>Android parity for non-approved hosts. With a global --proxy-server argument
    /// every WebView CONNECT lands here (Android instead uses per-domain proxy rules, so
    /// non-approved traffic never reaches its proxy). TunnelDirect reproduces Android's
    /// "everything else stays DIRECT": system DNS, IP guard, blind tunnel. Tests keep the
    /// strict fail-closed 403 by leaving this unset.</summary>
    public bool UnapprovedDirect { get; set; }

    public long Accepted => Interlocked.Read(ref _accepted);
    public long Rejected => Interlocked.Read(ref _rejected);
    public long Tunneled => Interlocked.Read(ref _tunneled);

    private long _accepted;
    private long _rejected;
    private long _tunneled;
    private Task? _acceptLoop;
    private bool _running;
    private bool _disposed;

    /// <summary>Bind on loopback and start the accept loop. Returns the bound port.</summary>
    /// <exception cref="InvalidOperationException">when already running or binding fails.</exception>
    public int Start(IReadOnlySet<string> allowlist, DohClient doh, bool allowPrivateForTest = false)
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if (_running) throw new InvalidOperationException("proxy already running");

        _allowlist = allowlist ?? throw new ArgumentNullException(nameof(allowlist));
        _doh = doh ?? throw new ArgumentNullException(nameof(doh));
        _allowPrivateForTest = allowPrivateForTest;

        _listener.Start();
        _running = true;
        var port = ((IPEndPoint)_listener.LocalEndpoint).Port;
        Log.Info($"local proxy listening on 127.0.0.1:{port} (allowlist={_allowlist.Count}, ports={string.Join(",", AllowedPorts)}, allowPrivate={allowPrivateForTest})");

        _acceptLoop = Task.Run(AcceptLoopAsync);
        return port;
    }

    private IReadOnlySet<string> _allowlist = new HashSet<string>();
    private DohClient _doh = new();
    private bool _allowPrivateForTest;

    public async Task StopAsync()
    {
        if (!_running) return;
        _running = false;
        _stop.Cancel();
        try { _listener.Stop(); }
        catch { /* already stopped */ }

        if (_acceptLoop is not null)
        {
            try { await Task.WhenAny(_acceptLoop, Task.Delay(2000)); }
            catch { /* ignore */ }
        }

        // give in-flight tunnels a short grace period to drain
        var deadline = DateTime.UtcNow + TimeSpan.FromSeconds(3);
        while (_slots.CurrentCount < MaxConcurrentConnections && DateTime.UtcNow < deadline)
            await Task.Delay(50);
        Log.Info("local proxy stopped");
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        _stop.Cancel();
        try { _listener.Stop(); } catch { /* ignore */ }
        _slots.Dispose();
        _stop.Dispose();
    }

    private async Task AcceptLoopAsync()
    {
        while (!_stop.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await _listener.AcceptTcpClientAsync(_stop.Token);
            }
            catch (Exception) when (_stop.IsCancellationRequested || !_running)
            {
                break;
            }
            catch (SocketException)
            {
                continue;
            }

            Interlocked.Increment(ref _accepted);
            _ = Task.Run(() => HandleClientAsync(client));
        }
    }

    private async Task HandleClientAsync(TcpClient client)
    {
        bool acquired = false;
        try
        {
            acquired = await _slots.WaitAsync(TimeSpan.FromSeconds(15));
            if (!acquired)
            {
                await ReplyAsync(client, "HTTP/1.1 503 Service Unavailable");
                Interlocked.Increment(ref _rejected);
                return;
            }
            await HandleClientCoreAsync(client);
        }
        catch (Exception ex)
        {
            Log.Error("proxy connection handler error", ex);
            Interlocked.Increment(ref _rejected);
        }
        finally
        {
            if (acquired) _slots.Release();
            try { client.Close(); } catch { /* ignore */ }
        }
    }

    private async Task HandleClientCoreAsync(TcpClient client)
    {
        var stream = client.GetStream();

        string? header;
        using (var headerCts = CancellationTokenSource.CreateLinkedTokenSource(_stop.Token))
        {
            headerCts.CancelAfter(HeaderTimeout);
            header = await ReadHeaderAsync(stream, headerCts.Token);
        }
        if (header is null) return; // client gave up / oversized header — silent close

        if (!TryParseConnectTarget(header, out var host, out var port))
        {
            await ReplyAsync(client, "HTTP/1.1 403 Forbidden");
            Interlocked.Increment(ref _rejected);
            return;
        }

        // 1. policy: only CONNECT, only approved ports, only approved hosts, never raw IP literals
        if (!AllowedPorts.Contains(port))
        {
            await ReplyAsync(client, "HTTP/1.1 403 Forbidden");
            Interlocked.Increment(ref _rejected);
            return;
        }
        if (IpGuard.IsForbiddenLiteral(host))
        {
            await ReplyAsync(client, "HTTP/1.1 403 Forbidden");
            Interlocked.Increment(ref _rejected);
            return;
        }
        IPAddress ip;
        if (!ApprovedDomains.IsApproved(host, _allowlist))
        {
            if (!UnapprovedDirect)
            {
                await ReplyAsync(client, "HTTP/1.1 403 Forbidden");
                Interlocked.Increment(ref _rejected);
                return;
            }
            // everything else stays DIRECT (Android parity): system DNS, IP guard, blind tunnel
            try
            {
                using var dnsCts = CancellationTokenSource.CreateLinkedTokenSource(_stop.Token);
                dnsCts.CancelAfter(TimeSpan.FromSeconds(5));
                var ips = await Dns.GetHostAddressesAsync(host, dnsCts.Token);
                ip = ips.FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork)
                     ?? throw new DohException($"no A record for '{host}'");
            }
            catch (OperationCanceledException) { return; } // app shutting down
            catch (Exception ex)
            {
                Log.Warn($"proxy: direct resolve failed for {host}: {ex.Message}");
                await ReplyAsync(client, "HTTP/1.1 502 Bad Gateway");
                Interlocked.Increment(ref _rejected);
                return;
            }
        }
        else
        {
            // protected hosts: resolve via DoH only (fail closed — no system resolver fallback)
            try
            {
                var ips = await _doh.ResolveAsync(host, _stop.Token);
                ip = ips.FirstOrDefault() ?? throw new DohException("no address returned");
            }
            catch (OperationCanceledException) { return; } // app shutting down
            catch (DohException ex)
            {
                Log.Warn($"proxy: DoH failed for {host}: {ex.Message}");
                await ReplyAsync(client, "HTTP/1.1 502 Bad Gateway");
                Interlocked.Increment(ref _rejected);
                return;
            }
        }

        // 3. IP guard (DNS-rebinding protection) — skipped only under explicit test mode
        if (!_allowPrivateForTest && IpGuard.IsForbidden(ip))
        {
            Log.Warn($"proxy: forbidden IP {ip} for {host} — rejected");
            await ReplyAsync(client, "HTTP/1.1 403 Forbidden");
            Interlocked.Increment(ref _rejected);
            return;
        }

        // 4. blind tunnel to ip:port
        TcpClient remote = new();
        try
        {
            using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(_stop.Token);
            connectCts.CancelAfter(ConnectTimeout);
            await remote.ConnectAsync(ip, port, connectCts.Token);
        }
        catch (Exception ex)
        {
            remote.Dispose();
            Log.Warn($"proxy: connect {host} -> {ip}:{port} failed: {ex.Message}");
            await ReplyAsync(client, "HTTP/1.1 502 Bad Gateway");
            Interlocked.Increment(ref _rejected);
            return;
        }

        try
        {
            await stream.WriteAsync(TunnelEstablished, _stop.Token);
            await stream.FlushAsync(_stop.Token);
        }
        catch (Exception)
        {
            remote.Dispose();
            return;
        }
        Interlocked.Increment(ref _tunneled);

        await TunnelAsync(stream, remote.GetStream());
        remote.Dispose();
    }

    /// <summary>Bidirectional copy with a shared 30s idle window: as long as either direction
    /// makes progress the tunnel lives; when both go quiet for 30s (or either side EOFs) both
    /// are torn down. 8 KB chunks.</summary>
    private async Task TunnelAsync(NetworkStream clientStream, NetworkStream remoteStream)
    {
        using var idle = CancellationTokenSource.CreateLinkedTokenSource(_stop.Token);
        var c2r = PumpAsync(clientStream, remoteStream, idle);
        var r2c = PumpAsync(remoteStream, clientStream, idle);
        await Task.WhenAny(c2r, r2c);
        idle.Cancel();
        try { await Task.WhenAll(c2r, r2c); }
        catch { /* one side already failed — both sockets are closed by the caller */ }
    }

    private static async Task PumpAsync(NetworkStream from, NetworkStream to, CancellationTokenSource idle)
    {
        var buf = new byte[8192];
        try
        {
            while (true)
            {
                idle.CancelAfter(IdleTimeout); // reset the shared idle window
                var n = await from.ReadAsync(buf, idle.Token);
                idle.CancelAfter(IdleTimeout);
                if (n <= 0) return;
                await to.WriteAsync(buf.AsMemory(0, n), idle.Token);
            }
        }
        catch (Exception)
        {
            // tunnel torn down (EOF on the other side, 30s idle timeout, app shutdown,
            // socket reset) — normal teardown path, both sockets are closed by the caller
        }
    }

    private static async Task ReplyAsync(TcpClient client, string statusLine)
    {
        try
        {
            var stream = client.GetStream();
            var bytes = Encoding.ASCII.GetBytes($"{statusLine}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
            await stream.WriteAsync(bytes);
            await stream.FlushAsync();
        }
        catch { /* client already gone */ }
    }

    private static async Task<string?> ReadHeaderAsync(NetworkStream stream, CancellationToken ct)
    {
        var data = new MemoryStream();
        var buf = new byte[2048];
        while (data.Length < MaxHeaderBytes)
        {
            var n = await stream.ReadAsync(buf, ct);
            if (n <= 0) return null;
            data.Write(buf, 0, n);
            var all = data.GetBuffer();
            var len = (int)data.Length;
            for (var i = 0; i + 3 < len; i++)
            {
                if (all[i] == (byte)'\r' && all[i + 1] == (byte)'\n' && all[i + 2] == (byte)'\r' && all[i + 3] == (byte)'\n')
                    return Encoding.ASCII.GetString(all, 0, i);
            }
        }
        return null; // header too large
    }

    private static bool TryParseConnectTarget(string header, out string host, out int port)
    {
        host = "";
        port = 443;
        var firstLine = header;
        var nl = header.IndexOf("\r\n", StringComparison.Ordinal);
        if (nl >= 0) firstLine = header[..nl];

        var parts = firstLine.Split(' ', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);
        if (parts.Length < 3 || !parts[0].Equals("CONNECT", StringComparison.OrdinalIgnoreCase)) return false;

        var target = parts[1];
        var colon = target.LastIndexOf(':');
        if (colon > 0)
        {
            if (!int.TryParse(target[(colon + 1)..], out port) || port is < 1 or > 65535) return false;
            host = target[..colon];
        }
        else
        {
            host = target;
        }

        host = ApprovedDomains.NormalizeHost(host.Trim('[', ']'));
        return host.Length > 0;
    }
}
