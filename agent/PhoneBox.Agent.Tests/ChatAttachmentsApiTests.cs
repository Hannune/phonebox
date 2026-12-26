using Microsoft.AspNetCore.Http;
using PhoneBox.Agent;
using Xunit;

/// <summary>Chat attachments: the upload path must be reachable over the paired phone's Wi-Fi/USB route (same
/// gate as every other phone-files endpoint, PhoneFilesApi.cs), and /api/chat's attachmentIds query param must
/// parse the same way typed-chat.js's query-string-only POSTs send it.</summary>
public sealed class ChatAttachmentsApiTests
{
    [Fact]
    public void TheUploadPathIsReachableOverWifiAndUsb() =>
        Assert.True(Lan.AllowedOverLan(new PathString("/api/phone/files/up/chat")));

    [Fact]
    public void NullOrEmptyParsesToNull()
    {
        Assert.Null(ChatAttachmentsApi.ParseAttachmentIds(null));
        Assert.Null(ChatAttachmentsApi.ParseAttachmentIds(""));
        Assert.Null(ChatAttachmentsApi.ParseAttachmentIds("   "));
    }

    [Fact]
    public void SingleIdParsesToOneEntry() =>
        Assert.Equal(["abc123"], ChatAttachmentsApi.ParseAttachmentIds("abc123"));

    [Fact]
    public void CommaSeparatedIdsTrimAndDropEmpties() =>
        Assert.Equal(["a", "b", "c"], ChatAttachmentsApi.ParseAttachmentIds("a, b,,c "));
}
