using System.Text.Json;
using System.Text.Json.Nodes;
using PhoneBox.Agent;
using Xunit;

/// <summary>Task buttons (TaskButtons.cs): add/update/delete and the run lock, saved to a temp file instead of the
/// real config folder.</summary>
public sealed class TaskButtonsTests : IDisposable
{
    private readonly string _path = Path.Combine(Path.GetTempPath(), "phonebox-task-buttons-" + Guid.NewGuid().ToString("N") + ".json");

    private TaskButtons New() => new(new ListLogger<TaskButtons>(), _path);

    [Fact]
    public void FirstLoadHasNoButtons()
    {
        Assert.Empty(New().List());
    }

    [Fact]
    public void AddUpdateAndDeleteAButton()
    {
        var buttons = New();
        var added = buttons.Add("Test", "Run the test", "/tmp/ws");
        Assert.Contains(buttons.List(), b => b.Id == added.Id && b.Name == "Test");

        var updated = buttons.Update(added.Id, "Test 2", "Run the test 2", "/tmp/ws2");
        Assert.NotNull(updated);
        Assert.Equal("Test 2", updated!.Name);
        Assert.Equal("Run the test 2", updated.Prompt);
        Assert.Equal("/tmp/ws2", updated.Workspace);

        Assert.Null(buttons.Delete(added.Id));
        Assert.DoesNotContain(buttons.List(), b => b.Id == added.Id);
    }

    [Fact]
    public void UpdatingOrDeletingAnUnknownIdFails()
    {
        var buttons = New();
        Assert.Null(buttons.Update("missing", "x", "y", "z"));
        Assert.Equal("not_found", buttons.Delete("missing"));
    }

    [Fact]
    public void RunningTheSameButtonTwiceFailsTheSecondTime()
    {
        var buttons = New();
        var id = buttons.Add("Run once", "Run once", "/tmp/ws").Id;

        Assert.Null(buttons.TryLock(id, out var first));
        Assert.True(first!.Running);

        Assert.Equal("running", buttons.TryLock(id, out var second));
        Assert.Null(second);
        Assert.True(buttons.List().Single(b => b.Id == id).Running);
    }

    [Fact]
    public void DeletingARunningButtonFails()
    {
        var buttons = New();
        var id = buttons.Add("Still running", "Still running", "/tmp/ws").Id;
        buttons.TryLock(id, out _);

        Assert.Equal("running", buttons.Delete(id));
        Assert.Contains(buttons.List(), b => b.Id == id);
    }

    [Fact]
    public void AnAnswerComingBackUnlocksTheButtonByItsTaskKey()
    {
        var buttons = New();
        var id = buttons.Add("Unlocks on answer", "Unlocks on answer", "/tmp/ws").Id;
        buttons.TryLock(id, out _);

        buttons.UnlockByTaskKey("task:" + id);

        Assert.False(buttons.List().Single(b => b.Id == id).Running);
    }

    [Fact]
    public void AnUnknownOrMissingTaskKeyIsIgnored()
    {
        var buttons = New();
        var id = buttons.Add("Ignore", "Ignore this", "/tmp/ws").Id;
        buttons.TryLock(id, out _);

        buttons.UnlockByTaskKey(null);
        buttons.UnlockByTaskKey("task:does-not-exist");
        buttons.UnlockByTaskKey("not-a-task-key");

        Assert.True(buttons.List().Single(b => b.Id == id).Running);
    }

    [Fact]
    public void AStaleLockIsFreedWhenTheStoreLoadsAgain()
    {
        var id = New().Add("Stale lock", "Stale lock", "/tmp/ws").Id;
        New().TryLock(id, out _);

        // Simulate a lock that started well before TaskButtons.StaleLockAge: rewrite the saved file's startedAtMs.
        var json = JsonNode.Parse(File.ReadAllText(_path))!;
        var items = json["Items"]!.AsArray();
        var item = items.Single(n => n!["Id"]!.GetValue<string>() == id);
        var staleMs = DateTimeOffset.UtcNow.Subtract(TaskButtons.StaleLockAge).AddMinutes(-1).ToUnixTimeMilliseconds();
        item!["StartedAtMs"] = staleMs;
        File.WriteAllText(_path, json.ToJsonString());

        var reloaded = New();
        Assert.False(reloaded.List().Single(b => b.Id == id).Running);
    }

    public void Dispose()
    {
        try { File.Delete(_path); } catch (IOException) { }
    }
}
