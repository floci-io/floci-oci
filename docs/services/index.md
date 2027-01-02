# Services Overview

| Service | API root | Coverage |
|---|---|---|
| [Identity (IAM)](identity.md) | `/20160918/…` | Compartments, users, groups, memberships, policies, reference data, work requests |
| [Object Storage](object-storage.md) | `/n/{ns}/b/{bucket}/o/{object}` | Buckets, objects, listing, rename, copy, batch delete, multipart, pre-authenticated requests, Amazon S3 Compatibility API |
| [DNS](dns.md) | `/20180115/…` | Zones by name or OCID, `GLOBAL` and `PRIVATE` scopes, protected SOA and NS, zone, domain and RRSet reads, PUT and PATCH (`ADD`, `REMOVE`, `REQUIRE`, `PROHIBIT`), normalized RDATA, private views, VCN resolvers, records resolved for sidecars by the embedded DNS server |
| [Networking (VCN)](networking.md) | `/20160918/…` | VCNs with default route table, security list and DHCP options, subnets, internet, NAT and service gateways, dynamic routing gateways with VCN attachments, route tables, security lists, network security groups and rules, DHCP options, CIDR validation |
| [Load Balancer](load-balancer.md) | `/20170115/…` | Load balancers (work-request driven, every mutation bodyless), backend sets, health checkers, backends named `ip:port`, listeners, rule sets, routing policies, path route sets, certificates, health, shapes, policies and protocols catalogs; HTTP and TCP listeners forward to backends by policy on their own host ports, with TLS terminated by the load balancer's certificate, health checks report OK or CRITICAL |
| [Network Load Balancer](network-load-balancer.md) | `/20200501/…` | Network load balancers, backend sets, health checkers (TCP, UDP, HTTP, HTTPS, DNS), backends by address or by instance and private IP OCID, listeners, health and operational status, policies and protocols catalogs, work requests; TCP and UDP listeners forward to backends by 2, 3 or 5-tuple hash on their own host ports, with drain, backup, fail open, instant failover and PROXY protocol v2 |
| [Queue](queue.md) | `/20210201/…` | Queues (work-request driven), messages with visibility timeouts and DLQ, stats, channels |
| [Vault, KMS & Secrets](kms-vault.md) | `/20180608/…`, `/20190301/…` | Vaults, keys and versions, **real** AES-GCM/RSA/ECDSA crypto, secrets and bundles |
| [Streaming](streaming.md) | `/20180418/…` | Stream pools (DefaultPool per compartment, a Kafka endpoint on Redpanda), streams, partitioned log, cursors (incl. group cursors), commit/heartbeat |
| [Functions](functions.md) | `/20260325/…`, `/20181201/…` | Applications, functions, real invocation via an `fnproject/fnserver` sidecar |
| [API Gateway](api-gateway.md) | `/20190501/…`, gateway hostnames | Gateways and deployments (work-request driven) with the specification stored verbatim, resource locks; a data plane on each gateway's hostname routing to stock responses, HTTP backends and Functions, with CORS policies enforced |
| [Events](events.md) | `/20181201/rules` | Rules with Oracle's condition matching (nesting, arrays, wildcards, child compartments); Object Storage bucket and object events delivered to Functions, Streaming and Notifications |
| [Logging](logging.md) | `/20200531/…`, `/20200831/…`, `/20190909/search` | Log groups and logs (work-request driven), saved searches, PutLogs ingestion in Oracle's log format, SearchLogs with the Logging query language (search, where, sort, top, dedup, select, count, summarize) |
| [Connector Hub](connector-hub.md) | `/20200909/…` | Connectors that move data from Streaming and Logging to Object Storage, Functions and Streaming, with batch settings, log filters, retries, activate and deactivate, work requests |
| [NoSQL Database](nosql.md) | `/20190828/…` | Tables created from DDL (work-request driven), indexes, row put/get/delete with conditional writes, identity and UUID columns and TTL, SQL SELECT queries with WHERE, ORDER BY, LIMIT/OFFSET, variables and aggregates, SQL INSERT, UPSERT, UPDATE and DELETE, prepare and summarize |
| [Monitoring](monitoring.md) | `/20180401/…` | Custom metrics (PostMetricData, SummarizeMetricsData with MQL, ListMetrics), alarms evaluated every minute with pending duration, overrides and repeat notifications to Notifications and Streaming, alarm status, history, dimension states, suppressions |
| [Notifications](notifications.md) | `/20181201/topics`, `/20181201/subscriptions` | Topics, subscriptions with confirmation and unsubscribe links, PublishMessage; real HTTPS POST and Functions delivery with retries, email, Slack, PagerDuty and SMS recorded in an inspection endpoint |
| [Container Engine for Kubernetes (OKE)](containerengine.md) | `/20180222/…` | Clusters CRUD, Node Pools CRUD, Options, Kubeconfig generation, work requests, real k3s sidecar |
| [Container Registry (OCIR)](artifacts.md) | `/20160918/container/…`, `/v2/…` | Container repositories, images read live from the registry, container configuration with create-on-first-push; Docker push and pull through a real `registry:2` sidecar |
| [Compute](compute.md) | `/20160918/instances…`, `/20160918/volumes…`, `/opc/v2/…` | Instances on Docker with SSH, user data, the metadata service on 169.254.169.254 and instance principals, power actions, VNIC, boot volume and block volume attachments, boot volumes and block volumes on Docker volumes, volume backups and restore, volume backup policy assignments, platform images and shapes; one VNIC per instance served by Networking |
| [Container Instances](container-instances.md) | `/20210415/…` | Container instances on Docker (one pod per instance on the shared network), containers, logs, start/stop/restart, restart policies, EMPTYDIR and CONFIGFILE volumes, BASIC and VAULT image pull secrets, local OCIR images, shapes, work requests; one VNIC per instance served by Networking |
| [Database with PostgreSQL](psql.md) | `/20220915/…` | DB systems CRUD, start/stop/restart, password reset, connection details with a CA certificate, shapes, custom configurations, default configurations, backups, restore and point-in-time recovery, instance patches, failover and replicas, Kerberos and insight settings, work requests, real PostgreSQL sidecar |
| [MySQL HeatWave](mysql.md) | `/20190415/…` | DB systems CRUD, start/stop/restart, manual backups and restore, shapes, versions, default and custom configurations, work requests, real MySQL sidecar |
| [OCI Cache](cache.md) | `/20220315/…` | Redis and Valkey clusters CRUD, nodes, compartment moves, work requests, real Valkey or Redis sidecar |
| [Autonomous Database](autonomous-database.md) | `/20160918/autonomousDatabases…` | Autonomous Databases CRUD, start/stop/restart, wallet generation, work requests on the core work-request client; one Autonomous Database Free container per database, or management plane only in mock mode |
| [Base Database](db-systems.md) | `/20160918/dbSystems…` | DB systems CRUD and compartment moves, DB homes, databases, DB nodes with start and stop, Data Guard associations with switchover, failover and reinstate, shapes and versions, work requests on the core work-request client; management plane only |
| [Autonomous Recovery Service](recovery.md) | `/20210216/…` | Recovery Service subnets CRUD, compartment moves, work requests; VCN, subnet and NSG references checked against Networking |
| [Oracle Integration](integration.md) | `/20190131/…` | Integration instances CRUD, start/stop, network endpoint, compartment and data retention changes, work requests; management plane only |
| [Organizations](organizations.md) | `/20230401/…` | Child tenancies with their own home region and isolated storage, organizations, organization tenancies, transfer approval, links and link features, invitations, governance opt-in, domains and domain governance, subscriptions and subscription mappings, orders, work requests |
| [Governance Rules](governance-rules.md) | `/20220504/…` | Governance rules (quota, tag, allowed regions), inclusion criteria, tenancy attachments, enforced rules, work requests; allowed regions enforced on region subscriptions |

