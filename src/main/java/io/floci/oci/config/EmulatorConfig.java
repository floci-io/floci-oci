package io.floci.oci.config;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

@ConfigMapping(prefix = "floci-oci")
public interface EmulatorConfig {

    @WithDefault("4599")
    int port();

    @WithDefault("http://localhost:4599")
    String baseUrl();

    /**
     * When set, overrides the hostname in base-url for URLs returned in API responses.
     * This is needed in multi-container Docker setups where "localhost" in the response
     * URL would resolve to the wrong container.
     *
     * Example: FLOCI_OCI_HOSTNAME=floci-oci
     */
    Optional<String> hostname();

    /**
     * Returns the effective base URL, taking hostname and TLS into account.
     * If hostname is set, replaces the host in baseUrl with it.
     * If TLS is enabled, switches the scheme from http:// to https://.
     */
    default String effectiveBaseUrl() {
        String url = hostname()
                .map(h -> baseUrl().replaceFirst("://[^:/]+(:\\d+)?", "://" + h + "$1"))
                .orElse(baseUrl());
        if (tls().enabled() && url.startsWith("http://")) {
            url = "https://" + url.substring(7);
        }
        return url;
    }

    @WithDefault("us-ashburn-1")
    String defaultRegion();

    /** OCI realm key used when minting OCIDs (oc1 = the commercial realm). */
    @WithDefault("oc1")
    String defaultRealm();

    /** Tenancy OCID used when a request carries no parseable Authorization signature. */
    @WithDefault("ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000")
    String defaultTenancyId();

    /**
     * The Object Storage namespace for the emulated tenancy. Real tenancies get an opaque
     * assigned namespace; the emulator uses a deterministic, configurable one and accepts
     * any namespace on read.
     */
    @WithDefault("floci-local")
    String defaultNamespace();

    @WithDefault("2048")
    int maxRequestSize();

    StorageConfig storage();

    DnsConfig dns();

    AuthConfig auth();

    SecurityConfig security();

    ServicesConfig services();

    DockerConfig docker();

    InitHooksConfig initHooks();

    TlsConfig tls();

    interface DnsConfig {
        /**
         * Additional hostname suffixes the embedded DNS server will resolve to the emulator's
         * container IP, alongside the primary {@code floci-oci.hostname}.
         *
         * Via environment variable (comma-separated for multiple values):
         * FLOCI_OCI_DNS_EXTRA_SUFFIXES=objectstorage.example.internal
         */
        Optional<List<String>> extraSuffixes();

        /**
         * When {@code true} (default), the configured {@link #containerFallbackServers()} are
         * appended after the embedded DNS to every spawned container's {@code HostConfig.Dns},
         * so public hostnames still resolve if the embedded forwarder cannot answer.
         */
        @WithDefault("true")
        boolean containerFallbackEnabled();

        /**
         * Ordered list of public DNS resolvers used both as the fallback upstream for the
         * embedded DNS forwarder and (when {@link #containerFallbackEnabled()}) as the
         * secondary resolvers injected into spawned containers.
         */
        @WithDefault("8.8.8.8,8.8.4.4")
        List<String> containerFallbackServers();

        /**
         * When floci-oci runs on the host (not in a container), the loopback UDP port the embedded
         * DNS server listens on, so tools on the host can query it ({@code dig @127.0.0.1 -p 5354}).
         * Unset (the default) starts no listener on the host. Ignored inside a container, which
         * serves port 53.
         */
        OptionalInt hostPort();
    }

    interface SecurityConfig {
        Optional<List<String>> extraCorsAllowedOrigins();

        Optional<List<String>> extraCorsAllowedHeaders();

        Optional<List<String>> extraCorsExposeHeaders();

        @WithDefault("false")
        boolean disableCorsHeaders();

        /**
         * Whether to grant Private Network Access preflights (respond with
         * {@code Access-Control-Allow-Private-Network: true}) when the browser asks.
         * Off by default: it lets a public origin reach the private network, so it
         * must be opted into explicitly.
         */
        @WithDefault("false")
        boolean corsAllowPrivateNetwork();
    }

    interface StorageConfig {
        /** Supported modes: memory, persistent, hybrid, wal. */
        @WithDefault("memory")
        String mode();

        @WithDefault("./data")
        String persistentPath();

        /** The path on the host machine where data is stored. Useful for Docker-in-Docker. */
        @WithDefault("${floci-oci.storage.persistent-path}")
        String hostPersistentPath();

