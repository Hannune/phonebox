using System.Text.Json;

namespace PhoneBox.Agent;

/// <summary>One "chat.say" message kept for backfill (see <see cref="ChatSayStore"/>), mirroring
/// <see cref="VoiceChatSayItem"/> for the chat/task-button path. Kind is "chat" (a reply to POST /api/chat) or
/// "task" (a task button's run finished); TaskKey ("task:&lt;id&gt;") is set only for the latter. Workspace is the
/// folder the typed-chat widget had picked when it sent the message that led to this answer (null for Gemma,
/// which has no workspace) — the widget uses it to file a late answer into the right folder's own conversation
/// even if the phone has since switched to a different folder.</summary>
public sealed record ChatSayItem(long Seq, string? TaskKey, string Kind, string Say, bool Ok, long AtMs, string? Workspace = null);

/// <summary>
/// Keeps the most recent chat/task-button replies (POST /api/chat/say) for GET /api/chat/say/recent, the same
/// backfill shape as <see cref="VoiceChatSayStore"/> (see its own doc comment) but for the chat/task-button path,
/// kept separately so neither path's history mixes into the other's.
/// </summary>
public sealed class ChatSayStore
{
    private const int MaxItems = 200;
    private static readonly TimeSpan MaxAge = TimeSpan.FromHours(24);

    private readonly string _dataPath;
    private readonly ILogger<ChatSayStore> _log;
    private readonly Lock _lock = new();
    private readonly LinkedList<ChatSayItem> _items = new();
    private long _seq;

    private sealed record Saved(long Seq, List<ChatSayItem> Items);

    /// <param name="dataPath">Where items are kept (tests pass a temporary file); default: chat-say.json next to config.json.</param>
    /// <param name="configDir">The real config folder (from --config), so a reply's seq survives an agent restart
    /// under a non-default profile too — without this, the seq counter silently resets to 1 on every restart there,
    /// colliding with a number the phone already marked delivered and dropping that answer for good (2026-12-25).</param>
    public ChatSayStore(ILogger<ChatSayStore> log, string? dataPath = null, string? configDir = null)
    {
        _log = log;
        _dataPath = Path.GetFullPath(dataPath ?? Path.Combine(string.IsNullOrEmpty(configDir) ? AppPaths.ConfigDir : configDir, "chat-say.json"));
        try
        {
            if (File.Exists(_dataPath))
            {
                var saved = JsonSerializer.Deserialize<Saved>(File.ReadAllText(_dataPath));
                if (saved is not null)
                {
                    foreach (var item in saved.Items) _items.AddLast(item);
                    _seq = Math.Max(saved.Seq, _items.Count == 0 ? 0 : _items.Max(i => i.Seq));
                    Trim();
                }
            }
        }
        catch (Exception ex) { log.LogWarning("could not read {Path}: {Msg}", _dataPath, ex.Message); }
    }

    public ChatSayItem Add(string? taskKey, string kind, string say, bool ok, string? workspace = null)
    {
        lock (_lock)
        {
            var item = new ChatSayItem(++_seq, taskKey, kind, say, ok, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), workspace);
            _items.AddLast(item);
            Trim();
            Save();
            return item;
        }
    }

    public IReadOnlyList<ChatSayItem> RecentSince(long since)
    {
        lock (_lock)
        {
            Trim();
            if (since > _seq) since = 0;
            return _items.Where(i => i.Seq > since).ToList();
        }
    }

    private void Trim()
    {
        var cutoff = DateTimeOffset.UtcNow - MaxAge;
        while (_items.Count > 0 && (_items.Count > MaxItems || DateTimeOffset.FromUnixTimeMilliseconds(_items.First!.Value.AtMs) < cutoff))
            _items.RemoveFirst();
    }

    private void Save()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_dataPath)!);
            var tmp = _dataPath + ".tmp";
            AppPaths.WriteAllTextPrivate(tmp, JsonSerializer.Serialize(new Saved(_seq, _items.ToList())));
            File.Move(tmp, _dataPath, overwrite: true);
        }
        catch (Exception ex) { _log.LogWarning("could not save {Path}: {Msg}", _dataPath, ex.Message); }
    }
}
