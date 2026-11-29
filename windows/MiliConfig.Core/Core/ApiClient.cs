using System.Net;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using MiliConfig.Core.Notifications;

namespace MiliConfig.Core;

public sealed class ApiException : Exception
{
    public int StatusCode { get; }
    public string? ErrorCode { get; }

    public ApiException(int statusCode, string? code, string message) : base(message)
    {
        StatusCode = statusCode;
        ErrorCode = code;
    }
}

public sealed class ChecksumMismatchException : Exception
{
    public ChecksumMismatchException(string message) : base(message) { }
}

public sealed class RegisterResponse
{
    public bool Ok { get; set; }
    public string? ClientKey { get; set; }
    public long ServerTime { get; set; }
}

public sealed class HeartbeatResponse
{
    public bool Ok { get; set; }
    public bool MaintenanceMode { get; set; }
    public bool ForceUpdate { get; set; }
    public string? MinVersion { get; set; }
    public string? LatestVersion { get; set; }
}

public sealed class ConfigResponse
{
    public string? WebsiteUrl { get; set; }
    public List<string> ApprovedDomains { get; set; } = new();
    public Dictionary<string, string> MinVersions { get; set; } = new();
    public bool UpdateEnforcement { get; set; }
    public bool MaintenanceMode { get; set; }
    public int UpdateCheckIntervalMin { get; set; } = AppInfo.UpdateCheckIntervalMinDefault;
    public AnnouncementPayload? Announcement { get; set; }
    public DohConfig? Doh { get; set; }
    public string? LandingUrl { get; set; }
    public string? DownloadPageUrl { get; set; }

    public sealed class AnnouncementPayload
    {
        public string? Title { get; set; }
        public string? Message { get; set; }
    }

    public sealed class DohConfig
    {
        public bool Enabled { get; set; } = true;
        public string? Endpoint { get; set; }
    }
}

public sealed class ReleaseCheckResponse
{
    public bool UpdateAvailable { get; set; }
    public string? CurrentVersion { get; set; }
    public string? Version { get; set; }
    public string? ReleaseNotes { get; set; }
    public string? DownloadUrl { get; set; }
    public string? FileName { get; set; }
    public long FileSize { get; set; }
    public string? Sha256 { get; set; }
    public string? Signature { get; set; }
    public string? MinimumVersion { get; set; }
    public bool Mandatory { get; set; }
    public long ReleaseId { get; set; }
    public long PublishedAt { get; set; }
}

public sealed class QueuedEvent
{
    public string Id { get; set; } = Guid.NewGuid().ToString("D");
    public long Ts { get; set; } = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
    public string Version { get; set; } = AppInfo.AppVersion;
    public string Type { get; set; } = "";
    public Dictionary<string, string>? Metadata { get; set; }
}

