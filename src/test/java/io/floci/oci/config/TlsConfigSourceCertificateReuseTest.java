package io.floci.oci.config;

import io.floci.oci.core.tls.CertificateGenerator;
import io.floci.oci.core.tls.KeyAlgorithm;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration test for Task 3.6: Certificate reuse logic with metadata checking
 * 
 * This test verifies that TlsConfigSource correctly:
 * 1. Checks metadata before reusing existing certificates
 * 2. Regenerates certificates when configuration changes
 * 3. Regenerates certificates when metadata is missing
 * 4. Reuses certificates when configuration is unchanged
 */
class TlsConfigSourceCertificateReuseTest {

    @TempDir
    Path tempDir;

    @BeforeAll
    static void setupBouncyCastle() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    @AfterEach
    void cleanupSystemProperties() {
        System.clearProperty("floci-oci.hostname");
        System.clearProperty("floci-oci.base-url");
        System.clearProperty("floci-oci.tls.enabled");
        System.clearProperty("floci-oci.tls.self-signed");
        System.clearProperty("floci-oci.storage.persistent-path");
    }

    /**
     * Test that certificate is regenerated when hostname configuration changes
     */
    @Test
    void testCertificateRegeneratedWhenHostnameChanges() throws Exception {
        // Arrange: Generate initial certificate with FLOCI_HOSTNAME=host1
        System.setProperty("floci-oci.hostname", "host1");
        System.setProperty("floci-oci.tls.enabled", "true");
        System.setProperty("floci-oci.tls.self-signed", "true");
        System.setProperty("floci-oci.storage.persistent-path", tempDir.toString());

        // Act: Create TlsConfigSource - this generates the initial certificate
        new TlsConfigSource();

        Path tlsDir = tempDir.resolve("tls");
        Path certFile = tlsDir.resolve("floci-selfsigned.crt");
        Path metadataFile = tlsDir.resolve("floci-selfsigned.metadata.json");

        // Verify initial certificate and metadata exist
        assertTrue(Files.exists(certFile), "Initial certificate should be generated");
        assertTrue(Files.exists(metadataFile), "Initial metadata should be generated");

        // Read initial metadata
        String initialMetadata = Files.readString(metadataFile);
        long initialModifiedTime = Files.getLastModifiedTime(certFile).toMillis();

        // Wait a bit to ensure timestamp difference
        Thread.sleep(100);

        // Change hostname configuration
        System.setProperty("floci-oci.hostname", "host2");

        // Act: Create new TlsConfigSource - should regenerate certificate
        new TlsConfigSource();

        // Assert: Certificate and metadata should be regenerated
        assertTrue(Files.exists(certFile), "Certificate should still exist");
        assertTrue(Files.exists(metadataFile), "Metadata should still exist");

        String newMetadata = Files.readString(metadataFile);
        long newModifiedTime = Files.getLastModifiedTime(certFile).toMillis();

        assertNotEquals(initialMetadata, newMetadata, 
            "Metadata should be updated with new hostname");
        assertTrue(newModifiedTime > initialModifiedTime, 
            "Certificate should be regenerated (newer timestamp)");
        assertTrue(newMetadata.contains("host2"), 
            "New metadata should contain 'host2'");
    }

    /**
     * Test that certificate is regenerated when metadata is missing
     */
    @Test
    void testCertificateRegeneratedWhenMetadataMissing() throws Exception {
        // Arrange: Generate initial certificate
        System.setProperty("floci-oci.hostname", "floci");
        System.setProperty("floci-oci.tls.enabled", "true");
        System.setProperty("floci-oci.tls.self-signed", "true");
        System.setProperty("floci-oci.storage.persistent-path", tempDir.toString());

        // Act: Create TlsConfigSource - this generates the initial certificate
        new TlsConfigSource();

        Path tlsDir = tempDir.resolve("tls");
        Path certFile = tlsDir.resolve("floci-selfsigned.crt");
        Path metadataFile = tlsDir.resolve("floci-selfsigned.metadata.json");

        // Verify initial certificate and metadata exist
        assertTrue(Files.exists(certFile), "Initial certificate should be generated");
        assertTrue(Files.exists(metadataFile), "Initial metadata should be generated");

        long initialModifiedTime = Files.getLastModifiedTime(certFile).toMillis();

        // Delete metadata file to simulate old version
        Files.delete(metadataFile);
        assertFalse(Files.exists(metadataFile), "Metadata should be deleted");

        // Wait a bit to ensure timestamp difference
        Thread.sleep(100);

        // Act: Create new TlsConfigSource - should regenerate certificate
        new TlsConfigSource();

        // Assert: Certificate and metadata should be regenerated
        assertTrue(Files.exists(certFile), "Certificate should still exist");
        assertTrue(Files.exists(metadataFile), "Metadata should be regenerated");

        long newModifiedTime = Files.getLastModifiedTime(certFile).toMillis();
        assertTrue(newModifiedTime > initialModifiedTime, 
            "Certificate should be regenerated when metadata is missing");
    }

