using Microsoft.AspNetCore.Http;
using PhoneBox.Agent;
using Xunit;

/// <summary>
/// The folder picker's GET /api/chat/workspaces must be reachable over the paired phone's Wi-Fi/USB route, the
/// same way /api/chat and /api/chat/say/recent are: without this, a phone away from USB saw every folder-picker
/// open fail as "Could not reach the computer." even while plain chat sends kept working (both go through the
/// same gate, but only /api/chat/workspaces was missing from the allow-list).
/// </summary>
public sealed class ChatWorkspacesLanTests
{
    [Fact]
    public void TheFolderPickerPathIsReachableOverWifiAndUsb() =>
        Assert.True(Lan.AllowedOverLan(new PathString("/api/chat/workspaces")));
}
