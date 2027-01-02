<p align="center">
  <img src="docs/assets/floci-black.svg#gh-light-mode-only" alt="floci-oci" width="500" />
  <img src="docs/assets/floci-white.svg#gh-dark-mode-only" alt="floci-oci" width="500" />
</p>

<p align="center">
  <strong>Any Cloud. Locally.</strong><br />
  Light, fluffy, and always free, now for Oracle Cloud<br />
  No account. No API key ceremony. No feature gates. Just <code>docker compose up</code>.
</p>

<p align="center">
  <a href="https://github.com/floci-io/floci-oci/releases/latest"><img src="https://img.shields.io/github/v/release/floci-io/floci-oci?label=latest%20release&color=blue" alt="Latest Release"></a>
  <a href="https://github.com/floci-io/floci-oci/actions/workflows/release.yml"><img src="https://img.shields.io/github/actions/workflow/status/floci-io/floci-oci/release.yml?label=build" alt="Build Status"></a>
  <a href="https://hub.docker.com/r/floci/floci-oci"><img src="https://img.shields.io/docker/pulls/floci/floci-oci?label=docker%20pulls" alt="Docker Pulls"></a>
  <a href="https://hub.docker.com/r/floci/floci-oci"><img src="https://img.shields.io/docker/image-size/floci/floci-oci/latest?label=image%20size" alt="Docker Image Size"></a>
  <a href="https://opensource.org/licenses/MIT"><img src="https://img.shields.io/badge/license-MIT-green" alt="License: MIT"></a>
  <a href="https://github.com/floci-io/floci-oci/stargazers"><img src="https://img.shields.io/github/stars/floci-io/floci-oci?style=flat" alt="GitHub Stars"></a>
</p>

<p align="center">
  <a href="#quick-start">Quick Start</a> ·
  <a href="#features">Features</a> ·
  <a href="#supported-services">Services</a> ·
  <a href="#sdk-integration">SDKs</a> ·
  <a href="#terraform-and-opentofu">Terraform</a> ·
  <a href="https://floci.io/floci-oci/">Docs</a>
</p>

---

## What is floci-oci?

floci-oci is a free, open-source local **Oracle Cloud Infrastructure (OCI)** emulator for development, testing, and CI.

It gives you OCI-shaped services on your machine without an Oracle Cloud account, uploaded API keys, or paid feature gates. Point the OCI SDKs, the OCI CLI, Terraform, or OpenTofu at `http://localhost:4599` and keep your existing workflows.

