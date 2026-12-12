using System.Collections.Concurrent;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;

namespace PhoneBox.Agent;

internal sealed record PhoneFileItem(string Path, string Name, long Size,
    [property: JsonNumberHandling(JsonNumberHandling.AllowReadingFromString)] long Mtime, string Kind);
internal sealed record PhoneFileResult(bool Ok, string Reason = "", string Message = "", IReadOnlyList<PhoneFileItem>? Items = null,
    string SavedPath = "", string Name = "", long Size = 0, string Mime = "", string Text = "");

/// <summary>Correlates local requests with authenticated phone uploads and keeps partial files isolated by request id.</summary>
internal sealed class PhoneFiles
{
    internal const int ChunkBytes = 1024 * 1024;
    private static readonly Regex SafeName = new(@"^[\p{L}\p{N}_ .()-]+\z", RegexOptions.CultureInvariant);
    private readonly ConfigStore _config;
    private readonly BridgeStream _bridge;
    private readonly ApprovalStore _approvals;
    private readonly ILogger<PhoneFiles> _log;
    private readonly Func<bool> _connected;
    private readonly string _configDirectory;
    private readonly ConcurrentDictionary<string, Pending> _pending = new();
    private static readonly HttpClient ForwardClient = new();

    private sealed class Pending(string op, string directory)
    {
        public readonly object Gate = new();
        public readonly SemaphoreSlim Upload = new(1, 1);
        public readonly TaskCompletionSource<PhoneFileResult> Done = new(TaskCreationOptions.RunContinuationsAsynchronously);
        public string Op = op;
        public string Directory = directory;
        public string Name = "";
        public string Mime = "";
        public long Total = -1;
        public long Received;
        public int Next;
        public FileStream? Stream;
        public string PartPath = "";
    }

    internal PhoneFiles(ConfigStore config, BridgeStream bridge, ApprovalStore approvals, ILogger<PhoneFiles> log, Func<bool> connected, string configDirectory)
    { _config = config; _bridge = bridge; _approvals = approvals; _log = log; _connected = connected; _configDirectory = configDirectory; }

    internal static bool IsSafeName(string? name) => !string.IsNullOrWhiteSpace(name) && SafeName.IsMatch(name) &&
        !name.Contains("..", StringComparison.Ordinal) && name != "." && !name.EndsWith(' ') && !name.EndsWith('.');
    internal static bool WithinFolder(string path, IEnumerable<PhoneFetchFolder> folders) =>
        !path.Contains("..", StringComparison.Ordinal) && !path.Contains('\\') &&
        folders.Any(f => Prefix(path, f.Uri) || Prefix(path, f.Root));

    private static bool Prefix(string path, string? prefix) =>
        !string.IsNullOrWhiteSpace(prefix) && path.StartsWith(prefix, StringComparison.Ordinal);

    private static PhoneFileResult Fail(string reason, string message) => new(false, reason, message);

    internal const string NoFoldersMessage = "No phone folders have been selected. Ask the owner to tap Add folder in the PhoneBox app.";

    /// <summary>The path to report to Claude for a saved file, substituting <see cref="PhoneFetchConfig.ReportedBaseDir"/>
    /// for the agent's own save folder when set (for example, a container path vs. the host path Claude runs under);
    /// the actual file on disk is unaffected.</summary>
    public string ReportSavedPath(string savedPath)
    {
        var c = _config.Get().PhoneFetch;
        if (string.IsNullOrWhiteSpace(c.ReportedBaseDir)) return savedPath;
        var actualBase = Destination(c.SaveDir);
        return savedPath.StartsWith(actualBase, StringComparison.Ordinal)
            ? c.ReportedBaseDir.TrimEnd('/', '\\') + savedPath[actualBase.Length..]
            : savedPath;
    }

