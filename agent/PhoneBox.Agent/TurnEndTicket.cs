using System.Security.Cryptography;
using System.Text;

namespace PhoneBox.Agent;

/// <summary>
/// Mints the 30-second signed ticket turn-end-listen's <c>/ws</c> accepts in place of a browser's session cookie
/// (the phone cannot send one). turn-end-listen's <c>ticket_auth.py</c> and pc-voice's copy of it verify the same
/// shape: <c>"{exp}.{nonce}.{hmacHex}"</c>, HMAC-SHA256 over <c>"{exp}.{nonce}"</c>, with a secret all three read
/// from the same file (<see cref="SecretPath"/>). Change one side's format and change all three.
/// </summary>
internal static class TurnEndTicket
{
    private const int TtlSeconds = 30;

    public static string? SecretPath => Environment.GetEnvironmentVariable("PHONEBOX_TICKET_SECRET_FILE");

    /// <summary>Reads the secret file fresh every call (ticket_auth.py does the same, no caching): a changed file
    /// (secret rotated) or a container started before it existed takes effect without a restart.</summary>
    private static byte[]? Secret()
    {
        var path = SecretPath;
        if (string.IsNullOrEmpty(path) || !File.Exists(path)) return null;
        try { return Convert.FromHexString(File.ReadAllText(path).Trim()); }
        catch (FormatException) { return null; }
    }

    /// <summary>A fresh ticket, or null when the secret file is not set up yet (not configured, not a missing phone).</summary>
    public static string? Issue(DateTimeOffset now)
    {
        var secret = Secret();
        if (secret is null) return null;
        var exp = now.ToUnixTimeSeconds() + TtlSeconds;
        var nonce = Convert.ToHexString(RandomNumberGenerator.GetBytes(8)).ToLowerInvariant();
        var payload = $"{exp}.{nonce}";
        var sig = Convert.ToHexString(HMACSHA256.HashData(secret, Encoding.ASCII.GetBytes(payload))).ToLowerInvariant();
        return $"{payload}.{sig}";
    }
}
