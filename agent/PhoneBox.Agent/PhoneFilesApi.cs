using System.Net;
using System.Text.Json;
using Microsoft.AspNetCore.Http.Features;

namespace PhoneBox.Agent;

/// <summary>Local request endpoints and phone-only upload endpoints.</summary>
internal static class PhoneFilesApi
{
    public static void Map(IEndpointRouteBuilder app, RequestGate gate)
    {
        app.MapPost("/api/phone/files/ask/list", (HttpContext ctx, PhoneFiles files) => Ask(ctx, files, "list"));
        app.MapPost("/api/phone/files/ask/get", (HttpContext ctx, PhoneFiles files) => Ask(ctx, files, "get"));
        app.MapPost("/api/phone/files/ask/recent", (HttpContext ctx, PhoneFiles files) => Ask(ctx, files, "recent"));

        app.MapPost("/api/phone/files/up/folders", async (HttpContext ctx, ConfigStore cfg) =>
        {
            if (!Phone(gate, ctx)) return Results.StatusCode(403);
            try
            {
                using var doc = await JsonDocument.ParseAsync(ctx.Request.Body, cancellationToken: ctx.RequestAborted);
                var folders = ParseFolders(doc.RootElement);
                if (folders is null || folders.Any(f => string.IsNullOrWhiteSpace(f.Uri)))
                    return Results.BadRequest();
                var (current, version) = cfg.GetLive();
                var copy = JsonSerializer.Deserialize<AgentConfig>(JsonSerializer.Serialize(current, ConfigStore.WriteOpts), ConfigStore.ReadOpts)!;
                copy.PhoneFetch.Folders = folders;
                // The phone sends its own switch and permission state with every folder push, even while its file
                // access switch is off, so this agent never has to guess from a stale cache (see PhoneFiles.AskAsync).
                copy.PhoneFetch.PhoneEnabled = Bool(doc.RootElement, "enabled", true);
                copy.PhoneFetch.PhoneOutsideAllowed = Bool(doc.RootElement, "outsideEnabled", false);
                copy.PhoneFetch.PhoneOutsideHasPermission = Bool(doc.RootElement, "outsidePermission", false);
                var error = cfg.Save(JsonSerializer.Serialize(copy, ConfigStore.WriteOpts), version);
                return error is null ? Results.Ok() : Results.Conflict(new { reason = error });
            }
            catch (JsonException) { return Results.BadRequest(); }
        });

        app.MapPost("/api/phone/files/up/listing", async (HttpContext ctx, PhoneFiles files) =>
        {
            if (!Phone(gate, ctx)) return Results.StatusCode(403);
            try
            {
                using var doc = await JsonDocument.ParseAsync(ctx.Request.Body, cancellationToken: ctx.RequestAborted);
                var root = doc.RootElement;
                if (!root.TryGetProperty("req", out var id) || id.ValueKind != JsonValueKind.String) return Results.BadRequest();
                return files.ReceiveListing(id.GetString() ?? "", root) ? Results.Ok() : Results.NotFound();
            }
            catch (JsonException) { return Results.BadRequest(); }
        });

        app.MapPost("/api/phone/files/up/chunk", async (HttpContext ctx, PhoneFiles files) =>
        {
            if (!Phone(gate, ctx)) return Results.StatusCode(403);
            var sizeFeature = ctx.Features.Get<IHttpMaxRequestBodySizeFeature>();
            if (sizeFeature is { IsReadOnly: false }) sizeFeature.MaxRequestBodySize = PhoneFiles.ChunkBytes + 4096;
            var q = ctx.Request.Query;
            if (!int.TryParse(q["index"], out var index) || !long.TryParse(q["total"], out var total) ||
                !TryParseLast(q["last"], out var last) || string.IsNullOrEmpty(q["req"]) || string.IsNullOrEmpty(q["name"]))
                return Results.BadRequest();
            return await files.ReceiveChunkAsync(q["req"]!, index, total, q["name"]!, last, ctx.Request.Body, ctx.RequestAborted)
                ? Results.Ok() : Results.BadRequest();
        });
    }

    private static bool Bool(JsonElement body, string key, bool fallback) =>
        body.ValueKind == JsonValueKind.Object && body.TryGetProperty(key, out var v) && v.ValueKind is JsonValueKind.True or JsonValueKind.False
            ? v.GetBoolean() : fallback;

    internal static List<PhoneFetchFolder>? ParseFolders(JsonElement body)
    {
        var folders = body;
        if (body.ValueKind == JsonValueKind.Object && !body.TryGetProperty("folders", out folders)) return null;
        if (folders.ValueKind != JsonValueKind.Array) return null;
        return JsonSerializer.Deserialize<List<PhoneFetchFolder>>(folders.GetRawText(), new JsonSerializerOptions(JsonSerializerDefaults.Web));
    }

    internal static bool TryParseLast(string? value, out bool last)
    {
        if (value == "1") { last = true; return true; }
        if (value == "0") { last = false; return true; }
        return bool.TryParse(value, out last);
    }

    private static bool Phone(RequestGate gate, HttpContext ctx) =>
        gate.PhoneAllowed(ctx.Connection.LocalPort, ctx.Request.IsHttps, ctx.Request.Method, ctx.Request.Path,
            ctx.Request.Headers.Origin.ToString(), ctx.Request.Headers.Authorization.ToString(), ctx.Request.Headers["X-PhoneBox-Device"].ToString());

    private static bool Local(HttpContext ctx) => !ctx.Request.IsHttps &&
        IPAddress.IsLoopback(ctx.Connection.RemoteIpAddress ?? IPAddress.None);

    private static async Task<IResult> Ask(HttpContext ctx, PhoneFiles files, string op)
    {
        if (!Local(ctx)) return Results.StatusCode(403);
        try
        {
            using var doc = await JsonDocument.ParseAsync(ctx.Request.Body, cancellationToken: ctx.RequestAborted);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return Results.BadRequest();
            static string Str(JsonElement e, string key) => e.TryGetProperty(key, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() ?? "" : "";
            var count = root.TryGetProperty("count", out var n) && n.TryGetInt32(out var parsed) ? parsed : 0;
            var result = await files.AskAsync(op, Str(root, "folder"), Str(root, "path"), Str(root, "kind"), count, ctx.RequestAborted);
            return result.Ok ? op == "get"
                ? Results.Json(new { ok = true, savedPath = files.ReportSavedPath(result.SavedPath), name = result.Name, size = result.Size, mime = result.Mime, text = result.Text })
                : Results.Json(new { ok = true, items = result.Items ?? [] })
                : Results.Json(new { ok = false, reason = result.Reason, message = result.Message });
        }
        catch (JsonException) { return Results.BadRequest(); }
    }
}
