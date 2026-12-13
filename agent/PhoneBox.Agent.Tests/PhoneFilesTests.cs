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
    [InlineData("not-found", "not-found")]
    [InlineData("not_found", "not-found")]
    [InlineData("too-big", "too-big")]
    [InlineData("too_big", "too-big")]
    [InlineData("no-folders", "no-folders")]
    [InlineData("no_folders", "no-folders")]
    [InlineData("read-failed", "read-failed")]
    [InlineData("read_failed", "read-failed")]
    [InlineData("outside-disabled", "outside-disabled")]
    [InlineData("outside-no-permission", "outside-no-permission")]
    public void ListingAcceptsBothErrorSpellings(string error, string canonical) =>
        Assert.Equal(canonical, PhoneFiles.NormalizePhoneError(error));

    [Theory]
    [InlineData("list", "not-found", "not-found", "The file was not found on the phone.")]
    [InlineData("get", "not_found", "not-found", "The file was not found on the phone.")]
    [InlineData("get", "too-big", "too-big", "The file is too large.")]
    [InlineData("get", "too_big", "too-big", "The file is too large.")]
    [InlineData("list", "no-folders", "no_folders", "No phone folders have been selected. Ask the owner to tap Add folder in the PhoneBox app.")]
    [InlineData("list", "not-allowed", "no_folders", "The selected phone folder is not allowed.")]
    [InlineData("get", "not-allowed", "outside-folder", "The requested file is outside the selected folders.")]
    [InlineData("get", "outside-disabled", "outside-disabled", "The phone has turned off access to files outside the selected folders.")]
    [InlineData("get", "outside-no-permission", "outside-no-permission", "The phone has not granted access to all files.")]
    [InlineData("get", "read-failed", "read_failed", "The phone could not read the file.")]
    [InlineData("get", "something-unknown", "failed", "The phone could not list files.")]
    public void ErrorReasonMapsWireErrorsToDistinctReasonsAndMessages(string op, string error, string reason, string message)
    {
        var (r, m) = PhoneFiles.ErrorReason(op, error);
        Assert.Equal(reason, r);
        Assert.Equal(message, m);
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

    [Fact]
    public async Task ListingWithoutFoldersFailsInsteadOfReturningAnEmptyList()
    {
        var s = new Setup(noFolders: true);
        var result = await s.Files.AskAsync("list", "", "", "", 0, CancellationToken.None);
        Assert.False(result.Ok);
        Assert.Equal("no_folders", result.Reason);
        Assert.Equal(PhoneFiles.NoFoldersMessage, result.Message);
    }

    [Fact]
    public async Task RecentWithoutFoldersFails()
    {
        var s = new Setup(noFolders: true);
        var result = await s.Files.AskAsync("recent", "", "", "", 0, CancellationToken.None);
        Assert.False(result.Ok);
        Assert.Equal("no_folders", result.Reason);
    }

    [Fact]
    public void ReportSavedPathKeepsTheRealPathWhenNotConfigured()
    {
        var s = new Setup();
        var real = Path.Combine(s.Root, "received", "a.txt");
        Assert.Equal(real, s.Files.ReportSavedPath(real));
    }

    [Fact]
    public void ReportSavedPathSubstitutesTheConfiguredBaseDir()
    {
        var s = new Setup(reportedBaseDir: "/home/user/phone-files");
        var real = Path.Combine(s.Root, "received", "a.txt");
        Assert.Equal("/home/user/phone-files" + real[(s.Root.Length + "/received".Length)..], s.Files.ReportSavedPath(real));
    }

    private sealed class Setup
    {
        public readonly string Root = Path.Combine(Path.GetTempPath(), "phone-files-test-" + Guid.NewGuid().ToString("N"));
        public readonly BridgeStream Bridge = new();
        public readonly ConfigStore Config;
        public readonly ApprovalStore Approvals;
        public readonly PhoneFiles Files;

        public Setup(long max = 100, bool phoneEnabled = true, bool outsideAllowed = false, bool outsideHasPermission = false,
            bool noFolders = false, string reportedBaseDir = "")
        {
            Directory.CreateDirectory(Root);
            Config = new ConfigStore(Path.Combine(Root, "config.json"));
            File.WriteAllText(Path.Combine(Root, "config.json"), JsonSerializer.Serialize(new
            {
                phoneFetch = new
                {
                    enabled = true,
                    folders = noFolders ? Array.Empty<object>() : new object[] { new { uri = "content://tree", label = "Documents", root = "/Documents" } },
                    saveDir = "received", maxFileBytes = max, timeoutSec = 2, approvalTimeoutSec = 1,
                    phoneEnabled, phoneOutsideAllowed = outsideAllowed, phoneOutsideHasPermission = outsideHasPermission,
                    reportedBaseDir
                }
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
        Assert.Equal("too-big", (await ask).Reason);
        Assert.False(Directory.Exists(Path.Combine(s.Root, "received")));
    }

    [Fact]
    public async Task OutsideFolderIsRefusedInstantlyWhenThePhonesOutsideSwitchIsOff()
    {
        var s = new Setup(); // outsideAllowed defaults to false, matching the phone's own default
        var result = await s.Files.AskAsync("get", "", "/Private/a.txt", "", 0, CancellationToken.None);
        Assert.Equal("outside-disabled", result.Reason);
        Assert.Equal("The phone has turned off access to files outside the selected folders.", result.Message);
        Assert.Empty(s.Bridge.Since(0, null));
        Assert.Empty(s.Approvals.Snapshot());
    }

    [Fact]
    public async Task OutsideFolderIsRefusedInstantlyWithoutTheAllFilesPermission()
    {
        var s = new Setup(outsideAllowed: true, outsideHasPermission: false);
        var result = await s.Files.AskAsync("get", "", "/Private/a.txt", "", 0, CancellationToken.None);
        Assert.Equal("outside-no-permission", result.Reason);
        Assert.Equal("The phone has not granted access to all files.", result.Message);
        Assert.Empty(s.Bridge.Since(0, null));
        Assert.Empty(s.Approvals.Snapshot());
    }

    [Fact]
    public async Task OutsideFolderAsksForApprovalOnlyWhenThePhoneAllowsIt()
    {
        var s = new Setup(outsideAllowed: true, outsideHasPermission: true);
        var previous = ApprovalStore.PhoneLastSeen;
        try
        {
            ApprovalStore.PhoneLastSeen = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            var ask = s.Files.AskAsync("get", "", "/Private/a.txt", "", 0, CancellationToken.None);
            var approval = Assert.Single(s.Approvals.Snapshot());
            Assert.True(s.Approvals.Decide(approval.Id, "allow"));
            // Decide only resolves the pending task; AskAsync's continuation (the publish below) runs on its own
            // schedule, so the test waits for it instead of asserting the instant Decide() returns.
            for (var i = 0; i < 200 && s.Bridge.Since(0, null).Count == 0; i++) await Task.Delay(10);
            Assert.Single(s.Bridge.Since(0, null)); // only published to the phone after the human approved it
            var id = s.RequestId();
            Assert.True(await s.Files.ReceiveChunkAsync(id, 0, 1, "a.txt", true, new MemoryStream([1]), CancellationToken.None));
            Assert.True((await ask).Ok);
        }
        finally { ApprovalStore.PhoneLastSeen = previous; }
    }

    [Fact]
    public async Task OutsideFolderApprovalDeniedDiffersFromTimeout()
    {
        var s = new Setup(outsideAllowed: true, outsideHasPermission: true);
        var previous = ApprovalStore.PhoneLastSeen;
        try
        {
            ApprovalStore.PhoneLastSeen = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            var ask = s.Files.AskAsync("get", "", "/Private/a.txt", "", 0, CancellationToken.None);
            var approval = Assert.Single(s.Approvals.Snapshot());
            Assert.True(s.Approvals.Decide(approval.Id, "deny"));
            var result = await ask;
            Assert.Equal("denied", result.Reason);
            Assert.Equal("The phone file request was not approved.", result.Message);
        }
        finally { ApprovalStore.PhoneLastSeen = previous; }
    }

    [Fact]
    public async Task OutsideFolderApprovalTimeoutIsNotDenied()
    {
        var s = new Setup(outsideAllowed: true, outsideHasPermission: true); // approvalTimeoutSec: 1 in Setup's config
        var result = await s.Files.AskAsync("get", "", "/Private/a.txt", "", 0, CancellationToken.None);
        Assert.Equal("timeout", result.Reason);
        Assert.Equal("The phone did not answer in time.", result.Message);
        Assert.NotEqual("The phone file request was not approved.", result.Message); // denied and timeout must read differently
    }

    [Fact]
    public async Task PhoneSideDisabledIsRefusedInstantlyWithoutWaiting()
    {
        var s = new Setup(phoneEnabled: false);
        var result = await s.Files.AskAsync("get", "", "/Documents/a.txt", "", 0, CancellationToken.None);
        Assert.Equal("disabled", result.Reason);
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
