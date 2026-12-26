using Microsoft.Extensions.Logging.Abstractions;
using PhoneBox.Agent;
using Xunit;

/// <summary>Every way a request can end lands exactly once in the history, with the right outcome label.</summary>
[Collection("Approval request expiry")] // shares the static PhoneLastSeen with ApprovalExpiryTests
public sealed class ApprovalHistoryTests : IDisposable
{
    private sealed class Clock : TimeProvider
    {
        public long Now = 100_000;
        public override DateTimeOffset GetUtcNow() => DateTimeOffset.FromUnixTimeMilliseconds(Now);
    }

    private readonly Clock _clock = new();
    private readonly long _phone = Interlocked.Read(ref ApprovalStore.PhoneLastSeen);
    private readonly string _dir = Directory.CreateTempSubdirectory("pb-approval-history-").FullName;
    private readonly PushStore _events;

    public ApprovalHistoryTests()
    {
        _events = new PushStore(NullLogger<PushStore>.Instance, Path.Combine(_dir, "events.json"));
        Interlocked.Exchange(ref ApprovalStore.PhoneLastSeen, long.MaxValue);
    }

    public void Dispose()
    {
        Interlocked.Exchange(ref ApprovalStore.PhoneLastSeen, _phone);
        _events.Dispose();
        Directory.Delete(_dir, recursive: true);
    }

    private Approval Request(long expires, string id = "test") => new(id, "Claude Code", "s", "p", "/work/p", "tool", "detail", null, _clock.Now, expires);

    private ApprovalHistoryStore NewHistory() => new(path: Path.Combine(_dir, "approval-history.json"));

    [Fact]
    public async Task AllowIsRecordedAsAllow()
    {
        var history = NewHistory();
        var store = new ApprovalStore(_events, NullLogger<ApprovalStore>.Instance, _clock, history: history);
        using var abort = new CancellationTokenSource();
        var pending = store.AskAsync(Request(_clock.Now + 60_000), abort.Token);
        Assert.True(store.Decide("test", "allow"));
        Assert.Equal("allow", await pending);
        var entry = Assert.Single(history.Snapshot());
        Assert.Equal("allow", entry.Outcome);
        Assert.Equal("test", entry.Id);
        Assert.Equal("Claude Code", entry.Source);
    }

    [Fact]
    public async Task DenyIsRecordedAsDeny()
    {
        var history = NewHistory();
        var store = new ApprovalStore(_events, NullLogger<ApprovalStore>.Instance, _clock, history: history);
        using var abort = new CancellationTokenSource();
        var pending = store.AskAsync(Request(_clock.Now + 60_000), abort.Token);
        Assert.True(store.Decide("test", "deny"));
        Assert.Equal("deny", await pending);
        Assert.Equal("deny", Assert.Single(history.Snapshot()).Outcome);
    }

    [Fact]
    public async Task TimeoutIsRecordedAsTimeout()
    {
        var history = NewHistory();
        var store = new ApprovalStore(_events, NullLogger<ApprovalStore>.Instance, _clock, history: history);
        using var abort = new CancellationTokenSource();
        var pending = store.AskAsync(Request(_clock.Now + 100), abort.Token);
        _clock.Now += 100;
        Assert.Null(await pending.WaitAsync(TimeSpan.FromSeconds(5)));
        Assert.Equal("timeout", Assert.Single(history.Snapshot()).Outcome);
    }

    [Fact]
    public async Task TheHookConnectionEndingBeforeTheDeadlineIsRecordedAsWithdrawnNotTimeout()
    {
        // a no-limit card's deadline is effectively never (ClaudeHook.NoLimitMs, ~10 years): the only way AskAsync's
        // wait ever ends on its own is the hook's own connection dropping (aborted), which must not be filed the
        // same as a real timeout (2026-12-25, #1733).
        var history = NewHistory();
        var store = new ApprovalStore(_events, NullLogger<ApprovalStore>.Instance, _clock, history: history);
        using var abort = new CancellationTokenSource();
        var pending = store.AskAsync(Request(_clock.Now + 10L * 365 * 24 * 3600 * 1000), abort.Token);
        abort.Cancel();
        Assert.Null(await pending.WaitAsync(TimeSpan.FromSeconds(5)));
        Assert.Equal("withdrawn", Assert.Single(history.Snapshot()).Outcome);
    }

    [Fact]
    public async Task PhoneNotConnectedIsRecordedAsDisconnected()
    {
        Interlocked.Exchange(ref ApprovalStore.PhoneLastSeen, 0); // not seen since start => not connected
        var history = NewHistory();
        var store = new ApprovalStore(_events, NullLogger<ApprovalStore>.Instance, _clock, history: history);
        Assert.Null(await store.AskAsync(Request(_clock.Now + 60_000), CancellationToken.None));
        Assert.Equal("disconnected", Assert.Single(history.Snapshot()).Outcome);
    }

    [Fact]
    public async Task AnsweredOnComputerFirstIsRecordedAsWithdrawn()
    {
        var history = NewHistory();
        var store = new ApprovalStore(_events, NullLogger<ApprovalStore>.Instance, _clock, history: history);
        using var abort = new CancellationTokenSource();
        var pending = store.AskAsync(Request(_clock.Now + 60_000), abort.Token);
        Assert.Equal(1, store.Withdraw("Claude Code", "s"));
        Assert.Null(await pending);
        Assert.Equal("withdrawn", Assert.Single(history.Snapshot()).Outcome);
    }

    [Fact]
    public void HistorySurvivesACorruptFile()
    {
        var path = Path.Combine(_dir, "broken-history.json");
        File.WriteAllText(path, "{ not json at all");
        var history = new ApprovalHistoryStore(path: path);
        Assert.Empty(history.Snapshot());
    }

    [Fact]
    public void HistoryReloadsFromDiskAndStaysTrimmed()
    {
        var path = Path.Combine(_dir, "reload-history.json");
        var first = new ApprovalHistoryStore(path: path);
        for (var i = 0; i < 205; i++)
            first.Add(new ApprovalHistoryEntry($"id{i}", 1000 + i, "Claude Code", "p", "tool", null, "detail", "allow"));
        var reloaded = new ApprovalHistoryStore(path: path);
        var items = reloaded.Snapshot();
        Assert.Equal(200, items.Count);
        Assert.Equal("id204", items[0].Id); // newest first
    }
}
