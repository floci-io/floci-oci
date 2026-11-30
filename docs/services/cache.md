# OCI Cache

OCI Cache clusters (Redis and Valkey), API version `20220315` (SDK package `redis`, client
`RedisClusterClient`, CLI `oci redis redis-cluster`, Terraform `oci_redis_redis_cluster`). Each
cluster is backed by a real Valkey or Redis container, so the primary endpoint `GetRedisCluster`
returns is one an application can connect to with any Redis client. Real OCI serves the API on
`redis.{region}.oci.{domain}`; floci-oci serves it on port 4599 with the other services.

## Supported operations

| Area | Operations |
|---|---|
| Clusters | `CreateRedisCluster`, `GetRedisCluster`, `ListRedisClusters`, `UpdateRedisCluster`, `DeleteRedisCluster`, `ChangeRedisClusterCompartment` |
| Nodes | `ListRedisClusterNodes` |
| Work requests | `GetWorkRequest`, `ListWorkRequests`, `ListWorkRequestErrors`, `ListWorkRequestLogs`, `CancelWorkRequest` |

## How a cluster runs

- **One container per cluster.** `CreateRedisCluster` returns the cluster `CREATING` with an
  `IN_PROGRESS` work request and starts a container in the background. Once the server answers
  `PING` the cluster becomes `ACTIVE` and the work request `SUCCEEDED`. A container that exits, or
  one that does not answer within `FLOCI_OCI_SERVICES_REDIS_READY_TIMEOUT_SECONDS` (default 60),
  marks the cluster `FAILED` and its work request `FAILED`, with the reason listed by
  `ListWorkRequestErrors`.
- **Software version and image.** `VALKEY_8_1` and `VALKEY_7_2` run
  `FLOCI_OCI_SERVICES_REDIS_VALKEY_IMAGE` (default `valkey/valkey:{version}-alpine`, with `8.1` or
  `7.2`); `REDIS_7_0` and `V7_0_5` run `FLOCI_OCI_SERVICES_REDIS_REDIS_IMAGE` (default
  `redis:{version}-alpine`, with `7.0` or `7.0.5`). A new `softwareVersion` on
  `UpdateRedisCluster` restarts the server on the new image.
- **The port.** OCI Cache listens on 6379, and the RedisCluster model has no port field: clients
  assume 6379. Host ports come from `FLOCI_OCI_SERVICES_REDIS_BASE_PORT`..`MAX_PORT` (default
  `6379..6478`), so the first cluster on the host sits on the port clients assume. A later cluster
  gets the next free port, which floci-oci logs (`clients must use port ...`) since it cannot travel
  on the wire. When floci-oci runs in a container, the endpoint is the cluster container's name on
  port 6379, which other containers on the shared network reach directly.
- **Endpoints.** `primaryFqdn`, `replicasFqdn` and every node's `privateEndpointFqdn` name the one
  container: `localhost` on the host, the container's name in a container. The IP fields carry the
  address that name resolves to from floci-oci (`127.0.0.1` for `localhost`).
