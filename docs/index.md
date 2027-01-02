# floci-oci

<p align="center">
  <img src="assets/floci.svg" alt="floci-oci" width="500" />
</p>

<p align="center"><em>Light, fluffy, and always free — now for Oracle Cloud</em></p>

---

floci-oci is a fast, free, and open-source local **Oracle Cloud Infrastructure (OCI)** emulator built for developers who need reliable OCI services in development and CI without cost, complexity, or vendor lock-in.

It implements real OCI wire protocols so the official OCI SDKs, the OCI CLI, Terraform, and OpenTofu work unchanged against `http://localhost:4599`.

## The Floci family

| Emulator                                               | Cloud | Port |
|--------------------------------------------------------|---|---|
| [floci](https://github.com/floci-io/floci)             | AWS | 4566 |
| [floci-az](https://github.com/floci-io/floci-az)       | Azure | 4577 |
| [floci-gcp](https://github.com/floci-io/floci-gcp)     | GCP | 4588 |
| **[floci-oci](https://github.com/floci-io/floci-oci)** | **OCI** | **4599** |

## Supported services

| Service | API | Coverage |
|---|---|---|
| Identity (IAM) | `/20160918/…` | Compartments, users, groups, memberships, policies, availability and fault domains, regions, region subscriptions, tenancy, work requests |
| Object Storage | `/n/{ns}/b/{bucket}/o/{object}` | Namespaces, buckets, objects, listing, rename, copy, multipart uploads, pre-authenticated requests, work requests |
| Queue | `/20210201/…` | Queues, messages, visibility timeouts, dead-letter queues, stats |
| Vault, KMS & Secrets | `/20180608/…`, `/20190301/…` | Vaults, keys, real AES-GCM/RSA/ECDSA crypto, secrets and bundles |
| Streaming | `/20180418/…` | Stream pools with a Kafka endpoint on Redpanda, streams, partitions, cursors, consumer groups |
| Functions | `/20260325/…`, `/20181201/…` | Applications, functions, real invocation via an Fn Project sidecar |
| API Gateway | `/20190501/…` | Gateways, deployments, work requests; routing to stock responses, HTTP backends and Functions |
| Logging | `/20200531/…`, `/20200831/…`, `/20190909/…` | Log groups, logs, saved searches, PutLogs, SearchLogs with the query language |
| Connector Hub | `/20200909/…` | Connectors from Streaming and Logging to Object Storage, Functions and Streaming, log filters, work requests |
| NoSQL Database | `/20190828/…` | Tables from DDL, indexes, rows with conditional writes and TTL, SQL SELECT queries |
| DNS | `/20180115/…` | Zones, records and RRSets with PATCH preconditions, private views, VCN resolvers |
| Load Balancer | `/20170115/…` | Load balancers, backend sets, health checkers, backends, listeners, rule sets, routing policies, path route sets, certificates, work requests; listeners forward HTTP and TCP on their own host ports, terminate TLS, and run health checks |
| Network Load Balancer | `/20200501/…` | Network load balancers, backend sets, health checkers, backends, listeners, health, work requests; listeners forward TCP and UDP on their own host ports and run health checks |
| Monitoring | `/20180401/…` | Custom metrics, MQL queries, alarms notifying Notifications and Streaming, suppressions |
| Notifications | `/20181201/…` | Topics, subscriptions, publish; HTTPS and Functions delivery, other protocols recorded |
| Container Engine for Kubernetes (OKE) | `/20180222/…` | Clusters, node pools, options, kubeconfig generation, work requests, real k3s sidecar |
| Compute | `/20160918/instances…`, `/20160918/volumes…`, `/20160918/blockVolumeReplicas…` | Instances on Docker with SSH, user data and the metadata service, power actions, attachments, boot volumes, block volumes and their replicas, images, shapes |
| Container Instances | `/20210415/…` | Container instances running on Docker, containers, logs, start/stop/restart, volumes, image pull secrets, shapes, work requests |
| Database with PostgreSQL | `/20220915/…` | DB systems, start/stop/restart, password reset, connection details, shapes, default and custom configurations, backups and restore, instances and replicas, Kerberos and insight settings, work requests, real PostgreSQL sidecar |
| MySQL HeatWave | `/20190415/…` | DB systems, start/stop/restart, manual backups and restore, shapes, versions, default and custom configurations, work requests, real MySQL sidecar |
| OCI Cache | `/20220315/…` | Redis and Valkey clusters, nodes, work requests, real Valkey or Redis sidecar |
| Autonomous Database | `/20160918/autonomousDatabases…` | Autonomous Databases, start/stop/restart, wallet generation, work requests (Autonomous Database Free sidecar, or mock mode) |
| Base Database | `/20160918/dbSystems…` | DB systems with their DB home, database and nodes, Data Guard associations, shapes and versions, work requests (management plane only) |
| Autonomous Recovery Service | `/20210216/…` | Recovery Service subnets, work requests |
| Oracle Integration | `/20190131/…` | Integration instances, work requests |
| Organizations | `/20230401/…` | Child tenancies, organizations, organization tenancies, links, invitations, domains, subscriptions, orders, work requests |
| Governance Rules | `/20220504/…` | Governance rules, inclusion criteria, tenancy attachments, enforced rules, work requests |

## Quick start

```bash
docker compose up -d
curl http://localhost:4599/_floci/health
oci os ns get --endpoint http://localhost:4599
```

See the [Quick Start](getting-started/quick-start.md) for details.
