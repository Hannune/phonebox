using Microsoft.Extensions.Logging.Abstractions;
using PhoneBox.Agent;
using Xunit;

/// <summary>
/// ChatSayStore keeps which folder (workspace) a typed-chat answer belongs to, so the phone can file a late
/// answer into that folder's own conversation even after switching to a different one (null for Gemma, which
/// has no workspace). Mirrors the save/reload pattern other *Store tests use; no real agent or network involved.
/// </summary>
public sealed class ChatSayWorkspaceTests : IDisposable
{
    private readonly string _path = Path.Combine(Path.GetTempPath(), "phonebox-chat-say-ws-" + Guid.NewGuid().ToString("N") + ".json");

    public void Dispose() { if (File.Exists(_path)) File.Delete(_path); }

    [Fact]
    public void AddKeepsTheWorkspaceOnTheItem()
    {
        var store = new ChatSayStore(NullLogger<ChatSayStore>.Instance, _path);
        var item = store.Add(taskKey: null, kind: "chat", say: "reply from work", ok: true, workspace: "/home/me/work");

        Assert.Equal("/home/me/work", item.Workspace);
        Assert.Equal("/home/me/work", Assert.Single(store.RecentSince(0)).Workspace);
    }

    [Fact]
    public void AddWithNoWorkspaceStaysNull()
    {
        var store = new ChatSayStore(NullLogger<ChatSayStore>.Instance, _path);
        var item = store.Add(taskKey: null, kind: "chat", say: "hello", ok: true);

        Assert.Null(item.Workspace);
    }

    [Fact]
    public void WorkspaceSurvivesASaveAndReload()
    {
        var first = new ChatSayStore(NullLogger<ChatSayStore>.Instance, _path);
        first.Add(taskKey: null, kind: "chat", say: "reply from personal", ok: true, workspace: "/home/me/personal");

        var reloaded = new ChatSayStore(NullLogger<ChatSayStore>.Instance, _path);
        Assert.Equal("/home/me/personal", Assert.Single(reloaded.RecentSince(0)).Workspace);
    }

    /// <summary>
    /// Without this, a restart under a non-default profile (--config pointing elsewhere) resets the seq counter
    /// to 1, colliding with a number the phone already marked delivered and silently dropping that answer for
    /// good — found 2026-12-25 testing an agent restart against a non-default config folder.
    /// </summary>
    [Fact]
    public void SeqSurvivesARestartUnderAConfigDirNotDefaultConfigDir()
    {
        var dir = Path.Combine(Path.GetTempPath(), "phonebox-chat-say-dir-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        try
        {
            var first = new ChatSayStore(NullLogger<ChatSayStore>.Instance, configDir: dir);
            first.Add(taskKey: null, kind: "chat", say: "one", ok: true);
            first.Add(taskKey: null, kind: "chat", say: "two", ok: true);

            var restarted = new ChatSayStore(NullLogger<ChatSayStore>.Instance, configDir: dir);
            var item = restarted.Add(taskKey: null, kind: "chat", say: "three", ok: true);

            Assert.Equal(3, item.Seq);
        }
        finally { Directory.Delete(dir, recursive: true); }
    }
}
