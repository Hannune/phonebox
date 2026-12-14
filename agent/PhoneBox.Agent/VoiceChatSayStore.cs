namespace PhoneBox.Agent;

/// <summary>One "voicechat.say" message kept for backfill (see <see cref="VoiceChatSayStore"/>).</summary>
public sealed record VoiceChatSayItem(long Seq, string? TaskId, string Kind, string Say, string Raw, string Ts, long AtMs);

/// <summary>
/// Keeps the most recent voice-chat replies (POST /api/voicechat/say) on top of PushStore's own push/poll path,
/// whose <see cref="PushStore.Since"/> only looks back a minute (by design — other push consumers rely on that
/// short window). A phone that was backgrounded longer uses GET /api/voicechat/say/recent to fetch what it missed.
/// Memory-only: an agent restart empties it, which is fine, because a phone that asks for a seq this run never
/// issued is treated as starting over (see <see cref="RecentSince"/>).
/// </summary>
public sealed class VoiceChatSayStore
{
    private const int MaxItems = 50;
    private static readonly TimeSpan MaxAge = TimeSpan.FromHours(24);

    private readonly Lock _lock = new();
    private readonly LinkedList<VoiceChatSayItem> _items = new();
    private long _seq;

    public VoiceChatSayItem Add(string? taskId, string kind, string say, string raw)
    {
        lock (_lock)
        {
            var item = new VoiceChatSayItem(++_seq, taskId, kind, say, raw, DateTimeOffset.UtcNow.ToString("O"),
                DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            _items.AddLast(item);
            Trim();
            return item;
        }
    }

    /// <summary>Items after <paramref name="since"/>, oldest first. A <paramref name="since"/> higher than anything
    /// this run has issued means the agent restarted since the phone last asked, so everything still held is
    /// returned (the phone cannot have seen it from this run).</summary>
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
}
