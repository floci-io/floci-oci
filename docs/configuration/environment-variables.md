# Environment Variables

All configuration lives under the `floci-oci.*` prefix; every property maps to an
`FLOCI_OCI_*` environment variable via the standard MicroProfile Config rules
(dots and dashes become underscores, uppercase).

See [Shared Core Settings](shared-core.md) for canonical keys, legacy aliases and duration units.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_OCI_JACKSON_MAX_STRING_LENGTH` | `100000000` | JSON string-length limit for core-configured request mappers; ordinary standalone mappers keep their own limits. Separate from HTTP request-body limits. See [Shared Core Settings](shared-core.md#jackson-string-length) |
| `FLOCI_OCI_PORT` | `4599` | Listen port |
| `FLOCI_OCI_BASE_URL` | `http://localhost:4599` | Base URL used in returned URLs |
| `FLOCI_OCI_HOSTNAME` | – | Overrides the hostname in returned URLs (multi-container setups) |
| `FLOCI_OCI_DEFAULT_REGION` | `us-ashburn-1` | Home region given to a tenancy the first time it is seen, which is also where its requests land when the `Host` names no OCI region |
| `FLOCI_OCI_DEFAULT_REALM` | `oc1` | Realm key for OCIDs when the region is not a known OCI region; known regions use their own realm (e.g. `uk-gov-london-1` is `oc4`) |
| `FLOCI_OCI_DEFAULT_TENANCY_ID` | `ocid1.tenancy.oc1..flocilocal…` | Tenancy used for unsigned requests |
| `FLOCI_OCI_DEFAULT_NAMESPACE` | `floci-local` | Object Storage namespace |
| `FLOCI_OCI_MAX_REQUEST_SIZE` | `2048` | Max request body size in MB |
| `FLOCI_OCI_STORAGE_MODE` | `memory` | `memory`, `persistent`, `hybrid`, or `wal` |
| `FLOCI_OCI_STORAGE_PERSISTENT_PATH` | `./data` | Where persisted state is written |
| `FLOCI_OCI_AUTH_REQUIRE_SIGNATURE` | `false` | Reject unsigned requests with 401. `/health`, `/_floci/*`, the deprecated `/_floci-oci/*`, pre-authenticated requests (`/p/*`) and the OCIR registry protocol (`/v2/*` and its token endpoint) are always exempt, and so is an unsigned CORS preflight (`OPTIONS` with `Origin` and `Access-Control-Request-Method`) |
| `FLOCI_OCI_AUTH_SIGNATURE_VERIFICATION` | `off` | Verify OCI request signatures: `off` (keyId parsed only), `known-keys` (security tokens and uploaded or trusted API keys must verify; unknown API keys pass unverified) or `strict` (every API key must be known and verify, a security token must have a trusted issuer, and OCIR `docker login` takes an Identity auth token as its password). Failures are `401 NotAuthenticated`. See [Request signing](../services/identity.md#request-signing) |
| `FLOCI_OCI_AUTH_TRUSTED_PUBLIC_KEYS` | – | Comma-separated PEM files (public, or unencrypted private) whose key verifies any keyId with that key's fingerprint, whatever tenancy and user it names. Bootstraps the first `UploadApiKey` in `strict` mode, where the same keys are the trusted issuers of user session tokens. An unreadable file stops startup |
| `FLOCI_OCI_SECURITY_EXTRA_CORS_ALLOWED_ORIGINS` | – | Comma-separated browser origins (`http://localhost:3000`) that get CORS headers and preflight answers; `*` allows any origin. Empty leaves CORS off |
| `FLOCI_OCI_TLS_ENABLED` | `false` | Serve HTTPS + HTTP on the same port |
| `FLOCI_OCI_TLS_HTTPS_PORT` | `443` | Extra HTTPS binding for clients that assume 443 (0 disables) |
| `FLOCI_OCI_DNS_HOST_PORT` | – | When floci-oci runs on the host, the embedded DNS server also answers on `127.0.0.1:<port>` (for example `dig @127.0.0.1 -p 5354 app.example.internal`). It refuses names it does not hold instead of forwarding them. Ignored in a container, where it serves port 53 to the sidecars |
| `FLOCI_OCI_SERVICES_IDENTITY_ENABLED` | `true` | Enable/disable Identity |
| `FLOCI_OCI_SERVICES_OBJECTSTORAGE_ENABLED` | `true` | Enable/disable Object Storage |
| `FLOCI_OCI_SERVICES_OBJECTSTORAGE_LIFECYCLE_SWEEP_INTERVAL_SECONDS` | `60` | How often object lifecycle policies run |
| `FLOCI_OCI_SERVICES_QUEUE_ENABLED` | `true` | Enable/disable Queue |
| `FLOCI_OCI_SERVICES_NETWORKING_ENABLED` | `true` | Enable/disable Networking (VCNs, subnets, gateways, route tables, security lists, NSGs, DHCP options) |
| `FLOCI_OCI_SERVICES_KMS_ENABLED` | `true` | Enable/disable KMS (vaults, keys, crypto) |
| `FLOCI_OCI_SERVICES_VAULT_ENABLED` | `true` | Enable/disable Vault secrets + bundles |
| `FLOCI_OCI_SERVICES_STREAMING_ENABLED` | `true` | Enable/disable Streaming |
| `FLOCI_OCI_SERVICES_STREAMING_MOCK` | `false` | Skip the Redpanda sidecars: streams keep their messages in floci-oci and pools have no Kafka endpoint. Set it when no Docker daemon is available |
| `FLOCI_OCI_SERVICES_STREAMING_KAFKA_IMAGE` | `redpandadata/redpanda:v24.2.7` | Redpanda image for stream pool brokers |
| `FLOCI_OCI_SERVICES_STREAMING_KAFKA_BASE_PORT` | `19092` | First host port for stream pool Kafka endpoints |
| `FLOCI_OCI_SERVICES_STREAMING_KAFKA_MAX_PORT` | `19191` | Last host port for stream pool Kafka endpoints |
| `FLOCI_OCI_SERVICES_STREAMING_READY_TIMEOUT_SECONDS` | `60` | How long a stream pool's broker may take to start before the pool goes `FAILED` |
| `FLOCI_OCI_SERVICES_ORGANIZATIONS_ENABLED` | `true` | Enable/disable Organizations (child tenancies, organizations, links) |
| `FLOCI_OCI_SERVICES_GOVERNANCERULES_ENABLED` | `true` | Enable/disable Governance Rules (rules, inclusion criteria, tenancy attachments) |
| `FLOCI_OCI_SERVICES_FUNCTIONS_ENABLED` | `true` | Enable/disable Functions |
| `FLOCI_OCI_SERVICES_APIGATEWAY_ENABLED` | `true` | Enable/disable API Gateway (gateways, deployments and the data plane on gateway hostnames) |
| `FLOCI_OCI_SERVICES_EVENTS_ENABLED` | `true` | Enable/disable Events (rules, event delivery to Functions, Streaming and Notifications) |
| `FLOCI_OCI_SERVICES_LOGGING_ENABLED` | `true` | Enable/disable Logging (log groups, logs, ingestion, search) |
| `FLOCI_OCI_SERVICES_NOSQL_ENABLED` | `true` | Enable/disable NoSQL Database (tables, indexes, rows, queries) |
| `FLOCI_OCI_SERVICES_NOSQL_TTL_SWEEP_INTERVAL_SECONDS` | `60` | Seconds between sweeps that delete rows whose time to live has passed |
| `FLOCI_OCI_SERVICES_DNS_ENABLED` | `true` | Enable/disable DNS (zones, records, views) |
| `FLOCI_OCI_SERVICES_LOADBALANCER_ENABLED` | `true` | Enable/disable Load Balancer (load balancers, backend sets, backends, listeners) |
| `FLOCI_OCI_SERVICES_LOADBALANCER_MOCK` | `false` | Bind no listener port and run no health check; health reads `UNKNOWN` |
| `FLOCI_OCI_SERVICES_LOADBALANCER_LISTENER_BASE_PORT` | `14080` | First host port a listener binds, one per listener |
| `FLOCI_OCI_SERVICES_LOADBALANCER_LISTENER_MAX_PORT` | `14179` | Last host port a listener binds |
| `FLOCI_OCI_SERVICES_LOADBALANCER_BACKEND_KEEP_ALIVE` | `true` | Reuse connections from HTTP listeners to their backends |
| `FLOCI_OCI_SERVICES_LOADBALANCER_BACKEND_KEEP_ALIVE_TIMEOUT_SECONDS` | `60` | How long an idle pooled backend connection stays open; `0` keeps it open |
| `FLOCI_OCI_SERVICES_NETWORKLOADBALANCER_ENABLED` | `true` | Enable/disable Network Load Balancer (network load balancers, backend sets, backends, listeners) |
| `FLOCI_OCI_SERVICES_NETWORKLOADBALANCER_MOCK` | `false` | Bind no listener port and run no health check; health reads `UNKNOWN` |
| `FLOCI_OCI_SERVICES_NETWORKLOADBALANCER_LISTENER_BASE_PORT` | `14200` | First host port a listener binds, one per listener, for TCP and UDP |
| `FLOCI_OCI_SERVICES_NETWORKLOADBALANCER_LISTENER_MAX_PORT` | `14299` | Last host port a listener binds |
| `FLOCI_OCI_SERVICES_MONITORING_ENABLED` | `true` | Enable/disable Monitoring (metrics, alarms, suppressions) |
| `FLOCI_OCI_SERVICES_MONITORING_ALARM_EVALUATION_INTERVAL_SECONDS` | `60` | Seconds between alarm evaluations (OCI evaluates once a minute) |
| `FLOCI_OCI_SERVICES_NOTIFICATIONS_ENABLED` | `true` | Enable/disable Notifications (topics, subscriptions, message delivery) |
| `FLOCI_OCI_SERVICES_FUNCTIONS_MOCK` | `false` | Skip the Fn sidecar; invocations return a synthetic body |
| `FLOCI_OCI_SERVICES_FUNCTIONS_SERVER_IMAGE` | `fnproject/fnserver:0.3.770` | Fn Project server image |
| `FLOCI_OCI_SERVICES_ARTIFACTS_ENABLED` | `true` | Enable/disable Container Registry (OCIR) |
| `FLOCI_OCI_SERVICES_ARTIFACTS_MOCK` | `false` | Skip the registry sidecar; image lists are empty and `/v2/` answers 503 |
| `FLOCI_OCI_SERVICES_ARTIFACTS_REGISTRY_IMAGE` | `registry:2` | Docker Distribution image for the OCIR data plane |
| `FLOCI_OCI_SERVICES_OKE_ENABLED` | `true` | Enable/disable Container Engine for Kubernetes (OKE) |
| `FLOCI_OCI_SERVICES_OKE_MOCK` | `false` | Skip the k3s sidecar; clusters become `ACTIVE` at once with synthetic endpoints |
| `FLOCI_OCI_SERVICES_OKE_DEFAULT_IMAGE` | `rancher/k3s:v1.30.1-k3s1` | k3s image for cluster sidecars |
| `FLOCI_OCI_SERVICES_OKE_API_SERVER_BASE_PORT` | `6443` | First host port for cluster API servers |
| `FLOCI_OCI_SERVICES_OKE_API_SERVER_MAX_PORT` | `6543` | Last host port for cluster API servers |
| `FLOCI_OCI_SERVICES_OKE_KUBECONFIG_AUTH` | `exec` | Kubeconfig user: `exec` (real OKE `oci ce cluster generate-token`) or `token` (static bearer token). Any other value stops startup while OKE is enabled |
| `FLOCI_OCI_SERVICES_OKE_ENDPOINT_MODE` | `host` | Cluster API address in `endpoints.kubernetes` and the kubeconfig: `host` (`https://127.0.0.1:<hostPort>`, for the Docker host) or `network` (the k3s sidecar's container name, for other containers on floci-oci's network; only when floci-oci runs in a container). Any other value stops startup while OKE is enabled |
| `FLOCI_OCI_SERVICES_OKE_READY_TIMEOUT_SECONDS` | `300` | How long a cluster may stay `CREATING` before it goes `FAILED` |
| `FLOCI_OCI_SERVICES_CONTAINERINSTANCES_ENABLED` | `true` | Enable/disable Container Instances |
| `FLOCI_OCI_SERVICES_CONTAINERINSTANCES_MOCK` | `false` | Start no containers; container instances become `ACTIVE` at once and their logs are empty |
| `FLOCI_OCI_SERVICES_CONTAINERINSTANCES_PAUSE_IMAGE` | `registry.k8s.io/pause:3.10` | Image of the container that holds each container instance's network namespace |
| `FLOCI_OCI_SERVICES_CONTAINERINSTANCES_HELPER_IMAGE` | `busybox:1.36` | Image of the helper container that runs a container instance's HTTP and TCP health checks (needs `wget`, `nc` and `sleep`) |
| `FLOCI_OCI_SERVICES_COMPUTE_ENABLED` | `true` | Enable/disable Compute |
| `FLOCI_OCI_SERVICES_COMPUTE_MOCK` | `false` | Start no containers; instances are `RUNNING` at once and power actions take effect immediately |
| `FLOCI_OCI_SERVICES_COMPUTE_ORACLE_LINUX_IMAGE` | `oraclelinux:{version}` | Docker image of an Oracle Linux instance; `{version}` is the image's major version |
| `FLOCI_OCI_SERVICES_COMPUTE_UBUNTU_IMAGE` | `ubuntu:{version}` | Docker image of an Ubuntu instance; `{version}` is the release, e.g. `24.04` |
| `FLOCI_OCI_SERVICES_COMPUTE_SSH_BASE_PORT` | `12200` | First host port published for an instance's SSH port 22 |
| `FLOCI_OCI_SERVICES_COMPUTE_SSH_MAX_PORT` | `12299` | Last host port for SSH |
| `FLOCI_OCI_SERVICES_COMPUTE_METADATA_PROXY` | `true` | Answer `169.254.169.254` inside each instance (adds the `NET_ADMIN` capability, never privileged mode) |
| `FLOCI_OCI_SERVICES_COMPUTE_USER_DATA_TIMEOUT_SECONDS` | `600` | How long an instance's `user_data` script may run |
| `FLOCI_OCI_SERVICES_COMPUTE_TERMINATED_RETENTION_SECONDS` | `3600` | How long a `TERMINATED` instance stays readable |
| `FLOCI_OCI_SERVICES_PSQL_ENABLED` | `true` | Enable/disable Database with PostgreSQL |
| `FLOCI_OCI_SERVICES_PSQL_MOCK` | `false` | Skip the PostgreSQL sidecar; DB systems become `ACTIVE` at once with nothing listening on their endpoint |
| `FLOCI_OCI_SERVICES_PSQL_IMAGE` | `postgres:{major}-alpine` | PostgreSQL image for DB system sidecars; `{major}` is replaced with the major of the DB system's `dbVersion` |
| `FLOCI_OCI_SERVICES_PSQL_BASE_PORT` | `15432` | First host port for DB system endpoints |
| `FLOCI_OCI_SERVICES_PSQL_MAX_PORT` | `15531` | Last host port for DB system endpoints |
| `FLOCI_OCI_SERVICES_PSQL_READY_TIMEOUT_SECONDS` | `120` | How long a DB system may take to accept connections before it goes `FAILED` |
| `FLOCI_OCI_SERVICES_MYSQL_ENABLED` | `true` | Enable/disable MySQL HeatWave |
| `FLOCI_OCI_SERVICES_MYSQL_MOCK` | `false` | Skip the MySQL sidecar; DB systems become `ACTIVE` at once with nothing listening on their endpoint |
| `FLOCI_OCI_SERVICES_MYSQL_IMAGE` | `mysql:{version}` | MySQL image for DB system sidecars; `{version}` is replaced with the DB system's `mysqlVersion` |
| `FLOCI_OCI_SERVICES_MYSQL_BASE_PORT` | `13306` | First host port for MySQL DB system endpoints |
| `FLOCI_OCI_SERVICES_MYSQL_MAX_PORT` | `13405` | Last host port for MySQL DB system endpoints |
| `FLOCI_OCI_SERVICES_MYSQL_READY_TIMEOUT_SECONDS` | `180` | How long a MySQL DB system may take to accept connections before it goes `FAILED` |
| `FLOCI_OCI_SERVICES_DATABASE_ENABLED` | `true` | Enable/disable Autonomous Database and Base Database DB systems |
| `FLOCI_OCI_SERVICES_DATABASE_MOCK` | `false` | Emulate Autonomous Databases without containers: they become `AVAILABLE` at once. When `false`, each database runs in its own Autonomous Database Free container, which needs about 4 GB of memory |
| `FLOCI_OCI_SERVICES_DATABASE_IMAGE` | `container-registry.oracle.com/database/adb-free:26.11.3.1-26ai` | Autonomous Database Free image each database runs (about 12 GB, amd64; raise `FLOCI_OCI_DOCKER_IMAGE_PULL_TIMEOUT_SECONDS` for the first pull, or pull it beforehand) |
| `FLOCI_OCI_SERVICES_DATABASE_BASE_PORT` | `11522` | First host port for Autonomous Database mTLS listeners (container port 1522) |
| `FLOCI_OCI_SERVICES_DATABASE_MAX_PORT` | `11621` | Last host port for Autonomous Database mTLS listeners |
| `FLOCI_OCI_SERVICES_DATABASE_READY_TIMEOUT_SECONDS` | `600` | How long an Autonomous Database container may take to report healthy before the database goes `UNAVAILABLE` |
| `FLOCI_OCI_SERVICES_REDIS_ENABLED` | `true` | Enable/disable OCI Cache |
| `FLOCI_OCI_SERVICES_REDIS_MOCK` | `false` | Skip the cache sidecar; clusters become `ACTIVE` at once with nothing listening on their endpoints |
| `FLOCI_OCI_SERVICES_REDIS_VALKEY_IMAGE` | `valkey/valkey:{version}-alpine` | Image for `VALKEY_8_1` and `VALKEY_7_2` clusters; `{version}` is replaced with `8.1` or `7.2` |
| `FLOCI_OCI_SERVICES_REDIS_REDIS_IMAGE` | `redis:{version}-alpine` | Image for `REDIS_7_0` and `V7_0_5` clusters; `{version}` is replaced with `7.0` or `7.0.5` |
| `FLOCI_OCI_SERVICES_REDIS_BASE_PORT` | `6379` | First host port for cluster endpoints (one per non-sharded cluster, one per shard of a sharded one); the first cluster gets the 6379 clients assume |
| `FLOCI_OCI_SERVICES_REDIS_MAX_PORT` | `6478` | Last host port for cluster endpoints |
| `FLOCI_OCI_SERVICES_REDIS_READY_TIMEOUT_SECONDS` | `60` | How long a cluster may take to serve clients (answer `PING` over TLS; for a sharded cluster, have every slot assigned) before it goes `FAILED` |
| `FLOCI_OCI_SERVICES_RECOVERY_ENABLED` | `true` | Enable/disable Autonomous Recovery Service |
| `FLOCI_OCI_SERVICES_INTEGRATION_ENABLED` | `true` | Enable/disable Oracle Integration |
| `FLOCI_OCI_SERVICES_CONNECTORHUB_ENABLED` | `true` | Enable/disable Connector Hub |
| `FLOCI_OCI_SERVICES_CONNECTORHUB_POLL_INTERVAL_SECONDS` | `1` | How often connectors look for new data in their sources |
| `FLOCI_OCI_SERVICES_CONNECTORHUB_DEFAULT_BATCH_TIME_SECONDS` | `5` | How long a batch waits for more data when its Object Storage or Functions target sets no batch time (OCI documents 7 minutes for Object Storage) |
| `FLOCI_OCI_DOCKER_NETWORK` | – | Shared Docker network for sidecar containers |
| `FLOCI_OCI_DOCKER_RESOURCE_NAMESPACE` | – | Namespace inserted into sidecar container/volume names (`floci-oci-<ns>-…`) so parallel emulator instances on one Docker host don't collide |
| `FLOCI_OCI_DOCKER_IMAGE_PULL_TIMEOUT_SECONDS` | `300` | How long one sidecar image pull may take before the start fails. Raise it for large images on a slow connection, or pull the image beforehand |
| `FLOCI_OCI_DOCKER_ENDPOINT_MODE` | `auto` | How a sidecar's published port is addressed in the endpoints returned to clients: `auto` (`localhost` when floci-oci runs on the host, the sidecar's container name when it runs in a container) or `published` (always the Docker daemon's host and the published port; for a remote daemon, or host-side clients of a containerised floci-oci). Only services that build their client endpoint from this setting follow it: OKE cluster endpoints do not, and are always `127.0.0.1` |

Per-service storage overrides use the map form:

```bash
FLOCI_OCI_STORAGE_SERVICES_OBJECTSTORAGE_MODE=wal
FLOCI_OCI_STORAGE_SERVICES_OBJECTSTORAGE_FLUSH_INTERVAL=5s
```

## Resource identity labels

Every container and volume floci-oci creates carries the base labels `floci=true`,
`floci_emulator=floci-oci` and, when `FLOCI_OCI_DOCKER_RESOURCE_NAMESPACE` is set,
`floci_namespace`. Function containers that `fnserver` starts itself are not labelled. A container backing an emulated OCI resource also carries labels tying
it back to that resource, additive to the base labels:

| Label | Value | Purpose |
|---|---|---|
| `io.floci` | `oci` | Cloud provider, for multi-cloud discovery when several Floci emulators share a host |
| `io.floci.service` | e.g. `oke` | The OCI service the container backs |
| `io.floci.resource-id` | e.g. `ocid1.cluster.oc1.iad.…` | The resource OCID, as the OCI CLI and SDKs take it |
| `io.floci.compartment` | the compartment OCID | The compartment the resource belongs to |
| `io.floci.region` | e.g. `us-ashburn-1` | The region the resource belongs to (an OKE cluster's own region). The shared Fn server serves every region and carries no region label |
| `floci_service` | same value as `io.floci.service` | Legacy alias, written alongside `io.floci.service`; prefer the new key |

This makes `docker ps --filter label=io.floci.resource-id=<cluster-ocid>` resolve an emulated
resource to its backing container directly. Applied to Container Engine (OKE) clusters and
Functions. The Functions `fnserver` container is a shared singleton serving every application,
so it carries every label except `io.floci.resource-id` and `io.floci.compartment`.

The `io.floci.*` key set is shared with floci-aws, floci-gcp and floci-az, so
`docker ps --filter label=io.floci` lists every resource-backing container on a shared host.

The shared Docker network uses `FLOCI_OCI_DOCKER_NETWORK`. The former `FLOCI_OCI_SERVICES_DOCKER_NETWORK` remains a deprecated alias; the canonical key wins when both are explicitly set at the same configuration priority.
