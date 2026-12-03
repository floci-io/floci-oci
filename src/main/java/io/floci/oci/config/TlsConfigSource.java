package io.floci.oci.config;

import io.floci.oci.core.common.JacksonConfig;
import io.floci.oci.core.tls.CertificateGenerator;
import io.floci.oci.core.tls.KeyAlgorithm;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A MicroProfile {@link ConfigSource} that dynamically provides Quarkus TLS/SSL
 * configuration when {@code floci-oci.tls.enabled=true}.
 *
 * <p>
 * This runs <em>before</em> the Quarkus HTTP server starts, which is critical
 * because Quarkus reads {@code quarkus.http.ssl.*} properties during server
 * initialization. A CDI {@code @Startup} bean or {@code StartupEvent} observer
 * would be too late.
 *
 * <p>
 * When TLS is enabled with self-signed mode, the certificate is generated
 * using the ACM {@link CertificateGenerator} and persisted under
 * {@code {persistent-path}/tls/} for reuse across restarts.
 *
 * <p>
 * Both HTTP and HTTPS are served simultaneously (LocalStack parity).
 */
public class TlsConfigSource implements ConfigSource {

    /** floci-oci's default port, the {@code @WithDefault} of {@code EmulatorConfig.port()}. */
    static final String DEFAULT_PORT = "4599";

    private static final Logger LOG = Logger.getLogger(TlsConfigSource.class);

    public static final String SELF_SIGNED_CERT_NAME = "floci-selfsigned.crt";
    public static final String SELF_SIGNED_KEY_NAME = "floci-selfsigned.key";
    private static final String SELF_SIGNED_METADATA_NAME = "floci-selfsigned.metadata.json";
    private static final String TLS_DIR = "tls";
    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();

    // host.docker.internal: how Lambda containers reach Floci when it runs on the host (not in a container).
    private static final List<String> DEFAULT_SAN_HOSTNAMES = List.of(
            "localhost", "127.0.0.1", "0.0.0.0", "*.localhost",
            "localhost.floci.io", "*.localhost.floci.io", "host.docker.internal");

    private final Map<String, String> properties = new HashMap<>();

    public TlsConfigSource() {
        String enabled = resolveProperty("floci-oci.tls.enabled", "false");
        if (!"true".equalsIgnoreCase(enabled)) {
            LOG.debug("TLS disabled — TlsConfigSource inactive");
            return;
        }

        // BouncyCastle may not be registered yet — this ConfigSource runs before CDI (@Startup beans)
        // and before quarkus-security's runtime provider registration. Register it up front so BOTH
        // certificate parsing (usableAsTrustAnchor/parseCertificate) and generation work; otherwise
        // parseCertificate fails "no such provider: BC", usableAsTrustAnchor returns false, and the persisted
        // self-signed certificate is needlessly regenerated on every restart.
        ensureBouncyCastleRegistered();

        String certPath = resolveProperty("floci-oci.tls.cert-path", "");
        String keyPath = resolveProperty("floci-oci.tls.key-path", "");
        String selfSigned = resolveProperty("floci-oci.tls.self-signed", "true");
        String persistentPath = resolveProperty("floci-oci.storage.persistent-path", "./data");

        if (!certPath.isBlank() && !keyPath.isBlank()) {
            validateFileExists(certPath, "TLS certificate");
            validateFileExists(keyPath, "TLS private key");
            LOG.infov("TLS: using user-provided certificate: {0}", certPath);
        } else if ("true".equalsIgnoreCase(selfSigned)) {
            Path tlsDir = selfSignedDir(persistentPath);
            Path certFile = tlsDir.resolve(SELF_SIGNED_CERT_NAME);
            Path keyFile = tlsDir.resolve(SELF_SIGNED_KEY_NAME);

            // Check if certificate files exist and configuration hasn't changed
            if (Files.exists(certFile) && Files.exists(keyFile)) {
                // Extract current hostname configuration
                List<String> customHostnames = extractCustomHostnames();
                List<String> currentHostnames = new ArrayList<>();
                currentHostnames.addAll(DEFAULT_SAN_HOSTNAMES);
                currentHostnames.addAll(customHostnames);
                
                // Regenerate when the hostname config changed, or when the existing certificate
                // cannot serve as a trust anchor: a legacy non-self-signed cert (issuer != subject),
                // or one without a Subject Key Identifier, which strict OpenSSL clients reject as a
                // CA. An upgrade must replace both.
                if (hostnameConfigChanged(tlsDir, currentHostnames) || !usableAsTrustAnchor(certFile)) {
                    generateSelfSignedCert(tlsDir, certFile, keyFile);
                } else {
                    // Configuration unchanged - reuse existing certificate
                    LOG.infov("TLS: reusing existing self-signed certificate: {0}", certFile);
                }
            } else {
                // Certificate files don't exist - generate new certificate
                generateSelfSignedCert(tlsDir, certFile, keyFile);
            }

            certPath = certFile.toAbsolutePath().toString();
            keyPath = keyFile.toAbsolutePath().toString();
        } else {
            throw new IllegalStateException(
                    "TLS enabled but no certificate provided and self-signed generation disabled. "
                            + "Set FLOCI_OCI_TLS_CERT_PATH + FLOCI_OCI_TLS_KEY_PATH, or enable FLOCI_OCI_TLS_SELF_SIGNED.");
        }

        properties.put("quarkus.http.ssl.certificate.files", certPath);
        properties.put("quarkus.http.ssl.certificate.key-files", keyPath);
        // When TLS is enabled, Quarkus HTTP and HTTPS run on internal ports.
        // A TlsProxyServer (NetServer) listens on the public floci-oci port (4599 by default)
        // and does protocol detection to route HTTP and HTTPS to the correct backend.
        properties.put("quarkus.http.insecure-requests", "enabled");
        properties.put("quarkus.http.host", "127.0.0.1");
        properties.put("quarkus.http.port", "4510");
        properties.put("quarkus.http.ssl-port", "4511");

        LOG.infov("TLS: HTTPS enabled — proxy will listen on port {0} (HTTP+HTTPS), cert={1}",
                publicPort(), certPath);
    }

