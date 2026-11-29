using System.Text.Json;
using System.Text.Json.Serialization;

namespace MiliConfig.Core.Notifications;

/// <summary>One notification from GET /api/v1/notifications (docs/api.md).</summary>
public sealed class NotificationItem
{
    [JsonPropertyName("id")] public long Id { get; set; }
    [JsonPropertyName("title")] public string? Title { get; set; }
    [JsonPropertyName("message")] public string? Message { get; set; }
    [JsonPropertyName("type")] public string? Type { get; set; }
    [JsonPropertyName("destinationUrl")] public string? DestinationUrl { get; set; }
    [JsonPropertyName("priority")] public string? Priority { get; set; }
    [JsonPropertyName("createdAt")] public long CreatedAt { get; set; }

    public string DisplayTitle => string.IsNullOrWhiteSpace(Title) ? "MiliConfig" : Title!;
    public string DisplayMessage => Message ?? "";
}

/// <summary>
/// Pull-based notification fetch (pure — the polling DispatcherTimer lives in the UI layer so
/// Core stays WPF-free and Linux-testable). Works with zero push credentials, per architecture §2.
/// </summary>
public sealed class NotificationService
{
    private readonly ApiClient _api;

    public NotificationService(ApiClient api) => _api = api;

    /// <summary>Fetch the current notification list for this installation. Empty list on any
    /// transport failure — polling must never disturb the user.</summary>
    public async Task<List<NotificationItem>> PollAsync(CancellationToken ct = default)
    {
        try
        {
            return await _api.GetNotificationsAsync(ct);
        }
        catch (Exception ex)
        {
            Log.Warn($"notification poll failed: {ex.Message}");
            return new List<NotificationItem>();
        }
    }
}

/// <summary>Extension used by the UI layer to serialize toast-launch arguments (kept here so the
/// model and its wire format stay together).</summary>
public static class NotificationItemExtensions
{
    private static readonly JsonSerializerOptions Opts = new() { PropertyNamingPolicy = JsonNamingPolicy.CamelCase };

    public static string ToLaunchArguments(this NotificationItem n)
        => JsonSerializer.Serialize(new { url = n.DestinationUrl ?? "", nid = n.Id }, Opts);
}
