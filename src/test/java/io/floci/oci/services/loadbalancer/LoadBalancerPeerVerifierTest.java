package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.tls.CertificateGenerator.GeneratedCertificate;
import io.floci.oci.core.tls.PemMaterial;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import static org.junit.jupiter.api.Assertions.*;

/** The depths Oracle documents: 1 for a client certificate and its root, 2 with an intermediate certificate. */
class LoadBalancerPeerVerifierTest {

    private static GeneratedCertificate root;
    private static GeneratedCertificate intermediate;

    @BeforeAll
    static void issue() throws Exception {
        root = LoadBalancerTestCertificates.authority("client-root");
        intermediate = LoadBalancerTestCertificates.intermediate("client-intermediate", root);
    }

    private static X509Certificate[] chain(String pem) throws CertificateException {
        return PemMaterial.certificates(pem).toArray(X509Certificate[]::new);
    }

    private static void verify(String trusted, int depth, String chain) throws CertificateException {
        LoadBalancerPeerVerifier.create(trusted, depth).checkClientTrusted(chain(chain), "RSA");
    }

    @Test
    void aCertificateOfTheRootHasDepthOne() throws Exception {
        String client = LoadBalancerTestCertificates.issue("client", root).certificatePem();

        verify(root.certificatePem(), 1, client);
        verify(root.certificatePem(), 1, client + root.certificatePem());
        assertThrows(CertificateException.class, () -> verify(root.certificatePem(), 0, client));
    }

    @Test
    void anIntermediateCertificateAddsOne() throws Exception {
        String client = LoadBalancerTestCertificates.issue("client", intermediate).certificatePem();

        verify(root.certificatePem(), 2, client + intermediate.certificatePem());
        verify(root.certificatePem() + intermediate.certificatePem(), 2, client);
        assertThrows(CertificateException.class,
                () -> verify(root.certificatePem(), 1, client + intermediate.certificatePem()));
        assertThrows(CertificateException.class,
                () -> verify(root.certificatePem() + intermediate.certificatePem(), 1, client));
    }

    @Test
    void aRootSentAboveTheTrustedIntermediateDoesNotCount() throws Exception {
        String client = LoadBalancerTestCertificates.issue("client", intermediate).certificatePem();

        verify(intermediate.certificatePem(), 1, client + intermediate.certificatePem());
        verify(intermediate.certificatePem(), 1,
                client + intermediate.certificatePem() + root.certificatePem());
    }

    @Test
    void aTrustedSelfSignedCertificateHasDepthZero() throws Exception {
        verify(root.certificatePem(), 0, root.certificatePem());
    }

    @Test
    void aCertificateOfAnotherRootIsRefused() {
        GeneratedCertificate sameName = LoadBalancerTestCertificates.authority("client-root");
        String client = LoadBalancerTestCertificates.issue("client", sameName).certificatePem();

        assertThrows(CertificateException.class, () -> verify(root.certificatePem(), 5, client));
    }
}
