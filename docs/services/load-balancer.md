# Load Balancer

OCI Load Balancer, API version `20170115`. Load balancers, backend sets, health checkers,
backends, listeners and certificates are stored and read back the way the OCI SDKs, the OCI CLI and Terraform
expect, and **listeners carry traffic**: each one binds a host port of its own, forwards HTTP or
TCP to its backends by the backend set's policy, with TLS terminated by a certificate of the load
balancer when it has an `sslConfiguration`, and health checks run so the health operations
report `OK`, `WARNING` or `CRITICAL`. Everything runs in process: no sidecar container.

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
| Certificates | CreateCertificate, ListCertificates, DeleteCertificate |
| Health | GetLoadBalancerHealth, GetBackendSetHealth, GetBackendHealth, ListLoadBalancerHealths |
| Catalogs | ListShapes, ListPolicies, ListProtocols |
| Work requests | GetWorkRequest, ListWorkRequests |

Not emulated: hostnames, path route sets, rule sets, routing policies and custom SSL cipher
suites. Their paths answer `501 MethodNotImplemented`, and their embedded maps on a load
balancer are always `{}`. TLS to the backends is not emulated either: an `sslConfiguration` on a
backend set is a `501`.

## Data plane

- **Each listener gets its own host port** from
  `FLOCI_OCI_SERVICES_LOADBALANCER_LISTENER_BASE_PORT`..`LISTENER_MAX_PORT` (default
  `14080..14179`), not the listener's `port`: many load balancers may each listen on 80, and the
  wire `ipAddresses` shape has no port to report. The port is logged when the listener binds:

  ```
  Load balancer ocid1.loadbalancer.oc1.iad.... listener http (HTTP port 80) is served on host port 14080
  ```

  A listener keeps its host port across updates: when an update rebinds it, it tries that port for
  3 seconds. When its port turns out to be taken at bind time, or still is after those 3 seconds, it
  moves to another free port of the range, logs it, and stores that one. With persistent storage it
  gets the same port back after a restart when that port is still free. Deleting the listener or the
  load balancer releases it. When the range is used up, creating a listener is `400 LimitExceeded`.
- **HTTP and HTTP2 listeners** proxy each request to the backend; **TCP listeners** relay the
  connection's bytes, and when one side closes, the other first gets what was still on its way.
  **GRPC listeners** bind no port (logged).
- **TLS**: a listener with an `sslConfiguration` terminates TLS with the certificate bundle
  `certificateName` names, and sends plain text to its backends. See [TLS listeners](#tls-listeners).
- **Backend choice** follows the backend set's `policy`: `ROUND_ROBIN` and `IP_HASH` (by client
  address) share traffic by `weight`; `LEAST_CONNECTIONS` takes the backend with the fewest open
  connections per unit of weight. An `offline` or `drain` backend, or one whose health is
  `CRITICAL`, gets no new connection. A `backup` backend gets traffic only when no other backend
  can take it, and a backend set with `IP_HASH` cannot have one (`400 InvalidParameter`; the code is
  not confirmed against a real tenancy). With no backend left, an HTTP listener answers `502` and a TCP listener closes the
  connection.
- **WebSockets**: an HTTP or HTTP2 listener passes an HTTP/1.1 WebSocket handshake on to the
  backend and, once it answers `101`, relays bytes both ways until either side closes. Any other
  answer is relayed as a normal response. No other `Upgrade` is passed on. An open WebSocket counts
  as a connection of its backend for `LEAST_CONNECTIONS`. It is closed when its listener or load
  balancer is deleted, when the settings of the listener or its backend set change, when its backend
  is removed or set `offline`, and on a state reset. Draining its backend, or changing another
  backend, leaves it open.
- **Session persistence** on HTTP and HTTP2 listeners, by one of two mutually exclusive
  configurations of the backend set. Set neither on UpdateBackendSet to turn it off.
    - `sessionPersistenceConfiguration` (application cookie): the session starts when a backend's
      response sets the cookie `cookieName` (`*` is any cookie), and ends when the client no longer
      sends that cookie, for example because the backend deleted it with a past expiration date.
      The load balancer adds a cookie of its own, `X-Oracle-BMC-LBS-Route`, that leads back to the
      backend. It is named `X-Oracle-BMC-LBS-Route-Session` when `cookieName` already is that name.
    - `lbCookieSessionPersistenceConfiguration` (load balancer cookie): the load balancer sets the
      cookie `cookieName` (default `X-Oracle-BMC-LBS-Route`) with `Path` (default `/`), and with
      `Domain`, `Max-Age`, `Secure` and `HttpOnly` when `domain`, `maxAgeInSeconds`, `isSecure` and
      `isHttpOnly` ask for them. A backend set with `isSecure` cannot be used by an HTTP listener
      without an `sslConfiguration` (`400 InvalidParameter`).
    - A `drain` backend still serves the sessions it has. When a session's backend is `offline`,
      `CRITICAL` or removed, the policy picks another one, or with `disableFallback` the answer is
      `502` until the client stops sending the cookie. A cookie the load balancer did not issue for
      this backend set and configuration is ignored.