    public async Task<PhoneFileResult> AskAsync(string op, string folder, string path, string kind, int count, CancellationToken aborted)
    {
        var c = _config.Get().PhoneFetch;
        var inside = WithinFolder(path, c.Folders);
        var approval = "not needed";
        var started = DateTimeOffset.UtcNow;
        PhoneFileResult result = Fail("failed", "The phone file request failed.");
        string? req = null;
        try
        {
            // "disabled" covers both switches: this computer's own (c.Enabled) and the phone's own, the latter
            // reported by the phone's state push (PhoneFilesApi) instead of guessed from a 90-second silence.
            if (!c.Enabled) return result = Fail("disabled", "Phone file access is turned off.");
            if (!c.PhoneEnabled) return result = Fail("disabled", "Phone file access is turned off.");
            if (!_connected()) return result = Fail("unreachable", "The phone is not connected.");
            if (op != "get" && c.Folders.Count == 0) return result = Fail("no_folders", NoFoldersMessage);
            if (op == "list" && string.IsNullOrEmpty(folder))
                return result = new PhoneFileResult(true, Items: c.Folders.Select(f => new PhoneFileItem(f.Uri, f.Label, 0, 0, "folder")).ToList());
            if (op == "list" && !c.Folders.Any(f => f.Uri == folder))
                return result = Fail("no_folders", "The selected phone folder is not allowed.");
            if (op == "recent")
            {
                count = Math.Clamp(count, 1, Math.Max(1, c.RecentMax));
            }
            if (op == "get" && string.IsNullOrWhiteSpace(path)) return result = Fail("not-found", "The file was not found on the phone.");
            if (op == "get" && !inside)
            {
                // The phone, not a human at the PC, decides whether this is even possible: its last reported state
                // (pushed on every folder, switch or permission change) says so before anyone is asked to approve.
                if (!c.PhoneOutsideAllowed)
                    return result = Fail("outside-disabled", "The phone has turned off access to files outside the selected folders.");
                if (!c.PhoneOutsideHasPermission)
                    return result = Fail("outside-no-permission", "The phone has not granted access to all files.");
                approval = "waiting";
                var now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                var a = new Approval(ApprovalStore.NewId(), "Phone files", "", "Phone", "", "Get phone file", path,
                    "Send this phone file to the computer?", now, now + Math.Max(1, c.ApprovalTimeoutSec) * 1000L, "file");
                using var approvalCts = CancellationTokenSource.CreateLinkedTokenSource(aborted);
                approvalCts.CancelAfter(TimeSpan.FromSeconds(Math.Max(1, c.ApprovalTimeoutSec)));
                var answer = await _approvals.AskAsync(a, approvalCts.Token);
                if (answer == "allow") approval = "allowed";
                else if (answer is null) { approval = "timeout"; return result = Fail("timeout", "The phone did not answer in time."); }
                else { approval = "denied"; return result = Fail("denied", "The phone file request was not approved."); }
            }
            req = Guid.NewGuid().ToString("N")[..12];
            var directory = Destination(c.SaveDir);
            var pending = new Pending(op, directory);
            if (!_pending.TryAdd(req, pending)) return result = Fail("failed", "Could not start the phone request.");
            _bridge.Publish("phone-files", JsonSerializer.Serialize(new { req, op, folder, path, kind, count, chunk = ChunkBytes, maxBytes = c.MaxFileBytes }), null);
            using var timeout = CancellationTokenSource.CreateLinkedTokenSource(aborted);
            timeout.CancelAfter(TimeSpan.FromSeconds(Math.Max(1, c.TimeoutSec)));
            try { result = await pending.Done.Task.WaitAsync(timeout.Token); }
            catch (OperationCanceledException) { result = Fail("timeout", "The phone did not answer in time."); }
            if (result.Ok && op == "get" && !string.IsNullOrWhiteSpace(c.ForwardUrl))
                await ForwardAsync(result.SavedPath, result.Name, c);
            return result;
        }
        catch (Exception ex)
        {
            result = Fail("failed", "The phone file request failed.");
            _log.LogWarning(ex, "Phone file request failed");
            return result;
        }
        finally
        {
            long bytes = 0;
            if (req is not null && _pending.TryRemove(req, out var p))
            {
                lock (p.Gate) { bytes = p.Received; p.Stream?.Dispose(); }
            }
            _log.LogInformation("Phone files at {Started}: op {Op}, path {Path}, inside {Inside}, approval {Approval}, bytes {Bytes}, result {Result}",
                started, op, path, inside, approval, bytes, result.Ok ? "success" : result.Reason);
        }
    }

