using System.Text;
using System.Text.Json;

namespace PhoneBox.Agent;

/// <summary>One earlier turn of the phone's conversation, as the phone remembers it: who said it and the text.
/// TaskId is set only for an assistant turn that answered a relay task (see VoiceChatRelay.cs), and only if the
/// phone's own history entry carried one — older phone app versions never send it.</summary>
public sealed record VoiceChatTurn(string Role, string Text, string? TaskId = null);

/// <summary>What the voice chat relay answers with. Error is a human-readable English sentence with no address or
/// secret in it; the caller maps Status to the HTTP status. <paramref name="Outcome"/> is one of "ok", "rejected"
/// (never reached the LLM server: bad input or not configured), "timeout", "connection_failed", "upstream_status"
/// or "bad_answer" — for the agent's own voice chat log (see VoiceChatLog.cs), never sent to the phone.
/// <paramref name="UpstreamStatus"/> is set only for "upstream_status". <paramref name="HistoryTurnsUsed"/> is how
/// many of the phone's history turns were actually sent, after this call's history-length setting trimmed them.</summary>
public sealed record VoiceChatResult(int Status, string? Error = null, string? Reply = null, string? Model = null,
    long? ElapsedMs = null, string Outcome = "rejected", int? UpstreamStatus = null, int HistoryTurnsUsed = 0);

/// <summary>
/// Relays the phone's recognized speech text to a local, OpenAI-compatible LLM server (for example llama.cpp or
/// llama-swap serving Gemma) and returns its reply text. No audio ever passes through this class: the phone does
/// its own speech recognition and text-to-speech. The server's address and the conversation text never reach the
/// agent log; only lengths, counts and timings do (see Program.cs's call site).
/// </summary>
public sealed class VoiceChat(ConfigStore config, ILogger<VoiceChat> log)
{
    /// <summary>The longest one recognized-text turn may be before it is rejected outright.</summary>
    public const int MaxTextChars = 4000;
    /// <summary>The largest response body read from the LLM server.</summary>
    public const int MaxResponseBytes = 256 * 1024;

    internal Func<HttpRequestMessage, HttpCompletionOption, CancellationToken, Task<HttpResponseMessage>> SendAsync { get; set; } =
        (request, completion, ct) => Http.SendAsync(request, completion, ct);

    private static readonly HttpClient Http = new(new HttpClientHandler { AllowAutoRedirect = false });

    private const string NotConfigured = "Voice chat is not set up.";
    private const string CouldNotReach = "Could not reach the LLM server.";
    private const string BadAnswer = "The LLM server returned an answer we could not understand.";

    /// <summary>
    /// Sends the phone's newly recognized text, together with as much of its own conversation history as the
    /// setting allows, to the configured LLM server, and returns its reply text.
    /// </summary>
    public async Task<VoiceChatResult> AskAsync(string? text, IReadOnlyList<VoiceChatTurn>? history, CancellationToken ct)
    {
        var cfg = config.Get().VoiceChat;
        var spoken = (text ?? "").Trim();
        if (spoken.Length == 0) return new(400, "There is nothing to say.", Model: cfg.Model);
        if (spoken.Length > MaxTextChars) return new(413, "That is too long to say.", Model: cfg.Model);

        if (!cfg.Enabled) return new(403, NotConfigured, Model: cfg.Model);
        if (!Uri.TryCreate(cfg.BaseUrl.Trim(), UriKind.Absolute, out var baseUri) || baseUri.Scheme is not ("http" or "https"))
            return new(400, NotConfigured, Model: cfg.Model);

        var turns = (history ?? [])
            .Where(t => t.Role is "user" or "assistant" && !string.IsNullOrWhiteSpace(t.Text))
            .TakeLast(Math.Max(0, cfg.HistoryTurns))
            .ToList();

        var messages = new List<object> { new { role = "system", content = cfg.SystemPrompt } };
        messages.AddRange(turns.Select(t => (object)new { role = t.Role, content = t.Text }));
        messages.Add(new { role = "user", content = spoken });

        var payload = new
        {
            model = cfg.Model,
            messages,
            max_tokens = cfg.MaxTokens,
            stream = false,
            // Without this, a thinking model "reasons" at length before it answers and can run out of its token
            // budget before any reply text comes out (see the agent's own run notes for this feature).
            chat_template_kwargs = new { enable_thinking = false },
        };

        var sw = System.Diagnostics.Stopwatch.StartNew();
        try
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, new Uri(baseUri, "v1/chat/completions"));
            req.Content = new StringContent(JsonSerializer.Serialize(payload), Encoding.UTF8, "application/json");

            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeout.CancelAfter(TimeSpan.FromSeconds(Math.Clamp(cfg.TimeoutSeconds, 1, 600)));
            using var res = await SendAsync(req, HttpCompletionOption.ResponseHeadersRead, timeout.Token);
            sw.Stop();