- **Single node, plain TCP.** `nodeCount` nodes are listed, but they are one server: there are no
  replicas, and the replicas endpoint is the primary. Real OCI Cache accepts only TLS by default
  ([Connecting to an OCI Cache Cluster](https://docs.oracle.com/en-us/iaas/Content/ocicache/connecttocluster.htm)); floci-oci serves plain RESP, so connect without TLS.
- **No persistence.** The server keeps its data in memory. A version change, a restart of
  floci-oci or a reset empties the cache, as a node replacement would on OCI.
- **Delete** removes the container and releases its port, then the cluster itself: `GetRedisCluster`
  answers `404`, which Terraform reads as deleted. When Docker refuses to remove the container,
  the delete's work request is `FAILED` with the Docker error, the cluster is `FAILED` and keeps
  its port, and it can be deleted again (inferred).
- **Mock mode** (`FLOCI_OCI_SERVICES_REDIS_MOCK=true`) starts nothing: clusters become `ACTIVE` at
  once, with endpoints in OCI's documented shape (`<id>-p.redis.<region>.oci.oraclecloud.com`)
  that nothing listens on.

## Wire notes

- `CreateRedisCluster` answers `200` with the RedisCluster, `etag` and `opc-work-request-id`.
  Update, delete and changeCompartment answer `202` with only `opc-work-request-id`.
- Lists are wrapped collections (`{"items": [...]}`: `RedisClusterCollection`,
  `RedisNodeCollection`, `WorkRequestSummaryCollection`, `WorkRequestErrorCollection`,
  `WorkRequestLogEntryCollection`), paged with `limit`, `page` and `opc-next-page`.
  `ListRedisClusters` takes `compartmentId`, `lifecycleState`, `displayName`, `id`, `sortBy`
  (`timeCreated`, `displayName`) and `sortOrder`; `compartmentId` is optional, as in the SDK.
- Work requests carry one resource with `entityType` `redisCluster` and the action Terraform
  matches: `CREATED` for a create, `UPDATED` for an update or a compartment move, `DELETED` for a
  delete. The operation types are `CREATE_REDIS_CLUSTER`, `UPDATE_REDIS_CLUSTER`,
  `DELETE_REDIS_CLUSTER` and `MOVE_REDIS_CLUSTER`. The `entityType` value is inferred; Terraform
  only needs it to contain `cluster`.
- `subnetId` and `nsgIds` must exist in Networking, otherwise
  `400 RelatedResourceNotAuthorizedOrNotFound`, and a subnet or NSG a cluster uses cannot be
  deleted. Missing mandatory fields answer `400 MissingParameter`; an unknown `softwareVersion`,
  `clusterMode` or `lifecycleState` answers `400 InvalidParameter`.
- The cluster OCID type is `rediscluster` (inferred).

## Emulator choices

These are floci-oci's own; no Oracle source in the reference corpus states them.

- `clusterMode` defaults to `NONSHARDED`. A `SHARDED` cluster is recorded and listed with
  `shardCount` (default 3) times `nodeCount` nodes in mock mode; with the sidecar it goes `FAILED`
  with a failed work request, since sharding is not emulated yet. `shardCount` on a non-sharded
  cluster is `400 InvalidParameter`.
- `nodeCount` must be at least 1 and `nodeMemoryInGBs` greater than 0; the memory is recorded, not
  enforced on the container.
- Node display names are `<cluster displayName>-<n>`.
- An update, a delete or a move the cluster's state does not allow is refused with `409`:
  `IncorrectState` while the cluster is `CREATING`, `UPDATING` or `DELETING`, which OCI SDKs
  retry, and `Conflict` otherwise. A delete cancels an operation in progress.
- `CancelWorkRequest` answers `409 Conflict`: operations are not cancellable.

## Quickstart

```bash
# A cluster on an existing subnet (see the Networking page for creating one)
oci redis redis-cluster redis-cluster create \
  --compartment-id "$COMPARTMENT" --subnet-id "$SUBNET" \
  --display-name sessions --node-count 1 --node-memory-in-gbs 2 \
  --software-version VALKEY_8_1 --wait-for-state SUCCEEDED

# Connect with the primary endpoint
HOST=$(oci redis redis-cluster redis-cluster-summary list-redis-clusters --compartment-id "$COMPARTMENT" \
  --display-name sessions --query 'data.items[0]."primary-fqdn"' --raw-output)
valkey-cli -h "$HOST" -p 6379 PING
```

## Not emulated

TLS, IAM authentication and identity tokens, OCI Cache users and their attach and detach
operations, configuration sets and default configuration sets, engine options, backups and
export to Object Storage, import from Object Storage, cross-region replication (secondary clusters,
switchover, convert to standalone), sharded clusters with the sidecar, real replicas, and IPv6
endpoints. Each is a follow-up in the backlog.
