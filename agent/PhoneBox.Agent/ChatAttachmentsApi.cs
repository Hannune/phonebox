using System.Text.Json;
using Microsoft.AspNetCore.Http.Features;

namespace PhoneBox.Agent;

/// <summary>Typed chat's file attachments: the phone uploads one file's raw bytes (its name in the query
/// string), gated the same way as PhoneFilesApi's phone-only endpoints. This agent's own container has no
/// mount for the save folder, so the bytes are streamed straight through to the outside relay (voice-desk),
/// which actually saves them and hands back an id — see app/chat_attachment_store.py. Nothing here buffers
/// the whole file in memory.</summary>
internal static class ChatAttachmentsApi
{
    internal const long MaxBytes = 100L * 1024 * 1024;

    public static void Map(IEndpointRouteBuilder app, RequestGate gate)
    {
        app.MapPost("/api/phone/files/up/chat", async (HttpContext ctx, string? name, ConfigStore cfg, CancellationToken ct) =>
        {
            if (!Phone(gate, ctx)) return Results.StatusCode(403);
            if (string.IsNullOrWhiteSpace(name)) return Results.BadRequest(new { ok = false, error = "name is required" });
            var length = ctx.Request.ContentLength;
            if (length is null or <= 0 || length > MaxBytes)
                return Results.Json(new { ok = false, error = "too-big" }, statusCode: 413);
            var sizeFeature = ctx.Features.Get<IHttpMaxRequestBodySizeFeature>();
            if (sizeFeature is { IsReadOnly: false }) sizeFeature.MaxRequestBodySize = MaxBytes + 4096;
            if (!TaskChatRelay.TryBaseUri(cfg, out var baseUri))
                return Results.Json(new { ok = false, error = "relay_disabled" }, statusCode: 403);

            var (status, doc, error) = await TaskChatRelay.PostStreamAsync(baseUri,
                "relay/chat/attachment?name=" + Uri.EscapeDataString(name), ctx.Request.Body, length.Value,
                cfg.Get().VoiceChat.RelayTimeoutSeconds, ct);
            using (doc)
            {
                if (error is not null || doc is null
                    || !doc.RootElement.TryGetProperty("id", out var idEl) || idEl.ValueKind != JsonValueKind.String)
                    return Results.Json(new { ok = false, error = error ?? "relay_bad_answer" },
                        statusCode: status is >= 400 and < 600 ? status : 502);
                var savedName = doc.RootElement.TryGetProperty("name", out var n) && n.ValueKind == JsonValueKind.String
                    ? n.GetString() : name;
                var size = doc.RootElement.TryGetProperty("size", out var s) && s.TryGetInt64(out var sz) ? sz : length.Value;
                return Results.Ok(new { ok = true, id = idEl.GetString(), name = savedName, size });
            }
        });
    }

    /// <summary>Parses /api/chat's attachmentIds query param (comma-separated, from the panel's query-string-only
    /// POSTs — see typed-chat.js's postQuery()) into the list /relay/chat forwards; null for none.</summary>
    internal static string[]? ParseAttachmentIds(string? attachmentIds) =>
        string.IsNullOrWhiteSpace(attachmentIds)
            ? null
            : attachmentIds.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);

    private static bool Phone(RequestGate gate, HttpContext ctx) =>
        gate.PhoneAllowed(ctx.Connection.LocalPort, ctx.Request.IsHttps, ctx.Request.Method, ctx.Request.Path,
            ctx.Request.Headers.Origin.ToString(), ctx.Request.Headers.Authorization.ToString(), ctx.Request.Headers["X-PhoneBox-Device"].ToString());
}
