using System.Text.Json;

namespace PhoneBox.Agent;

/// <param name="At">When the request ended, epoch ms.</param>
/// <param name="Outcome">"allow" | "deny" | "timeout" (ran out of time, left to the computer) | "disconnected" (the
/// phone was not around, left to the computer at once) | "withdrawn" (the computer answered first).</param>
public sealed record ApprovalHistoryEntry(string Id, long At, string Source, string Project, string Tool, string? Description, string Detail, string Outcome);

/// <summary>
/// The last <see cref="MaxEntries"/> finished approval requests (allowed, denied, left to the computer, or answered
/// there first), so a missed phone notification can still be looked up afterwards. Kept in a file next to
/// config.json, owner-only (0600): the detail can hold a command or a file path that is not meant for the agent's
/// own log (which people sometimes paste into a bug report). Reading it over the API needs the same pairing the
/// settings screen does; this class itself does no authorization.
/// </summary>
public sealed class ApprovalHistoryStore
{
    private const int MaxEntries = 200;
    private readonly string _path;
    private readonly Lock _lock = new();
    private readonly List<ApprovalHistoryEntry> _items = new();

    /// <param name="path">Where entries are kept (tests pass a temporary file); default: approval-history.json next to config.json.</param>
    public ApprovalHistoryStore(ILogger<ApprovalHistoryStore>? log = null, string? path = null)
    {
        _path = Path.GetFullPath(path ?? Path.Combine(AppPaths.ConfigDir, "approval-history.json"));
        try
        {
            if (File.Exists(_path))
            {
                using var doc = JsonDocument.Parse(File.ReadAllText(_path));
                if (doc.RootElement.ValueKind == JsonValueKind.Array)
                    // one record at a time: a damaged one must not take the rest of the list with it
                    foreach (var e in doc.RootElement.EnumerateArray())
                    {
                        try
                        {
                            var v = e.Deserialize<ApprovalHistoryEntry>();
                            if (v is not null) _items.Add(v);
                        }
                        catch (JsonException) { }
                    }
            }
        }
        catch (Exception ex) { log?.LogWarning("could not read {Path}, starting with an empty approval history: {Msg}", _path, ex.Message); }
    }

    /// <summary>Newest first.</summary>
    public IReadOnlyList<ApprovalHistoryEntry> Snapshot()
    {
        lock (_lock) return _items.ToList();
    }

    public void Add(ApprovalHistoryEntry entry)
    {
        lock (_lock)
        {
            _items.Insert(0, entry);
            if (_items.Count > MaxEntries) _items.RemoveRange(MaxEntries, _items.Count - MaxEntries);
            try
            {
                Directory.CreateDirectory(Path.GetDirectoryName(_path)!);
                var tmp = _path + ".tmp";
                AppPaths.WriteAllTextPrivate(tmp, JsonSerializer.Serialize(_items));
                File.Move(tmp, _path, overwrite: true);
            }
            catch { /* a request already got its answer; losing the history entry does not undo that */ }
        }
    }
}