    private string Destination(string saveDir)
    {
        if (string.IsNullOrWhiteSpace(saveDir) || Path.IsPathRooted(saveDir) || saveDir.Contains("..", StringComparison.Ordinal) ||
            saveDir.Contains('\\')) throw new InvalidDataException("Unsafe save directory");
        return Path.Combine(_configDirectory, saveDir);
    }

    public bool ReceiveListing(string req, JsonElement body)
    {
        if (!_pending.TryGetValue(req, out var p)) return false;
        lock (p.Gate)
        {
            if (p.Done.Task.IsCompleted) return false;
            if (body.TryGetProperty("error", out var error) && error.ValueKind == JsonValueKind.String)
            {
                var (reason, message) = ErrorReason(p.Op, error.GetString());
                p.Done.TrySetResult(Fail(reason, message));
                return true;
            }
            if (p.Op == "get")
            {
                if (body.TryGetProperty("mime", out var mime) && mime.ValueKind == JsonValueKind.String) p.Mime = mime.GetString() ?? "";
                return true;
            }
            if (!body.TryGetProperty("items", out var items) || items.ValueKind != JsonValueKind.Array) return false;
            try
            {
                var list = JsonSerializer.Deserialize<List<PhoneFileItem>>(items.GetRawText(), new JsonSerializerOptions(JsonSerializerDefaults.Web));
                p.Done.TrySetResult(new PhoneFileResult(true, Items: list ?? []));
                return true;
            }
            catch (JsonException) { return false; }
        }
    }

    internal static string? NormalizePhoneError(string? error) => error switch
    {
        "not-found" or "not_found" => "not-found",
        "not-allowed" or "not_allowed" => "not-allowed",
        "too-big" or "too_big" => "too-big",
        "no-folders" or "no_folders" => "no-folders",
        "read-failed" or "read_failed" => "read-failed",
        "outside-disabled" => "outside-disabled",
        "outside-no-permission" => "outside-no-permission",
        _ => null
    };

    /// <summary>Maps a wire error from the phone to the PC-facing reason and message; <paramref name="op"/>
    /// distinguishes "not-allowed" meaning a get request landed outside every selected folder (an
    /// <c>outside-folder</c> fallback, since the phone normally answers those with the two reasons above instead)
    /// from the same wire error on a list/recent request, which just names an unregistered folder.</summary>
    internal static (string Reason, string Message) ErrorReason(string op, string? error) => NormalizePhoneError(error) switch
    {
        "not-found" => ("not-found", "The file was not found on the phone."),
        "too-big" => ("too-big", "The file is too large."),
        "outside-disabled" => ("outside-disabled", "The phone has turned off access to files outside the selected folders."),
        "outside-no-permission" => ("outside-no-permission", "The phone has not granted access to all files."),
        "no-folders" => ("no_folders", NoFoldersMessage),
        "not-allowed" => op == "get"
            ? ("outside-folder", "The requested file is outside the selected folders.")
            : ("no_folders", "The selected phone folder is not allowed."),
        "read-failed" => ("read_failed", "The phone could not read the file."),
        _ => ("failed", "The phone could not list files."),
    };

    public async Task<bool> ReceiveChunkAsync(string req, int index, long total, string name, bool last, Stream body, CancellationToken ct)
    {
        if (!_pending.TryGetValue(req, out var p) || p.Op != "get") return false;
        await p.Upload.WaitAsync(ct);
        try { return await ReceiveChunkSerialAsync(p, req, index, total, name, last, body, ct); }
        finally { p.Upload.Release(); }
    }

