using PhoneBox.Agent;
using Xunit;

/// <summary>TurnEndTicket's own shape: matches ticket_auth.py's verify() byte for byte (see BridgeApiTests for the endpoint).</summary>
public sealed class TurnEndTicketTests : IDisposable
{
    private readonly string _secretPath = Path.Combine(Path.GetTempPath(), "pb-ticket-secret-" + Guid.NewGuid());
    private readonly string? _prevEnv = Environment.GetEnvironmentVariable("PHONEBOX_TICKET_SECRET_FILE");

    public TurnEndTicketTests()
    {
        File.WriteAllText(_secretPath, new string('a', 64)); // 32 bytes of hex
        Environment.SetEnvironmentVariable("PHONEBOX_TICKET_SECRET_FILE", _secretPath);
    }

    public void Dispose()
    {
        Environment.SetEnvironmentVariable("PHONEBOX_TICKET_SECRET_FILE", _prevEnv);
        File.Delete(_secretPath);
    }

    [Fact]
    public void IssueProducesThreePartTicket()
    {
        var ticket = TurnEndTicket.Issue(DateTimeOffset.UtcNow);
        Assert.NotNull(ticket);
        Assert.Equal(3, ticket!.Split('.').Length);
    }

    [Fact]
    public void IssueMatchesPythonHmacShape()
    {
        var now = DateTimeOffset.FromUnixTimeSeconds(1_800_000_000);
        var ticket = TurnEndTicket.Issue(now)!;
        var parts = ticket.Split('.');
        Assert.Equal((1_800_000_000 + 30).ToString(), parts[0]);
        using var hmac = new System.Security.Cryptography.HMACSHA256(Convert.FromHexString(new string('a', 64)));
        var expectedSig = Convert.ToHexString(hmac.ComputeHash(System.Text.Encoding.ASCII.GetBytes($"{parts[0]}.{parts[1]}"))).ToLowerInvariant();
        Assert.Equal(expectedSig, parts[2]);
    }

    [Fact]
    public void IssueReturnsNullWithoutSecretFile()
    {
        Environment.SetEnvironmentVariable("PHONEBOX_TICKET_SECRET_FILE", null);
        Assert.Null(TurnEndTicket.Issue(DateTimeOffset.UtcNow));
    }
}