    /**
     * Test that certificate is reused when configuration is unchanged
     */
    @Test
    void testCertificateReusedWhenConfigurationUnchanged() throws Exception {
        // Arrange: Generate initial certificate
        System.setProperty("floci-oci.hostname", "floci");
        System.setProperty("floci-oci.tls.enabled", "true");
        System.setProperty("floci-oci.tls.self-signed", "true");
        System.setProperty("floci-oci.storage.persistent-path", tempDir.toString());

        // Act: Create TlsConfigSource - this generates the initial certificate
        new TlsConfigSource();

        Path tlsDir = tempDir.resolve("tls");
        Path certFile = tlsDir.resolve("floci-selfsigned.crt");
        Path metadataFile = tlsDir.resolve("floci-selfsigned.metadata.json");

        // Verify initial certificate and metadata exist
        assertTrue(Files.exists(certFile), "Initial certificate should be generated");
        assertTrue(Files.exists(metadataFile), "Initial metadata should be generated");

        long initialModifiedTime = Files.getLastModifiedTime(certFile).toMillis();
        String initialMetadata = Files.readString(metadataFile);

        // Wait a bit to ensure timestamp difference would be visible if regenerated
        Thread.sleep(100);

        // Act: Create new TlsConfigSource with same configuration - should reuse certificate
        new TlsConfigSource();

        // Assert: Certificate and metadata should NOT be regenerated
        assertTrue(Files.exists(certFile), "Certificate should still exist");
        assertTrue(Files.exists(metadataFile), "Metadata should still exist");

        long newModifiedTime = Files.getLastModifiedTime(certFile).toMillis();
        String newMetadata = Files.readString(metadataFile);

        assertEquals(initialModifiedTime, newModifiedTime, 
            "Certificate should be reused (same timestamp)");
        assertEquals(initialMetadata, newMetadata, 
            "Metadata should be unchanged");
    }

    @Test
    void certificateWithoutSubjectKeyIdentifierIsReplaced() throws Exception {
        System.setProperty("floci-oci.tls.enabled", "true");
        System.setProperty("floci-oci.tls.self-signed", "true");
        System.setProperty("floci-oci.storage.persistent-path", tempDir.toString());
        new TlsConfigSource();
        Path certFile = tempDir.resolve("tls").resolve("floci-selfsigned.crt");
        Path keyFile = tempDir.resolve("tls").resolve("floci-selfsigned.key");
        assertTrue(TlsConfigSource.usableAsTrustAnchor(certFile), "a generated certificate is a usable trust anchor");

        String[] legacy = selfSignedWithoutSubjectKeyIdentifier();
        Files.writeString(certFile, legacy[0]);
        Files.writeString(keyFile, legacy[1]);
        assertFalse(TlsConfigSource.usableAsTrustAnchor(certFile), "no Subject Key Identifier, not usable");

        new TlsConfigSource();

        assertNotEquals(legacy[0], Files.readString(certFile), "the certificate was regenerated");
        X509Certificate regenerated = new CertificateGenerator().parseCertificate(Files.readString(certFile));
        assertNotNull(regenerated.getExtensionValue(Extension.subjectKeyIdentifier.getId()));
    }

    @Test
    void generatedSelfSignedCertificatesCarryASubjectKeyIdentifier() {
        X509Certificate certificate = new CertificateGenerator().parseCertificate(new CertificateGenerator()
                .generateSelfSignedCertificate("localhost", List.of(), KeyAlgorithm.EC_prime256v1).certificatePem());

        assertNotNull(certificate.getExtensionValue(Extension.subjectKeyIdentifier.getId()));
        assertTrue(certificate.getBasicConstraints() >= 0);
    }

    /** A self-signed CA as older floci-oci versions wrote it: no Subject Key Identifier. Certificate, then key. */
    private static String[] selfSignedWithoutSubjectKeyIdentifier() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        X500Name name = new X500Name("CN=localhost");
        Instant now = Instant.now();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(name, BigInteger.ONE,
                Date.from(now), Date.from(now.plus(1, ChronoUnit.DAYS)), name, keyPair.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(
                builder.build(new JcaContentSignerBuilder("SHA256WithRSA").build(keyPair.getPrivate())));
        return new String[]{pem(certificate), pem(keyPair.getPrivate())};
    }

    private static String pem(Object object) throws Exception {
        StringWriter out = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(out)) {
            writer.writeObject(object);
        }
        return out.toString();
    }

    /**
     * Test that certificate is regenerated when base URL hostname changes
     */
    @Test
    void testCertificateRegeneratedWhenBaseUrlChanges() throws Exception {
        // Arrange: Generate initial certificate with FLOCI_BASE_URL=https://host1:4566
        System.setProperty("floci-oci.base-url", "https://host1:4566");
        System.setProperty("floci-oci.tls.enabled", "true");
        System.setProperty("floci-oci.tls.self-signed", "true");
        System.setProperty("floci-oci.storage.persistent-path", tempDir.toString());

        // Act: Create TlsConfigSource - this generates the initial certificate
        new TlsConfigSource();

        Path tlsDir = tempDir.resolve("tls");
        Path certFile = tlsDir.resolve("floci-selfsigned.crt");
        Path metadataFile = tlsDir.resolve("floci-selfsigned.metadata.json");

        // Verify initial certificate and metadata exist
        assertTrue(Files.exists(certFile), "Initial certificate should be generated");
        assertTrue(Files.exists(metadataFile), "Initial metadata should be generated");

        String initialMetadata = Files.readString(metadataFile);
        long initialModifiedTime = Files.getLastModifiedTime(certFile).toMillis();

        // Wait a bit to ensure timestamp difference
        Thread.sleep(100);

        // Change base URL hostname
        System.setProperty("floci-oci.base-url", "https://host2:4566");

        // Act: Create new TlsConfigSource - should regenerate certificate
        new TlsConfigSource();

        // Assert: Certificate and metadata should be regenerated
        assertTrue(Files.exists(certFile), "Certificate should still exist");
        assertTrue(Files.exists(metadataFile), "Metadata should still exist");

        String newMetadata = Files.readString(metadataFile);
        long newModifiedTime = Files.getLastModifiedTime(certFile).toMillis();

        assertNotEquals(initialMetadata, newMetadata, 
            "Metadata should be updated with new hostname");
        assertTrue(newModifiedTime > initialModifiedTime, 
            "Certificate should be regenerated (newer timestamp)");
        assertTrue(newMetadata.contains("host2"), 
            "New metadata should contain 'host2'");
    }
}
