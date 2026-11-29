using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using MiliConfig.Core;
using MiliConfig.Core.Proxy;

namespace MiliConfig.SelfTest;

/// <summary>
/// Linux-runnable self-tests for MiliConfig.Core: semver, IP guard, DNS wire roundtrip,
/// approved-domain matcher, local CONNECT proxy end-to-end (fake DoH + loopback echo),
/// settings save/load, verified download (local HttpListener). Pure .NET, no Windows needed.
/// </summary>
public static class Program
{
    private static int _pass;
    private static int _fail;
    private static int _skip;

    public static int Main()
    {
        TestSemver();
        TestIpGuard();
        TestDnsWire();
        TestApprovedDomains();
        TestSettingsRoundtrip();
        TestPanelUrlGuard();
        TestDirectRenderHelpers();
        TestDohBootstrapCooldown();
        TestLocalProxy();
        TestDownloadVerified();

        Console.WriteLine();
        Console.WriteLine($"RESULT: {_pass}/{_pass + _fail} passed ({_skip} skipped)");
        return _fail == 0 ? 0 : 1;
    }

    private static void Check(string name, bool condition)
    {
        if (condition)
        {
            _pass++;
            Console.WriteLine($"PASS {name}");
        }
        else
        {
            _fail++;
            Console.WriteLine($"FAIL {name}");
        }
    }

    private static void Skip(string name, string reason)
    {
        _skip++;
        Console.WriteLine($"SKIP {name} ({reason})");
    }

    // ---------- Semver (10 cases) ----------

    private static void TestSemver()
    {
        Console.WriteLine("-- Semver");
        Check("semver-equal", Semver.Compare("1.0.0", "1.0.0") == 0);
        Check("semver-patch-newer", Semver.Compare("1.0.1", "1.0.0") == 1);
        Check("semver-patch-older", Semver.Compare("1.0.0", "1.0.1") == -1);
        Check("semver-major", Semver.Compare("2.0.0", "1.9.9") == 1);
        Check("semver-minor-numeric", Semver.Compare("1.10.0", "1.9.0") == 1);
        Check("semver-v-prefix", Semver.Compare("v2.0.0", "2.0.0") == 0);
        Check("semver-prerelease-suffix-ignored", Semver.Compare("1.0.0-beta", "1.0.0") == 0);
        Check("semver-tryparse-valid", Semver.TryParse("1.2.3", out var p) && p == (1, 2, 3));
        Check("semver-tryparse-invalid", !Semver.TryParse("1.2.x", out _));
        Check("semver-invalid-sorts-lowest", Semver.Compare("", "0.0.1") == -1);
    }

    // ---------- IpGuard ----------

    private static void TestIpGuard()
    {
        Console.WriteLine("-- IpGuard");
        Check("ipguard-loopback-v4", IpGuard.IsForbidden(IPAddress.Parse("127.0.0.1")));
        Check("ipguard-loopback-v6", IpGuard.IsForbidden(IPAddress.Parse("::1")));
        Check("ipguard-unspecified", IpGuard.IsForbidden(IPAddress.Parse("0.0.0.0")));
        Check("ipguard-site-local-10", IpGuard.IsForbidden(IPAddress.Parse("10.1.2.3")));
        Check("ipguard-site-local-172", IpGuard.IsForbidden(IPAddress.Parse("172.16.0.9")));
        Check("ipguard-site-local-192", IpGuard.IsForbidden(IPAddress.Parse("192.168.1.5")));
        Check("ipguard-cgnat", IpGuard.IsForbidden(IPAddress.Parse("100.64.0.1")));
        Check("ipguard-metadata", IpGuard.IsForbidden(IPAddress.Parse("169.254.169.254")));
        Check("ipguard-link-local", IpGuard.IsForbidden(IPAddress.Parse("169.254.10.10")));
        Check("ipguard-benchmark", IpGuard.IsForbidden(IPAddress.Parse("198.18.0.1")));
        Check("ipguard-multicast", IpGuard.IsForbidden(IPAddress.Parse("224.0.0.1")));
        Check("ipguard-v6-ula-fc00", IpGuard.IsForbidden(IPAddress.Parse("fc00::1")));
        Check("ipguard-v6-ula-fd00", IpGuard.IsForbidden(IPAddress.Parse("fd12:3456::1")));
        Check("ipguard-v6-link-local", IpGuard.IsForbidden(IPAddress.Parse("fe80::1")));
        Check("ipguard-v4-mapped-v6", IpGuard.IsForbidden(IPAddress.Parse("::ffff:192.168.1.1")));
        Check("ipguard-public-8-8-8-8", !IpGuard.IsForbidden(IPAddress.Parse("8.8.8.8")));
        Check("ipguard-public-1-1-1-1", !IpGuard.IsForbidden(IPAddress.Parse("1.1.1.1")));
        Check("ipguard-public-v6", !IpGuard.IsForbidden(IPAddress.Parse("2606:4700:4700::1111")));
        Check("ipguard-literal-loopback", IpGuard.IsForbiddenLiteral("127.0.0.1"));
        Check("ipguard-literal-metadata", IpGuard.IsForbiddenLiteral("169.254.169.254"));
        Check("ipguard-literal-hostname-not-ip", !IpGuard.IsForbiddenLiteral("miliconfigpro-6pp.pages.dev"));
        Check("ipguard-literal-empty", IpGuard.IsForbiddenLiteral(""));
    }

