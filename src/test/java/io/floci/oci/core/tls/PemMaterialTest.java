package io.floci.oci.core.tls;

import io.floci.oci.core.common.BouncyCastleInitializer;
import org.bouncycastle.asn1.sec.SECObjectIdentifiers;
import org.bouncycastle.openssl.jcajce.JcaMiscPEMGenerator;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcePEMEncryptorBuilder;
import org.bouncycastle.util.io.pem.PemObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringWriter;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PemMaterialTest {

    private static final String PASSPHRASE = "open sesame";

    private static CertificateGenerator generator;
    private static CertificateGenerator.GeneratedCertificate rsa;
    private static CertificateGenerator.GeneratedCertificate ec;

    @BeforeAll
    static void generate() {
        new BouncyCastleInitializer();
        generator = new CertificateGenerator();
        rsa = generator.generateSelfSignedCertificate("rsa.example", List.of(), KeyAlgorithm.RSA_2048);
        ec = generator.generateSelfSignedCertificate("ec.example", List.of(), KeyAlgorithm.EC_prime256v1);
    }

    private static String pem(Object object) throws IOException {
        StringWriter out = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(out)) {
            writer.writeObject(object);
        }
        return out.toString();
    }

    private static X509Certificate certificate(String pem) throws CertificateException {
        return PemMaterial.certificates(pem).getFirst();
    }

    @Test
    void certificatesKeepTheOrderOfTheChain() throws Exception {
        List<X509Certificate> chain = PemMaterial.certificates(rsa.certificatePem() + ec.certificatePem());

        assertEquals(List.of("CN=rsa.example", "CN=ec.example"),
                chain.stream().map(certificate -> certificate.getSubjectX500Principal().getName()).toList());
    }

    @Test
    void whatIsNotACertificateIsRefused() {
        assertThrows(CertificateException.class, () -> PemMaterial.certificates("not a certificate"));
        assertThrows(CertificateException.class, () -> PemMaterial.certificates(rsa.privateKeyPem()));
        assertThrows(CertificateException.class, () -> PemMaterial.certificates(
                "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"));
    }

    @Test
    void rsaAndEcKeysPairWithTheirCertificate() throws Exception {
        PrivateKey rsaKey = PemMaterial.privateKey(rsa.privateKeyPem(), null);
        PrivateKey ecKey = PemMaterial.privateKey(ec.privateKeyPem(), null);

        assertTrue(PemMaterial.isPair(rsaKey, certificate(rsa.certificatePem()).getPublicKey()));
        assertTrue(PemMaterial.isPair(ecKey, certificate(ec.certificatePem()).getPublicKey()));
        assertFalse(PemMaterial.isPair(ecKey, certificate(rsa.certificatePem()).getPublicKey()));
        CertificateGenerator.GeneratedCertificate other = generator.generateSelfSignedCertificate("other.example",
                List.of(), KeyAlgorithm.EC_prime256v1);
        assertFalse(PemMaterial.isPair(ecKey, certificate(other.certificatePem()).getPublicKey()));
    }

    @Test
    void curveParametersBeforeAnEcKeyAreSkipped() throws Exception {
        PemObject curve = new PemObject("EC PARAMETERS", SECObjectIdentifiers.secp256r1.getEncoded());
        PrivateKey key = PemMaterial.privateKey(pem(curve) + ec.privateKeyPem(), null);

        assertTrue(PemMaterial.isPair(key, certificate(ec.certificatePem()).getPublicKey()));
    }

    @Test
    void bothEncryptedFormsNeedTheirPassphrase() throws Exception {
        PrivateKey key = PemMaterial.privateKey(rsa.privateKeyPem(), null);
        String pkcs8 = generator.encryptPrivateKey(rsa.privateKeyPem(), PASSPHRASE);
        String openssl = pem(new JcaMiscPEMGenerator(key,
                new JcePEMEncryptorBuilder("AES-256-CBC").build(PASSPHRASE.toCharArray())));
        assertTrue(pkcs8.contains("BEGIN ENCRYPTED PRIVATE KEY"), pkcs8.substring(0, 40));
        assertTrue(openssl.contains("Proc-Type: 4,ENCRYPTED"), openssl.substring(0, 80));

        for (String encrypted : List.of(pkcs8, openssl)) {
            assertEquals(key, PemMaterial.privateKey(encrypted, PASSPHRASE));
            assertThrows(GeneralSecurityException.class, () -> PemMaterial.privateKey(encrypted, "wrong"));
            assertThrows(GeneralSecurityException.class, () -> PemMaterial.privateKey(encrypted, null));
        }
    }

    @Test
    void aWrittenKeyReadsBack() throws Exception {
        PrivateKey key = PemMaterial.privateKey(ec.privateKeyPem(), null);

        assertEquals(key, PemMaterial.privateKey(PemMaterial.toPem(key), null));
        assertThrows(GeneralSecurityException.class, () -> PemMaterial.privateKey("not a key", null));
    }
}
