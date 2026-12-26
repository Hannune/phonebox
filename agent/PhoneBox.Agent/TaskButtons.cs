using System.Text.Json;

namespace PhoneBox.Agent;

/// <summary>One task button. <see cref="StartedAtMs"/> is non-null exactly while the button is "running" (a run in
/// flight, locked so a second tap — from either phone, or the same phone after a restart — does not start another
/// one); it is cleared when the relay answer comes back (see <see cref="ChatSayStore"/>'s taskKey) or, on load,
/// when it is older than <see cref="TaskButtons.StaleLockAge"/> (the agent restarted while the relay never answered).</summary>
public sealed record TaskButton(string Id, string Name, string Prompt, string Workspace, long? StartedAtMs = null)
{
    public bool Running => StartedAtMs is not null;
}

/// <summary>
/// Task buttons (Settings-defined shortcuts the phone can tap to ask the outside relay to run a prompt in a
/// workspace), saved to task-buttons.json next to config.json (see <see cref="VoiceChatSayStore"/> for the same
/// save/load shape). The run lock lives in this same file, not in memory, so it survives an agent restart and is
/// shared by every phone that pairs with this agent.
/// </summary>
public sealed class TaskButtons
{
    public static readonly TimeSpan StaleLockAge = TimeSpan.FromHours(6);

    private readonly string _dataPath;
    private readonly ILogger<TaskButtons> _log;
    private readonly Lock _lock = new();
    private readonly List<TaskButton> _items;

    private sealed record Saved(List<TaskButton> Items);

    /// <param name="dataPath">Where buttons are kept (tests pass a temporary file); default: task-buttons.json next to config.json.</param>
    public TaskButtons(ILogger<TaskButtons> log, string? dataPath = null)
    {
        _log = log;
        _dataPath = Path.GetFullPath(dataPath ?? Path.Combine(AppPaths.ConfigDir, "task-buttons.json"));
        _items = Load();
        var cutoff = DateTimeOffset.UtcNow - StaleLockAge;
        var unlocked = false;
        for (var i = 0; i < _items.Count; i++)
        {
            var item = _items[i];
            if (item.StartedAtMs is { } startedAtMs && DateTimeOffset.FromUnixTimeMilliseconds(startedAtMs) < cutoff)
            {
                _items[i] = item with { StartedAtMs = null };
                unlocked = true;
            }
        }
        if (unlocked) Save();
    }

    private List<TaskButton> Load()
    {
        try
        {
            if (File.Exists(_dataPath))
            {
                var saved = JsonSerializer.Deserialize<Saved>(File.ReadAllText(_dataPath));
                if (saved is not null) return saved.Items;
            }
        }
        catch (Exception ex) { _log.LogWarning("could not read {Path}: {Msg}", _dataPath, ex.Message); }

        var defaults = new List<TaskButton>
        {
            new(Guid.NewGuid().ToString(), "Check mail", "Check my mail", "/home/me/work"),
            new(Guid.NewGuid().ToString(), "Run tests", "Run the test suite", "/home/me/work"),
            new(Guid.NewGuid().ToString(), "Status update", "Summarize what changed today", "/home/me/work"),
        };
        Save(defaults);
        return defaults;
    }

    public IReadOnlyList<TaskButton> List()
    {
        lock (_lock) return _items.ToList();
    }

    public TaskButton Add(string name, string prompt, string workspace)
    {
        lock (_lock)
        {
            var item = new TaskButton(Guid.NewGuid().ToString(), name, prompt, workspace);
            _items.Add(item);
            Save();
            return item;
        }
    }

    /// <summary>Null if no button has this id.</summary>
    public TaskButton? Update(string id, string name, string prompt, string workspace)
    {
        lock (_lock)
        {
            var i = _items.FindIndex(b => b.Id == id);
            if (i < 0) return null;
            var item = _items[i] with { Name = name, Prompt = prompt, Workspace = workspace };
            _items[i] = item;
            Save();
            return item;
        }
    }

    /// <summary>"running" if the button is currently locked, "not_found" if no button has this id, otherwise null.</summary>
    public string? Delete(string id)
    {
        lock (_lock)
        {
            var i = _items.FindIndex(b => b.Id == id);
            if (i < 0) return "not_found";
            if (_items[i].StartedAtMs is not null) return "running";
            _items.RemoveAt(i);
            Save();
            return null;
        }
    }

    /// <summary>Locks the button for a run. Returns null (and leaves it locked) if it was free, or "running" if it
    /// already was (no state changes in that case) or "not_found".</summary>
    public string? TryLock(string id, out TaskButton? locked_)
    {
        lock (_lock)
        {
            var i = _items.FindIndex(b => b.Id == id);
            if (i < 0) { locked_ = null; return "not_found"; }
            if (_items[i].StartedAtMs is not null) { locked_ = null; return "running"; }
            var item = _items[i] with { StartedAtMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() };
            _items[i] = item;
            Save();
            locked_ = item;
            return null;
        }
    }

    /// <summary>Clears the run lock for the button whose id is embedded in <paramref name="taskKey"/> ("task:&lt;id&gt;"),
    /// if any; a stale or unknown taskKey is ignored. Unlocking always happens, whether the run succeeded or not.</summary>
    public void UnlockByTaskKey(string? taskKey)
    {
        if (taskKey is null || !taskKey.StartsWith("task:", StringComparison.Ordinal)) return;
        Unlock(taskKey["task:".Length..]);
    }

    public void Unlock(string id)
    {
        lock (_lock)
        {
            var i = _items.FindIndex(b => b.Id == id);
            if (i < 0 || _items[i].StartedAtMs is null) return;
            _items[i] = _items[i] with { StartedAtMs = null };
            Save();
        }
    }

    // Called under _lock, right after a mutation; buttons are few and this only runs on edits and runs, not a hot path.
    private void Save() => Save(_items);

    private void Save(List<TaskButton> items)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_dataPath)!);
            var tmp = _dataPath + ".tmp";
            AppPaths.WriteAllTextPrivate(tmp, JsonSerializer.Serialize(new Saved(items)));
            File.Move(tmp, _dataPath, overwrite: true);
        }
        catch (Exception ex) { _log.LogWarning("could not save {Path}: {Msg}", _dataPath, ex.Message); }
    }
}