        /**
         * When {@code true}, named volumes are removed immediately after a child container stops
         * on resource delete. In {@code memory} storage mode volumes are always removed regardless
         * of this flag. Defaults to {@code false} to match real OCI behaviour (data survives delete).
         */
        @WithDefault("false")
        boolean pruneVolumesOnDelete();

        WalConfig wal();

        /**
         * Per-service storage overrides keyed by storage key, e.g.
         * {@code floci-oci.storage.services.objectstorage.mode=wal}. Services without an
         * entry inherit the global {@link #mode()} and the default flush interval.
         */
        Map<String, ServiceStorageConfig> services();
    }

    interface ServiceStorageConfig {
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface WalConfig {
        @WithDefault("30000")
        long compactionIntervalMs();
    }

    interface AuthConfig {
        /**
         * When {@code true}, requests without a structurally valid OCI Signature
         * {@code Authorization} header are rejected with 401 NotAuthenticated. Whether the signature
         * itself is checked is {@link #signatureVerification()}.
         */
        @WithDefault("false")
        boolean requireSignature();

        /**
         * Whether OCI request signatures are verified. {@code off}: parsed for tenancy and user only.
         * {@code known-keys}: security tokens, and API keys that were uploaded or are trusted, must
         * verify; an unknown API key passes unverified. {@code strict}: every API key must be known and
         * verify, and OCIR {@code docker login} takes an Identity auth token as its password. A failure is
         * 401 NotAuthenticated.
         */
        @WithDefault("off")
        SignatureVerificationMode signatureVerification();

        /**
         * PEM files whose RSA key verifies any API-key keyId with its fingerprint, whatever tenancy and
         * user it names: how the first {@code UploadApiKey} is signed in {@code strict} mode. A private key
         * file is accepted too; only its public half is used.
         */
        Optional<List<String>> trustedPublicKeys();

        /**
         * Whether IAM {@code Deny} policy statements are evaluated. {@code false}: policies are stored and
         * every request is allowed. {@code true}: a request that a deny statement matches is refused, in the
         * services that report their operations to the policy evaluator. {@code Allow} statements are never
         * evaluated.
         */
        @WithDefault("false")
        boolean policyEnforcement();
    }

    interface ServicesConfig {
        /** Optional shared Docker network for sidecar containers. */
        Optional<String> dockerNetwork();

        IdentityServiceConfig identity();

        ObjectStorageServiceConfig objectstorage();

        QueueServiceConfig queue();

        KmsServiceConfig kms();

        VaultServiceConfig vault();

        StreamingServiceConfig streaming();

        FunctionsServiceConfig functions();

        OkeServiceConfig oke();

        OrganizationsServiceConfig organizations();

        GovernanceRulesServiceConfig governancerules();

        PsqlServiceConfig psql();

        MysqlServiceConfig mysql();

        DatabaseServiceConfig database();

        RedisServiceConfig redis();

        RecoveryServiceConfig recovery();

        EventsServiceConfig events();

        NotificationsServiceConfig notifications();

        MonitoringServiceConfig monitoring();

        LoggingServiceConfig logging();

        NosqlServiceConfig nosql();
        DnsServiceConfig dns();

        NetworkingServiceConfig networking();

        ArtifactsServiceConfig artifacts();

        ContainerInstancesServiceConfig containerinstances();

        ApiGatewayServiceConfig apigateway();

        LoadBalancerServiceConfig loadbalancer();

        ComputeServiceConfig compute();

        interface IdentityServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface ObjectStorageServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /** How often object lifecycle policies run. */
            @WithDefault("60")
            long lifecycleSweepIntervalSeconds();
        }

        interface QueueServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface EventsServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface NotificationsServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface LoggingServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface NosqlServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /** Seconds between sweeps that delete rows whose time to live has passed. */
            @WithDefault("60")
            int ttlSweepIntervalSeconds();
        }