floci-oci is the OCI member of the [Floci](https://github.com/floci-io) emulator family, named after [floccus](https://en.wikipedia.org/wiki/Cirrocumulus_floccus), the cloud formation that looks like popcorn.

| Emulator                                                           | Cloud | Port |
|--------------------------------------------------------------------|---|:---:|
| [floci](https://github.com/floci-io/floci)                         | AWS | 4566 |
| [floci-az](https://github.com/floci-io/floci-az)                   | Azure | 4577 |
| [floci-gcp](https://github.com/floci-io/floci-gcp)                 | GCP | 4588 |
| **[floci-oci](https://github.com/floci-io/floci-oci)** | **OCI** | **4599** |

## Quick Start

Create a `compose.yaml` file:

```yaml
services:
  floci-oci:
    image: floci/floci-oci:latest
    ports:
      - "4599:4599"
```

Start floci-oci:

```bash
docker compose up
```

Use your existing OCI tools normally:

```bash
oci os ns get --endpoint http://localhost:4599

oci os bucket create --endpoint http://localhost:4599 \
  --compartment-id ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000 \
  --namespace floci-local --name my-bucket

oci iam compartment list --endpoint http://localhost:4599 \
  --compartment-id ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000
```

Any locally generated API key works: floci-oci parses the request signature for tenancy and user context but never verifies it. See [OCI CLI & SDK Setup](https://floci.io/floci-oci/getting-started/oci-setup/) for a one-time throwaway config.

<details>
<summary>Prefer building from source?</summary>

Requirements: JDK 25.

```bash
./mvnw quarkus:dev          # dev mode on port 4599
# or
./mvnw clean package -DskipTests
java -jar target/quarkus-app/quarkus-run.jar
```

Verify it is up:

```bash
curl http://localhost:4599/_floci/health
```

floci-oci's own endpoints (health, info, init hooks, state reset, TLS certificate) live under `/_floci`, the
prefix every Floci emulator shares. The older `/_floci-oci` prefix still answers but is deprecated. See
[Emulator Endpoints](https://floci.io/floci-oci/configuration/endpoints/).

</details>

<details>
<summary>Bundled CLI wrapper</summary>

`bin/ocilocal` injects the emulator endpoint into every OCI CLI call:

```bash
bin/ocilocal os ns get
bin/ocilocal iam region list
```

</details>

## Features

<details open>
<summary><strong>Local OCI without the cloud account</strong></summary>

Run OCI-compatible services locally without an Oracle Cloud account, uploaded API keys, or paid feature gates.

</details>

<details>
<summary><strong>Real OCI wire protocols</strong></summary>

Real request and response shapes: `opc-request-id` on every response, `opc-next-page` pagination headers, `etag` / `if-match` conditional requests, OCIDs, work requests for async operations, and OCI's exact error bodies (`NotAuthorizedOrNotFound`, `BucketNotFound`, …).

</details>

<details>
<summary><strong>Drop-in SDK, CLI, and IaC compatibility</strong></summary>

The official oci-java-sdk, Python SDK, OCI CLI, and the `oracle/oci` Terraform provider work unchanged, validated continuously by the [compatibility suite](#compatibility-testing).

</details>

<details>
<summary><strong>Fast enough for CI</strong></summary>

Built on Quarkus with GraalVM native-image support, so it starts fast and stays light in test pipelines.

</details>

<details>
<summary><strong>Configurable persistence</strong></summary>

Choose from in-memory, persistent, hybrid, and write-ahead log storage depending on the durability profile you need.

</details>

## Why floci-oci?

Oracle Cloud has no official local emulator: no LocalStack equivalent, no all-in-one dev container. Testing OCI integrations means a real tenancy, real credentials, and real network round-trips, even in CI.

floci-oci fills that gap the same way its siblings do for AWS, Azure, and GCP: one container, one port, real wire protocols, MIT licensed, free forever.

## Architecture Overview

```mermaid
flowchart LR
    Client["OCI SDK / CLI / Terraform"]

    subgraph FlociOci ["floci-oci, port 4599"]
        Router["HTTP Router\nJAX-RS"]

        subgraph Services ["Services"]
            A["Identity /20160918\nObject Storage /n/…\nQueue /20210201\nStreaming /20180418"]
            B["Vault · KMS · Secrets\n/20180608 · /20190301\nreal AES/RSA/ECDSA"]
            C["Functions /20260325"]
            D["OKE Container Engine\n/20180222"]
        end

        WR["Work Requests\nasync-operation plane"]
        Auth["Signature parsing\ntenancy context"]

        Router --> Auth --> Services
        Services --> WR
        Services --> Store[("StorageBackend\nmemory · hybrid · persistent · wal\ntenancy-isolated")]
    end

    Docker["Docker Engine"]
    Client -->|"HTTP :4599\nOCI wire protocol"| Router
    C -->|"invoke"| Fn["fnproject/fnserver\nsidecar"]
    Fn -->|"runs your image"| Docker
    D -->|"startCluster"| K3s["rancher/k3s\nsidecar"]
    K3s -->|"spawns cluster"| Docker
```

## Supported Services

| Category | Services |
|---|---|
| Identity | Compartments, users, groups, user-group memberships, policies, auth tokens, availability domains, regions, region subscriptions, tenancies |
| Storage | Object Storage: namespaces, buckets, objects, versioning, listing, rename, copy, batch delete, multipart uploads, pre-authenticated requests |
| Networking | Load Balancer: load balancers, backend sets, health checkers, backends, listeners, rule sets, routing policies, path route sets, certificates, health, catalogs, work requests, an HTTP and TCP data plane with TLS listeners and health checks |
| Networking | Network Load Balancer: network load balancers, backend sets, health checkers, backends, listeners, health, catalogs, work requests, a TCP and UDP data plane with health checks |
| Messaging | Queue (visibility timeouts, dead-letter queues, channels), Streaming (stream pools, partitioned log, cursors, consumer groups), Notifications (topics, subscriptions, HTTPS and Functions delivery) |
| Security | Vault + KMS (vaults, keys, key versions, **real** AES-GCM / RSA / ECDSA crypto), Secrets and secret bundles |
| Serverless | Functions on API versions `20260325` and `20181201` (applications, functions, work requests, runtime catalog, real invocation through an Fn Project sidecar) |
| API management | API Gateway: gateways, deployments with the specification read back as sent, resource locks, work requests; a data plane on each gateway's hostname routing to stock responses, HTTP backends and Functions, with CORS, authentication, rate limits, request validation and header and query transformations enforced |
| Compute | Compute instances on Docker: launch, update, power actions, terminate, SSH as `opc` or `ubuntu`, `user_data` scripts, the metadata service on `169.254.169.254`, instance principals, VNIC, boot volume and block volume attachments, boot volumes, block volumes as Docker volumes, volume backups and restore, block volume replicas (records in their own region, activation), platform images and shapes |
| Containers | Container Instances: container instances running on Docker, containers, logs, start/stop/restart, restart policies, volumes, image pull secrets, shapes, work requests, one VNIC per instance |
| Kubernetes | Container Engine for Kubernetes (OKE): clusters with their settings read back as sent, endpoint config updates, node pools, options, kubeconfig generation, work requests, real-mode k3s sidecar |
| NoSQL | NoSQL Database: tables created from DDL, indexes, row put/get/delete with conditional writes, identity and UUID columns and TTL, SQL SELECT, INSERT, UPSERT, UPDATE and DELETE, work requests |
| Database | Database with PostgreSQL: DB systems, start/stop/restart, master password reset, connection details with a CA certificate, shapes, default and custom configurations, backups, restore and point-in-time recovery, instance patches, failover and replicas, Kerberos and insight settings, work requests, real PostgreSQL sidecar |
| Database | MySQL HeatWave: DB systems, start/stop/restart, manual backups and restore, shapes, versions, default and custom configurations, work requests, real MySQL sidecar |
| Cache | OCI Cache: Redis and Valkey clusters, nodes, compartment moves, work requests, real Valkey or Redis sidecar |
| Database | Autonomous Database (Serverless): create, get, list, update, delete, start/stop/restart, wallet generation, work requests; a real Autonomous Database Free container per database, or management plane only in mock mode; Base Database DB systems and Data Guard associations, management plane only; Autonomous Recovery Service subnets |
| Integration | Oracle Integration: Integration instances with start/stop, network endpoint and compartment changes, work requests; management plane only |
| Organizations | Child tenancies (each with its own home region and isolated storage), organizations, organization tenancies, links, invitations, domains, subscriptions and mappings, orders; Governance Rules (allowed regions enforced) |
| Observability | Logging: log groups, logs, PutLogs ingestion and SearchLogs with the query language; Monitoring: custom metrics, MQL queries (SummarizeMetricsData), alarms evaluated every minute that notify Notifications topics and streams, alarm suppressions |
| Messaging | Connector Hub: connectors that move data from streams and logs to buckets, functions and streams, batch settings, log filters, activate and deactivate, work requests |
| Async operations | Work requests, partitioned per service (Identity/Queue/Streaming use `SUCCEEDED`, Object Storage/OKE use `COMPLETED`) |

For operation-level compatibility, see the [Services Overview](https://floci.io/floci-oci/services/).

<details>
<summary>Detailed service notes</summary>

| Service | How it works | Notable features |
|---|---|---|
| Identity (IAM) | In-process | Compartment CRUD incl. `compartmentIdInSubtree` listing and async delete via work request; users, groups, memberships; policies (statements stored verbatim); reference data (3 ADs, regions, tenancy); etag concurrency on every mutation |
| Object Storage | In-process | Bucket CRUD (delete requires empty); objects with `Content-MD5` verification, `opc-meta-*` metadata, Range/206 reads, conditional headers; ListObjects with `prefix`/`start`/`end`/`delimiter`/`fields` and `nextStartWith` truncation; rename; async copy via work request; batch delete with per-object success/failure results; multipart uploads (per-part `etag` + `opc-content-md5`); pre-authenticated requests with anonymous `/p/{token}/…` data path; replication policies, same-region or cross-region, with a read-only destination and `MakeBucketWritable`; object versioning with delete markers and ListObjectVersions; Amazon S3 Compatibility API on `<namespace>.compat.objectstorage.<region>…` (SigV4 with Customer Secret Keys, path style, multipart, aws-chunked) |
| Networking (VCN) | In-process | VCNs with the default route table, security list and DHCP options real OCI creates; subnets with CIDR containment and overlap checks; internet, NAT and service gateways; dynamic routing gateways with VCN attachments; route tables, security lists, network security groups with rule actions, DHCP options; dependency checks on delete; state only, no Docker networks |
| DNS | In-process | Zones (`/20180115`) addressed by name or OCID, `GLOBAL` and `PRIVATE` scopes, protected apex SOA and NS records, zone, domain and RRSet reads, PUT and PATCH (`ADD`, `REMOVE`, `REQUIRE`, `PROHIBIT`, atomic, `412` on a failed precondition), RDATA normalized the way Terraform expects, serials and RRSet versions, private views, VCN-dedicated resolvers with attached views and forward rules (`dnsResolverAssociation`); zone records resolved for the sidecar containers through the embedded DNS server |
| Load Balancer | In-process | Load balancers (`/20170115`) with embedded, name-keyed backend sets and listeners; every mutation answers with only an `opc-work-request-id`, and the Load Balancer work request carries the `loadBalancerId` Terraform reads; backends named `ip:port`; health checker defaults; subnets and NSGs checked against Networking; rule sets redirect, filter and change the headers of HTTP traffic; routing policies and path route sets route HTTP traffic across backend sets; hostnames, custom SSL cipher suites and TLS to backends answer `501`. Each HTTP or TCP listener binds its own host port (`14080..14179`, logged) and forwards to backends by `ROUND_ROBIN`, `LEAST_CONNECTIONS` or `IP_HASH` with weight, backup, drain and offline, and terminates TLS with a certificate of the load balancer; health checks drive `OK`/`CRITICAL` |
| Network Load Balancer | In-process | Network load balancers (`/20200501`) with backend sets, backends by address or `targetId`, and listeners; a create answers with the resource, every other mutation with only an `opc-work-request-id`. Each TCP, UDP or TCP_AND_UDP listener binds its own host port (`14200..14299`, logged) and forwards to backends by 2, 3 or 5-tuple hash with weight, backup, drain, offline, fail open and instant failover; TCP, UDP, HTTP, HTTPS and DNS health checks drive `OK`/`CRITICAL`; reserved and assigned addresses answer `501` |
| Queue | In-process | Work-request-driven control plane (mutations return no body); data plane with visibility timeouts, `0`-visibility peeks, long polling, dead-letter queues, per-channel filtering, stats; wrapped `{"items":[…]}` list shape |
| Streaming | Real Docker (Redpanda) / In-process | Stream pools, each with a Redpanda broker that holds its streams (topic = stream name) and serves Kafka clients at the pool's `bootstrapServers`; a `DefaultPool` per compartment; partitioned append-only log with key-hash placement; opaque cursors (`TRIM_HORIZON`/`LATEST`/`AT_OFFSET`/`AFTER_OFFSET`/`AT_TIME`), group cursors with commit + resume, `opc-next-cursor` paging; CreateStream returns body *and* work request. `mock: true` keeps the log in-process with no Kafka endpoint |
| Vault + KMS | In-process, real crypto | Vaults and keys with schedule/cancel deletion (no DELETE verb), key rotation, AES and RSA key import via `GetWrappingKey`/`ImportKey`/`ImportKeyVersion`; AES-GCM encrypt/decrypt whose envelope survives rotation, RSA/ECDSA sign/verify via JCA, CRC32 `plaintextChecksum` |
| Secrets | In-process | Secret versions with CURRENT/PREVIOUS/LATEST stages; the `Secret` shape never echoes content: retrieval is through `/20190301/secretbundles`, including the bodyless POST `getByName` |
| Functions | Real Docker (Fn Project) | Applications and functions with deterministic image digests; invocation proxied to a shared `fnproject/fnserver` sidecar that runs your real FDK image. `mock: true` disables Docker entirely |
| API Gateway | In-process | Gateways and deployments (`/20190501`) with work requests Terraform waits on, a `DELETED` tombstone, resource locks and the deployment specification stored verbatim; each gateway gets a hostname `<label>.apigateway.<region>.oci.localhost.floci.io` whose requests floci-oci routes to the deployment with the longest path prefix and its most specific route: `STOCK_RESPONSE_BACKEND`, `HTTP_BACKEND` with `${request.path\|query\|headers[...]}` substitution, and `ORACLE_FUNCTIONS_BACKEND` invoked through Functions with the Fn HTTP trigger encoding; CORS, authentication, authorization, rate limiting, request validation and header and query transformation policies enforced, response caching, mutual TLS and usage plans stored but not enforced |
| Events | In-process | Rules (`/20181201`) with Oracle's condition matching; Object Storage emits bucket events, and object events on buckets with `objectEventsEnabled`; delivery to Functions (invoke with the CloudEvents envelope), Streaming (one message per event) and Notifications (published to the topic) |
| Logging | In-process | Log groups and logs (`/20200531`) driven by work requests, saved searches, PutLogs (`/20200831`) storing entries in Oracle's log format, service logs written by Functions and Object Storage, SearchLogs (`/20190909`) with a subset of the Logging query language: scopes by compartment, log group and log, `where` with wildcards and functions, `sort`, `top`, `dedup`, `select`, `count` and `summarize` |
| Connector Hub | In-process | Connectors (`/20200909`) with work requests Terraform waits on and a `DELETED` tombstone; each active connector reads its stream or logs every second and sends batches to a bucket (gzip, one item per line), a function (JSON list) or a stream; at-least-once delivery that goes on where it stopped after a restart |
| NoSQL Database | In-process | Tables (`/20190828`) created from CREATE TABLE DDL with shard keys, identity and UUID columns and a default TTL, altered with ALTER TABLE, read back with the DDL echoed verbatim; work requests with a `TABLE` resource that Terraform waits on; indexes on columns and JSON paths; UpdateRow with `IF_ABSENT`/`IF_PRESENT` and version conditions reported as results, GetRow and DeleteRow by `column:value` keys, row TTL; Query with a SELECT subset (WHERE, ORDER BY, LIMIT/OFFSET, `$variables`, JSON paths, aggregates) and INSERT, UPSERT, UPDATE and DELETE with RETURNING, PrepareStatement and SummarizeStatement; the native driver protocol (`/V2/nosql/data`, serial version 4) for the Oracle NoSQL drivers: table DDL, get/put/delete with conditions and TTL, prepared and paged queries, over the same tables |
| Monitoring | In-process | Custom metrics (`/20180401`) with PostMetricData validation and an MQL subset (intervals, fuzzy dimension filters, groupBy/grouping, mean/sum/count/min/max/percentile/rate/absent, conditions, arithmetic, `&&`/`||`); alarms evaluated on a one-minute tick with pending duration, slack period, overrides and per-stream notifications, sending OK_TO_FIRING, FIRING_TO_OK and REPEAT messages to Notifications topics and streams; alarm status, history, dimension states and suppressions |
| Notifications | In-process | Topics and subscriptions (`/20181201`) with confirmation and unsubscribe links; PublishMessage with `RAW_TEXT` and `JSON` messages; real POST to HTTPS endpoints with the `X-OCI-NS-*` headers and Oracle's retry schedule; function subscriptions invoked in-process; email, Slack, PagerDuty and SMS recorded at `/_floci/notifications/messages` |
| OKE (Container Engine) | Real Docker (k3s) / In-process | Control plane CRUD (`/20180222`), options, kubeconfig YAML generator, work requests tracking; real-mode k3s sidecar driver (`rancher/k3s:v1.30.1-k3s1`) binding dynamic host ports (`6443..6543`) and persistent volumes (`/var/lib/rancher/k3s`). `mock: true` disables sidecar |
| Container Registry (OCIR) | Real Docker (registry:2) / In-process | Container repositories and configuration (`/20160918/container`); `docker login`/`push`/`pull` at `<region-key>.ocir.localhost.floci.io:4599/<namespace>/<repo>` proxied to a shared `registry:2` sidecar; images listed live from the registry; create-on-first-push. `mock: true` disables the sidecar |
| Compute | Real Docker / In-process | Instances (`/20160918/instances`) as one `oraclelinux` or `ubuntu` container each on the shared Docker network, `PROVISIONING` until it runs; sshd with the image's default user and `ssh_authorized_keys`, port 22 on a host port from `12200..12299` (logged at start); `#!` scripts and `#cloud-config` (a documented subset of modules, applied by floci-oci) in `user_data` run once as root; the metadata service (`/opc/v1`, `/opc/v2`) relayed from `169.254.169.254` inside each instance, with instance principals (`identity/*.pem` and the `/v1/x509` federation); block volumes as Docker named volumes mounted at `/mnt/<device>`; STOP/START/RESET on the container; one VNIC per instance with the container's address. `mock: true` disables Docker |
| Container Instances | Real Docker / In-process | Container instances (`/20210415`) driven by work requests: one pause container per instance on the shared Docker network, each container joining its network namespace; images from any registry or the local OCIR, with `BASIC` and `VAULT` pull secrets; `EMPTYDIR` and `CONFIGFILE` volumes; CPU and memory limits; restart policies; `RetrieveLogs` from Docker; one VNIC per instance on `GetVnic` with the pod's address. `mock: true` disables Docker |
| Database with PostgreSQL | Real Docker (PostgreSQL) / In-process | DB system CRUD (`/20220915`) driven by work requests, with a `DELETED` tombstone clients can poll; one `postgres:<major>-alpine` container per DB system, started in the background; connection details with a per-system CA certificate (`sslmode=verify-full` works); master password from the request or a Vault secret, never stored, reset in the running database; start/stop/restart keep the data volume; shapes and default configurations catalog. `mock: true` disables Docker |
| MySQL HeatWave | Real Docker (MySQL) / In-process | DB system CRUD (`/20190415`) with work requests and a `DELETED` tombstone clients can poll; one `mysql:<version>` container per DB system, started in the background, with the admin user from the request (its password never stored); start/stop/restart keep the data volume; manual backups copy it, and a DB system can be created from one with its data and admin user; shapes, versions and default and custom configurations. `mock: true` disables Docker |
| OCI Cache | Real Docker (Valkey / Redis) / In-process | Cluster CRUD (`/20220315`) driven by work requests that Terraform matches by `entityType` and action; one `valkey/valkey` or `redis` container per non-sharded cluster, or one per shard joined into a Valkey cluster behind the discovery endpoint (topology and `MOVED` replies name reachable host names and ports), `ACTIVE` once it serves clients, on host ports from `6379..6478` so the first cluster sits on the port clients assume; TLS only, as on OCI, with certificates from the CA `/_floci/sidecar-ca` serves; no replicas, no persistence. `mock: true` disables Docker |
| Autonomous Database | Real Docker (Autonomous Database Free) / In-process | Autonomous Databases (`/20160918/autonomousDatabases`) driven by work requests on the core work-request client, with etags and a `TERMINATED` tombstone; one `adb-free` container per database (about 12 GB image, about 4 GB of memory each), `AVAILABLE` once Docker reports it healthy, stopped and started in place and adopted after a restart; connection strings and the wallet come from the container, with the keystores re-encrypted to the request password, for mTLS JDBC clients. `mock: true` keeps the management plane only |
| Base Database | In-process | DB systems (`/20160918/dbSystems`) with their DB home, database and nodes, recorded against OCI: launch, update, resize, compartment moves, node start and stop, Data Guard associations with their role changes, and a `TERMINATED` tombstone, with work requests Terraform waits on; each node has a VNIC in Networking. Management plane only: no Oracle Database runs |
| Autonomous Recovery Service | In-process | Recovery Service subnets (`/20210216`) with work requests Terraform waits on, etags and a `DELETED` tombstone; the VCN, subnets and NSGs they name must exist in Networking, which then refuses to delete them |
| Oracle Integration | In-process | Integration instances (`/20190131`), the management plane only: create, update, start, stop and delete through work requests Terraform waits on, etags, network allow lists and custom endpoints; no integrations run |
| Organizations | In-process | `CreateChildTenancy` registers a child tenancy with its own home region; requests signed with it see only its own resources; organizations, organization tenancies and links live with the parent tenancy; invitations bring an existing tenancy in; domains, domain governance, subscriptions (one V2 subscription per tenancy), subscription mappings and order activation complete the Tenant Manager control plane; wrapped `{"items":[…]}` lists |
| Governance Rules | In-process | Governance rules (`/20220504`) of type `QUOTA`, `TAG` and `ALLOWED_REGIONS`, inclusion criteria, tenancy attachments for children opted in to governance, enforced rules as the child sees them; `ALLOWED_REGIONS` refuses a governed child's region subscription outside the list |
| Work Requests | In-process | `202` + `opc-work-request-id` responses, pollable per service (`/20160918`, `/20210201`, `/20180418`, `/20180222` and unversioned `/workRequests`) with errors/logs endpoints |

Not implemented yet: identity domains, dynamic groups, tag namespaces, retention rules (stubbed empty for Terraform compatibility), lifecycle policies, queue consumer groups, Streaming connect harnesses and Kafka SASL authentication, KMS key backup and replication, secret rotation, and pre-built functions (PBF).

</details>

## Real Docker Integration

floci-oci runs a real container where in-process emulation would not be faithful.

| Service | Default image | What is real |
|---|---|---|
| Functions | `fnproject/fnserver:0.3.770` | The open-source engine OCI Functions is built on. Your function image runs for real: fnserver spawns it as a sibling container and speaks the FDK http-stream contract |
| OKE | `rancher/k3s:v1.30.1-k3s1` | Real local Kubernetes cluster execution via a k3s sidecar container with dynamic host port mapping (`6443..6543`) and named data volume `/var/lib/rancher/k3s` |
| Streaming | `redpandadata/redpanda:v24.2.7` | A Kafka broker per stream pool, holding its streams as topics, with the Kafka port on a host port from `19092..19191` and a named data volume. Kafka clients and the OCI API see the same messages at the same offsets |
| Compute | `oraclelinux:{version}`, `ubuntu:{version}` | Each instance is a privileged container you can SSH into, running its `user_data`, with `169.254.169.254` answering from floci-oci's metadata service |
| Container Instances | `registry.k8s.io/pause:3.10` plus your images | Every container of an instance runs as a real container, joined to one pause container's network namespace so they share `localhost` and the VNIC's address |
| Database with PostgreSQL | `postgres:{major}-alpine` | A real PostgreSQL server per DB system, of the major the DB system asks for, with TLS, a host port from `15432..15531` and a named data volume; backup dumps are kept by the emulator, outside the containers |
| MySQL HeatWave | `mysql:{version}` | A real MySQL server per DB system, of the version the DB system asks for, with a host port from `13306..13405` and a named data volume |
| OCI Cache | `valkey/valkey:{version}-alpine`, `redis:{version}-alpine` | A real Valkey or Redis server per cluster (per shard for a sharded one), of the software version the cluster asks for, TLS only, with a host port from `6379..6478` |

Docker-backed services need the Docker socket:

```bash
docker run -d --name floci-oci \
  -p 4599:4599 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  floci/floci-oci:latest
```

Set `FLOCI_OCI_SERVICES_FUNCTIONS_MOCK=true`, `FLOCI_OCI_SERVICES_OKE_MOCK=true`, `FLOCI_OCI_SERVICES_PSQL_MOCK=true`,
`FLOCI_OCI_SERVICES_MYSQL_MOCK=true`, `FLOCI_OCI_SERVICES_REDIS_MOCK=true`, `FLOCI_OCI_SERVICES_STREAMING_MOCK=true` or `FLOCI_OCI_SERVICES_CONTAINERINSTANCES_MOCK=true`
to skip Docker entirely. The management plane stays fully usable and invocations, cluster records, DB systems and container
instances return synthetic data; streams keep their messages in-process. Streaming needs Docker by default: without a daemon, set `FLOCI_OCI_SERVICES_STREAMING_MOCK=true`. That is the default in
the test suite, so `./mvnw test` never needs a Docker daemon.

`services/functions/` is also the **reference implementation** for contributing a
sidecar-backed service; see the "Services with Container Sidecars" section of
[AGENTS.md](AGENTS.md).

## Persistence and Storage Modes

floci-oci can trade speed for durability depending on the workflow. Configure the default mode with `FLOCI_OCI_STORAGE_MODE`, or override storage per service.

| Mode | Behavior | Best for | Durability |
|---|---|---|:---:|
| `memory` | Entirely in RAM. Data is lost when the container stops. | CI and ephemeral tests | None |
| `persistent` | Loaded at startup and flushed to disk immediately on every write operation. | Simple local state preservation with immediate persistence | Medium |
| `hybrid` | In-memory performance with periodic async flushing every 5 seconds. | Local development | Good |
| `wal` | Write-ahead log. Every mutation is logged before responding. | Maximum durability | Highest |

Per-service overrides use the map form: `FLOCI_OCI_STORAGE_SERVICES_OBJECTSTORAGE_MODE=wal`.

For more detail, see the [Storage Configuration documentation](https://floci.io/floci-oci/configuration/storage/).

## Multi-Tenancy Isolation

floci-oci supports per-tenancy resource isolation with no extra setup. The tenancy OCID in your signing key's `keyId` is the storage partition: requests signed with different tenancy OCIDs see fully isolated resources.

```bash
# Two profiles with different tenancy OCIDs see independent worlds
oci --profile TENANCY_A iam user list --endpoint http://localhost:4599
oci --profile TENANCY_B iam user list --endpoint http://localhost:4599
```

Unsigned requests fall back to `FLOCI_OCI_DEFAULT_TENANCY_ID`. Compartments are a field on each resource (filtered via `compartmentId`), exactly as on real OCI. Tenancy is the isolation boundary, compartments are the organizational one.

## SDK Integration

Point your existing OCI SDK at `http://localhost:4599`. Any locally generated RSA key works: by default the signature is parsed for tenancy/user context, never verified. `FLOCI_OCI_AUTH_SIGNATURE_VERIFICATION=known-keys` or `strict` verifies it against uploaded API keys ([Request signing](docs/services/identity.md#request-signing)).

<details>
<summary><strong>Java, oci-java-sdk</strong></summary>

```java
KeyPair pair = KeyPairGenerator.getInstance("RSA").generateKeyPair();
var auth = SimpleAuthenticationDetailsProvider.builder()
        .tenantId("ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000")
        .userId("ocid1.user.oc1..anyuser")
        .fingerprint("aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99")
        .privateKeySupplier(() -> new ByteArrayInputStream(pemOf(pair)))
        .region(Region.US_ASHBURN_1)
        .build();

ObjectStorageClient client = ObjectStorageClient.builder().build(auth);
client.setEndpoint("http://localhost:4599");

String namespace = client.getNamespace(GetNamespaceRequest.builder().build()).getValue();
client.createBucket(CreateBucketRequest.builder()
        .namespaceName(namespace)
        .createBucketDetails(CreateBucketDetails.builder()
                .name("my-bucket")
                .compartmentId(auth.getTenantId())
                .build())
        .build());
```

</details>

<details>
<summary><strong>Python, oci</strong></summary>

```python
import oci

config = {
    "user": "ocid1.user.oc1..anyuser",
    "fingerprint": "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99",
    "tenancy": "ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000",
    "region": "us-ashburn-1",
    "key_file": "~/.oci/floci_key.pem",   # any locally generated key
}

client = oci.object_storage.ObjectStorageClient(
    config, service_endpoint="http://localhost:4599")

namespace = client.get_namespace().data
client.put_object(namespace, "my-bucket", "hello.txt", b"hello from floci-oci")
print(client.get_object(namespace, "my-bucket", "hello.txt").data.content)
```

</details>

<details>
<summary><strong>Go, oci-go-sdk</strong></summary>

```go
package main

import (
	"context"
	"fmt"
	"github.com/oracle/oci-go-sdk/v65/common"
	"github.com/oracle/oci-go-sdk/v65/containerengine"
)

func main() {
	provider := common.NewRawConfigurationProvider(
		"ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000",
		"ocid1.user.oc1..anyuser",
		"us-ashburn-1",
		"aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99",
		"-----BEGIN RSA PRIVATE KEY-----\n...\n-----END RSA PRIVATE KEY-----",
		nil,
	)

	client, err := containerengine.NewContainerEngineClientWithConfigurationProvider(provider)
	if err != nil {
		panic(err)
	}
	client.Host = "http://localhost:4599"

	resp, err := client.CreateCluster(context.Background(), containerengine.CreateClusterRequest{
		CreateClusterDetails: containerengine.CreateClusterDetails{
			CompartmentId:     common.String("ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000"),
			Name:              common.String("go-demo-cluster"),
			VcnId:             common.String("ocid1.vcn.oc1.iad.demovcn"),
			KubernetesVersion: common.String("v1.30.1"),
		},
	})
	if err != nil {
		panic(err)
	}
	fmt.Println("Cluster OCID:", *resp.Cluster.Id)
}
```

</details>

<details>
<summary><strong>Bash, OCI CLI</strong></summary>

```bash
# One-time throwaway profile
mkdir -p ~/.oci && openssl genrsa -out ~/.oci/floci_key.pem 2048
cat >> ~/.oci/config <<'EOF'
[FLOCI]
user=ocid1.user.oc1..flocilocaluser0000000000000000000000000000000000000000000000
fingerprint=aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99
tenancy=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000
region=us-ashburn-1
key_file=~/.oci/floci_key.pem
EOF

oci --profile FLOCI os ns get --endpoint http://localhost:4599
```

</details>

## Terraform and OpenTofu

The official `oracle/oci` provider works against floci-oci through its per-client host overrides, with no provider fork and no wrapper:

```bash
export TF_VAR_CLIENT_HOST_OVERRIDES="oci_identity.IdentityClient=http://localhost:4599;oci_object_storage.ObjectStorageClient=http://localhost:4599"
```

```hcl
provider "oci" {
  tenancy_ocid     = "ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000"
  user_ocid        = "ocid1.user.oc1..anyuser"
  fingerprint      = "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"
  private_key_path = "./any_local_key.pem"
  region           = "us-ashburn-1"
}

resource "oci_objectstorage_bucket" "demo" {
  compartment_id = "ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000"
  namespace      = "floci-local"
  name           = "demo-bucket"
}
```

The full apply → plan (zero drift) → destroy cycle is validated in CI for both Terraform and OpenTofu. See [`compatibility-tests/compat-terraform`](./compatibility-tests/compat-terraform/) for a working example.

## Compatibility Testing

The [`compatibility-tests`](./compatibility-tests/) directory validates floci-oci with real SDKs and IaC tooling, not just theoretical protocol adherence.

| Module | Language / Tool | SDK / Client | Tests |
|---|---|---|---:|
| `sdk-test-java` | Java | oci-java-sdk (incl. OKE integration, Organizations child tenancies, invitations, domains and subscriptions, governance rules, the Functions management plane, and a JDBC connection to a PostgreSQL DB system, custom configurations and an in-place restore, Container Instances with their logs and VNIC, OCI Cache clusters over RESP and TLS, Load Balancer, Compute instances) | 52 |
| `sdk-test-python` | Python 3 | oci (incl. `UploadManager` streaming, Organizations invitations, domains, subscriptions and orders, governance rules, OKE clusters and node pools, PostgreSQL custom configurations, backups and instance patches, Container Instances, OCI Cache clusters, Load Balancer, Network Load Balancer, Compute instances) | 79 |
| `sdk-test-go` | Go | oci-go-sdk (Identity, Object Storage incl. multipart, Queue, Streaming, KMS, Vault and Secrets, the Functions management plane, OKE, OCI Cache, Compute instances) | 22 |
| `sdk-test-cli` | Bash / BATS | OCI CLI 3.96.0 (all 10 services, incl. error codes, PAR access, kubectl through the OKE exec kubeconfig, Container Instances, OCI Cache, Load Balancer and Compute instances) | 96 |
| `compat-terraform` | Terraform | oracle/oci provider (14 resources, zero-drift plan) | 6 |
| `compat-opentofu` | OpenTofu | oracle/oci provider (14 resources, zero-drift plan) | 6 |

Run everything in Docker against a compose-built emulator:

```bash
make compat-docker
```

Or a single suite against a locally running emulator: `make test-java-compat`, `make test-python-compat`, `make test-cli-compat`, `make test-go-compat`, `make test-terraform-compat`, `make test-opentofu-compat`.

## Image Tags

Every tag combines a variant and a channel.

| Channel | Standard | Compat with OCI CLI and Python SDK |
|---|---|---|
| Release, floating | `latest` | `latest-compat` |
| Release, pinned | `x.y.z` | `x.y.z-compat` |
| Nightly, floating | `nightly` | `nightly-compat` |
| Nightly, dated | `nightly-mmddyyyy` | `nightly-mmddyyyy-compat` |

Use `latest` for stable releases, a pinned version for reproducible builds, and `nightly` to track `main`.

```yaml
# Recommended
image: floci/floci-oci:latest

# Includes the OCI CLI and the oci Python SDK
image: floci/floci-oci:latest-compat

# Pinned release
image: floci/floci-oci:x.y.z

# Track main
image: floci/floci-oci:nightly
```

The compat image ships a throwaway API key and config, so the CLI works with no setup:

```bash
docker run -d --name floci-oci -p 4599:4599 floci/floci-oci:latest-compat
docker exec floci-oci ocilocal os ns get
```

`ocilocal` is a thin wrapper that points `oci` at the emulator. The bundled key exists
only because the OCI CLI refuses to run without one. floci-oci parses request
signatures but never verifies them, so the key is public by design. Never point that
config at real OCI.

### Release train

Stable releases ship on the **15th and the last day of each month**, cut automatically at 00:30 US Central time. Between trains, `floci/floci-oci:nightly` tracks `main`. Every merged fix is available the next day, and dated `nightly-mmddyyyy` tags let you pin a specific night's build.

Versions are derived from Conventional Commits by [semantic-release](https://github.com/semantic-release/semantic-release); `CHANGELOG.md` is generated, never hand-edited. Releases are cut from `main` only: there are no maintenance branches.

## Configuration

All settings are overridable through environment variables with the `FLOCI_OCI_` prefix.

| Variable | Default | Description |
|---|---|---|
| `FLOCI_OCI_PORT` | `4599` | Port exposed by the floci-oci API |
| `FLOCI_OCI_DEFAULT_REGION` | `us-ashburn-1` | Home region given to a tenancy the first time it is seen, which is also where its requests land when the `Host` names no OCI region |
| `FLOCI_OCI_DEFAULT_REALM` | `oc1` | Realm key for OCIDs when the region is not a known OCI region; known regions use their own realm (e.g. `uk-gov-london-1` is `oc4`) |
| `FLOCI_OCI_DEFAULT_TENANCY_ID` | `ocid1.tenancy.oc1..flocilocal…` | Tenancy used for unsigned requests |
| `FLOCI_OCI_DEFAULT_NAMESPACE` | `floci-local` | Object Storage namespace |
| `FLOCI_OCI_BASE_URL` | `http://localhost:4599` | Base URL used when floci-oci returns service URLs |
| `FLOCI_OCI_HOSTNAME` | Unset | Hostname used in returned URLs when floci-oci runs inside Docker Compose |
| `FLOCI_OCI_STORAGE_MODE` | `memory` | Storage mode: `memory`, `persistent`, `hybrid`, or `wal` |
| `FLOCI_OCI_STORAGE_PERSISTENT_PATH` | `./data` | Directory used for persisted state |
| `FLOCI_OCI_AUTH_REQUIRE_SIGNATURE` | `false` | Reject unsigned requests with 401 `NotAuthenticated`. `/health`, `/_floci/*`, the deprecated `/_floci-oci/*` and pre-authenticated requests (`/p/*`) are always exempt |
| `FLOCI_OCI_TLS_ENABLED` | `false` | Serve HTTPS + HTTP on the same port |

Full reference: [configuration docs](https://floci.io/floci-oci/configuration/environment-variables/)

### Multi-container Docker Compose

When your application runs in a different container, set `FLOCI_OCI_HOSTNAME` to the floci-oci service name so returned URLs resolve correctly.

```yaml
services:
  floci-oci:
    image: floci/floci-oci:latest
    ports:
      - "4599:4599"
    environment:
      - FLOCI_OCI_HOSTNAME=floci-oci

  my-app:
    environment:
      - OCI_ENDPOINT=http://floci-oci:4599
    depends_on:
      - floci-oci
```

## Community

Join the Floci community on [Slack](https://floci.io/slack) or [GitHub Discussions](https://github.com/orgs/floci-io/discussions). Feature ideas, compatibility questions, design tradeoffs, and rough proposals are welcome.

## Sponsors

Floci is independent open source, funded by the people and companies who use it.
Sponsorship buys gratitude and nothing else: every emulated service is free for
everyone, forever, and no sponsor gets features, priority, or roadmap influence
that the rest of the Flock does not.

### 🥇 Gold

Large logo with top placement in the emulator READMEs and on floci.io, plus a
mention in release notes.

[IceGuard](https://github.com/iceguard) · [Softmax](https://softmax.com/)

### 🥈 Silver

Logo in the emulator READMEs and on floci.io, plus a mention in release notes.

*Your logo here. [Become a sponsor](https://github.com/sponsors/floci-io).*

### 🥉 Community

Name in the emulator READMEs, a sponsor badge on GitHub, and our sincere thanks.

[AutoScout24](https://www.autoscout24.com) · [Nexxion AI](https://nexxion.ai/) · [Rod Jenkins](https://github.com/scriptmonkey) · [RangeWX](https://rangewx.com) · [Kris Monsen](https://github.com/N35N0M)

Every sponsor, including the Friends of the Flock who support Floci outside these
tiers, is listed in [THANKS.md](https://github.com/floci-io/.github/blob/main/THANKS.md).

**[Sponsor Floci](https://github.com/sponsors/floci-io)**

## Star History

<p align="center">
  <a href="https://www.star-history.com/?repos=floci-io%2Ffloci-oci&type=date&legend=top-left">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=floci-io/floci-oci&type=date&theme=dark&legend=top-left" />
      <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=floci-io/floci-oci&type=date&legend=top-left" />
      <img width="600" alt="Star History Chart" src="https://api.star-history.com/chart?repos=floci-io/floci-oci&type=date&legend=top-left" />
    </picture>
  </a>
</p>

## Contributors

<a href="https://github.com/floci-io/floci-oci/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=floci-io/floci-oci&max=100&columns=20" />
</a>

## License

MIT. Use it however you want.
