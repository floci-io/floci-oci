package io.floci.oci.core.common.docker;

import io.floci.core.dns.EmulatorNamesResolver;
import io.floci.core.docker.DockerHostResolver;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.dns.EmbeddedDnsServer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Computes the Floci base URL reachable from <em>inside</em> a Lambda container.
 *
 * <p>When the embedded DNS server is active, Lambda containers have it wired as their
 * resolver and can reach Floci by the configured hostname (or the default DNS suffix).
 * Otherwise we fall back to the raw Docker host address (e.g. {@code host.docker.internal}
 * or the bridge IP) resolved by {@link DockerHostResolver}.
 *
 * <p>This is the address that must back any URL handed to a Lambda for a callback —
 * most notably the {@code ResponseURL} a CloudFormation custom resource PUTs its result to.
 * Extracted from {@code ContainerLauncher} so both the launcher and the CloudFormation
 * provisioner share one definition of "how a container reaches Floci".
 *
 * <p>Shared code: floci-core has this class too. Replace this copy once {@code floci-core.version} includes it, see
 * <a href="https://github.com/floci-io/floci-oci/issues/275">#275</a>.
 */
@ApplicationScoped
public class ContainerReachableEndpoint {

    private final EmulatorConfig config;
    private final DockerHostResolver dockerHostResolver;
    private final EmbeddedDnsServer embeddedDnsServer;
    private final int httpPort;

    @Inject
    public ContainerReachableEndpoint(EmulatorConfig config,
                                      DockerHostResolver dockerHostResolver,
                                      EmbeddedDnsServer embeddedDnsServer,
                                      @ConfigProperty(name = "quarkus.http.port") int httpPort) {
        this.config = config;
        this.dockerHostResolver = dockerHostResolver;
        this.embeddedDnsServer = embeddedDnsServer;
        this.httpPort = httpPort;
    }

    /**
     * The Floci {@code http://host:port} base URL reachable from inside a Lambda container.
     *
     * <p>The port is the one floci-oci listens on. The port in {@code base-url} is for clients on the host, so it
     * differs under a port mapping such as {@code -p 4811:4599} and may be absent. With TLS enabled the HTTP server
     * moves to an internal port on the loopback interface, and the TLS proxy listens on {@code port} instead.
     */
    public String baseUrl() {
        int flociPort = config.tls().enabled() ? config.port() : httpPort;
        String flociHostname = embeddedDnsServer.getServerIp().isPresent()
                ? config.hostname().orElse(EmulatorNamesResolver.DEFAULT_SUFFIX)
                : dockerHostResolver.resolve();
        return "http://" + flociHostname + ":" + flociPort;
    }
}
