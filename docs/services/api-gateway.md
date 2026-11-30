# API Gateway

OCI API Gateway, API version `20190501` (SDK package `apigateway`, clients `GatewayClient`,
`DeploymentClient` and `WorkRequestsClient`, CLI `oci api-gateway`). Real OCI serves the management
API on `apigateway.{region}.oci.{domain}`; floci-oci serves it on port 4599 under `/20190501`.

Each gateway also gets a hostname, and requests to that hostname are the data plane: floci-oci
routes them through the gateway's deployments to stock responses, HTTP backends and Functions. No
container is started; the service runs in-process and has no `mock` flag.

## Supported operations

| Area | Operations |
|---|---|
| Gateways | `CreateGateway`, `GetGateway`, `ListGateways`, `UpdateGateway`, `DeleteGateway`, `ChangeGatewayCompartment`, `AddGatewayLock`, `RemoveGatewayLock` |
| Deployments | `CreateDeployment`, `GetDeployment`, `ListDeployments`, `UpdateDeployment`, `DeleteDeployment`, `ChangeDeploymentCompartment`, `AddDeploymentLock`, `RemoveDeploymentLock` |
| Work requests | `ListWorkRequests`, `GetWorkRequest`, `ListWorkRequestErrors`, `ListWorkRequestLogs`, `CancelWorkRequest` |
| Data plane | Any method on `<gateway hostname>/<pathPrefix>/<route path>` |

APIs, SDKs, certificates, usage plans and subscribers are not implemented.

## Wire notes

- **Create** answers with the gateway or deployment, its `etag` and `opc-work-request-id`.
  **Update**, **Delete** and **ChangeCompartment** answer `202` with only `opc-work-request-id`.
  **AddLock** and **RemoveLock** answer with the resource and its `etag`.
- **Writes finish before they return.** A gateway or deployment is `ACTIVE` as soon as it is
  created, and its work request is `SUCCEEDED` with `timeFinished` set. The work request's
  resource has `entityType` `gateway` or `deployment` and `actionType` `CREATED`, `UPDATED` or
  `DELETED`, which is what the Terraform provider matches. A compartment change is `UPDATED`.
- **Delete** keeps the resource with `lifecycleState` `DELETED`, the state Terraform waits for.
  A deleted resource still answers Get, refuses every other operation with
  `404 NotAuthorizedOrNotFound`, and leaves the lists unless `lifecycleState=DELETED` is asked for.
- **Lists** are `{"items": [...]}` collections paged with `limit`, `page` and `opc-next-page`.
  `compartmentId` is required and must be a known compartment. They sort by `timeCreated`
  (the default) or `displayName`, `DESC` by default. ListWorkRequests returns WorkRequestSummary
  items, which carry the OCID as `workRequestId` and no resources.
- **Gateway create** requires `compartmentId`, `endpointType` (`PUBLIC` or `PRIVATE`) and
  `subnetId`. The subnet and the `networkSecurityGroupIds` must exist in Networking (otherwise
  `400 RelatedResourceNotAuthorizedOrNotFound`), and a subnet or NSG a gateway uses cannot be
  deleted. `certificateId`, `responseCacheDetails`, `caBundles`, `ipMode` and the address
  configurations are stored and returned as sent; `ipMode` defaults to `IPV4` and
  `responseCacheDetails` to `{"type": "NONE"}`. `ipAddresses` is `[{"ipAddress": "127.0.0.1"}]`.
- **Deployment create** requires `gatewayId`, `compartmentId`, `pathPrefix` and `specification`.
  The gateway must exist and not be deleted (`400 RelatedResourceNotAuthorizedOrNotFound`).
  `pathPrefix` starts with `/`. The `specification` is stored and returned exactly as sent, so
  every policy reads back unchanged.
