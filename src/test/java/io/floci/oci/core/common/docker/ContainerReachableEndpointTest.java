package io.floci.oci.core.common.docker;

import io.floci.core.docker.DockerHostResolver;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.dns.EmbeddedDnsServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContainerReachableEndpointTest {

    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
    private final DockerHostResolver dockerHost = mock(DockerHostResolver.class);
    private final EmbeddedDnsServer dns = mock(EmbeddedDnsServer.class);

    @BeforeEach
    void setUp() {
        when(config.tls()).thenReturn(tls);
        when(config.port()).thenReturn(4599);
        when(config.hostname()).thenReturn(Optional.empty());
        when(dns.getServerIp()).thenReturn(Optional.empty());
        when(dockerHost.resolve()).thenReturn("172.17.0.2");
    }

    private String baseUrl(int httpPort) {
        return new ContainerReachableEndpoint(config, dockerHost, dns, httpPort).baseUrl();
    }

    @Test
    void baseUrl_mappedOrMissingPortInBaseUrl_usesTheListeningPort() {
        for (String advertised : new String[] {"http://localhost:4811", "http://oci.example.com"}) {
            when(config.baseUrl()).thenReturn(advertised);
            assertEquals("http://172.17.0.2:4599", baseUrl(4599), advertised);
        }
    }

    @Test
    void baseUrl_httpPortOverridden_usesIt() {
        assertEquals("http://172.17.0.2:8080", baseUrl(8080));
    }

    @Test
    void baseUrl_tlsEnabled_usesThePublicPort() {
        when(tls.enabled()).thenReturn(true);
        assertEquals("http://172.17.0.2:4599", baseUrl(4510));
    }

    @Test
    void baseUrl_embeddedDnsRunning_usesTheHostname() {
        when(dns.getServerIp()).thenReturn(Optional.of("172.17.0.2"));
        when(config.hostname()).thenReturn(Optional.of("floci-oci"));
        assertEquals("http://floci-oci:4599", baseUrl(4599));
    }
}
