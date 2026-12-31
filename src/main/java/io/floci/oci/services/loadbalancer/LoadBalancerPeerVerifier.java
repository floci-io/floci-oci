package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.tls.PemMaterial;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

/**
 * Verifies the certificate of a client against the CA certificates of a bundle, over at most {@code verifyDepth}
 * issuers: 1 for a client certificate the root signed, 2 with one intermediate between them
 * (<a href="https://docs.oracle.com/en-us/iaas/Content/Balance/Tasks/managingcertificates.htm">Configuring Peer
 * Certificate Verification</a>).
 */
final class LoadBalancerPeerVerifier implements X509TrustManager {

    private final X509TrustManager delegate;
    private final int verifyDepth;

    private LoadBalancerPeerVerifier(X509TrustManager delegate, int verifyDepth) {
        this.delegate = delegate;
        this.verifyDepth = verifyDepth;
    }

    static LoadBalancerPeerVerifier create(String caCertificates, int verifyDepth) {
        try {
            KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
            trusted.load(null, null);
            for (X509Certificate certificate : PemMaterial.certificates(caCertificates)) {
                trusted.setCertificateEntry("ca-" + trusted.size(), certificate);
            }
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(trusted);
            for (TrustManager manager : factory.getTrustManagers()) {
                if (manager instanceof X509TrustManager x509) {
                    return new LoadBalancerPeerVerifier(x509, verifyDepth);
                }
            }
            throw new IllegalStateException("This JVM has no X.509 trust manager");
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Cannot trust the caCertificate of a certificate bundle", e);
        }
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        delegate.checkClientTrusted(chain, authType);
        int depth = depth(chain);
        if (depth > verifyDepth) {
            throw new CertificateException("The certificate chain has depth " + depth + ", over the verifyDepth of "
                    + verifyDepth);
        }
    }

    /**
     * How many issuers lead from the client's certificate to the last trusted one. Above a trusted certificate only
     * trusted issuers count, so a root the client sends along does not change the depth.
     */
    private int depth(X509Certificate[] chain) {
        List<X509Certificate> trusted = List.of(delegate.getAcceptedIssuers());
        List<X509Certificate> known = new ArrayList<>(trusted);
        known.addAll(List.of(chain));
        int depth = 0;
        X509Certificate current = chain[0];
        while (depth < known.size() && !signed(current, current)) {
            List<X509Certificate> issuers = trusted.contains(current) ? trusted : known;
            X509Certificate issuer = null;
            for (X509Certificate candidate : issuers) {
                if (signed(candidate, current)) {
                    issuer = candidate;
                    break;
                }
            }
            if (issuer == null) {
                break;
            }
            current = issuer;
            depth++;
        }
        return depth;
    }

    /** Whether {@code issuer} signed {@code certificate}; another key under the same name did not. */
    private static boolean signed(X509Certificate issuer, X509Certificate certificate) {
        if (!issuer.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())) {
            return false;
        }
        try {
            certificate.verify(issuer.getPublicKey());
            return true;
        } catch (GeneralSecurityException ignored) {
            return false;
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new CertificateException("Only for the certificates of clients");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return delegate.getAcceptedIssuers();
    }
}
