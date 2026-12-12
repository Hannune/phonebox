using System.Net.Http.Json;
using System.Text.Json;

namespace PhoneBox.Agent;

/// <summary>A stdio MCP bridge to the already running local agent.</summary>
internal sealed class ClaudeMcpServer
{
    // A phone approval can take 180 seconds, followed by the file transfer.
    internal const int HttpTimeoutSeconds = 300;
    private readonly TextReader _input;
    private readonly TextWriter _output;
    private readonly Func<string, JsonElement, CancellationToken, Task<JsonElement>> _post;

    internal ClaudeMcpServer(TextReader input, TextWriter output,
        Func<string, JsonElement, CancellationToken, Task<JsonElement>> post)
    {
        _input = input;
        _output = output;
        _post = post;
    }

    internal static async Task<int> RunAsync(int port)
    {
        using var client = new HttpClient { BaseAddress = new Uri($"http://127.0.0.1:{port}"), Timeout = TimeSpan.FromSeconds(HttpTimeoutSeconds) };
        var server = new ClaudeMcpServer(Console.In, Console.Out, async (path, body, ct) =>
        {
            using var response = await client.PostAsJsonAsync(path, body, ct);
            response.EnsureSuccessStatusCode();
            using var doc = await JsonDocument.ParseAsync(await response.Content.ReadAsStreamAsync(ct), cancellationToken: ct);
            return doc.RootElement.Clone();
        });
        await server.ServeAsync();
        return 0;
    }

    internal async Task ServeAsync(CancellationToken ct = default)
    {
        while (await _input.ReadLineAsync(ct) is { } line)
        {
            object? reply;
            try
            {
                using var doc = JsonDocument.Parse(line);
                reply = await HandleAsync(doc.RootElement, ct);
            }
            catch (JsonException) { reply = Error(null, -32700, "Parse error"); }
            if (reply is not null)
            {
                await _output.WriteLineAsync(JsonSerializer.Serialize(reply));
                await _output.FlushAsync(ct);
            }
        }
    }

    private async Task<object?> HandleAsync(JsonElement request, CancellationToken ct)
    {
        if (request.ValueKind != JsonValueKind.Object ||
            !request.TryGetProperty("jsonrpc", out var rpc) || rpc.ValueKind != JsonValueKind.String || rpc.GetString() != "2.0" ||
            !request.TryGetProperty("method", out var method) || method.ValueKind != JsonValueKind.String)
            return Error(null, -32600, "Invalid Request");

        if (!request.TryGetProperty("id", out var rawId)) return null;
        var id = rawId.Clone();
        var parameters = request.TryGetProperty("params", out var p) ? p : default;
        object result;
        switch (method.GetString())
        {
            case "initialize":
                var version = parameters.ValueKind == JsonValueKind.Object &&
                    parameters.TryGetProperty("protocolVersion", out var v) && v.ValueKind == JsonValueKind.String
                    ? v.GetString() : "2024-11-05";
                result = new { protocolVersion = version, capabilities = new { tools = new { } }, serverInfo = new { name = "phonebox", version = AppPaths.Version } };
                break;
            case "tools/list": result = new { tools = Tools }; break;
            case "tools/call": result = await CallAsync(parameters, ct); break;
            case "ping": result = new { }; break;
            default: return Error(id, -32601, "Method not found");
        }
        return new { jsonrpc = "2.0", id, result };
    }

