using System.Net;
using System.Text;
using System.Text.Json;
using PhoneBox.Agent;
using Xunit;

/// <summary>The voice chat relay: a fake HTTP transport stands in for the local LLM server, so no real server is called.</summary>
public sealed class VoiceChatTests : IDisposable
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "phonebox-voicechat-" + Guid.NewGuid().ToString("N"));
    private readonly ConfigStore _store;

    public VoiceChatTests()
    {
        Directory.CreateDirectory(_dir);
        var path = Path.Combine(_dir, "config.json");
        File.WriteAllText(path, "{}");
        _store = new ConfigStore(path);
    }

    private void Configure(bool enabled = true, string baseUrl = "http://127.0.0.1:8080", string model = "gemma-test", int historyTurns = 8)
    {
        var error = _store.Save(JsonSerializer.Serialize(new
        {
            voiceChat = new { enabled, baseUrl, model, historyTurns }
        }));
        if (error is not null) throw new Exception(error);
    }

    private VoiceChat Client(Func<HttpRequestMessage, HttpCompletionOption, CancellationToken, Task<HttpResponseMessage>>? send = null)
    {
        var chat = new VoiceChat(_store, new ListLogger<VoiceChat>());
        if (send is not null) chat.SendAsync = send;
        return chat;
    }

    private static HttpResponseMessage Json(HttpStatusCode status, string body) => new(status)
    {
        Content = new StringContent(body, Encoding.UTF8, "application/json")
    };

    [Fact]
    public async Task DisabledReturnsAHumanReadableError()
    {
        Configure(enabled: false);
        var result = await Client().AskAsync("hello", null, default);

        Assert.Equal(403, result.Status);
        Assert.NotNull(result.Error);
        Assert.Null(result.Reply);
    }

    [Fact]
    public async Task EmptyBaseUrlAlsoReturnsAnError()
    {
        Configure(baseUrl: "");
        var result = await Client().AskAsync("hello", null, default);

        Assert.Equal(400, result.Status);
        Assert.NotNull(result.Error);
    }

    [Fact]
    public async Task RequestBodyDisablesThinkingAndIsNotStreamed()
    {
        Configure();
        HttpRequestMessage? captured = null;
        string? capturedBody = null;
        var chat = Client(async (req, completion, ct) =>
        {
            captured = req;
            capturedBody = req.Content is null ? "" : await req.Content.ReadAsStringAsync(ct);
            return Json(HttpStatusCode.OK, """{"choices":[{"message":{"content":"Nice to meet you."}}]}""");
        });

        var result = await chat.AskAsync("hi there", null, default);

        Assert.Equal(200, result.Status);
        Assert.Equal("http://127.0.0.1:8080/v1/chat/completions", captured!.RequestUri!.ToString());
        using var body = JsonDocument.Parse(capturedBody!);
        Assert.False(body.RootElement.GetProperty("chat_template_kwargs").GetProperty("enable_thinking").GetBoolean());
        Assert.False(body.RootElement.GetProperty("stream").GetBoolean());
        Assert.Equal("gemma-test", body.RootElement.GetProperty("model").GetString());
    }

    [Fact]
    public async Task ExtractsTheReplyTextFromAnOpenAiCompatibleResponse()
    {
        Configure();
        var chat = Client((req, completion, ct) =>
            Task.FromResult(Json(HttpStatusCode.OK, """{"choices":[{"message":{"content":"It's sunny today."}}]}""")));

        var result = await chat.AskAsync("What's the weather like today?", null, default);

        Assert.Equal(200, result.Status);
        Assert.Equal("It's sunny today.", result.Reply);
        Assert.Equal("gemma-test", result.Model);
        Assert.NotNull(result.ElapsedMs);
    }

    [Fact]
    public async Task AConnectionFailureBecomesAnErrorWithoutTheAddress()
    {
        Configure();
        var chat = Client((req, completion, ct) => throw new HttpRequestException("connection refused"));

        var result = await chat.AskAsync("hello", null, default);

        Assert.Equal(502, result.Status);
        Assert.NotNull(result.Error);
        Assert.DoesNotContain("8080", result.Error);
        Assert.DoesNotContain("127.0.0.1", result.Error);
        Assert.Null(result.Reply);
    }

    [Fact]
    public async Task ANonSuccessUpstreamStatusBecomesAnErrorWithoutLeakingTheBody()
    {
        Configure();
        var chat = Client((req, completion, ct) =>
            Task.FromResult(Json(HttpStatusCode.InternalServerError, "{\"error\":\"PRIVATE UPSTREAM BODY\"}")));

        var result = await chat.AskAsync("hello", null, default);

        Assert.Equal(502, result.Status);
        Assert.DoesNotContain("PRIVATE", result.Error ?? "");
        Assert.Null(result.Reply);
    }

    [Fact]
    public async Task HistoryIsClippedToTheConfiguredTurnCountAndOldestFirst()
    {
        Configure(historyTurns: 2);
        string? capturedBody = null;
        var chat = Client(async (req, completion, ct) =>
        {
            capturedBody = await req.Content!.ReadAsStringAsync(ct);
            return Json(HttpStatusCode.OK, """{"choices":[{"message":{"content":"Yes."}}]}""");
        });
        var history = new List<VoiceChatTurn>
        {
            new("user", "turn1"), new("assistant", "reply1"),
            new("user", "turn2"), new("assistant", "reply2"),
        };

        await chat.AskAsync("What did you just say?", history, default);

        using var body = JsonDocument.Parse(capturedBody!);
        var messages = body.RootElement.GetProperty("messages").EnumerateArray().ToList();
        // system + last 2 history turns + the new user message
        Assert.Equal(4, messages.Count);
        Assert.Equal("turn2", messages[1].GetProperty("content").GetString());
        Assert.Equal("reply2", messages[2].GetProperty("content").GetString());
        Assert.Equal("What did you just say?", messages[3].GetProperty("content").GetString());
    }

    [Fact]
    public async Task EmptyOrOverlongTextIsRejectedBeforeAnyRequestIsSent()
    {
        var called = false;
        Configure();
        var chat = Client((req, completion, ct) => { called = true; return Task.FromResult(Json(HttpStatusCode.OK, "{}")); });

        Assert.Equal(400, (await chat.AskAsync("   ", null, default)).Status);
        Assert.Equal(413, (await chat.AskAsync(new string('x', VoiceChat.MaxTextChars + 1), null, default)).Status);
        Assert.False(called);
    }

    public void Dispose()
    {
        try { Directory.Delete(_dir, recursive: true); } catch (IOException) { }
    }
}