- **Headers**: an HTTP listener drops hop-by-hop headers, and the headers a `Connection` header
  names, in both directions, and adds `X-Forwarded-For` (appended
  to), `X-Forwarded-Host`, `X-Forwarded-Port` (the listener's `port`), `X-Forwarded-Proto`
  (`https` when the listener terminates TLS) and `X-Real-IP`. With `isRequestIdEnabled` the `requestIdHeader` (default `X-Request-Id`) is kept
  when the client sent one, generated otherwise, and set on the backend request and on the
  response (oci-go-sdk `load_balancer.go`).
- **Idle timeout**: `connectionConfiguration.idleTimeout` when set, otherwise 60 s for HTTP and
  300 s for TCP. A WebSocket is closed when either direction carries nothing for that long:
  traffic one way does not keep the other alive.
- **Health checks** run every `intervalInMillis` with the backend set's health checker: an HTTP
  `GET` of `urlPath` that must answer `returnCode` with a body matching `responseBodyRegex`, or a
  TCP connect, on `port` (0 is the backend's port), within `timeoutInMillis`. The regex is
  matched against the first 64 KiB of the body. An HTTP check that runs out of time is aborted,
  and the next check of that backend starts only once its connection is closed. A backend turns
  `CRITICAL` after `retries` failed checks in a row and `OK` after as many passing ones. Each
  GetBackendHealth carries the last check's `healthCheckStatus` (`OK`, `INVALID_STATUS_CODE`,
  `TIMED_OUT`, `REGEX_MISMATCH`, `CONNECT_FAILED`, `IO_ERROR`, `OFFLINE`).
- **Health roll-up** follows the oci-go-sdk `backend_set_health.go` and
  `load_balancer_health.go` rules: a backend set no listener uses, or with more than half its
  backends `UNKNOWN`, is `UNKNOWN`; all `OK` is `OK`; at least half `OK` is `WARNING`; fewer is
  `CRITICAL`. A load balancer is `CRITICAL` when any set is, `WARNING` when any set is, and `OK`
  when all are.
- **Reaching backends**: `ipAddress` is dialled from the floci-oci process. A backend on
  `127.0.0.1` is the host when floci-oci runs on the host, and the floci-oci container when it
  runs in Docker: there, use an address or Compose service name the container can reach, and
  publish the listener port range (`-p 14080-14179:14080-14179`). The ports floci-oci's own
  container publishes do not count as taken when a listener picks its port. A host name is resolved once
  per connection. Link-local addresses such as `169.254.169.254` are refused.
- **Mock mode**: `FLOCI_OCI_SERVICES_LOADBALANCER_MOCK=true` binds no port and runs no check;
  health reads `UNKNOWN`. That is the default in the test suite.

## TLS listeners

Upload a certificate bundle, then name it in the listener's `sslConfiguration` (`$E` is the endpoint of the
[quickstart](#quickstart)):

```bash
oci lb certificate create $E --load-balancer-id <loadBalancerId> --certificate-name web \
  --public-certificate-file server.pem --private-key-file server.key --wait-for-state SUCCEEDED
oci lb listener create $E --load-balancer-id <loadBalancerId> --name https \
  --default-backend-set-name web --port 443 --protocol HTTP --ssl-certificate-name web \
  --ssl-verify-peer-certificate false --ssl-verify-depth 1 --wait-for-state SUCCEEDED

curl --cacert ca.pem https://localhost:14080/
```

- **Certificate bundles** need only a `certificateName` (letters, digits, `-` and `_`). What else they
  carry has to be usable: PEM certificates, an RSA or EC `privateKey` that belongs to the first
  certificate of `publicCertificate`, and the `passphrase` of an encrypted key. Anything else is
  `400 InvalidParameter`. For a chain, put the server certificate first and the intermediate
  certificates after it, all in `publicCertificate`. The private key and the passphrase are never
  returned. The key is kept decrypted in floci-oci's storage, so do not upload one that protects
  anything real.
- **A listener needs** a bundle with a `publicCertificate` and a `privateKey`. A bundle a listener uses
  cannot be deleted (`409 Conflict`): upload a new one under another name, and update the listener to
  use it. An UpdateListener without `sslConfiguration` turns TLS off. Any change to the TLS settings
  rebinds the listener's host port, which closes its open connections.
- **`protocols`** are the TLS versions served, by default `TLSv1.2` only. `TLSv1` and `TLSv1.1` are stored,
  but the Java runtime has them disabled, so a listener with nothing else fails every handshake.
- **`cipherSuiteName`** is one of the cipher suites Oracle predefines, by default
  `oci-default-ssl-cipher-suite-v1`, and the listener serves its ciphers in their order. The default suite
  has only ciphers for RSA certificates and for TLS 1.2: for an EC certificate or for `TLSv1.3`, name one that
  has them, such as `oci-tls-12-13-ssl-cipher-suite-v3`. A listener whose protocols, ciphers and certificate
  do not fit together is accepted, and its handshakes fail. Ciphers the Java runtime does not
  serve (static RSA key exchange, CCM, 3DES and older) are left out of a suite. A load balancer with a
  `TLSv1.3` listener cannot use `oci-wider-compatible-ssl-cipher-suite-v1`.
- **`verifyPeerCertificate`** makes the listener ask for a client certificate that the bundle's
  `caCertificate` verifies, over at most `verifyDepth` issuers: 1 for a client certificate its root signed,
  2 with one intermediate certificate between them. Any other client fails the handshake. The Terraform
  provider sends `true` unless `verify_peer_certificate = false` is set.
- **HTTP2 listeners** with TLS negotiate HTTP/2, and still serve HTTP/1.1 clients. Backends get HTTP/1.1.
- `serverOrderPreference` and `hasSessionResumption` are stored and read back, with no effect.
- `certificateIds` and `trustedCertificateAuthorityIds` belong to the Certificates service, which
  floci-oci does not have: they are a `501`.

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

# The listener's host port is in the floci-oci log ("is served on host port 14080")
curl http://localhost:14080/
oci lb backend-health get $E --load-balancer-id <loadBalancerId> --backend-set-name web \
  --backend-name 10.0.0.3:8080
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
- Certificates: every error code, the `400` for a `verifyPeerCertificate` without a `caCertificate`, and a
  second bundle under the same name being a `409`. An `sslConfiguration` without `verifyPeerCertificate` reads back
  `false`, and without `verifyDepth` 5, the default of the Terraform provider. The `caCertificate` is not
  added to the chain clients get.
- Work request ids are the shared `ocid1.coreservicesworkrequest` OCIDs.
- Data plane: the host port per listener, the 60 s and 300 s idle timeouts, a backend's first
  health check deciding its status at once, traffic reaching a backend before its first check,
  an `offline` backend reading `CRITICAL` with `healthCheckStatus` `OFFLINE`, an empty backend
  set reading `UNKNOWN`, a load balancer with `OK` sets and at most half `UNKNOWN` ones reading
  `WARNING`, the `502` with no backend left, and the forwarded headers (taken from the Load
  Balancer documentation, not the SDK models). `healthCheckResults` holds one entry, from
  `sourceIpAddress` `127.0.0.1`, since floci-oci runs one load balancer node.
- WebSockets: which changes close an open one (see above), and the `502` or `504` when the backend
  cannot be reached.
- Session persistence: the value of the load balancer's cookie (a keyed hash; Oracle only says to
  treat it as opaque), its key lasting until floci-oci restarts, after which clients are balanced
  anew, the name and `Path=/` of the cookie added for application cookie stickiness, the load
  balancer cookie being set on every response of a backend, a session staying with its original
  backend after a fallback until a new cookie is set, and the `400` for a cookie name, `domain` or
  `path` that a `Set-Cookie` header cannot carry.

## Notes & limitations

- Not in the data plane: TLS to the backends (backend sets reject `sslConfiguration`),
  `backendMaxConnections` and `maxConnections`, GRPC, rule sets, and the backend TCP proxy protocol.
- A WebSocket client must wait for the `101` before it sends data, as RFC 6455 section 4.1 requires:
  what it sends earlier is dropped.
- `ipMode` and `ipv6SubnetCidr` are accepted but have no effect. Reserved IPs are not emulated: `reservedIps` on create or update is a `501`.
- `ListLoadBalancers` ignores `detail`: the full shape is always returned.