## Wire contract

Every service follows the OCI wire contract:

- **Errors** are `{"code": "...", "message": "..."}` with the correct HTTP status;
  missing resources report `404 NotAuthorizedOrNotFound` exactly as real OCI does.
- Every response carries an **`opc-request-id`** header (echoing yours if provided),
  and `opc-client-request-id` is echoed back.
- Lists paginate via `limit`/`page` query parameters and the **`opc-next-page`**
  response header. Identity lists return bare JSON arrays.
- Mutations carry **`etag`** headers and honour `if-match` / `if-none-match`.
- Writes honour **`opc-retry-token`**: a repeat of a successful request with the same token, within
  24 hours, returns the first response (status, headers and body, with a request id of its own) instead
  of running the action again, so an SDK retry after a lost response never makes a second resource.
  A token is scoped to the tenancy, region, method and path. Reusing it with a different request is
  `409 Conflict` (OCI does not document this case for these services; that answer is floci-oci's
  choice), field order in the body does not count as different, and a request that fails does not use
  its token up. Object Storage, Functions and Secrets declare no retry token, and their binary uploads
  are never replayed. Once the resource a token created is deleted (any successful `DELETE` of its
  OCID), a retry with that token is `409 InvalidatedRetryToken`, as in real OCI. A delete answered with a
  work request counts once that work request has `SUCCEEDED`: while it runs, or if it `FAILED` (a
  compartment that still holds resources), the token keeps replaying. Deletes that do not go
  through such a request, like a cascade from a parent or KMS and Vault scheduled deletion, do not
  invalidate the token, and those retries keep replaying.
- Async operations return **202 + `opc-work-request-id`**, pollable via the
  work-request endpoints.

## Disabling a service

```bash
FLOCI_OCI_SERVICES_IDENTITY_ENABLED=false
FLOCI_OCI_SERVICES_OBJECTSTORAGE_ENABLED=false
FLOCI_OCI_SERVICES_QUEUE_ENABLED=false
FLOCI_OCI_SERVICES_NETWORKING_ENABLED=false
FLOCI_OCI_SERVICES_KMS_ENABLED=false
FLOCI_OCI_SERVICES_VAULT_ENABLED=false
FLOCI_OCI_SERVICES_STREAMING_ENABLED=false
FLOCI_OCI_SERVICES_FUNCTIONS_ENABLED=false
FLOCI_OCI_SERVICES_EVENTS_ENABLED=false
FLOCI_OCI_SERVICES_OKE_ENABLED=false
FLOCI_OCI_SERVICES_ARTIFACTS_ENABLED=false
FLOCI_OCI_SERVICES_PSQL_ENABLED=false
FLOCI_OCI_SERVICES_MYSQL_ENABLED=false
FLOCI_OCI_SERVICES_DATABASE_ENABLED=false
FLOCI_OCI_SERVICES_REDIS_ENABLED=false
FLOCI_OCI_SERVICES_CONTAINERINSTANCES_ENABLED=false
FLOCI_OCI_SERVICES_COMPUTE_ENABLED=false
```

Disabled services answer `503 ServiceUnavailable`.
