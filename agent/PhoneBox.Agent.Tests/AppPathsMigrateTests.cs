using PhoneBox.Agent;
using Xunit;

/// <summary>
/// AppPaths.MigrateFile: a store whose real file moved from the default config dir to the one --config pointed at
/// (#1733) carries that one file over once, without ever deleting or overwriting anything.
/// </summary>
public sealed class AppPathsMigrateTests : IDisposable
{
    private readonly string _dir = Directory.CreateTempSubdirectory("pb-apppaths-migrate-").FullName;

    public void Dispose() => Directory.Delete(_dir, recursive: true);

    [Fact]
    public void ACopyOnlyTheOldDefaultEverHadIsCarriedOverToTheRealPath()
    {
        var oldPath = Path.Combine(_dir, "old", "data.json");
        var newPath = Path.Combine(_dir, "new", "data.json");
        Directory.CreateDirectory(Path.GetDirectoryName(oldPath)!);
        Directory.CreateDirectory(Path.GetDirectoryName(newPath)!);
        File.WriteAllText(oldPath, "{\"a\":1}");

        AppPaths.MigrateFile(newPath, oldPath);

        Assert.Equal("{\"a\":1}", File.ReadAllText(newPath));
        Assert.True(File.Exists(oldPath)); // never deleted: a rollback to an older agent still has it
    }

    [Fact]
    public void AnExistingRealFileIsNeverOverwritten()
    {
        var oldPath = Path.Combine(_dir, "old", "data.json");
        var newPath = Path.Combine(_dir, "new", "data.json");
        Directory.CreateDirectory(Path.GetDirectoryName(oldPath)!);
        Directory.CreateDirectory(Path.GetDirectoryName(newPath)!);
        File.WriteAllText(oldPath, "{\"old\":1}");
        File.WriteAllText(newPath, "{\"new\":1}");

        AppPaths.MigrateFile(newPath, oldPath);

        Assert.Equal("{\"new\":1}", File.ReadAllText(newPath));
    }

    [Fact]
    public void NoOldFileMeansNothingHappens()
    {
        var oldPath = Path.Combine(_dir, "old", "data.json");
        var newPath = Path.Combine(_dir, "new", "data.json");
        Directory.CreateDirectory(Path.GetDirectoryName(newPath)!);

        AppPaths.MigrateFile(newPath, oldPath);

        Assert.False(File.Exists(newPath));
    }

    [Fact]
    public void TheSamePathOldAndNewIsALeftAloneNoOp()
    {
        var path = Path.Combine(_dir, "data.json");
        File.WriteAllText(path, "{\"x\":1}");

        AppPaths.MigrateFile(path, path);

        Assert.Equal("{\"x\":1}", File.ReadAllText(path));
    }
}
