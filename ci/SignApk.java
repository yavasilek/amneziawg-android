// Local release signing with Google's apksig. Never provide production keys to CI.
import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import java.io.File;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;

public final class SignApk {
    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("SignApk key.p12 unsigned.apk signed.apk");
        File input = new File(args[1]), output = new File(args[2]);
        if (output.exists()) throw new IllegalStateException("Output exists");
        String path = System.getenv("AWG_PASS_FILE");
        char[] pass = path == null ? System.console().readPassword("Keystore password: ") :
                Files.readString(Path.of(path)).trim().toCharArray();
        KeyStore ks = KeyStore.getInstance(new File(args[0]),pass);
        PrivateKey key = (PrivateKey) ks.getKey("awg",pass);
        Arrays.fill(pass,'\0');
        X509Certificate cert = (X509Certificate) ks.getCertificate("awg");
        cert.checkValidity();
        var signer = new ApkSigner.SignerConfig.Builder("awg",key,List.of(cert)).build();
        new ApkSigner.Builder(List.of(signer)).setInputApk(input).setOutputApk(output)
                .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true)
                .setV4SigningEnabled(false).build().sign();
        var result = new ApkVerifier.Builder(output).build().verify();
        if (!result.isVerified() || !result.isVerifiedUsingV2Scheme() || !result.isVerifiedUsingV3Scheme()
                || !result.getSignerCertificates().equals(List.of(cert))) {
            throw new SecurityException("APK verification failed: " + result.getErrors());
        }
        System.out.println("Verified v2 + v3. Certificate SHA-256: " +
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded())));
    }
}