    // ---------- DnsWire ----------

    private static void TestDnsWire()
    {
        Console.WriteLine("-- DnsWire");
        var query = DnsWire.BuildQueryA("example.com", 0xABCD);
        var expected = new byte[]
        {
            0xAB, 0xCD,             // id
            0x01, 0x00,             // flags RD
            0x00, 0x01,             // qdcount
            0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x07, (byte)'e', (byte)'x', (byte)'a', (byte)'m', (byte)'p', (byte)'l', (byte)'e',
            0x03, (byte)'c', (byte)'o', (byte)'m',
            0x00,
            0x00, 0x01,             // qtype A
            0x00, 0x01,             // qclass IN
        };
        Check("dnswire-build-exact-bytes", query.SequenceEqual(expected));

        var reply = CraftDnsReply(new[] { ("93.184.216.34", 120u) });
        var answers = DnsWire.ParseAAnswers(reply);
        Check("dnswire-parse-single-answer", answers.Count == 1 && answers[0] == "93.184.216.34");

        var rec = DnsWire.ParseARecords(reply);
        Check("dnswire-parse-ttl", rec.Count == 1 && rec[0].Ttl == 120u);

        var multi = CraftDnsReply(new[] { ("93.184.216.34", 300u), ("104.16.132.229", 60u) });
        var many = DnsWire.ParseAAnswers(multi);
        Check("dnswire-parse-multi-answer", many.Count == 2 && many[0] == "93.184.216.34" && many[1] == "104.16.132.229");

        Check("dnswire-parse-truncated-safe", DnsWire.ParseAAnswers(reply.Take(20).ToArray()).Count == 0);
        Check("dnswire-parse-garbage-safe", DnsWire.ParseAAnswers(new byte[] { 1, 2, 3 }).Count == 0);
        Check("dnswire-parse-null-safe", DnsWire.ParseAAnswers(null).Count == 0);
        Check("dnswire-rcode", DnsWire.ResponseCode(reply) == 0 && DnsWire.IsResponse(reply));
    }

    private static byte[] CraftDnsReply((string Ip, uint Ttl)[] records)
    {
        var b = new List<byte>
        {
            0x12, 0x34,             // id
            0x81, 0x80,             // QR | RD | RA
            0x00, 0x01,             // qdcount
            0x00, (byte)records.Length, // ancount
            0x00, 0x00, 0x00, 0x00,
        };
        // question: example.com A IN
        b.AddRange(new byte[] { 7, (byte)'e', (byte)'x', (byte)'a', (byte)'m', (byte)'p', (byte)'l', (byte)'e', 3, (byte)'c', (byte)'o', (byte)'m', 0, 0, 1, 0, 1 });
        foreach (var (ip, ttl) in records)
        {
            // compressed owner name → pointer to question at offset 12
            b.AddRange(new byte[] { 0xC0, 0x0C, 0x00, 0x01, 0x00, 0x01 });
            b.Add((byte)(ttl >> 24)); b.Add((byte)(ttl >> 16)); b.Add((byte)(ttl >> 8)); b.Add((byte)ttl);
            b.AddRange(new byte[] { 0x00, 0x04 });
            b.AddRange(IPAddress.Parse(ip).GetAddressBytes());
        }
        return b.ToArray();
    }

