package io.floci.oci.core.tls;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.config.TlsConfigSource;
import io.floci.oci.core.tls.SidecarCertificates.ServerCertificate;
import org.bouncycastle.asn1.x509.AuthorityKeyIdentifier;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.SubjectKeyIdentifier;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Security;
import java.security.cert.CertPath;
import java.security.cert.CertPathValidator;
import java.security.cert.CertificateFactory;
import java.security.cert.PKIXParameters;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SidecarCertificatesTest {

    private SidecarCertificates certificates;

    @BeforeAll
    static void registerBouncyCastle() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.tls().enabled()).thenReturn(false);
        when(config.tls().certPath()).thenReturn(Optional.empty());
        when(config.tls().keyPath()).thenReturn(Optional.empty());
        certificates = new SidecarCertificates(config, new CertificateGenerator());
    }

    @Test
    void issuedCertificateVerifiesAgainstTheServedCaForEveryEndpointName() throws Exception {
        ServerCertificate issued = certificates.issue(List.of("floci-oci-redis-abc", "localhost"));

        X509Certificate leaf = parse(issued.certificatePem());
        X509Certificate ca = parse(certificates.caPem());
        assertEquals(certificates.caPem(), issued.caPem());

        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        CertPath path = factory.generateCertPath(List.of(leaf));
        PKIXParameters parameters = new PKIXParameters(Set.of(new TrustAnchor(ca, null)));
        parameters.setRevocationEnabled(false);
        CertPathValidator.getInstance("PKIX").validate(path, parameters);

        List<String> names = subjectAlternativeNames(leaf);
        assertTrue(names.containsAll(List.of("floci-oci-redis-abc", "localhost", "127.0.0.1", "host.docker.internal")),
                names.toString());
        assertEquals("CN=floci-oci-redis-abc", leaf.getSubjectX500Principal().getName());
        assertEquals(-1, leaf.getBasicConstraints(), "a server certificate is not a CA");
        assertNotNull(leaf.getExtensionValue("2.5.29.35"), "authority key identifier");
        assertNotNull(leaf.getExtensionValue("2.5.29.14"), "subject key identifier");
        assertTrue(issued.privateKeyPem().contains("PRIVATE KEY"));
    }

    @Test
    void theCaHasASubjectKeyIdentifierThatTheLeafsAuthorityKeyIdentifierNames() throws Exception {
        ServerCertificate issued = certificates.issue(List.of("floci-oci-redis-abc"));
        X509Certificate ca = parse(certificates.caPem());
        X509Certificate leaf = parse(issued.certificatePem());

        byte[] subjectKeyId = SubjectKeyIdentifier.getInstance(JcaX509ExtensionUtils.parseExtensionValue(
                ca.getExtensionValue(Extension.subjectKeyIdentifier.getId()))).getKeyIdentifier();
        byte[] authorityKeyId = AuthorityKeyIdentifier.getInstance(JcaX509ExtensionUtils.parseExtensionValue(
                leaf.getExtensionValue(Extension.authorityKeyIdentifier.getId()))).getKeyIdentifier();
        assertArrayEquals(subjectKeyId, authorityKeyId);
    }

    /**
     * The chain passes OpenSSL's strict verification, which rejects a CA without a Subject Key
     * Identifier and a leaf without an Authority Key Identifier. Runs where an OpenSSL 3 or later
     * binary is on the PATH; LibreSSL has no equivalent check.
     */
    @Test
    void theChainPassesOpensslStrictVerification(@TempDir Path dir) throws Exception {
        assumeTrue(openssl3(), "no OpenSSL 3 or later binary on the PATH");
        ServerCertificate issued = certificates.issue(List.of("floci-oci-redis-abc"));
        Path ca = Files.writeString(dir.resolve("ca.pem"), issued.caPem());
        Path leaf = Files.writeString(dir.resolve("leaf.pem"), issued.certificatePem());

        Process verify = new ProcessBuilder("openssl", "verify", "-x509_strict", "-purpose", "sslserver",
                "-CAfile", ca.toString(), leaf.toString()).redirectErrorStream(true).start();
        String output = new String(verify.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(verify.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, verify.exitValue(), output);
    }

    private static boolean openssl3() {
        try {
            Process version = new ProcessBuilder("openssl", "version").redirectErrorStream(true).start();
            String output = new String(version.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!version.waitFor(10, TimeUnit.SECONDS) || !output.startsWith("OpenSSL ")) {
                return false;
            }
            return Integer.parseInt(output.substring("OpenSSL ".length()).split("\\.")[0]) >= 3;
        } catch (Exception expected) {
            // No openssl binary: the strict check is skipped.
            return false;
        }
    }

    @Test
    void theProcessCaStaysTheSameAcrossCertificates() {
        String first = certificates.issue(List.of("a")).caPem();
        String second = certificates.issue(List.of("b")).caPem();

        assertEquals(first, second);
        assertEquals(first, certificates.caPem());
    }

    @Test
    void withSelfSignedHttpsTheEmulatorCertificateIsTheCa(@TempDir Path persistent) throws Exception {
        CertificateGenerator generator = new CertificateGenerator();
        CertificateGenerator.GeneratedCertificate selfSigned = generator.generateSelfSignedCertificate(
                "localhost", List.of("127.0.0.1"), KeyAlgorithm.RSA_2048);
        Path dir = TlsConfigSource.selfSignedDir(persistent.toString());
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(TlsConfigSource.SELF_SIGNED_CERT_NAME), selfSigned.certificatePem());
        Files.writeString(dir.resolve(TlsConfigSource.SELF_SIGNED_KEY_NAME), selfSigned.privateKeyPem());
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.tls().enabled()).thenReturn(true);
        when(config.tls().selfSigned()).thenReturn(true);
        when(config.tls().certPath()).thenReturn(Optional.empty());
        when(config.tls().keyPath()).thenReturn(Optional.empty());
        when(config.storage().persistentPath()).thenReturn(persistent.toString());
        SidecarCertificates emulatorCa = new SidecarCertificates(config, generator);

        ServerCertificate issued = emulatorCa.issue(List.of("floci-oci-redis-abc"));

        assertEquals(selfSigned.certificatePem(), emulatorCa.caPem());
        X509Certificate ca = parse(selfSigned.certificatePem());
        X509Certificate leaf = parse(issued.certificatePem());
        leaf.verify(ca.getPublicKey());
        assertEquals(ca.getSubjectX500Principal(), leaf.getIssuerX500Principal());
    }

    @Test
    void sansPutTheLoopbackNamesFirstAndDropBlanksAndDuplicates() {
        assertEquals(List.of("localhost", "127.0.0.1", "host.docker.internal", "redis-1"),
                SidecarCertificates.sans(List.of("redis-1", "localhost", " ")));
    }

    private static X509Certificate parse(String pem) throws Exception {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
    }

    private static List<String> subjectAlternativeNames(X509Certificate certificate) throws Exception {
        Collection<List<?>> names = certificate.getSubjectAlternativeNames();
        return names.stream().map(name -> String.valueOf(name.get(1))).toList();
    }
}
