using System.Text;
using System.Text.Json;
using Microsoft.Extensions.Logging.Abstractions;
using PhoneBox.Agent;
using Xunit;

public sealed class PhoneFilesTests
{
    [Theory]
    [InlineData("{\"folders\":[{\"uri\":\"content://tree\",\"label\":\"Documents\",\"root\":\"/Documents\"}]}")]
    [InlineData("[{\"uri\":\"content://tree\",\"label\":\"Documents\",\"root\":\"/Documents\"}]")]
    public void FolderUploadAcceptsObjectAndArray(string json)
    {
        using var doc = JsonDocument.Parse(json);
        Assert.Equal("content://tree", Assert.Single(PhoneFilesApi.ParseFolders(doc.RootElement)!).Uri);
    }

    [Theory]
    [InlineData("123456789", 123456789L)]
    [InlineData("\"123456789\"", 123456789L)]
    public void ListingAcceptsNumericAndStringMtime(string value, long expected)
    {
        var item = JsonSerializer.Deserialize<PhoneFileItem>("{\"path\":\"content://tree/a\",\"name\":\"a\",\"size\":1,\"mtime\":" + value + ",\"kind\":\"text\"}", new JsonSerializerOptions(JsonSerializerDefaults.Web));
        Assert.Equal(expected, item!.Mtime);
    }

    [Theory]
    [InlineData("not-found", "not-found", "not_found")]
    [InlineData("not_found", "not-found", "not_found")]
    [InlineData("not-allowed", "not-allowed", "failed")]
    [InlineData("not_allowed", "not-allowed", "failed")]
    [InlineData("too-big", "too-big", "failed")]
    [InlineData("too_big", "too-big", "failed")]
    [InlineData("no-folders", "no-folders", "failed")]
    [InlineData("no_folders", "no-folders", "failed")]
    [InlineData("read-failed", "read-failed", "failed")]
    [InlineData("read_failed", "read-failed", "failed")]
    public void ListingAcceptsBothErrorSpellings(string error, string canonical, string reason)
    {
        Assert.Equal(canonical, PhoneFiles.NormalizePhoneError(error));
        Assert.Equal(reason, PhoneFiles.ErrorReason(error));
    }

    [Theory]
    [InlineData("1", true)]
    [InlineData("0", false)]
    [InlineData("true", true)]
    [InlineData("false", false)]
    public void ChunkAcceptsNumericAndBooleanLast(string value, bool expected)
    {
        Assert.True(PhoneFilesApi.TryParseLast(value, out var last));
        Assert.Equal(expected, last);
    }

    [Fact]
    public void SafUriIsWithinFolder()
    {
        Assert.True(PhoneFiles.WithinFolder("content://tree/document/a", [new PhoneFetchFolder { Uri = "content://tree", Root = "/Documents" }]));
    }

    [Theory]
    [InlineData("a..txt")]
    [InlineData("a/b.txt")]
    [InlineData("a\\b.txt")]
    public void UnsafeNamesAreRejected(string name) => Assert.False(PhoneFiles.IsSafeName(name));

    private sealed class Setup
    {
        public readonly string Root = Path.Combine(Path.GetTempPath(), "phone-files-test-" + Guid.NewGuid().ToString("N"));
        public readonly BridgeStream Bridge = new();
        public readonly ConfigStore Config;
        public readonly ApprovalStore Approvals;
        public readonly PhoneFiles Files;

        public Setup(long max = 100)
        {
            Directory.CreateDirectory(Root);
            Config = new ConfigStore(Path.Combine(Root, "config.json"));
            File.WriteAllText(Path.Combine(Root, "config.json"), JsonSerializer.Serialize(new
            {
                phoneFetch = new { enabled = true, folders = new[] { new { uri = "content://tree", label = "Documents", root = "/Documents" } },
                    saveDir = "received", maxFileBytes = max, timeoutSec = 2, approvalTimeoutSec = 1 }
            }));
            Approvals = new ApprovalStore(new PushStore(NullLogger<PushStore>.Instance, Path.Combine(Root, "push.json")),
                NullLogger<ApprovalStore>.Instance, Config);
            Files = new PhoneFiles(Config, Bridge, Approvals, NullLogger<PhoneFiles>.Instance, () => true, Root);
        }

        public string RequestId()
        {
            var request = Assert.Single(Bridge.Since(0, null));
            return JsonDocument.Parse(request.Text).RootElement.GetProperty("req").GetString()!;
        }
    }