    // ---------- ApprovedDomains ----------

    private static void TestApprovedDomains()
    {
        Console.WriteLine("-- ApprovedDomains");
        var approved = new[] { "miliconfigpro-6pp.pages.dev" };
        Check("domains-exact", ApprovedDomains.IsApproved("miliconfigpro-6pp.pages.dev", approved));
        Check("domains-exact-case", ApprovedDomains.IsApproved("MiliConfigPro-6pp.Pages.Dev", approved));
        Check("domains-subdomain", ApprovedDomains.IsApproved("www.miliconfigpro-6pp.pages.dev", approved));
        Check("domains-deep-subdomain", ApprovedDomains.IsApproved("a.b.miliconfigpro-6pp.pages.dev", approved));
        Check("domains-trailing-dot", ApprovedDomains.IsApproved("miliconfigpro-6pp.pages.dev.", approved));
        Check("domains-suffix-attack", !ApprovedDomains.IsApproved("evilmiliconfigpro-6pp.pages.dev", approved));
        Check("domains-parent-domain", !ApprovedDomains.IsApproved("pages.dev", approved));
        Check("domains-unrelated", !ApprovedDomains.IsApproved("example.com", approved));
        Check("domains-null-host", !ApprovedDomains.IsApproved(null, approved));
        Check("domains-port-stripped", ApprovedDomains.NormalizeHost("www.example.com:443") == "www.example.com");
    }

    // ---------- Settings save/load ----------

    private static void TestSettingsRoundtrip()
    {
        Console.WriteLine("-- Settings");
        var temp = Path.Combine(Path.GetTempPath(), "miliconfig-selftest-" + Guid.NewGuid().ToString("N"));
        try
        {
            AppPaths.OverrideForTests(temp);
            var s1 = Settings.Load();
            var origInstall = s1.InstallationId;
            var origUser = s1.UserId;
            s1.DeviceLabel = "Test Desktop";
            s1.LastOfferedVersion = "1.2.3";
            s1.Save();

            var s2 = Settings.Load();
            Check("settings-guids-persist", s2.InstallationId == origInstall && s2.UserId == origUser);
            Check("settings-fields-persist", s2.DeviceLabel == "Test Desktop" && s2.LastOfferedVersion == "1.2.3");
            Check("settings-api-base", s2.ApiBase == AppInfo.ApiBaseDefault);
            Check("settings-distribution-detected", s2.DistributionType is "installer" or "portable");
            Check("settings-atomic-no-tmp-left", !File.Exists(Path.Combine(temp, "settings.json.tmp")));

            // v1.0.9 heal: a settings.json persisted by the broken v1.0.8 build carries the
            // NOT-SET-YET placeholder — Load must map it back to the live baked API base.
            var healed = Path.Combine(temp, "settings.json");
            File.WriteAllText(healed,
                "{\"installationId\":\"" + Guid.NewGuid() + "\",\"apiBase\":\"https://miliconfig-api.NOT-SET-YET.workers.dev\"}");
            var s3 = Settings.Load();
            Check("settings-api-base-heals-placeholder", s3.ApiBase == AppInfo.ApiBaseDefault);

            // a real configured URL is never rewritten
            File.WriteAllText(healed,
                "{\"installationId\":\"" + Guid.NewGuid() + "\",\"apiBase\":\"https://custom.example.com/api\"}");
            var s4 = Settings.Load();
            Check("settings-api-base-keeps-custom", s4.ApiBase == "https://custom.example.com/api");
        }
        finally
        {
            AppPaths.OverrideForTests(null);
            try { Directory.Delete(temp, recursive: true); } catch { /* ignore */ }
        }
    }

    // ---------- Panel URL guard (v1.0.9) ----------

