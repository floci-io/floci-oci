package io.floci.oci.core.common.dns;

import io.floci.core.dns.ContainerDns;
import io.floci.core.dns.DnsPackets;
import io.floci.core.dns.DnsQuery;
import io.floci.core.dns.DnsRecord;
import io.floci.core.dns.DnsResolver;
import io.floci.core.dns.DnsResponse;
import io.floci.core.dns.DnsServer;
import io.floci.core.dns.DnsUpstreams;
import io.floci.core.dns.EmulatorNamesResolver;
import io.floci.core.docker.ContainerDetector;
import io.floci.oci.config.EmulatorConfig;
import io.quarkus.runtime.Startup;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Runs floci-core's embedded DNS server inside the Floci container. It is injected into every
 * spawned container as their DNS resolver.
 *
 * Resolves *.{floci.hostname} (and any configured extra-suffixes) to Floci's own
 * Docker network IP so virtual-hosted S3 URLs (my-bucket.floci:4566) work from
 * inside Lambda containers without requiring wildcard Docker aliases.
 *
 * Names inside a zone a {@link DnsRecordSource} holds (OCI DNS zones) are answered from that source.
 * All other queries are forwarded to the upstream resolvers read from /etc/resolv.conf
 * (Docker's embedded DNS at 127.0.0.11), falling back to the configured public resolvers
 * (floci.dns.container-fallback-servers) so public hostnames still resolve when the
 * resolv.conf resolver does not answer.
 *
 * Only serves containers when Floci detects it is running inside Docker. On the host it listens
 * only when {@code floci-oci.dns.host-port} is set, on loopback, for tools such as
 * {@code dig @127.0.0.1 -p <port>}; names it does not hold are refused there.
 */
@ApplicationScoped
@Startup
public class EmbeddedDnsServer implements DnsResolver, ContainerDns {

    private static final Logger LOG = Logger.getLogger(EmbeddedDnsServer.class);

    private final EmulatorNamesResolver ownNames;
    private final Iterable<DnsRecordSource> recordSources;
    private DnsServer server;

    EmbeddedDnsServer(List<String> suffixes, Iterable<DnsRecordSource> recordSources) {
        this.ownNames = new EmulatorNamesResolver(suffixes);
        this.recordSources = recordSources;
    }

    @Inject
    public EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx,
                             Instance<DnsRecordSource> recordSources) {
        this.ownNames = new EmulatorNamesResolver(EmulatorNamesResolver.configuredSuffixes(config));
        this.recordSources = recordSources;
        OptionalInt hostPort = config.dns().hostPort();
        boolean inContainer = containerDetector.isRunningInContainer();
        if (!inContainer && hostPort.isEmpty()) {
            return;
        }
        try {
            server = new DnsServer(vertx, this, DnsUpstreams.compose(DnsUpstreams.resolvConfNameservers(),
                    config.dns().containerFallbackServers()));
            if (inContainer) {
                if (hostPort.isPresent()) {
                    LOG.info("floci-oci.dns.host-port only applies when floci-oci runs on the host; "
                            + "publish port 53/udp of the floci-oci container instead");
                }
                server.listenForContainers(InetAddress.getLocalHost().getHostAddress());
            } else {
                server.listenForHost(hostPort.getAsInt());
            }
        } catch (Exception e) {
            LOG.warnv("Failed to initialize embedded DNS server: {0}", e.getMessage());
        }
    }

    @Override
    public Optional<String> getServerIp() {
        return server == null ? Optional.empty() : server.containerAddress();
    }

    /**
     * An address query for one of floci-oci's own names is answered first, then the zones it holds, which can publish
     * other types under those names, then what is left of its own names.
     */
    @Override
    public Outcome resolve(DnsQuery query, Client client) {
        Outcome own = ownNames.resolve(query, client);
        if (query.type() == DnsRecord.TYPE_A && own instanceof Answer) {
            return own;
        }
        return resolveFromRecordSources(query.name(), query.type())
                .<Outcome>map(answer -> new Answer(response(answer, query))).orElse(own);
    }

    /** The first source that holds the name answers it; a failing source is skipped. */
    Optional<DnsAnswer> resolveFromRecordSources(String name, int type) {
        for (DnsRecordSource source : recordSources) {
            try {
                Optional<DnsAnswer> answer = source.resolve(name, type);
                if (answer != null && answer.isPresent()) {
                    return answer;
                }
            } catch (RuntimeException e) {
                LOG.debugv("DNS record source {0} failed to resolve {1}: {2}",
                        source.getClass().getSimpleName(), name, e.getMessage());
            }
        }
        return Optional.empty();
    }

    /**
     * An authoritative answer from a record source: each answer record under its own owner name, and the zone's SOA
     * in the authority section whenever the source supplies one. A source supplies it only for a negative answer,
     * which includes a CNAME chain ending at a missing name or one without the asked type: the answer then holds the
     * CNAMEs, and the SOA still gives the negative-cache TTL (RFC 2308 section 2.1).
     */
    static DnsResponse response(DnsAnswer answer, DnsQuery query) {
        List<DnsResponse.Entry> entries = new ArrayList<>();
        for (DnsAnswer.Record record : answer.records()) {
            entry(record.owner(), record.ttlSeconds(), record.data(), query).ifPresent(entries::add);
        }
        DnsAnswer.Authority soa = answer.authority();
        DnsResponse.Entry authority = soa == null ? null
                : entry(soa.zone(), soa.ttlSeconds(), soa.soa(), query).orElse(null);
        int flags = DnsResponse.AUTHORITATIVE | DnsResponse.RECURSION_AVAILABLE
                | DnsResponse.echoedFlags(query) & DnsResponse.RECURSION_DESIRED | answer.responseCode();
        return new DnsResponse(flags, entries, authority);
    }

    /** Empty for a record that has no wire form, so that it does not take the others with it. */
    private static Optional<DnsResponse.Entry> entry(String owner, int ttl, DnsRecord data, DnsQuery query) {
        try {
            data.data();
            if (owner.equalsIgnoreCase(query.name())) {
                return Optional.of(new DnsResponse.Entry(ttl, data));
            }
            DnsPackets.encodeName(owner);
            return Optional.of(new DnsResponse.Entry(owner, ttl, data));
        } catch (IllegalArgumentException e) {
            LOG.debugv("Skipping a DNS record for {0} that cannot be encoded: {1}", owner, e.getMessage());
            return Optional.empty();
        }
    }

    /** The suffixes, for the startup log. */
    @Override
    public String toString() {
        return ownNames.toString();
    }
}