/// <summary>
/// Typed client for the public MiliConfig API (docs/api.md). All traffic is DIRECT — the API base
/// is never sent through the local WebView proxy. JSON via System.Text.Json (camelCase wire format).
/// </summary>
public sealed class ApiClient : IDisposable
{
    private static readonly JsonSerializerOptions JsonOpts = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
    };

    private const int EventsBatchSize = 50;
    private static readonly TimeSpan ApiCallTimeout = TimeSpan.FromSeconds(15);

    private readonly HttpClient _http;
    private readonly Settings _settings;
    private readonly object _queueLock = new();

    public ApiClient(Settings settings, string? apiBase = null)
    {
        _settings = settings;
        var baseUrl = (string.IsNullOrWhiteSpace(apiBase) ? settings.ApiBase : apiBase).TrimEnd('/') + "/";
        var handler = new SocketsHttpHandler
        {
            // Honor the Windows system proxy (browser parity): on networks where outbound
            // traffic only flows through the user's system proxy, ignoring it made EVERY
            // API call fail while their browser (which uses the proxy) worked fine.
            PooledConnectionLifetime = TimeSpan.FromMinutes(10),
        };
        _http = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        _http.BaseAddress = new Uri(baseUrl);
        _http.DefaultRequestHeaders.UserAgent.ParseAdd($"MiliConfig/{AppInfo.AppVersion} (Windows)");
        _http.DefaultRequestHeaders.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
    }

    // ---------- installations ----------

    public async Task<RegisterResponse> RegisterAsync(CancellationToken ct = default)
    {
        var body = new
        {
            installationId = _settings.InstallationId,
            userId = _settings.UserId,
            platform = AppInfo.Platform,
            distributionType = _settings.DistributionType,
            appVersion = AppInfo.AppVersion,
            deviceLabel = string.IsNullOrWhiteSpace(_settings.DeviceLabel) ? null : _settings.DeviceLabel,
            notificationPermission = _settings.NotificationPermission,
        };
        var resp = await SendJsonAsync<RegisterResponse>(HttpMethod.Post, "installations/register", body, ct);
        if (!string.IsNullOrWhiteSpace(resp.ClientKey))
        {
            // clientKey is a secret — kept in local settings only, never logged
            _settings.ClientKey = resp.ClientKey;
        }
        return resp;
    }

    public async Task<HeartbeatResponse> HeartbeatAsync(CancellationToken ct = default)
    {
        var body = new { installationId = _settings.InstallationId, clientKey = _settings.ClientKey, appVersion = AppInfo.AppVersion };
        return await SendJsonAsync<HeartbeatResponse>(HttpMethod.Post, "installations/heartbeat", body, ct);
    }

    // ---------- config / releases ----------

    public async Task<ConfigResponse> GetConfigAsync(CancellationToken ct = default)
        => await SendJsonAsync<ConfigResponse>(HttpMethod.Get,
            $"config?platform={AppInfo.Platform}&version={AppInfo.AppVersion}", null, ct);

    public async Task<ReleaseCheckResponse> ReleasesCheckAsync(string platform, string distributionType, string version, CancellationToken ct = default)
        => await SendJsonAsync<ReleaseCheckResponse>(HttpMethod.Get,
            $"releases/check?platform={Uri.EscapeDataString(platform)}&distributionType={Uri.EscapeDataString(distributionType)}&version={Uri.EscapeDataString(version)}",
            null, ct);

    public async Task ReportReleaseAsync(string @event, long releaseId, string? detail, CancellationToken ct = default)
    {
        var body = new
        {
            installationId = _settings.InstallationId,
            clientKey = _settings.ClientKey,
            releaseId,
            platform = AppInfo.Platform,
            distributionType = _settings.DistributionType,
            version = AppInfo.AppVersion,
            @event,
            detail,
        };
        await SendJsonAsync<JsonElement>(HttpMethod.Post, "releases/report", body, ct);
    }

    // ---------- notifications ----------

    public async Task<List<NotificationItem>> GetNotificationsAsync(CancellationToken ct = default)
    {
        var resp = await SendJsonAsync<NotificationsResponse>(HttpMethod.Get,
            $"notifications?installationId={_settings.InstallationId}&clientKey={Uri.EscapeDataString(_settings.ClientKey)}&platform={AppInfo.Platform}",
            null, ct);
        return resp.Notifications ?? new List<NotificationItem>();
    }

    public async Task ReportNotificationAsync(long notificationId, string status, CancellationToken ct = default)
    {
        var body = new { installationId = _settings.InstallationId, clientKey = _settings.ClientKey, notificationId, status };
        await SendJsonAsync<JsonElement>(HttpMethod.Post, "notifications/report", body, ct);
    }

    private sealed class NotificationsResponse
    {
        public List<NotificationItem>? Notifications { get; set; }
    }

    // ---------- events: offline JSONL queue + batch flush ----------

    /// <summary>Append an event to %APPDATA%\MiliConfig\events.queue.jsonl (safe to call offline).</summary>
    public void EnqueueEvent(string type, Dictionary<string, string>? metadata = null)
    {
        var evt = new QueuedEvent { Type = type, Version = AppInfo.AppVersion, Metadata = metadata };
        try
        {
            Directory.CreateDirectory(AppPaths.SettingsDir);
            lock (_queueLock)
            {
                File.AppendAllText(AppPaths.EventsQueuePath, JsonSerializer.Serialize(evt, JsonOpts) + Environment.NewLine);
            }
        }
        catch (Exception ex)
        {
            Log.Error($"event enqueue failed for type={type}", ex);
        }
    }

    /// <summary>Flush the offline queue: batches of ≤50 events to /events/batch; successfully flushed
    /// lines are removed from the file; flushing stops on the first error (remaining events stay queued).</summary>
    public async Task FlushEventsAsync(CancellationToken ct = default)
    {
        var events = ReadQueue();
        var done = 0;
        while (done < events.Count)
        {
            var batch = events.Skip(done).Take(EventsBatchSize).ToList();
            try
            {
                await SendEventsAsync(batch, ct);
                done += batch.Count;
                RemoveFlushedFromQueue(batch.Select(e => e.Id).ToHashSet());
            }
            catch (Exception ex)
            {
                Log.Warn($"event flush stopped after {done}/{events.Count}: {ex.Message}");
                break;
            }
        }
    }

    public async Task SendEventsAsync(IReadOnlyList<QueuedEvent> events, CancellationToken ct = default)
    {
        if (events.Count == 0) return;
        var body = new
        {
            installationId = _settings.InstallationId,
            clientKey = _settings.ClientKey,
            events = events.Select(e => new { eventId = e.Id, type = e.Type, version = e.Version, ts = e.Ts, metadata = e.Metadata }),
        };
        await SendJsonAsync<JsonElement>(HttpMethod.Post, "events/batch", body, ct);
    }

    private List<QueuedEvent> ReadQueue()
    {
        try
        {
            lock (_queueLock)
            {
                if (!File.Exists(AppPaths.EventsQueuePath)) return new List<QueuedEvent>();
                var events = new List<QueuedEvent>();
                foreach (var line in File.ReadAllLines(AppPaths.EventsQueuePath))
                {
                    if (string.IsNullOrWhiteSpace(line)) continue;
                    try
                    {
                        var evt = JsonSerializer.Deserialize<QueuedEvent>(line, JsonOpts);
                        if (evt is not null) events.Add(evt);
                    }
                    catch (JsonException)
                    {
                        // skip malformed line
                    }
                }
                return events;
            }
        }
        catch (IOException ex)
        {
            Log.Error("event queue read failed", ex);
            return new List<QueuedEvent>();
        }
    }

    private void RemoveFlushedFromQueue(HashSet<string> flushedIds)
    {
        try
        {
            lock (_queueLock)
            {
                if (!File.Exists(AppPaths.EventsQueuePath)) return;
                var remaining = new List<string>();
                foreach (var line in File.ReadAllLines(AppPaths.EventsQueuePath))
                {
                    if (string.IsNullOrWhiteSpace(line)) continue;
                    string? id = null;
                    try { id = JsonSerializer.Deserialize<QueuedEvent>(line, JsonOpts)?.Id; }
                    catch (JsonException) { }
                    if (id is null || !flushedIds.Contains(id)) remaining.Add(line);
                }
                File.WriteAllText(AppPaths.EventsQueuePath,
                    remaining.Count > 0 ? string.Join(Environment.NewLine, remaining) + Environment.NewLine : "");
            }
        }
        catch (IOException ex)
        {
            Log.Error("event queue rewrite failed", ex);
        }
    }

    // ---------- verified download ----------

    /// <summary>Stream a file to <paramref name="destPath"/> while hashing SHA-256; on checksum
    /// mismatch the partial file is deleted and <see cref="ChecksumMismatchException"/> thrown.
    /// Never executes an unverified update (spec §8).</summary>
    public async Task DownloadVerifiedAsync(string url, string sha256, string destPath, IProgress<double>? progress = null, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(url)) throw new ArgumentException("download url required", nameof(url));
        if (string.IsNullOrWhiteSpace(sha256)) throw new ArgumentException("expected sha256 required", nameof(sha256));

        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(destPath))!);
        var partPath = destPath + ".part";

        try
        {
            using var resp = await _http.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, ct);
            if ((int)resp.StatusCode / 100 != 2)
                throw new ApiException((int)resp.StatusCode, null, $"download failed: HTTP {(int)resp.StatusCode}");

            var total = resp.Content.Headers.ContentLength;
            using var hasher = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            await using var src = await resp.Content.ReadAsStreamAsync(ct);
            await using var dst = new FileStream(partPath, FileMode.Create, FileAccess.Write, FileShare.None, 81920, useAsync: true);

            var buf = new byte[81920];
            long readTotal = 0;
            int n;
            while ((n = await src.ReadAsync(buf, ct)) > 0)
            {
                await dst.WriteAsync(buf.AsMemory(0, n), ct);
                hasher.AppendData(buf, 0, n);
                readTotal += n;
                if (total is > 0) progress?.Report(readTotal * 100.0 / total.Value);
            }
            await dst.FlushAsync(ct);

            var actual = Convert.ToHexString(hasher.GetHashAndReset());
            if (!string.Equals(actual, sha256, StringComparison.OrdinalIgnoreCase))
                throw new ChecksumMismatchException($"sha256 mismatch for {destPath}: expected {sha256}, got {actual}");

            File.Move(partPath, destPath, overwrite: true);
            progress?.Report(100);
        }
        catch
        {
            TryDelete(partPath);
            throw;
        }
    }

    private static void TryDelete(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); }
        catch (IOException) { }
    }

    // ---------- transport ----------

    private async Task<T> SendJsonAsync<T>(HttpMethod method, string path, object? body, CancellationToken ct)
    {
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(ApiCallTimeout);

        using var req = new HttpRequestMessage(method, path);
        if (body is not null)
            req.Content = new StringContent(JsonSerializer.Serialize(body, JsonOpts), Encoding.UTF8, "application/json");

        using var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseContentRead, timeout.Token);
        var raw = await resp.Content.ReadAsStringAsync(timeout.Token);

        if ((int)resp.StatusCode / 100 != 2)
        {
            var (code, message) = ParseErrorBody(raw);
            throw new ApiException((int)resp.StatusCode, code, message ?? $"HTTP {(int)resp.StatusCode} from /{path.TrimEnd('/')}");
        }

        if (string.IsNullOrWhiteSpace(raw)) throw new ApiException((int)resp.StatusCode, null, "empty response body");
        return JsonSerializer.Deserialize<T>(raw, JsonOpts)
               ?? throw new ApiException((int)resp.StatusCode, null, "unparsable response body");
    }

    private static (string? Code, string? Message) ParseErrorBody(string raw)
    {
        try
        {
            using var doc = JsonDocument.Parse(raw);
            if (doc.RootElement.TryGetProperty("error", out var err))
            {
                var code = err.TryGetProperty("code", out var c) ? c.GetString() : null;
                var message = err.TryGetProperty("message", out var m) ? m.GetString() : null;
                return (code, message);
            }
        }
        catch (JsonException) { }
        return (null, null);
    }

    public void Dispose() => _http.Dispose();
}
