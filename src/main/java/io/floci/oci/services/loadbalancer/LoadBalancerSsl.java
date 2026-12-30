package io.floci.oci.services.loadbalancer;

import io.floci.oci.core.common.OciException;
import io.floci.oci.core.tls.PemMaterial;
import io.floci.oci.services.loadbalancer.model.StoredCertificate;

import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Certificate bundles and the {@code sslConfiguration} of a listener, checked and put in their wire shape. */
final class LoadBalancerSsl {

    static final String CERTIFICATE_NAME = "certificateName";
    static final String CIPHER_SUITE_NAME = "cipherSuiteName";
    static final String PROTOCOLS = "protocols";
    static final String VERIFY_PEER = "verifyPeerCertificate";
    static final String VERIFY_DEPTH = "verifyDepth";
    static final String TLS_13 = "TLSv1.3";

    private static final List<String> SUPPORTED_PROTOCOLS = List.of("TLSv1", "TLSv1.1", "TLSv1.2", TLS_13);
    /** SslConfigurationDetails.protocols: "If this field is not specified, TLSv1.2 is the default". */
    private static final List<String> DEFAULT_PROTOCOLS = List.of("TLSv1.2");
    private static final List<String> SERVER_ORDER_PREFERENCES = List.of("ENABLED", "DISABLED");
    /** What the OCI Terraform provider sends when verify_depth is not set. The API names no default (inferred). */
    static final int DEFAULT_VERIFY_DEPTH = 5;
    /** CertificateDetails.certificateName: "only alphanumeric characters, dashes, and underscores". */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]+");

    private LoadBalancerSsl() {
    }

    /** A bundle from CreateCertificateDetails or CertificateDetails, whose only required field is the name. */
    static StoredCertificate certificate(Map<String, Object> details) {
        String name = LoadBalancerService.requireString(details, CERTIFICATE_NAME);
        if (!NAME.matcher(name).matches()) {
            throw OciException.invalidParameter("Invalid certificateName: only alphanumeric characters, dashes and "
                    + "underscores are allowed");
        }
        String publicCertificate = LoadBalancerService.string(details, "publicCertificate");
        String caCertificate = LoadBalancerService.string(details, "caCertificate");
        String privateKey = LoadBalancerService.string(details, "privateKey");
        List<X509Certificate> chain = publicCertificate == null ? List.of()
                : certificates("publicCertificate", publicCertificate);
        if (caCertificate != null) {
            certificates("caCertificate", caCertificate);
        }
        StoredCertificate certificate = new StoredCertificate();
        certificate.setCertificateName(name);
        certificate.setPublicCertificate(publicCertificate);
        certificate.setCaCertificate(caCertificate);
        if (privateKey != null) {
            certificate.setPrivateKey(PemMaterial.toPem(
                    privateKey(privateKey, LoadBalancerService.string(details, "passphrase"), chain)));
        }
        return certificate;
    }

    private static List<X509Certificate> certificates(String field, String pem) {
        try {
            return PemMaterial.certificates(pem);
        } catch (GeneralSecurityException e) {
            throw OciException.invalidParameter("Invalid " + field + ": " + e.getMessage());
        }
    }

    private static PrivateKey privateKey(String pem, String passphrase, List<X509Certificate> chain) {
        try {
            PrivateKey key = PemMaterial.privateKey(pem, passphrase);
            if (!chain.isEmpty() && !PemMaterial.isPair(key, chain.getFirst().getPublicKey())) {
                throw OciException.invalidParameter("privateKey does not match the first certificate in "
                        + "publicCertificate");
            }
            return key;
        } catch (GeneralSecurityException e) {
            throw OciException.invalidParameter("Invalid privateKey or passphrase: " + e.getMessage());
        }
    }

    /** The SslConfiguration a listener reads back from SslConfigurationDetails, its defaults filled in. */
    static Map<String, Object> listenerConfiguration(String listenerName, Map<String, Object> details,
                                                     Map<String, StoredCertificate> certificates) {
        for (String field : List.of("certificateIds", "trustedCertificateAuthorityIds")) {
            if (details.get(field) instanceof Collection<?> ids && !ids.isEmpty()) {
                throw OciException.notImplemented("sslConfiguration." + field + " needs the Certificates service, "
                        + "which floci-oci does not emulate; use certificateName");
            }
        }
        String certificateName = LoadBalancerService.string(details, CERTIFICATE_NAME);
        if (certificateName == null) {
            throw OciException.missingParameter("Missing required parameter: sslConfiguration.certificateName");
        }
        StoredCertificate certificate = certificates.get(certificateName);
        if (certificate == null) {
            throw OciException.invalidParameter("Listener " + listenerName + ": certificate " + certificateName
                    + " does not exist in this load balancer");
        }
        if (certificate.getPublicCertificate() == null || certificate.getPrivateKey() == null) {
            throw OciException.invalidParameter("Listener " + listenerName + ": certificate " + certificateName
                    + " has no publicCertificate or no privateKey, which a listener needs to terminate SSL");
        }
        boolean verifyPeer = Boolean.TRUE.equals(LoadBalancerService.bool(details, VERIFY_PEER));
        if (verifyPeer && certificate.getCaCertificate() == null) {
            throw OciException.invalidParameter("Listener " + listenerName + ": verifyPeerCertificate needs a "
                    + "caCertificate in certificate " + certificateName);
        }
        Integer verifyDepth = LoadBalancerService.integer(details, VERIFY_DEPTH);
        if (verifyDepth != null && verifyDepth < 0) {
            throw OciException.invalidParameter("verifyDepth must not be negative");
        }
        Map<String, Object> configuration = new LinkedHashMap<>();
        configuration.put(VERIFY_PEER, verifyPeer);
        configuration.put(VERIFY_DEPTH, verifyDepth != null ? verifyDepth : DEFAULT_VERIFY_DEPTH);
        configuration.put(PROTOCOLS, protocols(details.get(PROTOCOLS)));
        configuration.put(CIPHER_SUITE_NAME, cipherSuiteName(details));
        String serverOrder = LoadBalancerService.string(details, "serverOrderPreference");
        if (serverOrder != null) {
            if (!SERVER_ORDER_PREFERENCES.contains(serverOrder)) {
                throw OciException.invalidParameter("Invalid serverOrderPreference: " + serverOrder
                        + "; expected ENABLED or DISABLED");
            }
            configuration.put("serverOrderPreference", serverOrder);
        }
        configuration.put(CERTIFICATE_NAME, certificateName);
        Boolean resumption = LoadBalancerService.bool(details, "hasSessionResumption");
        if (resumption != null) {
            configuration.put("hasSessionResumption", resumption);
        }
        return configuration;
    }

    private static List<String> protocols(Object value) {
        if (value == null) {
            return DEFAULT_PROTOCOLS;
        }
        if (!(value instanceof Collection<?> items)) {
            throw OciException.invalidParameter("Invalid protocols: expected a list");
        }
        List<String> protocols = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof String protocol) || !SUPPORTED_PROTOCOLS.contains(protocol)) {
                throw OciException.invalidParameter("Invalid protocols: " + item + "; expected any of "
                        + SUPPORTED_PROTOCOLS);
            }
            protocols.add(protocol);
        }
        return protocols.isEmpty() ? DEFAULT_PROTOCOLS : protocols;
    }

    private static String cipherSuiteName(Map<String, Object> details) {
        String name = LoadBalancerService.string(details, CIPHER_SUITE_NAME);
        if (name == null) {
            return LoadBalancerCipherSuites.DEFAULT;
        }
        if (!LoadBalancerCipherSuites.names().contains(name)) {
            throw OciException.invalidParameter("Cipher suite " + name + " does not exist in this load balancer and "
                    + "is not one of Oracle's predefined ones; floci-oci does not emulate custom cipher suites");
        }
        return name;
    }

    /**
     * "If you plan to use TLS v1.3 protocol with either a backend set or a listener on the same load balancer, you
     * can't use the predefined cipher suite oci-wider-compatible-ssl-cipher-suite-v1" (Cipher Suites for Load
     * Balancers). The error code is inferred.
     */
    static void requireSuitesFitTls13(Collection<Map<String, Object>> configurations) {
        boolean tls13 = configurations.stream().anyMatch(ssl -> ((Collection<?>) ssl.get(PROTOCOLS)).contains(TLS_13));
        if (tls13 && configurations.stream()
                .anyMatch(ssl -> LoadBalancerCipherSuites.WIDER_COMPATIBLE.equals(ssl.get(CIPHER_SUITE_NAME)))) {
            throw OciException.invalidParameter("A load balancer with a TLSv1.3 listener cannot use cipher suite "
                    + LoadBalancerCipherSuites.WIDER_COMPATIBLE);
        }
    }
}
