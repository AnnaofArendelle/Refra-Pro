// SPDX-License-Identifier: Apache-2.0
import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import com.android.apksig.apk.ApkSigningBlockNotFoundException;
import com.android.apksig.apk.ApkUtils;
import com.android.apksig.util.DataSource;
import com.android.apksig.util.DataSources;
import java.io.*;
import java.nio.file.*;
import java.nio.channels.FileChannel;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.zip.ZipFile;

/** Trusted release job only. APK is data; never load its classes or execute its build scripts. */
public final class RefraSigner {
    private record Identity(PrivateKey key, X509Certificate cert) {}
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException();
        return value;
    }
    private static byte[] digest(X509Certificate cert) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
    }
    private static final class PinMismatch extends GeneralSecurityException {}
    private static void pin(X509Certificate cert, byte[] expected) throws Exception {
        if (!MessageDigest.isEqual(digest(cert), expected)) throw new PinMismatch();
    }
    private static Identity load(byte[] bytes, char[] storePass, String alias, char[] keyPass) throws Exception {
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(new ByteArrayInputStream(bytes), storePass);
            var cert = (X509Certificate)store.getCertificate(alias);
            cert.checkValidity();
            return new Identity((PrivateKey)store.getKey(alias, keyPass), cert);
        } finally {
            Arrays.fill(bytes, (byte)0);
            Arrays.fill(storePass, '\0');
            Arrays.fill(keyPass, '\0');
        }
    }
    private static Identity production() throws Exception {
        String alias = required("REFRA_KEY_ALIAS");
        String store = required("REFRA_STORE_PASSWORD"), pass = required("REFRA_KEY_PASSWORD");
        return load(Base64.getDecoder().decode(required("REFRA_KEYSTORE_B64").strip()),
                store.toCharArray(), alias, pass.toCharArray());
    }
    // Only self-test opens these JDK 21 internals. Exercise PKCS12 serialization in memory too.
    private static Identity ephemeral() throws Exception {
        var gen = Class.forName("sun.security.tools.keytool.CertAndKeyGen");
        var dn = Class.forName("sun.security.x509.X500Name");
        var pair = gen.getConstructor(String.class, String.class).newInstance("RSA", "SHA256withRSA");
        gen.getMethod("generate", int.class).invoke(pair, 2048);
        var name = dn.getConstructor(String.class).newInstance("CN=Refra Pro TEST ONLY DO NOT DISTRIBUTE");
        var cert = (X509Certificate)gen.getMethod("getSelfCertificate", dn, long.class).invoke(pair, name, 3600L);
        var key = (PrivateKey)gen.getMethod("getPrivateKey").invoke(pair);
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        char[] pass = UUID.randomUUID().toString().toCharArray();
        var data = new ByteArrayOutputStream();
        store.setKeyEntry("test", key, pass, new X509Certificate[]{cert});
        store.store(data, pass);
        return load(data.toByteArray(), pass, "test", pass);
    }
    private static long inspect(DataSource input, Path apk) throws Exception {
        var manifest = ApkUtils.getAndroidManifest(input);
        if (!"app.refrapro".equals(ApkUtils.getPackageNameFromBinaryAndroidManifest(manifest.duplicate())) ||
            ApkUtils.getDebuggableFromBinaryAndroidManifest(manifest.duplicate()) ||
            ApkUtils.getMinSdkVersionFromBinaryAndroidManifest(manifest.duplicate()) != 29)
            throw new SecurityException();
        long code = ApkUtils.getLongVersionCodeFromBinaryAndroidManifest(manifest.duplicate());
        if (code <= 0) throw new SecurityException();
        try {
            ApkUtils.findApkSigningBlock(input);
            throw new SecurityException();
        } catch (ApkSigningBlockNotFoundException expected) { /* unsigned */ }
        try (ZipFile zip = new ZipFile(apk.toFile())) {
            if (zip.stream().anyMatch(e -> e.getName().matches("(?i)META-INF/[^/]+\\.(SF|RSA|DSA|EC)")))
                throw new SecurityException();
        }
        return code;
    }
    private static void verify(Path apk, byte[] expected) throws Exception {
        // API 29+ normally selects v3, so explicitly verify v2 independently on 24–27 as well.
        var modern = new ApkVerifier.Builder(apk.toFile()).build().verify();
        var legacy = new ApkVerifier.Builder(apk.toFile()).setMinCheckedPlatformVersion(24)
                .setMaxCheckedPlatformVersion(27).build().verify();
        if (!modern.isVerified() || !modern.isVerifiedUsingV3Scheme() || !legacy.isVerified() ||
            !legacy.isVerifiedUsingV2Scheme()) throw new SecurityException();
        for (var report : List.of(modern, legacy)) {
            if (report.getSignerCertificates().size() != 1) throw new SecurityException();
            pin(report.getSignerCertificates().getFirst(), expected);
        }
    }
    private static void run(String[] args) throws Exception {
        if (Runtime.version().feature() != 21) throw new IllegalArgumentException();
        boolean test = args.length == 3 && args[2].equals("--self-test");
        if (!test && args.length != 2) throw new IllegalArgumentException();
        Path input = Path.of(args[0]), out = Path.of(args[1]).toAbsolutePath();
        if (!Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS) || Files.exists(out, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException();
        try (var file = FileChannel.open(input, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            DataSource source = DataSources.asDataSource(file);
            long version = inspect(source, input);
            Identity identity = test ? ephemeral() : production();
            byte[] expected = test ? digest(identity.cert()) :
                    HexFormat.of().parseHex(required("REFRA_CERT_SHA256").strip().replace(":", ""));
            pin(identity.cert(), expected);
            var signer = new ApkSigner.SignerConfig.Builder("REFRAPRO",
                    new com.android.apksig.KeyConfig.Jca(identity.key()), List.of(identity.cert())).build();
            // Only an APK may be staged. Publish it atomically, without replacing an existing file.
            Path staged = Files.createTempFile(out.getParent(), ".refra-", ".apk");
            try {
                new ApkSigner.Builder(List.of(signer)).setInputApk(source).setOutputApk(staged.toFile())
                        .setDebuggableApkPermitted(false).setOtherSignersSignaturesPreserved(false)
                        .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true)
                        .setV4SigningEnabled(false).setAlignmentPreserved(true).setLibraryPageAlignmentBytes(16384)
                        .build().sign();
                verify(staged, expected);
                if (test) {
                    byte[] wrong = expected.clone();
                    wrong[0] ^= 1;
                    try {
                        verify(staged, wrong);
                        throw new AssertionError("Bad certificate pin accepted");
                    } catch (PinMismatch rejected) {
                        System.out.println("SELF-TEST ONLY: incorrect certificate pin rejected; do not distribute APK");
                    }
                }
                Files.createLink(out, staged);
                System.out.println("Verified app.refrapro versionCode=" + version + " v2+v3, one pinned certificate");
            } finally { Files.deleteIfExists(staged); }
        }
    }
    public static void main(String[] args) {
        try { run(args); }
        catch (Exception ex) {
            // KeyStore exceptions and environment parsing messages can contain confidential data.
            System.err.println("Signing refused: " + ex.getClass().getSimpleName());
            System.exit(1);
        }
    }
}