    private async Task<object> CallAsync(JsonElement parameters, CancellationToken ct)
    {
        if (parameters.ValueKind != JsonValueKind.Object ||
            !parameters.TryGetProperty("name", out var nameElement) || nameElement.ValueKind != JsonValueKind.String)
            return ToolError("Tool name is required");
        var name = nameElement.GetString();
        var path = name switch
        {
            "phone_list_files" => "/api/phone/files/ask/list",
            "phone_get_file" => "/api/phone/files/ask/get",
            "phone_recent_files" => "/api/phone/files/ask/recent",
            _ => null
        };
        if (path is null) return ToolError("Unknown tool");
        var args = parameters.TryGetProperty("arguments", out var a) && a.ValueKind == JsonValueKind.Object ? a : default;
        if (name == "phone_get_file" && (args.ValueKind != JsonValueKind.Object ||
            !args.TryGetProperty("path", out var requestedPath) || requestedPath.ValueKind != JsonValueKind.String ||
            string.IsNullOrWhiteSpace(requestedPath.GetString()))) return ToolError("File path is required");
        if (name == "phone_recent_files" && args.ValueKind == JsonValueKind.Object &&
            args.TryGetProperty("count", out var count) && (count.ValueKind != JsonValueKind.Number || !count.TryGetInt32(out _)))
            return ToolError("Count must be an integer");
        if (name == "phone_list_files" && args.ValueKind == JsonValueKind.Object &&
            args.TryGetProperty("folder", out var folder) && folder.ValueKind != JsonValueKind.String)
            return ToolError("Folder must be a string");
        try
        {
            var body = args.ValueKind == JsonValueKind.Object ? args : JsonSerializer.SerializeToElement(new { });
            var response = await _post(path, body, ct);
            if (response.ValueKind != JsonValueKind.Object || !response.TryGetProperty("ok", out var ok))
                return ToolError("Invalid agent response");
            if (ok.ValueKind != JsonValueKind.True)
                return ToolError(String(response, "message"));
            if (name == "phone_get_file")
            {
                var fileText = String(response, "text");
                var text = !string.IsNullOrEmpty(fileText) ? fileText :
                    $"Saved file to {String(response, "savedPath")}\nName: {String(response, "name")}\nSize: {Number(response, "size")} bytes\nMIME: {String(response, "mime")}";
                return ToolText(text);
            }
            if (!response.TryGetProperty("items", out var items) || items.ValueKind != JsonValueKind.Array)
                return ToolError("Invalid agent response");
            return ToolText(string.Join("\n", items.EnumerateArray().Select(item =>
                $"{String(item, "name")} | {Number(item, "size")} bytes | {Mtime(item)} | {String(item, "kind")} | {String(item, "path")}")));
        }
        catch (Exception e) when (e is HttpRequestException or TaskCanceledException)
        {
            return ToolError("PhoneBox agent is not running or did not respond");
        }
        catch (Exception e) when (e is JsonException or InvalidOperationException or IOException)
        {
            return ToolError("Invalid agent response");
        }
    }

    private static string String(JsonElement obj, string key) => obj.TryGetProperty(key, out var value) && value.ValueKind == JsonValueKind.String ? value.GetString() ?? "" : "";
    private static string Number(JsonElement obj, string key) => obj.TryGetProperty(key, out var value) && value.ValueKind == JsonValueKind.Number ? value.GetRawText() : "0";
    private static string Mtime(JsonElement item) =>
        item.TryGetProperty("mtime", out var value) && value.ValueKind == JsonValueKind.Number &&
        value.TryGetInt64(out var ms) && ms > 0
            ? DateTimeOffset.FromUnixTimeMilliseconds(ms).ToLocalTime().ToString("yyyy-MM-ddTHH:mm:ss")
            : "unknown";
    private static object ToolText(string text) => new { content = new[] { new { type = "text", text } } };
    private static object ToolError(string message) => new { isError = true, content = new[] { new { type = "text", text = message } } };
    private static object Error(JsonElement? id, int code, string message) => new { jsonrpc = "2.0", id, error = new { code, message } };

    private static readonly object[] Tools =
    [
        new { name = "phone_list_files", description = "List files in a selected phone folder. Without a folder, list the available folders.", inputSchema = new { type = "object", properties = new { folder = new { type = "string" } }, additionalProperties = false } },
        new { name = "phone_get_file", description = "Get a phone file by the path returned from a file list.", inputSchema = new { type = "object", properties = new { path = new { type = "string" } }, required = new[] { "path" }, additionalProperties = false } },
        new { name = "phone_recent_files", description = "List the most recently changed files in user selected folders, regardless of file type.", inputSchema = new { type = "object", properties = new { count = new { type = "integer" } }, additionalProperties = false } }
    ];
}
