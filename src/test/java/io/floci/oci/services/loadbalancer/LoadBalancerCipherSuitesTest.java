package io.floci.oci.services.loadbalancer;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LoadBalancerCipherSuitesTest {

    @Test
    void openSslNamesMapToJsseNames() {
        assertEquals("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
                LoadBalancerCipherSuites.jsseName("ECDHE-RSA-AES128-GCM-SHA256"));
        assertEquals("TLS_DHE_RSA_WITH_AES_256_CBC_SHA256", LoadBalancerCipherSuites.jsseName("DHE-RSA-AES256-SHA256"));
        assertEquals("TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA",
                LoadBalancerCipherSuites.jsseName("ECDHE-ECDSA-AES256-SHA"));
        assertEquals("TLS_RSA_WITH_AES_128_CBC_SHA", LoadBalancerCipherSuites.jsseName("AES128-SHA"));
        assertEquals("TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
                LoadBalancerCipherSuites.jsseName("ECDHE-RSA-CHACHA20-POLY1305"));
        assertEquals("TLS_AES_128_GCM_SHA256", LoadBalancerCipherSuites.jsseName("TLS_AES_128_GCM_SHA256"));
    }

    @Test
    void theDefaultSuiteIsServedWholeAndInOrder() {
        assertEquals(List.of("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256",
                "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384",
                "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384", "TLS_DHE_RSA_WITH_AES_256_CBC_SHA256",
                "TLS_DHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_DHE_RSA_WITH_AES_128_CBC_SHA256"),
                LoadBalancerCipherSuites.served(LoadBalancerCipherSuites.DEFAULT));
    }

    /** An empty list would leave the socket on the ciphers of the JVM. */
    @Test
    void everyPredefinedSuiteHasACipherThisJvmServes() {
        assertEquals(16, LoadBalancerCipherSuites.names().size());
        for (String name : LoadBalancerCipherSuites.names()) {
            assertFalse(LoadBalancerCipherSuites.served(name).isEmpty(), name);
        }
    }
}
