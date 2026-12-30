package io.floci.oci.services.loadbalancer;

import io.floci.oci.services.loadbalancer.model.StoredCertificate;
import io.floci.oci.services.loadbalancer.model.StoredListener;
import io.floci.oci.services.loadbalancer.model.StoredLoadBalancer;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.TrustOptions;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * What a listener's server socket needs to terminate TLS. Two that are equal need no new socket.
 *
 * @param http2         whether the listener offers HTTP/2 to its clients (ALPN)
 * @param caCertificate what verifies the certificates of clients, or null when they need none
 */
record LoadBalancerListenerTls(String certificate, String privateKey, List<String> protocols, List<String> ciphers,
                               boolean http2, String caCertificate, int verifyDepth) {

    /** The listener's TLS, or null when it has no SSL configuration. */
    static LoadBalancerListenerTls of(StoredLoadBalancer lb, StoredListener listener) {
        Map<String, Object> ssl = listener.getSslConfiguration();
        if (ssl == null) {
            return null;
        }
        StoredCertificate certificate = lb.getCertificates().get(ssl.get(LoadBalancerSsl.CERTIFICATE_NAME).toString());
        boolean verifyPeer = Boolean.TRUE.equals(ssl.get(LoadBalancerSsl.VERIFY_PEER));
        return new LoadBalancerListenerTls(certificate.getPublicCertificate(), certificate.getPrivateKey(),
                ((Collection<?>) ssl.get(LoadBalancerSsl.PROTOCOLS)).stream().map(Object::toString).toList(),
                LoadBalancerCipherSuites.served(ssl.get(LoadBalancerSsl.CIPHER_SUITE_NAME).toString()),
                "HTTP2".equals(listener.getProtocol()),
                verifyPeer ? certificate.getCaCertificate() : null,
                ((Number) ssl.get(LoadBalancerSsl.VERIFY_DEPTH)).intValue());
    }

    void applyTo(NetServerOptions options) {
        options.setSsl(true)
                .setUseAlpn(http2)
                .setKeyCertOptions(new PemKeyCertOptions().addCertValue(Buffer.buffer(certificate))
                        .addKeyValue(Buffer.buffer(privateKey)))
                .setEnabledSecureTransportProtocols(new LinkedHashSet<>(protocols));
        ciphers.forEach(options::addEnabledCipherSuite);
        if (caCertificate != null) {
            options.setClientAuth(ClientAuth.REQUIRED)
                    .setTrustOptions(TrustOptions.wrap(LoadBalancerPeerVerifier.create(caCertificate, verifyDepth)));
        }
    }

    @Override
    public String toString() {
        return "LoadBalancerListenerTls" + protocols;
    }
}
