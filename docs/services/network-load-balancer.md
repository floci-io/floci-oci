# Network Load Balancer

OCI Network Load Balancer, API version `20200501`. Network load balancers, backend sets, health checkers,
backends and listeners are stored and read back the way the OCI SDKs, the OCI CLI and Terraform expect, and
**listeners carry traffic**: each one binds a host port of its own and forwards TCP, UDP or both to its
backends. Health checks run, so the health operations report `OK`, `WARNING` or `CRITICAL`. Everything runs in
process: no sidecar container.

For HTTP, TLS, cookies and WebSockets, see [Load Balancer](load-balancer.md), which is another service with
another API.

## Supported operations

| Area | Operations |
|---|---|
| Network load balancers | CreateNetworkLoadBalancer, GetNetworkLoadBalancer, ListNetworkLoadBalancers, UpdateNetworkLoadBalancer, DeleteNetworkLoadBalancer, ChangeNetworkLoadBalancerCompartment, UpdateNetworkSecurityGroups |
| Backend sets | CreateBackendSet, GetBackendSet, ListBackendSets, UpdateBackendSet, DeleteBackendSet |
| Health checkers | GetHealthChecker, UpdateHealthChecker |
| Backends | CreateBackend, GetBackend, ListBackends, UpdateBackend, DeleteBackend |
| Listeners | CreateListener, GetListener, ListListeners, UpdateListener, DeleteListener |
| Health | GetNetworkLoadBalancerHealth, GetBackendSetHealth, GetBackendHealth, GetBackendOperationalStatus, ListNetworkLoadBalancerHealths |
| Catalogs | ListNetworkLoadBalancersPolicies, ListNetworkLoadBalancersProtocols |
| Work requests | GetWorkRequest, ListWorkRequests, ListWorkRequestErrors, ListWorkRequestLogs |

`reservedIps`, `reservedIpv6Id`, `assignedPrivateIpv4`, `assignedIpv6` and `subnetIpv6Cidr` are a
`501 MethodNotImplemented`: a network load balancer is reached at the address of floci-oci.

## Data plane

- **Each listener gets its own host port** from
  `FLOCI_OCI_SERVICES_NETWORKLOADBALANCER_LISTENER_BASE_PORT`..`LISTENER_MAX_PORT` (default `14200..14299`),
  the same one for TCP and UDP, and not the listener's `port`. It is logged when the listener binds:

  ```
  Network load balancer ocid1.networkloadbalancer.oc1.iad.... listener dns (TCP_AND_UDP port 53) is served on host port 14200
  ```

  A listener keeps its host port across updates and, with persistent storage, across restarts. When another
  program has taken it, the listener moves to a free port of the range, logs it, and stores that one. Deleting
  the listener or the network load balancer releases it. When the range is used up, the request is
  `400 LimitExceeded` and changes nothing.
- **Protocols**: `TCP`, `UDP` and `TCP_AND_UDP` carry traffic. `ANY` and `L3IP` listeners, and listeners on
  port 0, take every port in OCI, which one host port cannot: they are stored, bind nothing, and say so in the
  log.
- **Backend choice** hashes what the `policy` names: client and network load balancer address (`TWO_TUPLE`),
  plus the protocol (`THREE_TUPLE`), plus both ports (`FIVE_TUPLE`), shared by `weight`. From one machine,
  every client has one address, so only `FIVE_TUPLE` spreads its connections. Removing a backend moves only the
  clients it had.
- **Which backends take new traffic**: not one that is `isOffline`, `isDrain` or `CRITICAL`, and an `isBackup`
  one only when no other can. With `isFailOpen`, a backend set with no healthy backend uses all of them. With
  none left, a TCP connection is closed and a datagram is dropped.
- **Existing traffic** stays with its backend: a TCP connection until either side ends it, a UDP client until
  it is idle. Draining does not change that. Setting the backend `isOffline`, deleting it, or deleting the
  listener ends it. With `isInstantFailoverEnabled`, it also ends when the backend turns `CRITICAL` while
  another one can take over: UDP clients move, and TCP clients get a reset, unless
  `isInstantFailoverTcpResetEnabled` is `false`.
- **Active-standby** (`areOperationallyActiveBackendsPreferred`): after a failover, the backend that took over
  stays active when the other one recovers. GetBackendOperationalStatus tells which one is `ACTIVE`.
- **Idle timeouts**: `tcpIdleTimeout` (360 s by default) resets a connection that carries nothing, and
  `udpIdleTimeout` (120 s) forgets a client.
- **Proxy protocol**: `isPpv2Enabled` sends a PROXY protocol v2 header with the client's address at the start
  of each TCP connection. Datagrams get none.