    private async Task<bool> ReceiveChunkSerialAsync(Pending p, string req, int index, long total, string name, bool last, Stream body, CancellationToken ct)
    {
        var max = _config.Get().PhoneFetch.MaxFileBytes;
        lock (p.Gate)
        {
            if (p.Done.Task.IsCompleted) return false;
            if (!IsSafeName(name)) { p.Done.TrySetResult(Fail("unsafe_name", "The phone sent an unsafe file name.")); return false; }
            if (total > max || total < 0) { p.Done.TrySetResult(Fail("too-big", "The file is too large.")); return false; }
            if (index != p.Next || (p.Total >= 0 && (p.Total != total || p.Name != name)))
            { p.Done.TrySetResult(Fail("chunk_order", "The phone sent file chunks out of order.")); return false; }
            p.Total = total; p.Name = name;
            if (p.Stream is null)
            {
                Directory.CreateDirectory(p.Directory);
                p.PartPath = Path.Combine(p.Directory, req + ".part");
                p.Stream = new FileStream(p.PartPath, FileMode.CreateNew, FileAccess.Write, FileShare.None);
            }
        }
        var buffer = new byte[ChunkBytes + 1];
        int n;
        try
        {
            using var ms = new MemoryStream();
            while ((n = await body.ReadAsync(buffer, ct)) > 0)
            {
                ms.Write(buffer, 0, n);
                if (ms.Length > ChunkBytes) { p.Done.TrySetResult(Fail("too-big", "The file chunk is too large.")); return false; }
            }
            lock (p.Gate)
            {
                if (p.Done.Task.IsCompleted || p.Received + ms.Length > max || p.Received + ms.Length > total)
                { p.Done.TrySetResult(Fail("too-big", "The file is too large.")); return false; }
                ms.Position = 0;
                ms.CopyTo(p.Stream!);
                p.Received += ms.Length;
                p.Next++;
                if (last)
                {
                    p.Stream!.Dispose(); p.Stream = null;
                    if (p.Received != total) { p.Done.TrySetResult(Fail("size_mismatch", "The file size did not match.")); return false; }
                    var final = UniquePath(p.Directory, p.Name);
                    File.Move(p.PartPath, final);
                    var text = p.Mime.StartsWith("text/", StringComparison.OrdinalIgnoreCase) && total <= 1024 * 1024
                        ? File.ReadAllText(final, Encoding.UTF8) : "";
                    p.Done.TrySetResult(new PhoneFileResult(true, SavedPath: final, Name: p.Name, Size: total, Mime: p.Mime, Text: text));
                }
                return true;
            }
        }
        catch (Exception ex)
        {
            _log.LogWarning(ex, "Phone file chunk failed for {Req}", req);
            p.Done.TrySetResult(Fail("failed", "The file could not be saved."));
            return false;
        }
    }

    private static string UniquePath(string dir, string name)
    {
        var candidate = Path.Combine(dir, name);
        if (!File.Exists(candidate)) return candidate;
        var stem = Path.GetFileNameWithoutExtension(name);
        var ext = Path.GetExtension(name);
        for (var i = 2; ; i++)
        {
            candidate = Path.Combine(dir, stem + "-" + i + ext);
            if (!File.Exists(candidate)) return candidate;
        }
    }

    private async Task ForwardAsync(string path, string name, PhoneFetchConfig c)
    {
        try
        {
            using var form = new MultipartFormDataContent();
            using var file = File.OpenRead(path);
            form.Add(new StreamContent(file), "file", name);
            using var request = new HttpRequestMessage(HttpMethod.Post, c.ForwardUrl) { Content = form };
            request.Headers.TryAddWithoutValidation("X-Inbox-Token", c.ForwardToken);
            using var response = await ForwardClient.SendAsync(request);
            response.EnsureSuccessStatusCode();
        }
        catch (Exception ex) { _log.LogWarning(ex, "Phone file forwarding failed"); }
    }
}
