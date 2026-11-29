# Load Balancer

OCI Load Balancer, API version `20170115`. The management plane only: load balancers, backend
sets, health checkers, backends and listeners are stored and read back the way the OCI SDKs, the
OCI CLI and Terraform expect, but **no traffic is carried**. No port is bound for a listener and
no health check runs, so health always reads `UNKNOWN`. Everything runs in process on port 4599.

The real service lives on the `iaas.{region}.oraclecloud.com` host it shares with Networking
(oci-go-sdk `loadbalancer_client.go`). floci-oci serves every service on one port, so point the
Load Balancer client at the emulator endpoint as you do for Networking.

## Supported operations

| Area | Operations |
|---|---|
| Load balancers | CreateLoadBalancer, GetLoadBalancer, ListLoadBalancers, UpdateLoadBalancer, DeleteLoadBalancer, ChangeLoadBalancerCompartment, UpdateLoadBalancerShape, UpdateNetworkSecurityGroups |
| Backend sets | CreateBackendSet, GetBackendSet, ListBackendSets, UpdateBackendSet, DeleteBackendSet |
| Health checkers | GetHealthChecker, UpdateHealthChecker |
| Backends | CreateBackend, GetBackend, ListBackends, UpdateBackend, DeleteBackend |
| Listeners | CreateListener, UpdateListener, DeleteListener, ListListenerRules |
| Health | GetLoadBalancerHealth, GetBackendSetHealth, GetBackendHealth, ListLoadBalancerHealths |
| Catalogs | ListShapes, ListPolicies, ListProtocols |
| Work requests | GetWorkRequest, ListWorkRequests |

Not emulated: certificates, hostnames, path route sets, rule sets, routing policies and SSL
cipher suites. Their paths answer `501 MethodNotImplemented`, and their embedded maps on a load
balancer are always `{}`. TLS is not emulated either: an `sslConfiguration` on a listener or a
backend set is a `501`.

## Wire notes

- **Every mutation returns no body**, CreateLoadBalancer included: only `opc-work-request-id`.
  The work request is already `SUCCEEDED`. Terraform reads the new load balancer's id from the
  work request's `loadBalancerId`, which every Load Balancer work request carries.
- Work requests have the Load Balancer shape (`id`, `loadBalancerId`, `type`,
  `lifecycleState`, `message`, `timeAccepted`, `timeFinished`, `errorDetails`), not the core
  one. `type` is the operation name, such as `CreateListener`. They are read at
  `/20170115/loadBalancerWorkRequests/{id}` and listed per load balancer.
- **Every list is a bare JSON array.** ListLoadBalancers, ListLoadBalancerHealths, the catalogs
  and ListWorkRequests paginate with `limit`, `page` and `opc-next-page`.
- **There is no GetListener.** Listeners are read from `LoadBalancer.listeners`, a map keyed by
  listener name, as are backend sets in `LoadBalancer.backendSets`.
- **Backends are named `ipAddress:port`.** The name travels URL-encoded in the path
  (`10.0.0.3%3A8080`), as Terraform sends it.
- Only `protocol` is required on a health checker. The defaults are `port` 0 (the backend's
  port), `retries` 3, `timeoutInMillis` 3000 and `intervalInMillis` 10000 (from oci-go-sdk
  `health_checker.go`).
- GetLoadBalancer and the backend set, backend and health checker reads return the load
  balancer's `etag`, and every mutation honours `if-match`.
- `subnetIds` and `networkSecurityGroupIds` must exist in the caller's tenancy and region, or
  the request is `400 RelatedResourceNotAuthorizedOrNotFound`. Networking refuses to delete a
  subnet or NSG a load balancer still uses.
- The `flexible` shape needs `shapeDetails`, with `minimumBandwidthInMbps` from 10 up to
  `maximumBandwidthInMbps`, and that at most 8000. A fixed shape drops `shapeDetails`.
- A deleted load balancer stays readable as `DELETED`. Its backend sets, backends, listeners and
  health read as `404`.

## Quickstart

The subnet has to exist first: create one as in the [Networking quickstart](networking.md#quickstart).

```bash
E="--endpoint http://localhost:4599"
TENANCY=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000

oci lb load-balancer create $E --compartment-id "$TENANCY" --display-name web \
  --shape-name flexible --shape-details '{"minimumBandwidthInMbps":10,"maximumBandwidthInMbps":100}' \
  --subnet-ids '["<subnetId>"]' --wait-for-state SUCCEEDED

oci lb backend-set create $E --load-balancer-id <loadBalancerId> --name web \
  --policy ROUND_ROBIN --health-checker-protocol HTTP --health-checker-url-path /health \
  --wait-for-state SUCCEEDED
oci lb backend create $E --load-balancer-id <loadBalancerId> --backend-set-name web \
  --ip-address 10.0.0.3 --port 8080 --wait-for-state SUCCEEDED
oci lb listener create $E --load-balancer-id <loadBalancerId> --name http \
  --default-backend-set-name web --port 80 --protocol HTTP --wait-for-state SUCCEEDED

oci lb load-balancer get $E --load-balancer-id <loadBalancerId> --query 'data.listeners'
```

## Inferred behavior

These are not stated by the oci-go-sdk or oci-python-sdk models and are floci-oci's choice:

- Mutations answer `204 No Content`. The SDKs read only the `opc-work-request-id` header.
- `ipAddresses` is one entry, `127.0.0.1`, with `isPublic` the opposite of `isPrivate`.
- The catalogs list the shapes `10Mbps-Micro`, `10Mbps`, `100Mbps`, `400Mbps`, `8000Mbps` and
  `flexible`, the policies `ROUND_ROBIN`, `LEAST_CONNECTIONS` and `IP_HASH`, and the protocols
  `HTTP`, `HTTP2`, `TCP` and `GRPC`. Any other value is `400 InvalidParameter`.
- A health checker without `returnCode` gets 200, without `responseBodyRegex` gets `.*`, and an
  HTTP one without `urlPath` gets `/`.
- A listener whose `defaultBackendSetName` does not exist is `400 InvalidParameter`. Deleting a
  backend set a listener uses, a second backend with the same `ipAddress:port`, a second
  listener on the same port, a duplicate name and deleting a load balancer with
  `isDeleteProtectionEnabled` are all `409 Conflict`.
- Work request ids are the shared `ocid1.coreservicesworkrequest` OCIDs.

## Notes & limitations

- No data plane yet: nothing listens on a listener's port and no health check is run.
- `ipMode`, `ipv6SubnetCidr` and the request id header settings are accepted but have no
  effect. Reserved IPs are not emulated: `reservedIps` on create or update is a `501`.
- `ListLoadBalancers` ignores `detail`: the full shape is always returned.