- **Health checks** run every `intervalInMillis`, within `timeoutInMillis`, on `port` (0 is the backend's):

    - `TCP` connects, and when `requestData` is set, sends it and expects `responseData`.
    - `UDP` sends `requestData` and expects `responseData`. Both are required, in base64.
    - `HTTP` and `HTTPS` send a `GET` of `urlPath` and expect `returnCode` and a body that matches
      `responseBodyRegex`. Any certificate is accepted.
    - `DNS` asks for `dns.domainName` over `UDP` or `TCP` and expects one of `dns.rcodes`.

  The first check decides the status, and `retries` checks in a row change it. GetBackendHealth has the result
  of the last one.
- **Reaching backends**: `ipAddress` is dialled from the floci-oci process. In Docker, use an address the
  container can reach, and publish the port range for both protocols
  (`-p 14200-14299:14200-14299 -p 14200-14299:14200-14299/udp`). Link-local addresses are refused.
- **`targetId`** takes the OCID of an instance or of a private IP. Traffic goes to the container of that
  instance, so a backend keeps working when the container gets another address.
- **Mock mode**: `FLOCI_OCI_SERVICES_NETWORKLOADBALANCER_MOCK=true` binds no port and runs no check; health
  reads `UNKNOWN`.

## Wire notes

- CreateNetworkLoadBalancer answers with the network load balancer, already `ACTIVE`. Every other mutation has
  no body, only `opc-work-request-id`, and the work request is already `SUCCEEDED`.
- **Every list is `{"items": [...]}`** and takes `limit`, `page`, `sortBy` and `sortOrder`. The items of the two
  catalogs are plain strings.
- A backend without a `name` is called `ipAddress:port` or `targetId:port`.
- An update changes only the fields it names. UpdateBackendSet with `backends` replaces all of them. Updating
  the `protocol` of a health checker drops the fields of the old protocol.
- Reads of a network load balancer and of its parts return its `etag`, and every mutation honours `if-match`.
- The subnet, NSGs and targets must exist in the caller's tenancy and region, or the request is
  `400 RelatedResourceNotAuthorizedOrNotFound`. Networking refuses to delete a subnet or NSG in use.
- A deleted network load balancer stays readable as `DELETED`. Its parts and health read as `404`.

These rules come from the documentation and are a `400` when broken:

- A listener and its backend set have the same `ipVersion`.
- An `L3IP` listener has port 0, and a backend set with `isPreserveSource` and a 2-tuple or 3-tuple policy.
- `isPreserveSourceDestination` needs a private network load balancer, `isPreserveSource` and backends with a
  `targetId`, and excludes `isPpv2Enabled`. `isSymmetricHashEnabled` needs it.
- A backend on port 0 needs a health check port. It gets traffic on the listener's port.
- An active-standby backend set has at most two backends, one of them a backup.
- The [service limits](https://docs.oracle.com/en-us/iaas/Content/NetworkLoadBalancer/introduction.htm): 50
  listeners, 50 backend sets, 512 backends per set and 1024 in all.

## Quickstart

The subnet has to exist first: create one as in the [Networking quickstart](networking.md#quickstart).

```bash
E="--endpoint http://localhost:4599"
W="--wait-for-state SUCCEEDED --wait-interval-seconds 1"
TENANCY=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000

oci nlb network-load-balancer create $E --compartment-id "$TENANCY" --display-name dns \
  --subnet-id <subnetId> $W

oci nlb backend-set create $E --network-load-balancer-id <nlbId> --name dns --policy FIVE_TUPLE \
  --health-checker '{"protocol":"TCP","port":5353}' $W
oci nlb backend create $E --network-load-balancer-id <nlbId> --backend-set-name dns \
  --ip-address 127.0.0.1 --port 5353 $W
oci nlb listener create $E --network-load-balancer-id <nlbId> --name dns \
  --default-backend-set-name dns --port 53 --protocol TCP_AND_UDP $W

# The listener's host port is in the floci-oci log ("is served on host port 14200")
dig @localhost -p 14200 example.com
oci nlb backend-health get $E --network-load-balancer-id <nlbId> --backend-set-name dns \
  --backend-name 127.0.0.1:5353
```

With Terraform, point `oci_network_load_balancer.NetworkLoadBalancerClient` in `CLIENT_HOST_OVERRIDES` at the
endpoint.

## Inferred behavior

These are not stated by the documentation or the oci-go-sdk models and are floci-oci's choice:

- The status codes: `201` for CreateNetworkLoadBalancer and `202` for the other mutations. The SDKs accept any
  `2xx`.
- `ipAddresses` is `127.0.0.1`, `::1` or both, by `nlbIpVersion`, with `isPublic` the opposite of `isPrivate`.
- `409 Conflict` for a duplicate name, for two listeners whose protocols overlap on one port, and for deleting a
  backend set that a listener uses. `400 InvalidParameter` for a listener whose backend set does not exist.
- The hash itself (weighted rendezvous hashing), a backend taking traffic before its first health check, and
  the first check deciding at once.
- The health roll-up, which is that of [Load Balancer](load-balancer.md#data-plane).
- Lists come newest first, and the parts of a network load balancer in the order they were created.

## Notes & limitations

- **`isPreserveSource` has no effect on traffic**: backends see the address of floci-oci. Use `isPpv2Enabled` to
  pass the client's address. OCI also asks to disable it for backends with an `ipAddress`, and not to edit the
  backends of an active-standby set; floci-oci accepts both.
- `isPreserveSourceDestination`, `isSymmetricHashEnabled` and `l3IpIdleTimeout` are stored with no effect.
- NSG rules are not applied to the traffic.
