using System.Text;
using System.Text.Json;

namespace PhoneBox.Agent;

/// <summary>What the outside relay answered with. Error is a short machine-readable code (e.g. "relay_disabled",
/// "empty_text") that the phone maps to a translated message, never a human sentence, an address or secret; the
/// caller maps Status to the HTTP status. <paramref name="Outcome"/> is one of "ok", "rejected" (never reached the
/// relay: bad input or not configured), "timeout", "connection_failed", "upstream_status" or "bad_answer" — for the
/// agent's own voice chat log (see VoiceChatLog.cs), never sent to the phone.</summary>
public sealed record VoiceChatRelayResult(int Status, string? Error = null, string? Reply = null, string? TaskId = null,
    string? Raw = null, long? ElapsedMs = null, string Outcome = "rejected", string? AckKey = null);

/// <summary>
/// Forwards the phone's recognized speech text, unchanged, to an outside relay address configured in Settings
/// (<see cref="VoiceChatConfig.RelayUrl"/>) and returns its short acknowledgement. What happens beyond the relay
/// (which workspace it picks, what it asks a coding agent) is outside this agent; this class only carries the text
/// there and the "ack" reply back. The relay's address never reaches the phone or the agent's own log.
/// </summary>
public sealed class VoiceChatRelay(ConfigStore config, ILogger<VoiceChatRelay> log)
{
    /// <summary>The largest response body read from the relay.</summary>
    public const int MaxResponseBytes = 256 * 1024;

    internal Func<HttpRequestMessage, HttpCompletionOption, CancellationToken, Task<HttpResponseMessage>> Send { get; set; } =
        (request, completion, ct) => Http.SendAsync(request, completion, ct);

    private static readonly HttpClient Http = new(new HttpClientHandler { AllowAutoRedirect = false });

    private const string CouldNotReach = "relay_unreachable";
    private const string BadAnswer = "relay_bad_answer";

    /// <summary>
    /// Sends the phone's newly recognized text (unmodified), together with as much of its own conversation history
    /// as it sent, to the configured relay and returns its short acknowledgement, an optional task id and an
    /// optional full-text answer.
    /// </summary>
    public async Task<VoiceChatRelayResult> RelayAsync(string? text, string? sttEngine, string? ttsEngine,
        IReadOnlyList<VoiceChatTurn>? history, CancellationToken ct)
    {
        var cfg = config.Get().VoiceChat;
        var spoken = text ?? "";
        if (spoken.Trim().Length == 0) return new(400, "empty_text");
        if (spoken.Length > VoiceChat.MaxTextChars) return new(413, "text_too_long");

        if (string.IsNullOrWhiteSpace(cfg.RelayUrl) || !Uri.TryCreate(cfg.RelayUrl.Trim(), UriKind.Absolute, out var baseUri)
            || baseUri.Scheme is not ("http" or "https"))
            return new(403, "relay_disabled", Outcome: "disabled");

        // taskId is left out entirely for a history entry that never had one (an older phone app, or a turn that
        // never came from a relay task), rather than sent as null, so the relay's own schema does not have to
        // special-case it.
        var historyPayload = (history ?? [])
            .Where(t => t.Role is "user" or "assistant" && !string.IsNullOrWhiteSpace(t.Text))
            .Select(t => t.TaskId is null
                ? (object)new { role = t.Role, text = t.Text }
                : new { role = t.Role, text = t.Text, taskId = t.TaskId })
            .ToList();

        var payload = new
        {
            text = spoken,
            sttEngine,
            ttsEngine,
            history = historyPayload,
            phoneTs = DateTimeOffset.UtcNow.ToString("O"),
        };

        var sw = System.Diagnostics.Stopwatch.StartNew();
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, new Uri(baseUri, "relay/say"));
            req.Content = new StringContent(JsonSerializer.Serialize(payload), Encoding.UTF8, "application/json");
            if (TurnEndTicket.Issue(DateTimeOffset.UtcNow) is { } ticket) req.Headers.Add("X-Ticket", ticket);

            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(Math.Clamp(cfg.RelayTimeoutSeconds, 1, 600)));
            using var res = await Send(req, HttpCompletionOption.ResponseHeadersRead, timeout.Token);
            sw.Stop();

            if (!res.IsSuccessStatusCode)
            {
                log.LogInformation("voice chat relay: sent {Chars} chars, upstream status {Status}, {Ms} ms",
                    spoken.Length, (int)res.StatusCode, sw.ElapsedMilliseconds);
                return new(502, CouldNotReach, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "upstream_status");
            }

            if (res.Content.Headers.ContentLength is > MaxResponseBytes)
                return new(502, BadAnswer, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "bad_answer");
            var body = await ReadBoundedAsync(res.Content, timeout.Token);
            if (body is null)
                return new(502, BadAnswer, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "bad_answer");

            using var doc = JsonDocument.Parse(body);
            if (doc.RootElement.ValueKind != JsonValueKind.Object
                || !doc.RootElement.TryGetProperty("ack", out var ackEl) || ackEl.ValueKind != JsonValueKind.String
                || string.IsNullOrWhiteSpace(ackEl.GetString()))
                return new(502, BadAnswer, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "bad_answer");

            var taskId = doc.RootElement.TryGetProperty("taskId", out var idEl) && idEl.ValueKind == JsonValueKind.String ? idEl.GetString() : null;
            var raw = doc.RootElement.TryGetProperty("raw", out var rawEl) && rawEl.ValueKind == JsonValueKind.String ? rawEl.GetString() : null;
            // A machine-readable code (e.g. "relay.ack.working") the phone can show translated instead of the ack
            // sentence below; optional, and only used if the phone recognizes it (see voice-chat.js's RELAY_ACK_KEYS).
            var ackKey = doc.RootElement.TryGetProperty("ackKey", out var ackKeyEl) && ackKeyEl.ValueKind == JsonValueKind.String ? ackKeyEl.GetString() : null;

            log.LogInformation("voice chat relay: sent {Chars} chars, upstream status 200, {Ms} ms", spoken.Length, sw.ElapsedMilliseconds);
            return new(200, Reply: ackEl.GetString()!.Trim(), TaskId: taskId, Raw: raw, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "ok", AckKey: ackKey);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (OperationCanceledException)
        {
            log.LogInformation("voice chat relay: sent {Chars} chars, timed out, {Ms} ms", spoken.Length, sw.ElapsedMilliseconds);
            return new(504, CouldNotReach, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "timeout");
        }
        catch (JsonException)
        {
            return new(502, BadAnswer, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "bad_answer");
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException)
        {
            log.LogInformation("voice chat relay: sent {Chars} chars, connection failed, {Ms} ms", spoken.Length, sw.ElapsedMilliseconds);
            return new(502, CouldNotReach, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "connection_failed");
        }
    }

    private static async Task<string?> ReadBoundedAsync(HttpContent content, CancellationToken ct)
    {
        await using var stream = await content.ReadAsStreamAsync(ct);
        using var read = new MemoryStream(Math.Min(MaxResponseBytes, 64 * 1024));
        var chunk = new byte[4096];
        var total = 0;
        while (true)
        {
            var room = MaxResponseBytes + 1 - total;
            if (room <= 0) return null;
            var count = await stream.ReadAsync(chunk.AsMemory(0, Math.Min(chunk.Length, room)), ct);
            if (count == 0) break;
            total += count;
            if (total > MaxResponseBytes) return null;
            await read.WriteAsync(chunk.AsMemory(0, count), ct);
        }
        return Encoding.UTF8.GetString(read.ToArray());
    }
}
