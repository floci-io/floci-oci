package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.BouncyCastleInitializer;
import io.floci.oci.core.tls.CertificateGenerator;
import io.floci.oci.core.tls.CertificateGenerator.GeneratedCertificate;
import io.floci.oci.core.tls.KeyAlgorithm;
import io.floci.oci.core.tls.PemMaterial;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Certificates for the TLS tests of the Load Balancer, and the clients that trust or present them. */
final class LoadBalancerTestCertificates {

    private static final CertificateGenerator GENERATOR;

    static {
        new BouncyCastleInitializer();
        GENERATOR = new CertificateGenerator();
    }

    private LoadBalancerTestCertificates() {
    }

    static GeneratedCertificate authority(String name) {
        return GENERATOR.generateSelfSignedCertificate(name, List.of(), KeyAlgorithm.EC_prime256v1);
    }

    /** A certificate for localhost, with an RSA key as Oracle's default cipher suite needs one. */
    static GeneratedCertificate issue(String name, GeneratedCertificate issuer) {
        return issue(name, issuer, KeyAlgorithm.RSA_2048);
    }

    static GeneratedCertificate issue(String name, GeneratedCertificate issuer, KeyAlgorithm algorithm) {
        return GENERATOR.issueCertificate(name, List.of("localhost", "127.0.0.1"), algorithm, issuer.certificatePem(),
                issuer.privateKeyPem());
    }

    static String encrypted(GeneratedCertificate certificate, String passphrase) {
        return GENERATOR.encryptPrivateKey(certificate.privateKeyPem(), passphrase);
    }

    /** A CA certificate that {@code issuer} signed, to put between it and a client's certificate. */
    static GeneratedCertificate intermediate(String name, GeneratedCertificate issuer) throws Exception {
        KeyPairGenerator keys = KeyPairGenerator.getInstance("EC");
        keys.initialize(256);
        KeyPair pair = keys.generateKeyPair();
        X509Certificate signer = PemMaterial.certificates(issuer.certificatePem()).getFirst();
        Instant now = Instant.now();
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(
                new JcaX509v3CertificateBuilder(signer, BigInteger.valueOf(now.toEpochMilli()),
                        Date.from(now.minusSeconds(60)), Date.from(now.plusSeconds(3600)), new X500Name("CN=" + name),
                        pair.getPublic())
                        .addExtension(Extension.basicConstraints, true, new BasicConstraints(true))
                        .build(new JcaContentSignerBuilder("SHA256withECDSA")
                                .build(PemMaterial.privateKey(issuer.privateKeyPem(), null))));
        String pem = "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder().encodeToString(certificate.getEncoded())
                + "\n-----END CERTIFICATE-----\n";
        return new GeneratedCertificate(pem, PemMaterial.toPem(pair.getPrivate()), null, now, now, name, null, null);
    }

    static Map<String, Object> bundle(String name, GeneratedCertificate certificate, String caCertificate) {
        Map<String, Object> bundle = new HashMap<>();
        bundle.put("certificateName", name);
        bundle.put("publicCertificate", certificate.certificatePem());
        bundle.put("privateKey", certificate.privateKeyPem());
        if (caCertificate != null) {
            bundle.put("caCertificate", caCertificate);
        }
        return bundle;
    }

    /** A client that trusts {@code authority} and presents {@code client} with {@code issuers}, or nothing. */
    static SSLContext clientContext(GeneratedCertificate authority, GeneratedCertificate client,
                                    GeneratedCertificate... issuers) throws Exception {
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        trusted.setCertificateEntry("ca", PemMaterial.certificates(authority.certificatePem()).getFirst());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        KeyManager[] keyManagers = null;
        if (client != null) {
            StringBuilder chain = new StringBuilder(client.certificatePem());
            for (GeneratedCertificate issuer : issuers) {
                chain.append(issuer.certificatePem());
            }
            PrivateKey key = PemMaterial.privateKey(client.privateKeyPem(), null);
            KeyStore presented = KeyStore.getInstance(KeyStore.getDefaultType());
            presented.load(null, null);
            presented.setKeyEntry("client", key, new char[0],
                    PemMaterial.certificates(chain.toString()).toArray(X509Certificate[]::new));
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(presented, new char[0]);
            keyManagers = keys.getKeyManagers();
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers, trust.getTrustManagers(), null);
        return context;
    }
}
