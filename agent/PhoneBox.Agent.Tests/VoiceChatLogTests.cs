using System.Text;
using System.Text.Json;
using PhoneBox.Agent;
using Xunit;

/// <summary>The appended JSONL file must be plain readable text: no BOM, no \uXXXX escapes for non-ASCII text.
/// <see cref="VoiceChatLog.Dir"/> is a static readonly field read from an env var once per process, so both
/// scenarios below share the one directory it picks up on first touch rather than each setting their own.</summary>
public sealed class VoiceChatLogTests : IDisposable
{
    private static readonly string Dir = Path.Combine(Path.GetTempPath(), "phonebox-voicechatlog-" + Guid.NewGuid().ToString("N"));

    static VoiceChatLogTests()
    {
        Environment.SetEnvironmentVariable("PHONEBOX_VOICECHAT_LOG_DIR", Dir);
    }

    [Fact]
    public void ServerAndPhoneLinesHaveNoBomAndNonAsciiTextLiteral()
    {
        Assert.True(VoiceChatLog.Enabled, "PHONEBOX_VOICECHAT_LOG_DIR must have been picked up at class load");

        VoiceChatLog.AppendServerLine(new { text = "what's the weather like, señor?", reply = "no sé" });
        var serverPath = Path.Combine(Dir, $"server-{VoiceChatLog.NowKst():yyyy-MM-dd}.jsonl");
        var serverBytes = File.ReadAllBytes(serverPath);
        Assert.Equal((byte)'{', serverBytes[0]);
        var serverText = File.ReadAllText(serverPath, Encoding.UTF8);
        Assert.Contains("señor", serverText);
        Assert.DoesNotContain("\\u", serverText);

        using var doc = JsonDocument.Parse("""{"question":"what's the weather like, señor?"}""");
        VoiceChatLog.AppendPhoneLines(new[] { doc.RootElement });
        var phonePath = Path.Combine(Dir, $"phone-{VoiceChatLog.NowKst():yyyy-MM-dd}.jsonl");
        var phoneBytes = File.ReadAllBytes(phonePath);
        Assert.Equal((byte)'{', phoneBytes[0]);
        var phoneText = File.ReadAllText(phonePath, Encoding.UTF8);
        Assert.Contains("señor", phoneText);
        Assert.DoesNotContain("\\u", phoneText);
    }

    public void Dispose()
    {
        try { Directory.Delete(Dir, recursive: true); } catch (IOException) { }
    }
}
