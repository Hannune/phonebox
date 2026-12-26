using System.Text.Json;

namespace PhoneBox.Agent;

/// <summary>One "voicechat.say" message kept for backfill (see <see cref="VoiceChatSayStore"/>).</summary>
public sealed record VoiceChatSayItem(long Seq, string? TaskId, string Kind, string Say, string Raw, string Ts, long AtMs);

/// <summary>
/// Keeps the most recent voice-chat replies (POST /api/voicechat/say) on top of PushStore's own push/poll path,
/// whose <see cref="PushStore.Since"/> only looks back a minute (by design — other push consumers rely on that
/// short window). A phone that was backgrounded longer uses GET /api/voicechat/say/recent to fetch what it missed.
/// Saved to disk (voicechat-say.json next to PushStore's data.json, same folder and atomic-write approach) so a
/// relay answer that lands while the phone is away survives an agent restart too.
/// </summary>
public sealed class VoiceChatSayStore
{
    private const int MaxItems = 200;
    private static readonly TimeSpan MaxAge = TimeSpan.FromHours(24);

    private readonly string _dataPath;
    private readonly ILogger<VoiceChatSayStore> _log;
    private readonly Lock _lock = new();
    private readonly LinkedList<VoiceChatSayItem> _items = new();
    private long _seq;

    private sealed record Saved(long Seq, List<VoiceChatSayItem> Items);

    /// <param name="dataPath">Where items are kept (tests pass a temporary file); default: voicechat-say.json next to config.json.</param>
    /// <param name="configDir">The real config folder (from --config); see <see cref="ChatSayStore"/>'s own doc
    /// comment for why this must not default to <see cref="AppPaths.ConfigDir"/> alone.</param>
    public VoiceChatSayStore(ILogger<VoiceChatSayStore> log, string? dataPath = null, string? configDir = null)
    {
        _log = log;
        _dataPath = Path.GetFullPath(dataPath ?? Path.Combine(string.IsNullOrEmpty(configDir) ? AppPaths.ConfigDir : configDir, "voicechat-say.json"));
        try
        {
            if (File.Exists(_dataPath))
            {
                var saved = JsonSerializer.Deserialize<Saved>(File.ReadAllText(_dataPath));
                if (saved is not null)
                {
                    foreach (var item in saved.Items) _items.AddLast(item);
                    // the next Add() must not reuse a seq the phone may already have seen from a previous run
                    _seq = Math.Max(saved.Seq, _items.Count == 0 ? 0 : _items.Max(i => i.Seq));
                    Trim();
                }
            }
        }
        catch (Exception ex) { log.LogWarning("could not read {Path}: {Msg}", _dataPath, ex.Message); }
    }

    public VoiceChatSayItem Add(string? taskId, string kind, string say, string raw)
    {
        lock (_lock)
        {
            var item = new VoiceChatSayItem(++_seq, taskId, kind, say, raw, DateTimeOffset.UtcNow.ToString("O"),
                DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            _items.AddLast(item);
            Trim();
            Save();
            return item;
        }
    }

    /// <summary>Items after <paramref name="since"/>, oldest first. A <paramref name="since"/> higher than anything
    /// ever issued (including across restarts, now that <see cref="_seq"/> survives them) means the phone is asking
    /// about a seq it cannot have received, so everything still held is returned.</summary>
    public IReadOnlyList<VoiceChatSayItem> RecentSince(long since)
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

    // Called under _lock, right after a mutation; items are few and this only runs when the relay actually says
    // something, so a synchronous write (unlike PushStore's debounced one, built for a much hotter path) is fine.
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