    /** The public port the TLS proxy listens on, as configured, or floci-oci's default 4599. */
    static String publicPort() {
        return resolveProperty("floci-oci.port", DEFAULT_PORT);
    }

    /** Where the self-signed certificate and its key are kept: {@code {persistent-path}/tls}. */
    public static Path selfSignedDir(String persistentPath) {
        return Path.of(persistentPath, TLS_DIR);
    }

    @Override
    public int getOrdinal() {
        // Higher than application.yml (250) so TLS properties take precedence
        return 300;
    }

    @Override
    public Set<String> getPropertyNames() {
        return properties.keySet();
    }

    @Override
    public String getValue(String propertyName) {
        return properties.get(propertyName);
    }

    @Override
    public String getName() {
        return "FlociTlsConfigSource";
    }

    /**
     * Resolves a property from system properties or environment variables.
     * Environment variable names follow the MicroProfile convention:
     * {@code floci-oci.tls.enabled} → {@code FLOCI_OCI_TLS_ENABLED}.
     */
    private static String resolveProperty(String key, String defaultValue) {
        // 1. System property (highest priority)
        String value = System.getProperty(key);
        if (value != null && !value.isBlank())
            return value;

        // 2. Environment variable (underscore + uppercase)
        String envKey = key.replace('.', '_').replace('-', '_').toUpperCase();
        value = System.getenv(envKey);
        if (value != null && !value.isBlank())
            return value;

        return defaultValue;
    }

    private static void ensureBouncyCastleRegistered() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    private void generateSelfSignedCert(Path tlsDir, Path certFile, Path keyFile) {
        try {
            Files.createDirectories(tlsDir);
            ensureBouncyCastleRegistered();

            // Extract custom hostnames and combine with defaults
            List<String> customHostnames = extractCustomHostnames();
            List<String> allSans = new ArrayList<>();
            allSans.addAll(DEFAULT_SAN_HOSTNAMES);
            allSans.addAll(customHostnames);

            CertificateGenerator gen = new CertificateGenerator();
            CertificateGenerator.GeneratedCertificate generated = gen.generateSelfSignedCertificate(
                    "localhost",
                    allSans,
                    KeyAlgorithm.RSA_2048);

            Files.writeString(certFile, generated.certificatePem());
            Files.writeString(keyFile, generated.privateKeyPem());

            LOG.infov("TLS: generated self-signed certificate: {0}", certFile);

            // Persist metadata for change detection on restart
            persistMetadata(tlsDir, allSans);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write self-signed TLS certificate", e);
        }
    }

    private static void validateFileExists(String path, String description) {
        if (!Files.isReadable(Path.of(path))) {
            throw new IllegalStateException(
                    description + " file not found or not readable: " + path);
        }
    }

    /**
     * Returns {@code true} if the certificate at {@code certFile} is genuinely self-signed
     * (issuer == subject) and carries a Subject Key Identifier, and is therefore usable as a trust
     * anchor, also by strict OpenSSL clients and as the issuer of sidecar certificates. Legacy Floci
     * certs carried a cosmetic Amazon issuer DN, and older self-signed ones no Subject Key
     * Identifier; both return {@code false} here, triggering regeneration on upgrade.
     */
    static boolean usableAsTrustAnchor(Path certFile) {
        try {
            X509Certificate cert = new CertificateGenerator().parseCertificate(Files.readString(certFile));
            return cert.getIssuerX500Principal().equals(cert.getSubjectX500Principal())
                    && cert.getExtensionValue(Extension.subjectKeyIdentifier.getId()) != null;
        } catch (Exception e) {
            LOG.warnv("TLS: could not inspect existing certificate ({0}); regenerating", e.getMessage());
            return false;
        }
    }