    private static void TestPanelUrlGuard()
    {
        Console.WriteLine("-- PanelUrlGuard");
        var baked = AppInfo.WebsiteUrlDefault;
        var worker = AppInfo.ApprovedDomainDefault;

        Check("guard-canonical-kept",
            PanelUrlGuard.Guard($"https://{worker}/panel", baked) == $"https://{worker}/panel");
        Check("guard-canonical-with-path-kept",
            PanelUrlGuard.Guard($"https://{worker}/panel?tab=1", baked) == $"https://{worker}/panel?tab=1");
        Check("guard-pages-dev-rejected",
            PanelUrlGuard.Guard("https://miliconfigpro-6pp.pages.dev/", baked) == baked);
        Check("guard-legacy-worker-rejected",
            PanelUrlGuard.Guard("https://mili.ewfewfewfewfewfewfe.workers.dev/", baked) == baked);
        Check("guard-suffix-attack-rejected",
            PanelUrlGuard.Guard($"https://evil{worker}/panel", baked) == baked);
        Check("guard-http-rejected",
            PanelUrlGuard.Guard($"http://{worker}/panel", baked) == baked);
        Check("guard-empty-rejected", PanelUrlGuard.Guard("", baked) == baked);
        Check("guard-null-rejected", PanelUrlGuard.Guard(null, baked) == baked);
        Check("guard-garbage-rejected", PanelUrlGuard.Guard("not a url", baked) == baked);
        Check("guard-relative-rejected", PanelUrlGuard.Guard("/panel", baked) == baked);

        Check("hostof-basic", PanelUrlGuard.HostOf("https://Example.COM:443/p") == "example.com");
        Check("hostof-garbage-empty", PanelUrlGuard.HostOf("nope") == "");
        Check("hostof-null-empty", PanelUrlGuard.HostOf(null) == "");

        // the baked defaults themselves must be consistent (guard can never loop)
        Check("guard-baked-url-self-consistent",
            PanelUrlGuard.Guard(AppInfo.WebsiteUrlDefault, AppInfo.WebsiteUrlDefault) == AppInfo.WebsiteUrlDefault);
        Check("guard-baked-is-https-worker-panel",
            AppInfo.WebsiteUrlDefault.StartsWith("https://", StringComparison.Ordinal)
            && AppInfo.WebsiteUrlDefault.EndsWith("/panel", StringComparison.Ordinal)
            && PanelUrlGuard.HostOf(AppInfo.WebsiteUrlDefault) == AppInfo.BakedPanelHost);
    }

    // ---------- Direct-render helpers (v1.0.9) ----------

    private static void TestDirectRenderHelpers()
    {
        Console.WriteLine("-- DirectHttp.EnsureBaseHref");
        var url = "https://mili.example.workers.dev/panel";

        Check("basehref-injected-after-head",
            DirectHttp.EnsureBaseHref("<html><head><meta charset=\"utf-8\"></head><body></body></html>", url)
                == $"<html><head><base href=\"{url}\"><meta charset=\"utf-8\"></head><body></body></html>");
        Check("basehref-injected-after-head-attrs",
            DirectHttp.EnsureBaseHref("<html><head lang=\"fa\"><title>t</title></head></html>", url)
                == $"<html><head lang=\"fa\"><base href=\"{url}\"><title>t</title></head></html>");
        Check("basehref-existing-respected",
            DirectHttp.EnsureBaseHref("<html><head><base href=\"https://a/\"></head></html>", url)
                == "<html><head><base href=\"https://a/\"></head></html>");
        Check("basehref-no-head-after-html",
            DirectHttp.EnsureBaseHref("<html><body>x</body></html>", url)
                == $"<html><base href=\"{url}\"><body>x</body></html>");
        Check("basehref-plain-fragment-prepended",
            DirectHttp.EnsureBaseHref("<div>hi</div>", url) == $"<base href=\"{url}\"><div>hi</div>");
        Check("basehref-not-confused-by-baseline",
            DirectHttp.EnsureBaseHref("<html><head><baseline/></head><body></body></html>", url)
                == $"<html><head><base href=\"{url}\"><baseline/></head><body></body></html>");
        Check("basehref-escapes-ampersand",
            DirectHttp.EnsureBaseHref("<html><head></head></html>", "https://x/?a=1&b=2")
                .Contains("href=\"https://x/?a=1&amp;b=2\""));
        Check("basehref-case-insensitive-head",
            DirectHttp.EnsureBaseHref("<HTML><HEAD></HEAD></HTML>", url)
                == $"<HTML><HEAD><base href=\"{url}\"></HEAD></HTML>");
    }

    // ---------- DoH bootstrap cooldown (v1.0.9) ----------

