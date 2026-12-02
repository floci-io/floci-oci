package io.floci.oci.core.tls;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.config.TlsConfigSource;
import io.floci.oci.core.tls.CertificateGenerator.GeneratedCertificate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Server certificates for sidecars that terminate TLS themselves (an OCI Cache node), issued by
 * one CA a client trusts, which {@code GET /_floci/sidecar-ca} serves.
 *
 * <ul>
 *   <li>floci-oci HTTPS on with its self-signed certificate: that certificate is a CA, so it
 *       issues the sidecar certificates too, and a client that trusts {@code /_floci/tls-cert}
 *       trusts the sidecars. It is kept under {@code {persistent-path}/tls}, so it survives
 *       restarts.</li>
 *   <li>Otherwise (HTTPS off, or a certificate of the user's whose CA key floci-oci does not
 *       hold): a CA generated once per process and never written to disk.</li>
 * </ul>
 */
@ApplicationScoped
public class SidecarCertificates {

    private static final Logger LOG = Logger.getLogger(SidecarCertificates.class);

    /** Names every certificate carries besides the sidecar's own: how clients on the Docker host reach it. */
    private static final List<String> COMMON_HOSTS = List.of("localhost", "127.0.0.1", "host.docker.internal");
    private static final String PROCESS_CA_NAME = "floci-oci sidecar CA";

    /**
     * @param certificatePem the server certificate, in PEM
     * @param privateKeyPem  its private key, in PEM
     * @param caPem          the CA certificate a client trusts to verify it
     */
    public record ServerCertificate(String certificatePem, String privateKeyPem, String caPem) {
    }

    private record Authority(String certificatePem, String privateKeyPem) {
    }

    private final EmulatorConfig config;
    private final CertificateGenerator generator;
    private Authority processAuthority;

    @Inject
    public SidecarCertificates(EmulatorConfig config, CertificateGenerator generator) {
        this.config = config;
        this.generator = generator;
    }

    /** A server certificate valid for {@code hosts} and the loopback names, under the active CA. */
    public synchronized ServerCertificate issue(Collection<String> hosts) {
        List<String> sans = sans(hosts);
        Authority authority = authority();
        String commonName = sans.size() > COMMON_HOSTS.size() ? sans.get(COMMON_HOSTS.size()) : sans.getFirst();
        GeneratedCertificate issued = generator.issueCertificate(commonName, sans, KeyAlgorithm.EC_prime256v1,
                authority.certificatePem(), authority.privateKeyPem());
        return new ServerCertificate(issued.certificatePem(), issued.privateKeyPem(), authority.certificatePem());
    }

    /** The CA certificate, in PEM, that every sidecar certificate is issued by. */
    public synchronized String caPem() {
        return authority().certificatePem();
    }

    /** The loopback names, then {@code hosts}, without duplicates or blanks. */
    static List<String> sans(Collection<String> hosts) {
        Set<String> all = new LinkedHashSet<>(COMMON_HOSTS);
        for (String host : hosts) {
            if (host != null && !host.isBlank()) {
                all.add(host);
            }
        }
        return new ArrayList<>(all);
    }

    private Authority authority() {
        return emulatorAuthority().orElseGet(this::processAuthority);
    }

    private Authority processAuthority() {
        if (processAuthority == null) {
            GeneratedCertificate ca = generator.generateSelfSignedCertificate(PROCESS_CA_NAME, List.of(),
                    KeyAlgorithm.EC_prime256v1);
            processAuthority = new Authority(ca.certificatePem(), ca.privateKeyPem());
            LOG.info("TLS: generated an in-memory CA for sidecar certificates, served at /_floci/sidecar-ca");
        }
        return processAuthority;
    }

    /** floci-oci's own self-signed HTTPS certificate and its key, when HTTPS runs on them. */
    private Optional<Authority> emulatorAuthority() {
        EmulatorConfig.TlsConfig tls = config.tls();
        boolean userCertificate = tls.certPath().filter(p -> !p.isBlank()).isPresent()
                && tls.keyPath().filter(p -> !p.isBlank()).isPresent();
        if (!tls.enabled() || userCertificate || !tls.selfSigned()) {
            return Optional.empty();
        }
        Path dir = TlsConfigSource.selfSignedDir(config.storage().persistentPath());
        Path certificate = dir.resolve(TlsConfigSource.SELF_SIGNED_CERT_NAME);
        Path key = dir.resolve(TlsConfigSource.SELF_SIGNED_KEY_NAME);
        if (!Files.isReadable(certificate) || !Files.isReadable(key)) {
            LOG.warnv("TLS: {0} or its key is not readable; sidecars use an in-memory CA instead", certificate);
            return Optional.empty();
        }
        return Optional.of(new Authority(read(certificate), read(key)));
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read TLS material " + file, e);
        }
    }
}
