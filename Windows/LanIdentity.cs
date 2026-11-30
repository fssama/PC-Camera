using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace PcCamera;

internal static class LanIdentity
{
    private const string Subject = "CN=PC Camera LAN";

    public static X509Certificate2 Open()
    {
        using var store = new X509Store(StoreName.My, StoreLocation.CurrentUser);
        store.Open(OpenFlags.ReadWrite);
        X509Certificate2? match = null;
        DateTime renewBefore = DateTime.Now.AddDays(7);
        foreach (var candidate in store.Certificates)
        {
            if (match is null && candidate.Subject == Subject && candidate.FriendlyName == Subject &&
                candidate.HasPrivateKey && candidate.NotBefore <= DateTime.Now && candidate.NotAfter > renewBefore)
                match = candidate;
            else candidate.Dispose();
        }
        if (match != null) return match;

        using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var request = new CertificateRequest(Subject, key, HashAlgorithmName.SHA256);
        request.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
        request.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
        using var generated = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddMinutes(-5), DateTimeOffset.UtcNow.AddYears(5));
        string password = Convert.ToHexString(RandomNumberGenerator.GetBytes(24));
        byte[] pfx = generated.Export(X509ContentType.Pfx, password);
        try
        {
            // Persist the key in the user's Personal store. No trusted root is installed.
            var identity = new X509Certificate2(pfx, password,
                X509KeyStorageFlags.UserKeySet | X509KeyStorageFlags.PersistKeySet);
            try
            {
                identity.FriendlyName = Subject;
                store.Add(identity);
                return identity;
            }
            catch { identity.Dispose(); throw; }
        }
        finally { CryptographicOperations.ZeroMemory(pfx); }
    }
}