    private static void TestDohBootstrapCooldown()
    {
        Console.WriteLine("-- DohClient bootstrap cooldown");
        DohClient.ResetBootstrapStateForTests();

        // simulate a failed bootstrap (the state BootstrapResolveAsync sets on failure)
        DohClient.SimulateBootstrapFailureForTests();

        // a resolve must now fail FAST with the cooldown reason — never pay the
        // multi-second DoT/UDP loop again (the 28s-hang class of bugs)
        using var doh = new DohClient("https://fake.invalid/dns-query");
        var sw = System.Diagnostics.Stopwatch.StartNew();
        Exception? caught = null;
        try
        {
            doh.ResolveAsync("any.example.com").GetAwaiter().GetResult();
        }
        catch (Exception ex)
        {
            caught = ex;
        }
        sw.Stop();
        // the handler wraps the ConnectCallback failure (DohException) into an
        // HttpRequestException — the behavioral point is: cooldown message + fast fail
        Check("doh-cooldown-fails-fast", caught is not null
            && caught.Message.Contains("cooldown", StringComparison.OrdinalIgnoreCase)
            && sw.ElapsedMilliseconds < 1000);
        if (caught is not null)
            Console.WriteLine($"  cooldown exception: {caught.GetType().Name}: {caught.Message}");

        // the reset hook clears the state again
        DohClient.ResetBootstrapStateForTests();
        Check("doh-cooldown-reset-clears", !DohClient.IsBootstrapCoolingDownForTests);
    }

    // ---------- LocalProxy end-to-end ----------

    private sealed class FakeDohClient : DohClient
    {
        private readonly IPAddress? _forced;
        public FakeDohClient(IPAddress? forced = null) : base("https://fake.invalid/dns-query") => _forced = forced;

        public override Task<IPAddress[]> ResolveAsync(string host, CancellationToken ct = default)
            => _forced is not null
                ? Task.FromResult(new[] { _forced })
                : Task.FromResult(new[] { IPAddress.Loopback }); // allowPrivateForTest=true in this test
    }

    private static void TestLocalProxy()
    {
        Console.WriteLine("-- LocalProxy");
        int echoPort;
        TcpListener echo;
        try
        {
            echo = new TcpListener(IPAddress.Loopback, 8443);
            echo.Start();
            echoPort = 8443;
        }
        catch (SocketException ex)
        {
            Skip("localproxy-end-to-end", $"port 8443 busy: {ex.Message}");
            Skip("localproxy-non-allowlist", "port 8443 busy");
            Skip("localproxy-private-ip-rejected", "port 8443 busy");
            Skip("localproxy-doh-failure-502", "port 8443 busy");
            Skip("localproxy-non-connect-403", "port 8443 busy");
            return;
        }

        var echoDone = EchoServerAsync(echo);
        LocalProxy? proxy = null;
        try
        {
            // 1. approved host → 200 + bytes echoed through the tunnel
            proxy = new LocalProxy();
            proxy.AllowedPorts.Clear();
            proxy.AllowedPorts.Add(8443);
            var port = proxy.Start(new HashSet<string> { "app.example.com" }, new FakeDohClient(), allowPrivateForTest: true);

            var (status, payload) = ConnectAndEcho(port, "app.example.com", 8443, "PING");
            if (!status.Contains("200") || payload != "PING")
                Console.WriteLine($"  debug: status='{status}' payload='{payload}'");
            Check("localproxy-end-to-end", status.Contains("200") && payload == "PING");

            // 2. non-allowlist host → 403
            var (status2, _) = ConnectAndEcho(port, "evil.example.net", 8443, "PING");
            Check("localproxy-non-allowlist", status2.Contains("403"));

            // 3. resolver returns a private IP with allowPrivateForTest=false → rejected
            var strict = new LocalProxy();
            strict.AllowedPorts.Clear();
            strict.AllowedPorts.Add(8443);
            var portStrict = strict.Start(new HashSet<string> { "app.example.com" }, new FakeDohClient(IPAddress.Parse("192.168.1.5")), allowPrivateForTest: false);
            var (status3, _) = ConnectAndEcho(portStrict, "app.example.com", 8443, "PING");
            Check("localproxy-private-ip-rejected", status3.Contains("403"));

            // 4. DoH failure → 502 (fails closed, no system-DNS fallback)
            var failProxy = new LocalProxy();
            failProxy.AllowedPorts.Clear();
            failProxy.AllowedPorts.Add(8443);
            var portFail = failProxy.Start(new HashSet<string> { "app.example.com" }, new ThrowingDohClient(), allowPrivateForTest: true);
            var (status4, _) = ConnectAndEcho(portFail, "app.example.com", 8443, "PING");
            Check("localproxy-doh-failure-502", status4.Contains("502"));

            // 5. plain GET request (not CONNECT) → 403
            var (status5, _) = SendRaw(port, "GET http://app.example.com/ HTTP/1.1\r\nHost: app.example.com\r\n\r\n");
            Check("localproxy-non-connect-403", status5.Contains("403"));

            Check("localproxy-counters", proxy.Tunneled == 1 && proxy.Rejected >= 1);
        }
        catch (Exception ex)
        {
            _fail++;
            Console.WriteLine($"FAIL localproxy-suite (unexpected: {ex.GetType().Name}: {ex.Message})");
        }
        finally
        {
            if (proxy is not null)
            {
                proxy.StopAsync().Wait(TimeSpan.FromSeconds(5));
                proxy.Dispose();
            }
            try { echo.Stop(); } catch { /* ignore */ }
        }
        try { echoDone.Wait(TimeSpan.FromSeconds(1)); } catch { /* ignore */ }
    }