- **Specification checks.** Each route needs a `path` starting with `/` and a `backend` whose
  `type` is one of the six ApiSpecificationRouteBackend types oci-go-sdk knows
  (`HTTP_BACKEND`, `ORACLE_FUNCTIONS_BACKEND`, `STOCK_RESPONSE_BACKEND`,
  `DYNAMIC_ROUTING_BACKEND`, `OAUTH2_LOGIN_BACKEND`, `OAUTH2_LOGOUT_BACKEND`). Any other type,
  an unknown method, a parameter that is not a whole path segment, or a wildcard that is not the
  last segment is `400 InvalidParameter`. A missing `url`, `functionId` or `status` is
  `400 MissingParameter`.
- **Locks.** A `FULL` lock refuses every change and the delete, a `DELETE` lock only the delete,
  with `409 ResourceLocked`, unless the request sets `isLockOverride=true`.
- **Validation.** An update or lock request is checked in full before anything changes: a `400`
  leaves the resource, its specification and its etag as they were.
- **Conflicts.** A second deployment with the same `pathPrefix` on one gateway, and deleting a
  gateway that still has deployments, are `409 Conflict`.

## Data plane

A gateway's hostname is `<label>.apigateway.<region>.oci.localhost.floci.io`, where the label is
26 lowercase base32 characters derived from the gateway's OCID. It has the shape OCI documents,
`<gatewayidentifier>.apigateway.<region-identifier>.oci.customer-oci.com`, with floci-oci's
domain, which resolves to `127.0.0.1`. A deployment's `endpoint` is
`http://<hostname>:4599<pathPrefix>` (the scheme and port floci-oci was reached on).

floci-oci tells a data-plane request apart by its `Host` header alone: any host that starts with
`<label>.apigateway.<region>.` is routed to that gateway, whatever the domain after it. So a client
that cannot resolve `localhost.floci.io` can call floci-oci by any address and send the gateway's
hostname as `Host`. Data-plane requests are never signed and pass even with
`FLOCI_OCI_AUTH_REQUIRE_SIGNATURE=true`. A route such as `/v2/...` stays on the gateway and never
reaches the Container Registry's `/v2` API.

A request goes to the gateway's `ACTIVE` deployment with the longest `pathPrefix` that matches,
then to the most specific route of its specification: segment by segment, a literal beats
`{param}`, and `{param}` beats a trailing `{param*}`. A route with no `methods` accepts every
method, as does `ANY`. No match is `404` and a path that matches only with another method is `405`.

| Backend | What floci-oci does |
|---|---|
| `STOCK_RESPONSE_BACKEND` | Answers with the stored `status`, `headers` and `body` |
| `HTTP_BACKEND` | Forwards the method, headers and body to `url`, after substituting `${request.path[...]}`, `${request.query[...]}` and `${request.headers[...]}`; the request's query string is passed on. Hop-by-hop headers, the fixed RFC 7230 list and any header a `Connection` header names, are dropped both ways. A `DELETE` forwards its body like `POST`, `PUT` and `PATCH`. `connectTimeoutInSeconds`, `sendTimeoutInSeconds`, `readTimeoutInSeconds` and `isSslVerifyDisabled` apply. An unreachable backend is `502`, a timeout `504` |
| `ORACLE_FUNCTIONS_BACKEND` | Invokes the function with the request in Fn's HTTP trigger encoding (`Fn-Http-Method`, `Fn-Http-Request-Url`, `Fn-Http-H-*`); the function's `Fn-Http-Status` and `Fn-Http-H-*` set the status and headers of the answer. A missing function, a failed invocation or a disabled Functions service is `502`. In Functions mock mode the answer is the synthetic `{"message": "mock invocation of <name>"}` |
| `DYNAMIC_ROUTING_BACKEND`, `OAUTH2_LOGIN_BACKEND`, `OAUTH2_LOGOUT_BACKEND` | Stored, but the route answers `501` |

The context variable syntax comes from the API Gateway docs
(`local/oracle/oci-docs/apigw-context-variables.md`): a key the table does not hold becomes the
empty string, only the first value of a repeated parameter is used, and encoded values are
substituted as they arrived. `request.auth`, `request.cert`, `request.host`, `request.subdomain`,
`request.usage_plan` and `request.body` are not filled and always substitute the empty string.

