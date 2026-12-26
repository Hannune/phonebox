using Microsoft.Extensions.Logging.Abstractions;
using PhoneBox.Agent;
using Xunit;

/// <summary>2026-12-25, "just leave it open": does Claude.TimeoutSec=0 actually wait forever, and does a phone
/// that's disconnected by a restart but was paired before stop the request from falling through to the
/// computer right away (ConfigStore.MarkEverPaired)?</summary>
[Collection("Approval request expiry")] // shares the static PhoneLastSeen with ApprovalExpiryTests
public sealed class ApprovalNoTimeLimitTests : IDisposable
{
    private sealed class Clock : TimeProvider
    {
        public long Now = 100_000;
        public override DateTimeOffset GetUtcNow() => DateTimeOffset.FromUnixTimeMilliseconds(Now);
    }
    private readonly Clock _clock = new();
    private readonly long _phone = Interlocked.Read(ref ApprovalStore.PhoneLastSeen);
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "pb-approval-no-limit-" + Guid.NewGuid().ToString("N"));
    private readonly string _configPath;

    public ApprovalNoTimeLimitTests()
    {
        Directory.CreateDirectory(_dir);
        _configPath = Path.Combine(_dir, "config.json");
    }

    public void Dispose()
    {
        Interlocked.Exchange(ref ApprovalStore.PhoneLastSeen, _phone);
        Directory.Delete(_dir, recursive: true);
    }

    [Fact]
    public void ClaudeHookExpiresAtWithZeroTimeoutIsTenYearsOut()
    {
        var zero = ClaudeHook.ExpiresAt(1_000_000, 0);
        var nonzero = ClaudeHook.ExpiresAt(1_000_000, 90);
        Assert.True(zero - 1_000_000 > TimeSpan.FromDays(3000).TotalMilliseconds);
        Assert.Equal(1_000_000 + 90_000, nonzero);
    }

    [Fact]
    public void MarkEverPairedPersistsAcrossNewConfigStoreInstances()
    {
        var store = new ConfigStore(_configPath);
        Assert.False(store.Get().Lan.EverPaired);
        store.MarkEverPaired();
        Assert.True(store.Get().Lan.EverPaired);

        // a fresh ConfigStore (as a restarted agent would make) reads the same file
        var reopened = new ConfigStore(_configPath);
        Assert.True(reopened.Get().Lan.EverPaired);
    }

    [Fact]
    public void MarkEverPairedTwiceDoesNotRewriteTheFileASecondTime()
    {
        var store = new ConfigStore(_configPath);
        store.MarkEverPaired();
        var stampAfterFirst = File.GetLastWriteTimeUtc(_configPath);
        Thread.Sleep(20);
        store.MarkEverPaired();
        Assert.Equal(stampAfterFirst, File.GetLastWriteTimeUtc(_configPath));
    }

    [Fact]
    public async Task APhoneThatPairedBeforeStillGetsAFullCardEvenAfterAnAgentRestartResetsPhoneLastSeen()
    {
        var store = new ConfigStore(_configPath);
        store.MarkEverPaired(); // the earlier agent process's phone had paired at least once

        // simulate the restart: PhoneLastSeen is a static, reset to 0 as it is on a fresh process
        Interlocked.Exchange(ref ApprovalStore.PhoneLastSeen, 0);
        var approvals = new ApprovalStore(new PushStore(NullLogger<PushStore>.Instance, Path.Combine(_dir, "events.json")),
            NullLogger<ApprovalStore>.Instance, _clock, store);

        using var abort = new CancellationTokenSource();
        var request = new Approval("id", "Claude Code", "s", "p", "/work/p", "tool", "detail", null, _clock.Now, _clock.Now + 60_000);
        var pending = approvals.AskAsync(request, abort.Token);
        // not skipped straight to the computer: the card is offered and waits, as a phone that merely dropped would
        Assert.Single(approvals.Snapshot());
        Assert.True(approvals.Decide("id", "allow"));
        Assert.Equal("allow", await pending);
    }

    [Fact]
    public async Task ANoLimitCardDoesNotOverflowTaskDelayAndStaysOfferedUntilAnswered()
    {
        // 2026-12-25 regression: Task.Delay's own timer caps at Int32.MaxValue ms (~24.8 days). A no-limit card's
        // ExpiresAt (ClaudeHook.ExpiresAt with timeoutSec=0, ten years out) used to throw ArgumentOutOfRangeException
        // inside AskAsync, which removed the card in its finally before anything ever saw it on the phone.
        Interlocked.Exchange(ref ApprovalStore.PhoneLastSeen, long.MaxValue);
        var approvals = new ApprovalStore(new PushStore(NullLogger<PushStore>.Instance, Path.Combine(_dir, "events.json")),
            NullLogger<ApprovalStore>.Instance, _clock);
        var request = new Approval("id", "Claude Code", "s", "p", "/work/p", "tool", "detail", null, _clock.Now,
            ClaudeHook.ExpiresAt(_clock.Now, 0));
        using var abort = new CancellationTokenSource();
        var pending = approvals.AskAsync(request, abort.Token);
        Assert.Single(approvals.Snapshot()); // still there well after a normal card's own wait would have ended
        Assert.True(approvals.Decide("id", "allow"));
        Assert.Equal("allow", await pending);
    }

    [Fact]
    public async Task APhoneThatNeverPairedIsStillSkippedAtOnce()
    {
        var store = new ConfigStore(_configPath); // Lan.EverPaired stays false: no MarkEverPaired call
        Interlocked.Exchange(ref ApprovalStore.PhoneLastSeen, 0);
        var approvals = new ApprovalStore(new PushStore(NullLogger<PushStore>.Instance, Path.Combine(_dir, "events.json")),
            NullLogger<ApprovalStore>.Instance, _clock, store);

        var request = new Approval("id", "Claude Code", "s", "p", "/work/p", "tool", "detail", null, _clock.Now, _clock.Now + 60_000);
        var result = await approvals.AskAsync(request, default);
        Assert.Null(result);
        Assert.Empty(approvals.Snapshot());
    }
}