    private sealed class ThrowingDohClient : DohClient
    {
        public ThrowingDohClient() : base("https://fake.invalid/dns-query") { }
        public override Task<IPAddress[]> ResolveAsync(string host, CancellationToken ct = default)
            => throw new DohException("simulated DoH outage");
    }

    private static async Task EchoServerAsync(TcpListener listener)
    {
        try
        {
            while (true)
            {
                var client = await listener.AcceptTcpClientAsync();
                _ = Task.Run(async () =>
                {
                    try
                    {
                        var stream = client.GetStream();
                        var buf = new byte[4096];
                        while (true)
                        {
                            var n = await stream.ReadAsync(buf);
                            if (n <= 0) break;
                            await stream.WriteAsync(buf.AsMemory(0, n));
                        }
                    }
                    catch { /* connection torn down */ }
                    finally { client.Close(); }
                });
            }
        }
        catch (SocketException) { /* listener stopped */ }
        catch (ObjectDisposedException) { /* listener stopped */ }
        catch (InvalidOperationException) { /* listener stopped */ }
    }

    /// <summary>Send CONNECT (or raw) to the proxy, read the status line, then (for tunnels)
    /// send payload bytes and read the echo back.</summary>
    private static (string Status, string Payload) ConnectAndEcho(int proxyPort, string host, int port, string payload)
        => SendRaw(proxyPort, $"CONNECT {host}:{port} HTTP/1.1\r\nHost: {host}\r\n\r\n", payload);

    private static (string Status, string Payload) SendRaw(int proxyPort, string request, string? payload = null)
    {
        using var client = new TcpClient();
        client.Connect(IPAddress.Loopback, proxyPort);
        var stream = client.GetStream();
        stream.ReadTimeout = 10000;
        stream.WriteTimeout = 10000;

        var bytes = Encoding.ASCII.GetBytes(request);
        stream.Write(bytes, 0, bytes.Length);
        stream.Flush();

        // read the complete response header block (…\r\n\r\n) — like a real HTTP client
        var status = ReadHeaderBlock(stream);

        if (payload is not null && status.Contains("200"))
        {
            var pb = Encoding.ASCII.GetBytes(payload);
            stream.Write(pb, 0, pb.Length);
            var echo = new byte[pb.Length];
            var read = 0;
            while (read < echo.Length)
            {
                var n = stream.Read(echo, read, echo.Length - read);
                if (n <= 0) break;
                read += n;
            }
            return (status, Encoding.ASCII.GetString(echo, 0, read));
        }
        return (status, "");
    }