    [Fact]
    public async Task OrderedChunksProduceTheOriginalFile()
    {
        var s = new Setup();
        var ask = s.Files.AskAsync("get", "", "/Documents/a.txt", "", 0, CancellationToken.None);
        var id = s.RequestId();
        Assert.True(await s.Files.ReceiveChunkAsync(id, 0, 5, "a.txt", false, new MemoryStream(Encoding.UTF8.GetBytes("he")), CancellationToken.None));
        Assert.True(await s.Files.ReceiveChunkAsync(id, 1, 5, "a.txt", true, new MemoryStream(Encoding.UTF8.GetBytes("llo")), CancellationToken.None));
        var result = await ask;
        Assert.True(result.Ok);
        Assert.Equal(5, result.Size);
        Assert.Equal("hello", File.ReadAllText(result.SavedPath));
    }

    [Fact]
    public async Task WrongIndexFails()
    {
        var s = new Setup();
        var ask = s.Files.AskAsync("get", "", "/Documents/a.txt", "", 0, CancellationToken.None);
        var id = s.RequestId();
        Assert.False(await s.Files.ReceiveChunkAsync(id, 1, 1, "a.txt", true, new MemoryStream([1]), CancellationToken.None));
        Assert.Equal("chunk_order", (await ask).Reason);
    }

    [Fact]
    public async Task OversizedTotalFailsBeforeWriting()
    {
        var s = new Setup(max: 1);
        var ask = s.Files.AskAsync("get", "", "/Documents/a.txt", "", 0, CancellationToken.None);
        var id = s.RequestId();
        Assert.False(await s.Files.ReceiveChunkAsync(id, 0, 2, "a.txt", true, new MemoryStream([1, 2]), CancellationToken.None));
        Assert.Equal("too_large", (await ask).Reason);
        Assert.False(Directory.Exists(Path.Combine(s.Root, "received")));
    }

    [Fact]
    public async Task OutsideFolderWithoutApprovalDoesNotPublish()
    {
        var s = new Setup();
        var result = await s.Files.AskAsync("get", "", "/Private/a.txt", "", 0, CancellationToken.None);
        Assert.Equal("user_denied", result.Reason);
        Assert.Empty(s.Bridge.Since(0, null));
    }

    [Fact]
    public async Task InsideFolderDoesNotCreateApproval()
    {
        var s = new Setup();
        using var stop = new CancellationTokenSource();
        var ask = s.Files.AskAsync("get", "", "/Documents/a.txt", "", 0, stop.Token);
        Assert.Empty(s.Approvals.Snapshot());
        Assert.Single(s.Bridge.Since(0, null));
        stop.Cancel();
        await ask;
    }

    [Fact]
    public void SkipEnvironmentRequiresSettingAndValue()
    {
        Assert.True(ClaudeHook.ShouldSkipPhoneApproval("WORKER", "yes"));
        Assert.False(ClaudeHook.ShouldSkipPhoneApproval("", "yes"));
        Assert.False(ClaudeHook.ShouldSkipPhoneApproval("WORKER", ""));
    }

    [Fact]
    public async Task SkipHeaderBypassesOnlyTheConfiguredHook()
    {
        var s = new Setup();
        var configPath = Path.Combine(s.Root, "config.json");
        var input = JsonDocument.Parse("{\"session_id\":\"phone-files-test\",\"cwd\":\"/tmp\",\"tool_name\":\"Read\",\"tool_input\":{\"file_path\":\"/tmp/a\"}}").RootElement;
        var sessions = new SessionMonitor(NullLogger<SessionMonitor>.Instance, s.Config);
        File.WriteAllText(configPath, "{\"claude\":{\"skipWhenEnv\":\"WORKER\",\"phoneApprovals\":true}}");
        Assert.Null(await ClaudeHook.HandleAsync(input, s.Config, s.Approvals, sessions, CancellationToken.None, "yes"));
        Assert.Empty(s.Approvals.Snapshot());

        File.WriteAllText(configPath, "{\"claude\":{\"skipWhenEnv\":\"\",\"phoneApprovals\":true}}");
        var ordinaryConfig = new ConfigStore(configPath);
        var previous = ApprovalStore.PhoneLastSeen;
        try
        {
            ApprovalStore.PhoneLastSeen = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            using var stop = new CancellationTokenSource();
            var pending = ClaudeHook.HandleAsync(input, ordinaryConfig, s.Approvals, sessions, stop.Token, "yes");
            Assert.Single(s.Approvals.Snapshot());
            stop.Cancel();
            await pending;
        }
        finally { ApprovalStore.PhoneLastSeen = previous; }
    }

    [Fact]
    public void EmptySkipSettingPreservesHookCommand()
    {
        Assert.Equal("curl -s --noproxy 127.0.0.1 --max-time 3600 -X POST http://127.0.0.1:8765/api/hooks/claude/permission -H \"Content-Type: application/json\" --data-binary \"@-\"",
            ClaudeHook.HookCommand(8765, ClaudeHook.Endpoint, false, ""));
    }
}