    /**
     * Extracts custom hostnames from FLOCI_OCI_HOSTNAME and FLOCI_OCI_BASE_URL configuration.
     * Filters out default values like "localhost" and "127.0.0.1".
     * Returns a deduplicated list of custom hostnames.
     *
     * @return List of custom hostnames (may be empty if no custom hostnames configured)
     */
    private List<String> extractCustomHostnames() {
        Set<String> hostnames = new LinkedHashSet<>();

        // Extract from FLOCI_OCI_HOSTNAME
        String hostname = resolveProperty("floci-oci.hostname", "");
        if (!hostname.isBlank() && !isDefaultHostname(hostname)) {
            hostnames.add(hostname);
            LOG.debugv("TLS: extracted hostname from floci-oci.hostname: {0}", hostname);
        }

        // Extract from FLOCI_OCI_BASE_URL
        String baseUrl = resolveProperty("floci-oci.base-url", "http://localhost:4599");
        try {
            URI uri = new URI(baseUrl);
            String host = uri.getHost();
            if (host != null && !isDefaultHostname(host)) {
                hostnames.add(host);
                LOG.debugv("TLS: extracted hostname from floci-oci.base-url: {0}", host);
            }
        } catch (URISyntaxException e) {
            LOG.warnv("TLS: failed to parse base URL for hostname extraction: {0}", baseUrl);
        }

        List<String> result = new ArrayList<>(hostnames);
        if (!result.isEmpty()) {
            LOG.infov("TLS: detected custom hostnames: {0}", result);
        }
        return result;
    }

    /**
     * Checks if a hostname is a default value that should be filtered out.
     *
     * @param hostname The hostname to check
     * @return true if the hostname is a default value (localhost, 127.0.0.1, 0.0.0.0)
     */
    private boolean isDefaultHostname(String hostname) {
        return hostname.equals("localhost") 
            || hostname.equals("127.0.0.1") 
            || hostname.equals("0.0.0.0");
    }

    /**
     * Persists certificate metadata to enable change detection on restart.
     * Writes metadata to {tls-dir}/floci-selfsigned.metadata.json.
     * 
     * @param tlsDir The TLS directory where metadata should be written
     * @param hostnames List of hostnames included in the certificate SANs
     */
    private void persistMetadata(Path tlsDir, List<String> hostnames) {
        Path metadataFile = tlsDir.resolve(SELF_SIGNED_METADATA_NAME);
        try {
            String version = resolveFlociVersion();
            CertificateMetadata metadata = CertificateMetadata.create(hostnames, version);
            
            String json = OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(metadata);
            
            Files.writeString(metadataFile, json);
            LOG.debugv("TLS: persisted certificate metadata: {0}", metadataFile);
        } catch (JacksonException | IOException e) {
            // Log warning but don't fail startup - metadata is for optimization, not critical
            LOG.warnv("TLS: failed to write certificate metadata (will regenerate on next restart): {0}", e.getMessage());
        }
    }

    /**
     * Resolves the Floci version from environment variable or defaults to "dev".
     * 
     * @return Floci version string
     */
    private static String resolveFlociVersion() {
        String env = System.getenv("FLOCI_OCI_VERSION");
        if (env != null && !env.isBlank()) {
            return env;
        }
        return "dev";
    }

    /**
     * Checks if the hostname configuration has changed since the last certificate generation.
     * Loads the metadata file and compares the hostnames with the current configuration.
     * 
     * @param tlsDir The TLS directory where metadata file is stored
     * @param currentHostnames List of hostnames from current configuration
     * @return true if configuration changed or metadata missing, false if same
     */
    private boolean hostnameConfigChanged(Path tlsDir, List<String> currentHostnames) {
        Path metadataFile = tlsDir.resolve(SELF_SIGNED_METADATA_NAME);
        
        // If metadata doesn't exist, trigger regeneration
        if (!Files.exists(metadataFile)) {
            LOG.infov("TLS: metadata file missing, regenerating certificate to ensure correctness");
            return true;
        }
        
        try {
            // Load and parse metadata file
            String json = Files.readString(metadataFile);
            CertificateMetadata metadata = OBJECT_MAPPER.readValue(json, CertificateMetadata.class);
            
            List<String> previousHostnames = metadata.getHostnames();
            if (previousHostnames == null) {
                LOG.warnv("TLS: metadata file has no hostnames field, regenerating certificate");
                return true;
            }
            
            // Compare hostnames (order-independent)
            Set<String> previousSet = new LinkedHashSet<>(previousHostnames);
            Set<String> currentSet = new LinkedHashSet<>(currentHostnames);
            
            if (!previousSet.equals(currentSet)) {
                LOG.infov("TLS: hostname configuration changed, regenerating certificate");
                LOG.debugv("TLS: previous hostnames: {0}", previousHostnames);
                LOG.debugv("TLS: current hostnames: {0}", currentHostnames);
                return true;
            }
            
            // Configuration unchanged
            LOG.debugv("TLS: hostname configuration unchanged, reusing certificate");
            return false;
            
        } catch (JacksonException | IOException e) {
            // Handle read/parse failures gracefully - trigger regeneration
            LOG.warnv("TLS: failed to read metadata file (will regenerate certificate): {0}", e.getMessage());
            return true;
        }
    }
}
