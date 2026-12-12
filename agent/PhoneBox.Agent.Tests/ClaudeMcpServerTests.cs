using System.Text.Json;
using PhoneBox.Agent;
using Xunit;

public class ClaudeMcpServerTests
{
    private static async Task<string[]> ExchangeAsync(string input,
        Func<string, JsonElement, CancellationToken, Task<JsonElement>>? post = null)
    {
        using var reader = new StringReader(input);
        using var writer = new StringWriter();
        var server = new ClaudeMcpServer(reader, writer, post ?? ((_, _, _) => throw new HttpRequestException("offline")));
        await server.ServeAsync();
        return writer.ToString().Split('\n', StringSplitOptions.RemoveEmptyEntries);
    }

    [Fact]
    public async Task InitializeReturnsProtocolAndCapabilities()
    {
        var lines = await ExchangeAsync("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""" + "\n");
        using var doc = JsonDocument.Parse(Assert.Single(lines));
        var result = doc.RootElement.GetProperty("result");
        Assert.Equal("2025-03-26", result.GetProperty("protocolVersion").GetString());
        Assert.Equal("phonebox", result.GetProperty("serverInfo").GetProperty("name").GetString());
        Assert.False(string.IsNullOrEmpty(result.GetProperty("serverInfo").GetProperty("version").GetString()));
        Assert.Equal(JsonValueKind.Object, result.GetProperty("capabilities").GetProperty("tools").ValueKind);
    }

    [Fact]
    public async Task ListsExactlyThreeTools()
    {
        var lines = await ExchangeAsync("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""" + "\n");
        using var doc = JsonDocument.Parse(Assert.Single(lines));
        var names = doc.RootElement.GetProperty("result").GetProperty("tools").EnumerateArray()
            .Select(tool => tool.GetProperty("name").GetString()).ToArray();
        Assert.Equal(new[] { "phone_list_files", "phone_get_file", "phone_recent_files" }, names);
    }

    [Fact]
    public async Task NotificationHasNoReply()
    {
        Assert.Empty(await ExchangeAsync("""{"jsonrpc":"2.0","method":"notifications/initialized"}""" + "\n"));
    }

    [Fact]
    public async Task BadJsonReturnsParseErrorAndContinues()
    {
        var lines = await ExchangeAsync("{bad\n" + """{"jsonrpc":"2.0","id":3,"method":"ping"}""" + "\n");
        Assert.Equal(2, lines.Length);
        using var error = JsonDocument.Parse(lines[0]);
        using var ping = JsonDocument.Parse(lines[1]);
        Assert.Equal(-32700, error.RootElement.GetProperty("error").GetProperty("code").GetInt32());
        Assert.Equal(JsonValueKind.Object, ping.RootElement.GetProperty("result").ValueKind);
    }

    [Fact]
    public async Task UnknownMethodReturnsMethodNotFound()
    {
        var lines = await ExchangeAsync("""{"jsonrpc":"2.0","id":4,"method":"missing"}""" + "\n");
        using var doc = JsonDocument.Parse(Assert.Single(lines));
        Assert.Equal(-32601, doc.RootElement.GetProperty("error").GetProperty("code").GetInt32());
    }

    [Fact]
    public async Task ListFilesFormatsMtimeAsALocalTimestampAndUnknownWhenMissing()
    {
        Task<JsonElement> Post(string path, JsonElement body, CancellationToken ct) =>
            Task.FromResult(JsonSerializer.Deserialize<JsonElement>(
                """{"ok":true,"items":[{"name":"a.txt","size":1,"mtime":1700000000000,"kind":"text","path":"p1"},{"name":"b.txt","size":2,"mtime":0,"kind":"text","path":"p2"}]}"""));
        var lines = await ExchangeAsync("""{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"phone_list_files","arguments":{}}}""" + "\n", Post);
        using var doc = JsonDocument.Parse(Assert.Single(lines));
        var text = doc.RootElement.GetProperty("result").GetProperty("content")[0].GetProperty("text").GetString()!;
        var rows = text.Split('\n');
        Assert.DoesNotContain(" |  |", rows[0]); // no empty mtime field
        Assert.Equal(DateTimeOffset.FromUnixTimeMilliseconds(1700000000000).ToLocalTime().ToString("yyyy-MM-ddTHH:mm:ss"), rows[0].Split(" | ")[2]);
        Assert.Equal("unknown", rows[1].Split(" | ")[2]);
    }

    [Fact]
    public async Task AgentFailureIsToolErrorAndServerContinues()
    {
        var lines = await ExchangeAsync("""{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"phone_list_files","arguments":{}}}""" + "\n" +
            """{"jsonrpc":"2.0","id":6,"method":"ping"}""" + "\n");
        Assert.Equal(2, lines.Length);
        using var error = JsonDocument.Parse(lines[0]);
        using var ping = JsonDocument.Parse(lines[1]);
        Assert.True(error.RootElement.GetProperty("result").GetProperty("isError").GetBoolean());
        Assert.Equal(JsonValueKind.Object, ping.RootElement.GetProperty("result").ValueKind);
    }
}
