package com.pulkit.phonelane;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import com.pulkit.phonelane.core.HttpMessages;
import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Date;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.security.auth.x500.X500Principal;

/** Manages the phone's AndroidKeyStore EC TLS identity and SHA-256 certificate fingerprint. */
public final class TlsIdentity {
    private static final String KEYSTORE_TYPE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "phonelane_tls_ec";

    private TlsIdentity() {}

    private static synchronized KeyStore ensureKeyStore() throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance(KEYSTORE_TYPE);
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_TYPE);
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(
                            KeyProperties.DIGEST_NONE,
                            KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384,
                            KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(new X500Principal("CN=PhoneLane"))
                    .setCertificateSerialNumber(BigInteger.ONE)
                    .setCertificateNotBefore(new Date(0L))
                    .setCertificateNotAfter(
                            new Date(System.currentTimeMillis() + 3650L * 86_400_000L))
                    .build();
            kpg.initialize(spec);
            kpg.generateKeyPair();
            ks.load(null);
        }
        return ks;
    }

    public static SSLContext createSslContext() throws GeneralSecurityException, IOException {
        KeyStore ks = ensureKeyStore();
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, null);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    public static String getCertFingerprintHex() throws GeneralSecurityException, IOException {
        KeyStore ks = ensureKeyStore();
        Certificate cert = ks.getCertificate(KEY_ALIAS);
        if (cert == null) {
            throw new GeneralSecurityException("Missing TLS certificate in AndroidKeyStore");
        }
        return HttpMessages.sha256Hex(cert.getEncoded());
    }
}