        interface DnsServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface MonitoringServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /** Seconds between alarm evaluations; OCI evaluates alarms once per minute. */
            @WithDefault("60")
            int alarmEvaluationIntervalSeconds();
        }

        interface NetworkingServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface ApiGatewayServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface ArtifactsServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When {@code true}, no registry container is started: repositories and the container
             * configuration work fully, image lists are empty and the {@code /v2/} data plane answers
             * 503. The only container toggle for this service. Env: FLOCI_OCI_SERVICES_ARTIFACTS_MOCK
             */
            @WithDefault("false")
            boolean mock();

            /** The Docker Distribution image backing the OCIR data plane. */
            @WithDefault("registry:2")
            String registryImage();

            @WithDefault("5200")
            int registryBasePort();

            @WithDefault("5299")
            int registryMaxPort();
        }

        interface ContainerInstancesServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When true, no Docker containers are started: container instances are management-plane
             * only and become ACTIVE at once. Env: FLOCI_OCI_SERVICES_CONTAINERINSTANCES_MOCK.
             */
            @WithDefault("false")
            boolean mock();

            /** The image of the container that holds each container instance's network namespace. */
            @WithDefault("registry.k8s.io/pause:3.10")
            String pauseImage();

            /**
             * The image of the helper container that runs the HTTP and TCP health checks inside a
             * container instance's network namespace. It needs {@code wget}, {@code nc} and
             * {@code sleep}.
             */
            @WithDefault("busybox:1.36")
            String helperImage();
        }

        interface LoadBalancerServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When true, listeners bind no host port and no health check runs: load balancers are
             * management-plane only and health reads UNKNOWN. Env: FLOCI_OCI_SERVICES_LOADBALANCER_MOCK.
             */
            @WithDefault("false")
            boolean mock();

            /** First host port a listener binds; each listener gets its own. */
            @WithDefault("14080")
            int listenerBasePort();

            /** Last host port a listener binds. */
            @WithDefault("14179")
            int listenerMaxPort();

            /** Whether HTTP listeners keep connections to their backends open between requests. */
            @WithDefault("true")
            boolean backendKeepAlive();

            /** How long an idle pooled backend connection stays open, in seconds; 0 keeps it open. */
            @WithDefault("60")
            int backendKeepAliveTimeoutSeconds();
        }

        interface ComputeServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When true, no Docker containers are started: instances are management-plane only and
             * are RUNNING at once. Env: FLOCI_OCI_SERVICES_COMPUTE_MOCK.
             */
            @WithDefault("false")
            boolean mock();

            /** The Docker image of an Oracle Linux instance; {version} is the image's major version. */
            @WithDefault("oraclelinux:{version}")
            String oracleLinuxImage();

            /** The Docker image of an Ubuntu instance; {version} is the release, e.g. 24.04. */
            @WithDefault("ubuntu:{version}")
            String ubuntuImage();

            /** First host port published for an instance's SSH port 22. */
            @WithDefault("12200")
            int sshBasePort();

            @WithDefault("12299")
            int sshMaxPort();

            /** Whether 169.254.169.254 answers inside each instance (adds NET_ADMIN, never privileged mode). */
            @WithDefault("true")
            boolean metadataProxy();

            /** How long the user_data script of an instance may run. */
            @WithDefault("600")
            int userDataTimeoutSeconds();

            /** How long a TERMINATED instance stays readable before it is forgotten. */
            @WithDefault("3600")
            long terminatedRetentionSeconds();
        }

        interface PsqlServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When true, no Docker containers are started: DB systems are management-plane only
             * and become ACTIVE at once. Env: FLOCI_OCI_SERVICES_PSQL_MOCK.
             */
            @WithDefault("false")
            boolean mock();

            /** Postgres image; {@code {major}} is replaced with the major of the DB system's dbVersion. */
            @WithDefault("postgres:{major}-alpine")
            String image();

            /** First host port published for a DB system's PostgreSQL endpoint. */
            @WithDefault("15432")
            int basePort();

            /** Last host port published for a DB system's PostgreSQL endpoint. */
            @WithDefault("15531")
            int maxPort();

            /** How long a DB system may take to accept connections before it is marked FAILED. */
            @WithDefault("120")
            int readyTimeoutSeconds();
        }

        interface MysqlServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When true, no Docker containers are started: DB systems are management-plane only
             * and become ACTIVE at once. Env: FLOCI_OCI_SERVICES_MYSQL_MOCK.
             */
            @WithDefault("false")
            boolean mock();

            /** MySQL image; {@code {version}} is replaced with the DB system's mysqlVersion, e.g. 8.4.4. */
            @WithDefault("mysql:{version}")
            String image();

            /** First host port published for a DB system's MySQL endpoint. */
            @WithDefault("13306")
            int basePort();

            /** Last host port published for a DB system's MySQL endpoint. */
            @WithDefault("13405")
            int maxPort();

            /** How long a DB system may take to accept connections before it is marked FAILED. */
            @WithDefault("180")
            int readyTimeoutSeconds();
        }

        interface DatabaseServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When true, no Docker containers are started: Autonomous Databases are
             * management-plane only and become AVAILABLE at once. When false, each database runs
             * in its own Autonomous Database Free container (about 12 GB image, about 4 GB of
             * memory per database). Env: FLOCI_OCI_SERVICES_DATABASE_MOCK.
             */
            @WithDefault("false")
            boolean mock();

            /** The Autonomous Database Free image each real database runs. */
            @WithDefault("container-registry.oracle.com/database/adb-free:26.11.3.1-26ai")
            String image();

            /** First host port published for a database's mTLS listener. */
            @WithDefault("11522")
            int basePort();

            /** Last host port published for a database's mTLS listener. */
            @WithDefault("11621")
            int maxPort();

            /** How long a database may take to become healthy before it is marked UNAVAILABLE. */
            @WithDefault("600")
            int readyTimeoutSeconds();
        }

        interface RecoveryServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface RedisServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When true, no Docker containers are started: OCI Cache clusters are
             * management-plane only and become ACTIVE at once. Env: FLOCI_OCI_SERVICES_REDIS_MOCK.
             */
            @WithDefault("false")
            boolean mock();

            /** Image for VALKEY_* clusters; {@code {version}} is replaced with 7.2 or 8.1. */
            @WithDefault("valkey/valkey:{version}-alpine")
            String valkeyImage();

            /** Image for REDIS_7_0 and V7_0_5 clusters; {@code {version}} is replaced with 7.0 or 7.0.5. */
            @WithDefault("redis:{version}-alpine")
            String redisImage();

            /** First host port published for a cluster (or shard) endpoint: 6379, the port clients assume. */
            @WithDefault("6379")
            int basePort();

            /** Last host port published for a cluster's endpoint. */
            @WithDefault("6478")
            int maxPort();

            /** How long a cluster may take to serve clients before it is marked FAILED. */
            @WithDefault("60")
            int readyTimeoutSeconds();
        }

        interface OrganizationsServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface GovernanceRulesServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface KmsServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface VaultServiceConfig {
            @WithDefault("true")
            boolean enabled();
        }

        interface StreamingServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When true, no Docker containers are started: streams keep their messages in
             * floci-oci's own storage and pools have no Kafka endpoint. When false, each stream
             * pool runs a Redpanda broker that is its streams' log and serves Kafka clients.
             * Env: FLOCI_OCI_SERVICES_STREAMING_MOCK.
             */
            @WithDefault("false")
            boolean mock();

            /** The Redpanda image each stream pool's broker runs. */
            @WithDefault("redpandadata/redpanda:v24.2.7")
            String kafkaImage();

            /** First host port published for a stream pool's Kafka endpoint. */
            @WithDefault("19092")
            int kafkaBasePort();

            /** Last host port published for a stream pool's Kafka endpoint. */
            @WithDefault("19191")
            int kafkaMaxPort();

            /** How long a stream pool's broker may take to start before the pool is marked FAILED. */
            @WithDefault("60")
            int readyTimeoutSeconds();
        }

        interface FunctionsServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When {@code true}, no Docker containers are started: the management plane
             * works fully and invocations return a synthetic body. The only container
             * toggle for this service. Env: FLOCI_OCI_SERVICES_FUNCTIONS_MOCK
             */
            @WithDefault("false")
            boolean mock();

            /** The Fn Project server image backing real invocations. */
            @WithDefault("fnproject/fnserver:0.3.770")
            String serverImage();

            @WithDefault("8085")
            int serverBasePort();

            @WithDefault("8095")
            int serverMaxPort();

            @WithDefault("120")
            int startupTimeoutSeconds();
        }

        interface OkeServiceConfig {
            @WithDefault("true")
            boolean enabled();

            /**
             * When {@code true}, no k3s Docker sidecar containers are started.
             * Env: FLOCI_OCI_SERVICES_OKE_MOCK
             */
            @WithDefault("false")
            boolean mock();

            @WithDefault("rancher/k3s:v1.30.1-k3s1")
            String defaultImage();

            @WithDefault("6443")
            int apiServerBasePort();

            @WithDefault("6543")
            int apiServerMaxPort();

            /**
             * User credentials in the {@code CreateKubeconfig} YAML. {@code exec} (real OKE token
             * version 2.0.0) runs {@code oci ce cluster generate-token}; {@code token} embeds the
             * cluster's static bearer token, for clients without the oci CLI.
             * Env: FLOCI_OCI_SERVICES_OKE_KUBECONFIG_AUTH
             */
            @WithDefault("exec")
            String kubeconfigAuth();

            /**
             * The API server address {@code endpoints.kubernetes} and the kubeconfig advertise.
             * {@code host} is {@code https://127.0.0.1:<hostPort>}, for clients on the Docker host;
             * {@code network} is the k3s sidecar's container name on floci-oci's Docker network, for
             * clients in other containers on it. {@code network} applies only when floci-oci itself
             * runs in a container, and falls back to {@code host} otherwise.
             * Env: FLOCI_OCI_SERVICES_OKE_ENDPOINT_MODE
             */
            @WithDefault("host")
            String endpointMode();

            /**
             * How long a real-mode cluster may stay CREATING before the k3s API answers; past it
             * the cluster and its work request go FAILED.
             * Env: FLOCI_OCI_SERVICES_OKE_READY_TIMEOUT_SECONDS
             */
            @WithDefault("300")
            int readyTimeoutSeconds();
        }
    }

    interface InitHooksConfig {
        @WithDefault("/bin/sh")
        String shellExecutable();

        @WithDefault("2")
        long shutdownGracePeriodSeconds();

        @WithDefault("30")
        long timeoutSeconds();
    }

    /**
     * Optional TLS configuration for enabling HTTPS on the emulator.
     * Both HTTP and HTTPS are served simultaneously via protocol sniffing.
     */
    interface TlsConfig {
        /** Enable TLS/HTTPS on the server. Env: FLOCI_OCI_TLS_ENABLED */
        @WithDefault("false")
        boolean enabled();

        /** Path to PEM certificate file. Env: FLOCI_OCI_TLS_CERT_PATH */
        Optional<String> certPath();

        /** Path to PEM private key file. Env: FLOCI_OCI_TLS_KEY_PATH */
        Optional<String> keyPath();

        /**
         * Auto-generate a self-signed certificate when no cert-path/key-path provided.
         * The generated files are persisted to {@code {storage.persistent-path}/tls/}
         * and reused across restarts. Env: FLOCI_OCI_TLS_SELF_SIGNED
         */
        @WithDefault("true")
        boolean selfSigned();

        /**
         * Additional port the TLS proxy binds for clients that assume OCI lives on 443,
         * alongside the public {@link EmulatorConfig#port()}. Set to {@code 0} to disable
         * the extra binding. Env: FLOCI_OCI_TLS_HTTPS_PORT
         */
        @WithDefault("443")
        int httpsPort();
    }

    /**
     * Configuration for Docker container management shared across all services
     * that spawn Docker containers.
     */
    interface DockerConfig {
        /** Maximum size of each container log file before rotation (json-file max-size format). */
        @WithDefault("10m")
        String logMaxSize();

        /** Maximum number of rotated log files to retain per container. */
        @WithDefault("3")
        String logMaxFile();

        /** Unix socket or TCP URL for the Docker daemon (e.g. unix:///var/run/docker.sock). */
        @WithDefault("unix:///var/run/docker.sock")
        String dockerHost();

        /**
         * How a sidecar's published port is addressed in the endpoints handed to clients.
         *
         * <p>{@code auto}: {@code localhost} and the published port when floci-oci runs on the
         * host, the container's name and internal port when it runs in a container.
         * {@code published}: always the Docker daemon's host and the published port. Use it when
         * the daemon is remote (docker-in-docker, a daemon on another machine), or when clients
         * run on the host while floci-oci runs in a container.
         */
        @WithDefault("auto")
        DockerEndpointMode endpointMode();

        /**
         * Optional override for the address at which spawned containers reach the emulator.
         * When empty it is auto-detected (container IP inside Docker, host.docker.internal
         * on the host).
         */
        Optional<String> hostOverride();

        /**
         * Optional namespace inserted into emulator-managed child container and volume names.
         * Useful when multiple emulator processes share one Docker daemon.
         */
        Optional<String> resourceNamespace();

        /**
         * Optional registry/repository base for every Docker image the emulator launches.
         */
        Optional<String> imageRegistryBase();

        /**
         * How long one image pull may take before it fails. Large sidecar images (several GB) need
         * more than the default on a slow connection.
         */
        @WithDefault("300")
        int imagePullTimeoutSeconds();

        /**
         * Path to a directory containing Docker's config.json (e.g. /root/.docker).
         */
        Optional<String> dockerConfigPath();

        /**
         * Explicit credentials for private Docker registries.
         */
        @WithDefault("")
        List<RegistryCredential> registryCredentials();

        interface RegistryCredential {
            /** Registry hostname (e.g. myregistry.example.com). */
            String server();

            String username();

            String password();
        }
    }

    enum DockerEndpointMode {
        AUTO,
        PUBLISHED
    }

    enum SignatureVerificationMode {
        OFF,
        KNOWN_KEYS,
        STRICT
    }
}