            if (!res.IsSuccessStatusCode)
            {
                log.LogInformation("voice chat: sent {Chars} chars with {History} history turns, upstream status {Status}, {Ms} ms",
                    spoken.Length, turns.Count, (int)res.StatusCode, sw.ElapsedMilliseconds);
                return new(502, CouldNotReach, Model: cfg.Model, ElapsedMs: sw.ElapsedMilliseconds,
                    Outcome: "upstream_status", UpstreamStatus: (int)res.StatusCode, HistoryTurnsUsed: turns.Count);
            }

            if (res.Content.Headers.ContentLength is > MaxResponseBytes)
                return new(502, BadAnswer, Model: cfg.Model, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "bad_answer", HistoryTurnsUsed: turns.Count);
            var body = await ReadBoundedAsync(res.Content, timeout.Token);
            if (body is null)
                return new(502, BadAnswer, Model: cfg.Model, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "bad_answer", HistoryTurnsUsed: turns.Count);

            using var doc = JsonDocument.Parse(body);
            var reply = ExtractReply(doc.RootElement);
            if (reply is null)
                return new(502, BadAnswer, Model: cfg.Model, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "bad_answer", HistoryTurnsUsed: turns.Count);

            log.LogInformation("voice chat: sent {Chars} chars with {History} history turns, upstream status 200, {Ms} ms, model {Model}",
                spoken.Length, turns.Count, sw.ElapsedMilliseconds, cfg.Model);
            return new(200, Reply: reply, Model: cfg.Model, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "ok", HistoryTurnsUsed: turns.Count);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested)
        {
            throw;
        }
        catch (OperationCanceledException)
        {
            log.LogInformation("voice chat: sent {Chars} chars with {History} history turns, timed out, {Ms} ms",
                spoken.Length, turns.Count, sw.ElapsedMilliseconds);
            return new(504, CouldNotReach, Model: cfg.Model, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "timeout", HistoryTurnsUsed: turns.Count);
        }
        catch (JsonException)
        {
            return new(502, BadAnswer, Model: cfg.Model, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "bad_answer", HistoryTurnsUsed: turns.Count);
        }
        catch (Exception ex) when (ex is HttpRequestException or IOException)
        {
            log.LogInformation("voice chat: sent {Chars} chars with {History} history turns, connection failed, {Ms} ms",
                spoken.Length, turns.Count, sw.ElapsedMilliseconds);
            return new(502, CouldNotReach, Model: cfg.Model, ElapsedMs: sw.ElapsedMilliseconds, Outcome: "connection_failed", HistoryTurnsUsed: turns.Count);
        }
    }

    /// <summary>The OpenAI chat completion shape: <c>choices[0].message.content</c>, a non-empty string.</summary>
    private static string? ExtractReply(JsonElement root)
    {
        if (root.ValueKind != JsonValueKind.Object || !root.TryGetProperty("choices", out var choices)
            || choices.ValueKind != JsonValueKind.Array || choices.GetArrayLength() == 0) return null;
        var first = choices[0];
        if (first.ValueKind != JsonValueKind.Object || !first.TryGetProperty("message", out var message)
            || message.ValueKind != JsonValueKind.Object || !message.TryGetProperty("content", out var content)
            || content.ValueKind != JsonValueKind.String) return null;
        var text = content.GetString();
        return string.IsNullOrWhiteSpace(text) ? null : text.Trim();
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
