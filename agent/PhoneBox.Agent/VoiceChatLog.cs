using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace PhoneBox.Agent;

/// <summary>
/// Append-only JSONL record of voice chat exchanges, split into a server file (one line per POST /api/voicechat,
/// written by this process) and a phone file (lines the phone itself recorded, uploaded through its own endpoint).
/// Off unless <c>PHONEBOX_VOICECHAT_LOG_DIR</c> names a directory: both files hold full conversation text, so a
/// public install must opt in (see PRIVACY.md).
/// </summary>
internal static class VoiceChatLog
{
    private static readonly object WriteLock = new();

    /// <summary>Keeps Korean (and other non-ASCII) text literal instead of <c>\uXXXX</c>-escaped, so the file reads
    /// like plain conversation text; still escapes the handful of characters HTML could misuse (safe for JSONL since
    /// nothing here is ever rendered as HTML).</summary>
    private static readonly JsonSerializerOptions SerializeOptions = new()
    {
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping,
    };

    /// <summary>No BOM: a BOM at the start of every append would be invalid JSON on the first line and is not how
    /// JSONL files are normally read.</summary>
    private static readonly UTF8Encoding Utf8NoBom = new(encoderShouldEmitUTF8Identifier: false);

    internal static string? Dir { get; } =
        Environment.GetEnvironmentVariable("PHONEBOX_VOICECHAT_LOG_DIR") is { Length: > 0 } d ? d : null;

    internal static bool Enabled => Dir is not null;

    /// <summary>Korea has no daylight saving, so a fixed +9 h offset is used instead of the host's tzdata (which a
    /// minimal container may not have).</summary>
    internal static DateTimeOffset NowKst() => DateTimeOffset.UtcNow.ToOffset(TimeSpan.FromHours(9));

    /// <summary>Writes one line to <c>server-&lt;Korea date&gt;.jsonl</c>. No-op when logging is off.</summary>
    internal static void AppendServerLine(object line)
    {
        if (Dir is not { } dir) return;
        AppendLine(Path.Combine(dir, $"server-{NowKst():yyyy-MM-dd}.jsonl"), JsonSerializer.Serialize(line, SerializeOptions));
    }

    /// <summary>Appends each of the phone's own JSON objects, one per line, to <c>phone-&lt;Korea date&gt;.jsonl</c>.
    /// Re-serialized (not the phone's raw text) so Korean text reads literally no matter how the phone escaped it.
    /// Elements that are not JSON objects are skipped. No-op when logging is off.</summary>
    internal static void AppendPhoneLines(IEnumerable<JsonElement> lines)
    {
        if (Dir is not { } dir) return;
        var path = Path.Combine(dir, $"phone-{NowKst():yyyy-MM-dd}.jsonl");
        foreach (var line in lines)
        {
            if (line.ValueKind != JsonValueKind.Object) continue;
            AppendLine(path, JsonSerializer.Serialize(line, SerializeOptions));
        }
    }

    private static void AppendLine(string path, string json)
    {
        lock (WriteLock)
        {
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            File.AppendAllText(path, json + "\n", Utf8NoBom);
        }
    }
}
