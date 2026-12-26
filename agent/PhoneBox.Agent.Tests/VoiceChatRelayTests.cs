using System.Net;
using System.Text;
using System.Text.Json;
using PhoneBox.Agent;
using Xunit;

/// <summary>The outside relay calls (relay/say via VoiceChatRelay, relay/task, relay/chat and activity via
/// TaskChatRelay in Program.cs) carry an X-Ticket header so voice-desk can require one (VOICE_DESK_REQUIRE_TICKET),
/// without the X-Ticket helper's own shape re-tested here (see TurnEndTicketTests).</summary>
public sealed class VoiceChatRelayTests : IDisposable
{
    private readonly string _secretPath = Path.Combine(Path.GetTempPath(), "pb-relay-ticket-secret-" + Guid.NewGuid());
    private readonly string? _prevEnv = Environment.GetEnvironmentVariable("PHONEBOX_TICKET_SECRET_FILE");
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "phonebox-voicechatrelay-" + Guid.NewGuid().ToString("N"));
    private readonly ConfigStore _store;

    public VoiceChatRelayTests()
    {
        Directory.CreateDirectory(_dir);
        var path = Path.Combine(_dir, "config.json");
        File.WriteAllText(path, "{}");
        _store = new ConfigStore(path);
        var error = _store.Save(JsonSerializer.Serialize(new
        {
            voiceChat = new { relayUrl = "http://127.0.0.1:9", relayTimeoutSeconds = 5 }
        }));
        if (error is not null) throw new Exception(error);
    }

    public void Dispose()
    {
        Environment.SetEnvironmentVariable("PHONEBOX_TICKET_SECRET_FILE", _prevEnv);
        if (File.Exists(_secretPath)) File.Delete(_secretPath);
    }

    private void SetSecret() => Environment.SetEnvironmentVariable("PHONEBOX_TICKET_SECRET_FILE", null);

    private void ConfigureSecret()
    {
        File.WriteAllText(_secretPath, new string('a', 64));
        Environment.SetEnvironmentVariable("PHONEBOX_TICKET_SECRET_FILE", _secretPath);
    }

    private static HttpResponseMessage Ack() => new(HttpStatusCode.OK)
    {
        Content = new StringContent("""{"ack":"ok"}""", Encoding.UTF8, "application/json")
    };

    private sealed class FakeHandler(Action<HttpRequestMessage> capture) : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
        {
            capture(request);
            return Task.FromResult(Ack());
        }
    }

    [Fact]
    public async Task RelayAsyncAttachesAFreshXTicketHeaderWhenTheSecretFileExists()
    {
        ConfigureSecret();
        var relay = new VoiceChatRelay(_store, new ListLogger<VoiceChatRelay>());
        HttpRequestMessage? captured = null;
        relay.Send = (req, completion, ct) => { captured = req; return Task.FromResult(Ack()); };

        var result = await relay.RelayAsync("hello", null, null, null, default);

        Assert.Equal(200, result.Status);
        Assert.True(captured!.Headers.TryGetValues("X-Ticket", out var values));
        Assert.Equal(3, values!.Single().Split('.').Length);
    }

    [Fact]
    public async Task RelayAsyncSendsNoXTicketHeaderWithoutASecretFile()
    {
        SetSecret();
        var relay = new VoiceChatRelay(_store, new ListLogger<VoiceChatRelay>());
        HttpRequestMessage? captured = null;
        relay.Send = (req, completion, ct) => { captured = req; return Task.FromResult(Ack()); };

        var result = await relay.RelayAsync("hello", null, null, null, default);

        Assert.Equal(200, result.Status);
        Assert.False(captured!.Headers.TryGetValues("X-Ticket", out _));
    }

    [Fact]
    public async Task TaskChatRelayPostAsyncAttachesAFreshXTicketHeaderWhenTheSecretFileExists()
    {
        ConfigureSecret();
        Assert.True(TaskChatRelay.TryBaseUri(_store, out var baseUri));
        HttpRequestMessage? captured = null;
        using var client = new HttpClient(new FakeHandler(req => captured = req));

        await TaskChatRelay.PostAsync(baseUri, "relay/task", new { prompt = "hi" }, 5, default, client);

        Assert.True(captured!.Headers.TryGetValues("X-Ticket", out var values));
        Assert.Equal(3, values!.Single().Split('.').Length);
    }

    [Fact]
    public async Task TaskChatRelayGetRawAsyncSendsNoXTicketHeaderWithoutASecretFile()
    {
        SetSecret();
        Assert.True(TaskChatRelay.TryBaseUri(_store, out var baseUri));
        HttpRequestMessage? captured = null;
        using var client = new HttpClient(new FakeHandler(req => captured = req));

        await TaskChatRelay.GetRawAsync(baseUri, "activity", 5, default, client);

        Assert.False(captured!.Headers.TryGetValues("X-Ticket", out _));
    }
}