    /// <summary>Read the HTTP response header block up to and including "\r\n\r\n"; returns the first line.</summary>
    private static string ReadHeaderBlock(NetworkStream stream)
    {
        var sb = new StringBuilder();
        var buf = new byte[1];
        while (sb.Length < 8192)
        {
            var n = stream.Read(buf, 0, 1);
            if (n <= 0) break;
            sb.Append((char)buf[0]);
            var s = sb.ToString();
            if (s.EndsWith("\r\n\r\n", StringComparison.Ordinal))
                return s.Split("\r\n")[0];
        }
        return sb.ToString().Split("\r\n")[0];
    }

    // ---------- DownloadVerifiedAsync ----------

    private static void TestDownloadVerified()
    {
        Console.WriteLine("-- DownloadVerified");
        const string payload = "MiliConfig self-test payload v1 — درس‌آزمایی دانلود";
        var payloadBytes = Encoding.UTF8.GetBytes(payload);
        var correctSha = Convert.ToHexString(SHA256.HashData(payloadBytes));
        var wrongSha = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes("not the payload")));

        var listener = new HttpListener();
        int port;
        try
        {
            port = FindFreePort();
            listener.Prefixes.Add($"http://127.0.0.1:{port}/");
            listener.Start();
        }
        catch (Exception ex)
        {
            Skip("download-verified-success", $"HttpListener unavailable: {ex.Message}");
            Skip("download-verified-mismatch-deletes-file", "HttpListener unavailable");
            return;
        }

        var serverDone = HttpServerAsync(listener, payloadBytes);
        var temp = Path.Combine(Path.GetTempPath(), "miliconfig-selftest-" + Guid.NewGuid().ToString("N"));
        try
        {
            AppPaths.OverrideForTests(temp);
            var settings = Settings.Load();
            using var api = new ApiClient(settings, apiBase: $"http://127.0.0.1:{port}/");
            var dest = Path.Combine(temp, "update.zip");

            // synchronous progress collector (Progress<T> would post to the ThreadPool without
            // a SynchronizationContext and race with the assertion below)
            var reported = new CollectingProgress();
            api.DownloadVerifiedAsync($"http://127.0.0.1:{port}/file.zip", correctSha, dest, reported).Wait(15000);
            var okDownloaded = File.Exists(dest) && File.ReadAllBytes(dest).SequenceEqual(payloadBytes);
            Check("download-verified-success", okDownloaded && reported.Values.Count > 0);

            var mismatchThrown = false;
            var dest2 = Path.Combine(temp, "update-bad.zip");
            try
            {
                api.DownloadVerifiedAsync($"http://127.0.0.1:{port}/file.zip", wrongSha, dest2).Wait(15000);
            }
            catch (AggregateException ag) when (ag.InnerException is ChecksumMismatchException)
            {
                mismatchThrown = true;
            }
            // mismatch must throw and remove the partial download; a previously verified
            // file at dest (from the successful case) must stay untouched
            Check("download-verified-mismatch-deletes-file",
                mismatchThrown && !File.Exists(dest2) && !File.Exists(dest2 + ".part") && File.Exists(dest));
        }
        catch (Exception ex)
        {
            _fail++;
            Console.WriteLine($"FAIL download-verified-suite (unexpected: {ex.GetType().Name}: {ex.Message})");
        }
        finally
        {
            AppPaths.OverrideForTests(null);
            try { listener.Stop(); } catch { /* ignore */ }
            try { Directory.Delete(temp, recursive: true); } catch { /* ignore */ }
        }
        try { serverDone.Wait(TimeSpan.FromSeconds(1)); } catch { /* ignore */ }
    }

    private static int FindFreePort()
    {
        var l = new TcpListener(IPAddress.Loopback, 0);
        l.Start();
        var port = ((IPEndPoint)l.LocalEndpoint).Port;
        l.Stop();
        return port;
    }

    private sealed class CollectingProgress : IProgress<double>
    {
        public readonly List<double> Values = new();
        public void Report(double value) { lock (Values) Values.Add(value); }
    }

    private static async Task HttpServerAsync(HttpListener listener, byte[] payload)
    {
        try
        {
            for (var i = 0; i < 4; i++)
            {
                var ctx = await listener.GetContextAsync();
                ctx.Response.ContentType = "application/octet-stream";
                ctx.Response.ContentLength64 = payload.Length;
                await ctx.Response.OutputStream.WriteAsync(payload);
                ctx.Response.OutputStream.Close();
            }
        }
        catch (Exception) { /* listener stopped or client aborted */ }
    }
}