**CORS** policies are enforced: a route's `requestPolicies.cors` replaces the deployment's. A
preflight (`OPTIONS` with `Origin` and `Access-Control-Request-Method`) takes the policy of the
route a request with the requested method would reach, or the deployment's when no route serves
that method; to an allowed origin it answers `204` with `Access-Control-Allow-Origin`, `-Allow-Methods`, `-Allow-Headers`, `-Max-Age`
and `-Allow-Credentials` from the policy; an origin the policy does not allow gets a `204` with no
CORS headers. Other responses to an allowed origin carry `Access-Control-Allow-Origin`,
`-Expose-Headers` and `-Allow-Credentials`. floci-oci's own `EXTRA_CORS_ALLOWED_ORIGINS` never
applies to a gateway hostname.

**Every other policy is stored but not enforced**: authentication and authorization (JWT, custom
authorizer functions, dynamic authentication), rate limiting, usage plans, mutual TLS, header,
query and body validations, header and query transformations, response caching and logging. A
deployment that sets any of them logs one warning naming them.

## Quickstart

The subnet has to exist first: create one as in the [Networking quickstart](networking.md#quickstart).

```bash
E="--endpoint http://localhost:4599"
TENANCY=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000

oci api-gateway gateway create $E --compartment-id "$TENANCY" \
  --endpoint-type PUBLIC --subnet-id <subnetId> --display-name demo-gw
cat > spec.json <<'JSON'
{"routes": [
  {"path": "/hello", "methods": ["GET"],
   "backend": {"type": "STOCK_RESPONSE_BACKEND", "status": 200, "body": "hello from floci-oci"}},
  {"path": "/fn", "methods": ["POST"],
   "backend": {"type": "ORACLE_FUNCTIONS_BACKEND", "functionId": "<fnId>"}}
]}
JSON
oci api-gateway deployment create $E --compartment-id "$TENANCY" --gateway-id <gatewayId> \
  --path-prefix /v1 --specification file://spec.json
oci api-gateway deployment get $E --deployment-id <deploymentId> --query 'data.endpoint'

curl http://<hostname>:4599/v1/hello
# Without DNS for localhost.floci.io, send the hostname as Host:
curl -H "Host: <hostname>" http://localhost:4599/v1/hello
```

## Inferred behavior

These points are not stated by the OCI SDK models, the CLI, the Terraform provider or the
snapshotted Oracle documentation under `local/oracle`. They are floci-oci's best reading:

- Create answers `200` with the body; Update, Delete and ChangeCompartment answer `202`.
- Deleting a gateway that still has deployments is refused, with `409 Conflict`.
- Deleted resources leave the lists unless `lifecycleState=DELETED` is requested.
- A resource keeps at most one lock of each type; adding a type it has replaces the message, and
  removing a type it does not have changes nothing.
- The default `displayName` is `gateway<yyyyMMddHHmm>` or `deployment<yyyyMMddHHmm>`.
- Route precedence, and a route with no `methods` accepting every method.
- The data plane's own errors are `{"code": <status>, "message": "Not Found"}` (and `Method Not
  Allowed`, `Bad Gateway`, `Gateway Timeout`), a preflight answers `204`, and `allowedOrigins`
  entries may hold `*` wildcards.
- The request's query string reaches an HTTP backend; no forwarding headers
  (`X-Forwarded-For`, `Forwarded`) are added.
- The HTTP backend timeouts default to 60 seconds to connect and 10 seconds each to send and read.

## Notes & limitations

- Gateways have no TLS front end: the data plane is served on floci-oci's own port and scheme,
  and `certificateId` and `caBundles` are stored only.
- `PUBLIC` and `PRIVATE` gateways behave the same; nothing checks that a public gateway sits in a
  public subnet.
- A function that writes no `Fn-Http-Status` answers `200`, as with fnserver's HTTP triggers.
