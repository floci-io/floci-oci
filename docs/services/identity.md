# Identity (IAM)

OCI Identity and Access Management — API version `20160918`.

## Supported operations

| Resource | Operations |
|---|---|
| Compartments | Create, Get, List (`compartmentIdInSubtree`, `name`, `lifecycleState`, `sortBy`, `sortOrder`, `accessLevel`), Update, Delete and Move (async, work request), Recover |
| Users | Create, Get, List, Update, Delete |
| Groups | Create, Get, List, Update, Delete |
| User group memberships | AddUserToGroup, Get, List (by user/group), RemoveUserFromGroup |
| Policies | Create, Get, List, Update, Delete |
| Auth tokens | Create, List, Update, Delete |
| Availability domains | List (3 ADs) |
| Fault domains | List (3 per AD) |
| Regions | List (every region in the realm of the request's region) |
| Region subscriptions | List, Create |
| Tenancies | Get |
| Work requests | Get, List |

## Quickstart

```bash
TENANCY=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000

oci iam compartment create --endpoint http://localhost:4599 \
  --compartment-id "$TENANCY" --name dev --description "Development"

oci iam compartment list --endpoint http://localhost:4599 --compartment-id "$TENANCY"
```

## Notes & limitations

- The root compartment is the tenancy itself; `GET /compartments/{tenancyOcid}` returns it.
- Deleting a compartment is asynchronous, like real OCI: `202` + `opc-work-request-id`. The
  compartment must be empty, in every region: no child compartments, no policies, and no
  resources of any other service (buckets, queues, streams, vaults, keys, secrets, functions
  applications, OKE clusters and node pools). If anything is left, the work request ends
  `FAILED` with a `Conflict` error listing it, and the compartment stays `ACTIVE`. Otherwise it
  ends `SUCCEEDED` and the compartment is `DELETED` with a random suffix appended to its name
  (`dev.qR5hP2BD`), which `RecoverCompartment` keeps. Deleting a `DELETED` compartment again
  succeeds and leaves it unchanged. The work request finishes immediately (real OCI takes a few
  minutes and passes through `DELETING`).
- Compartments nest at most six levels below the tenancy, and a tenancy holds at most 1,000
  compartments that are not `DELETED`, as on real OCI. OCI documents both limits but not their
  errors, so the codes are emulator choices: creating, moving or recovering a compartment past
  the depth limit is `400 InvalidParameter`, and the count limit is `400 LimitExceeded` with a message
  that starts "Maximum number of compartments", the text the Terraform provider looks for.
- Availability domains follow the real naming, `<prefix>:<region>-AD-<n>`: the prefix is `Floc`
  for the default tenancy and a stable four letters derived from the OCID for any other, and the
  region part is `PHX` and `US-ASHBURN` for the two original regions and the upper-cased region
  name elsewhere (`Floc:US-ASHBURN-AD-1`, `Floc:PHX-AD-1`, `Floc:US-CHICAGO-1-AD-1`). Fault
  domains are `FAULT-DOMAIN-1` to `FAULT-DOMAIN-3`.
- `compartmentIdInSubtree=true` is only accepted on the tenancy (root compartment), as on
  real OCI. `accessLevel` is validated but not enforced: every compartment is accessible.
- Region subscriptions complete immediately with status `READY`. Each tenancy has its own home
  region, reported by `GetTenancy` as `homeRegionKey`: a tenancy seen for the first time gets
  `default-region` and keeps it, so changing `default-region` later does not move an existing
  tenancy's home.
- A tenancy can only use the regions it is subscribed to, as on real OCI: a request whose
  `Host` names another region returns `401 NotAuthenticated`. The home region is always
  subscribed, and `CreateRegionSubscription` adds one more at once, so a multi-region setup
  needs that one call per extra region (by hand or from an init hook). A region outside the
  tenancy's realm is rejected the same way; OCI documents that rule but not its error code, so
  the `401` there is an emulator choice. A `Host` that names no region (`localhost`) always
  reaches the tenancy's home region. Emulator endpoints, pre-authenticated requests and
  `CreateRegionSubscription` itself are never blocked.
- Every other service requires its `compartmentId` to be an `ACTIVE` compartment created here,
  or the tenancy itself (the root compartment), as on real OCI: an unknown, deleted or blank
  one is `400 RelatedResourceNotAuthorizedOrNotFound` in a request body and
  `404 NotAuthorizedOrNotFound` in a query. Create the compartment first, or use the tenancy
  OCID. The check is skipped only when Identity is disabled, since nothing could then create a
  compartment.
- As on real OCI, compartments, users, groups, group memberships, policies and user credentials
  (API keys, auth tokens and customer secret keys) can only be created, updated or deleted
  through the home region's endpoint. A write sent with another
  region in the `Host` header returns `403 NotAllowed` ("This operation must be directed at the
  home region."). Reads work in every region, and changes are visible everywhere at once (real
  OCI takes a few minutes to propagate them). Clients that never set a region host reach
  their tenancy's home region, so they are unaffected.
  `CreateRegionSubscription` is accepted in every region: the SDKs do not tie it to the home
  region, so floci-oci does not either.
- Policy statements are parsed on `CreatePolicy` and `UpdatePolicy`: a statement that is not valid
  policy syntax is `400 InvalidParameter`, and a valid one is stored verbatim. Keywords are
  case-insensitive and `to` is optional. As on real OCI, a permission, a condition variable or a
  `request.operation` value that does not exist is accepted. The messages are the ones real OCI
  returns: `Failed to parse policy due to an issue with token: <token> at character: <n>` for an
  unexpected token, `no permissions found for metaverb: <verb> and resource-kind: <type>` for an
  unknown verb, `Invalid parameter` for text after the statement or an unclosed `any`/`all`
  block, and `1:<n>LexerNoViableAltException(...)` for a quote or a pattern that is never closed.
- Not checked, where real OCI answers `400 InvalidParameter`: an unknown resource-type
  (`No permissions found`), a compartment name or OCID that does not exist, and a `service`
  subject that does not exist. A group or dynamic group that does not exist is accepted, as on
  real OCI. `define`, `admit` and `endorse` statements are accepted without being parsed.
- `any` and `all` blocks nest at most 100 deep; a deeper condition is `400 InvalidParameter`. The
  limit and its error are emulator choices: real OCI accepts 3,000 levels and answers
  `500 InternalError` at 10,000.
- Policies are not enforced by default: every request is allowed whatever the statements say.
  [Policy enforcement](#policy-enforcement) evaluates `Deny` statements when it is turned on.
- Real OCI checks the syntax of a statement before the home region: a malformed statement sent to
  another region is `400 InvalidParameter` there. floci-oci answers `403 NotAllowed` first.
- Customer Secret Keys (`/20160918/users/{userId}/customerSecretKeys`) are served for the
  [Amazon S3 Compatibility API](object-storage.md#amazon-s3-compatibility-api): create returns the
  secret once, list and update return summaries without it. floci-oci stores the secret, in every
  signature-verification mode, so SigV4 requests can be
  [verified](object-storage.md#s3-compatibility-api-authentication) with it. A key created by an
  older floci-oci has no stored secret: `known-keys` lets it through unverified, `strict` refuses it.
- API signing keys (`/20160918/users/{userId}/apiKeys`): upload takes an RSA public key in PEM
  format and returns it ACTIVE, with `keyId` `<tenancy OCID>/<user OCID>/<fingerprint>`. The
  fingerprint is the MD5 of the DER public key, as `oci setup` computes it. A user holds at most
  three keys (`400 LimitExceeded`), list returns a bare array, and delete takes the fingerprint.
  Deleting a user deletes its keys. An uploaded key verifies requests only when signature
  verification is on: see [Request signing](#request-signing).
- Auth tokens (`/20160918/users/{userId}/authTokens`): create returns the token ACTIVE with its
  `token`, the only response that carries it. List (a bare array) and update return it without.
  Tokens never expire (`timeExpires` is null). A user holds at most two tokens (`400 LimitExceeded`),
  the limit `oci-go-sdk/identity/auth_token.go` documents. Only the token's SHA-256 is stored.
  Deleting a user deletes its tokens. In `strict` mode an auth token is the password of
  [OCIR `docker login`](artifacts.md#docker-login-in-strict-mode) and of a stream pool's
  [Kafka endpoint](streaming.md#kafka-endpoint).
- Identity domains, dynamic groups and tag namespaces are not implemented yet.

## Policy enforcement

`FLOCI_OCI_AUTH_POLICY_ENFORCEMENT=true` (`floci-oci.auth.policy-enforcement`, default `false`) evaluates
the `Deny` statements of the tenancy's policies on each request. A request that a deny statement
matches is refused the way real OCI refuses an unauthorized one: the service's own "not found or not
authorized" error.

```bash
oci iam policy create --endpoint http://localhost:4599 --compartment-id "$TENANCY" \
  --name no-bucket-delete --description "Buckets are kept" \
  --statements '["Deny any-user to manage buckets in tenancy where request.operation = '"'"'DeleteBucket'"'"'"]'
```

**What is evaluated**

- Only `Deny` statements. `Allow` statements are not evaluated, so nothing is refused for lack of one.
- Only the services that report their operations: today [Object Storage](object-storage.md#policy-enforcement).
  Every other request is allowed.
- The caller is the user the request's `keyId` names, with the groups it belongs to. An unsigned request
  has no user and no groups; `any-user` and `any-group` statements still apply to it.
- Members of a group named `Administrators` are never refused, as real OCI exempts the default
  administrators group.

**How a statement is matched**

- Subject: `any-user` and `any-group` match every caller, `group` matches by name or by `id`. An identity
  domain in front of a group name is ignored. `dynamic-group` and `service` match no caller.
- Verb: a deny covers the permissions its verb adds and those of every higher verb, as Oracle documents
  for deny policies. `deny ... to manage buckets` refuses deleting a bucket and leaves reading it
  allowed; `deny ... to inspect buckets` refuses everything on buckets. A `{PERMISSION, ...}` list
  refuses exactly those permissions.
- Resource-type: the operation's own type, its family (`object-family`) or `all-resources`.
- Location: `in tenancy`, `in compartment <name>` (the policy's own compartment or a `a:b` path below
  it) or `in compartment id <ocid>`. A statement covers its compartment and every compartment below it.
- Conditions: `=`, `!=`, `in`, `not in`, `any {}` and `all {}`, with `/pattern*/` values, compared without
  regard to case. The variables are `request.operation`, `request.permission`, `request.region` (the
  region key or name), `request.user.id`, `request.user.name`, `request.groups.id`,
  `request.groups.name`, `request.principal.id`, `request.principal.type`, `target.compartment.id`,
  `target.compartment.name` and the service's own. A condition on any other variable is false, as Oracle
  documents for a variable that does not apply to the request, so the statement refuses nothing.
  `before` and `after` are always false.

**What a real tenancy confirms**

These answers were captured in a tenancy with deny policies turned on, as users outside the
administrators group, and floci-oci gives the same ones:

- `Deny group <g> to inspect object-family in compartment <c>` refuses GetObject, HeadObject and
  ListObjects for the group's members (`404`, `BucketNotFound` on the list) and for nobody else.
- `Deny group <g> to manage object-family in compartment <c>` leaves those three allowed and refuses
  CreatePreauthenticatedRequest with `404 BucketNotFound`.
- `Deny any-user to manage object-family in <location> where all { request.operation = /*CreateBucket*/,
  request.operation != /List*/, request.operation != /Get*/ }` refuses CreateBucket with
  `409 BucketAlreadyExists` and leaves GetNamespace allowed.
- `Deny any-user to { PAR_MANAGE } in <location> where all { request.operation != /Get*/,
  request.operation != /List*/, request.operation != /Delete*/ }` refuses creating a pre-authenticated
  request and leaves creating buckets and objects and deleting a pre-authenticated request allowed.
- `request.groups.id != '<ocid>'` and `request.groups.id not in (...)` are true only when none of the
  caller's groups is named, so a member of an excluded group is not refused.
- A statement with a condition on a variable the caller does not have refuses nothing.

Not confirmed, or known to differ:

- `request.operation` is the API operation name. In a real tenancy
  `request.operation = /*CreatePreauthenticatedRequest*/` did not match the creation of a
  pre-authenticated request, and floci-oci matches it.
- A real tenancy checks a pre-authenticated request against its creator on every use: the URL
  answers `404` while a deny statement refuses the creator. floci-oci does not evaluate requests made
  with a pre-authenticated request.
- The format of `request.region`, whether `any-group` matches a caller with no group, and the error
  codes of a refused GetObject and ListBuckets.

## Request signing

OCI clients sign every request with an `Authorization: Signature ...` header (draft-cavage HTTP
Signatures). floci-oci always parses its `keyId` for the caller's tenancy and user. Whether it also
checks the signature is `FLOCI_OCI_AUTH_SIGNATURE_VERIFICATION`:

| Mode | API key (`keyId="<tenancy>/<user>/<fingerprint>"`) | Security token (`keyId="ST$<jwt>"`) |
|---|---|---|
| `off` (default) | parsed only | parsed only |
| `known-keys` | an uploaded or trusted key must verify; an unknown key passes unverified | must verify against the token's `jwk` |
| `strict` | the key must be uploaded or trusted, and verify | must have a trusted issuer, not be expired, and verify against the token's `jwk` |

A request that fails gets `401 NotAuthenticated` with the standard error body and `opc-request-id`.
The message is the catalog's ("The required authentication information was not provided or was
incorrect") followed by the reason, such as "the signature does not match the signing key" or
"the signing key is not known". It never repeats the signature.

`FLOCI_OCI_AUTH_REQUIRE_SIGNATURE` keeps its own meaning: it refuses requests with no Signature
header. Verification applies to signed requests, so set both to refuse everything that is not signed
with a known key. The exempt paths (`/health`, `/_floci/*`, the deprecated `/_floci-oci/*`, pre-authenticated
requests, the OCIR registry protocol and the Notifications subscription links) are never verified.
Neither is a CORS preflight: an `OPTIONS` request with `Origin` and `Access-Control-Request-Method` and no
`Authorization` header, which browsers never sign. It gets the CORS answer when its origin is allowed
(`FLOCI_OCI_SECURITY_EXTRA_CORS_ALLOWED_ORIGINS`), and reaches no operation otherwise.

**What is checked**, following oci-go-sdk `common/http_signer.go`, cross-checked against oci-python-sdk
`signer.py` and oci-java-sdk `RequestSignerImpl`:

- The signing string is rebuilt from the Signature's `headers=` list, in the order given, as
  `name: value` lines joined by `\n`. The list is never inferred from the method, because oci-go-sdk's
  PutObject and oci-python-sdk's `enforce_content_headers=False` sign a PUT or POST with
  `date (request-target) host` only. A listed header that the request lacks fails verification.
- `(request-target)` is the lowercase method, a space, and the raw path with `?` and the raw query,
  exactly as the client sent them. `host` is the `Host` header.
- The algorithm must be `rsa-sha256`. The signature is checked as RSA PKCS#1 v1.5 with SHA-256, then
  as RSASSA-PSS with SHA-256, since oci-go-sdk writes `algorithm="rsa-sha256"` for its PSS scheme too.
- The signed `date` must be within 5 minutes of the emulator's clock, either way. A signature that
  does not cover `date` (or `x-date`) fails.
- When `x-content-sha256` is signed, it must be the base64 SHA-256 of the body. Unsigned bodies are
  never read for this. A signed body over 64 MiB is refused.

**Which key verifies:**

- An API key: the ACTIVE key uploaded for the keyId's user, in the keyId's tenancy, with the keyId's
  fingerprint. While Identity is disabled, no uploaded key counts.
- Any key listed in `FLOCI_OCI_AUTH_TRUSTED_PUBLIC_KEYS` (comma-separated PEM paths) verifies every
  keyId with that key's fingerprint, whatever tenancy and user it names. That is how the first
  `CreateUser` and `UploadApiKey` of a `strict` emulator are signed, the same idea as floci-aws's
  `test` credentials, made explicit. A private key file (`oci setup keys` output, unencrypted) is
  accepted too, and only its public half is used.
- A security token: the RSA key in the JWT's `jwk` claim, which oci-java-sdk's `SecurityTokenAdapter`
  reads as the session key. The caller is the token's `tenant` and `sub` claims, or, for a resource
  principal session token, its `res_tenant` claim (oci-go-sdk `resource_principal_key_provider.go`
  `TenancyOCIDClaimKey`) and the resource in `sub`.
- Instance and resource principal tokens (`ptype` `instance` or `resource`, or a `res_tenant` claim)
  in `strict` mode: the JWT's own RS256 signature must also be floci-oci's, and its `exp` must not have
  passed. floci-oci signs the instance principal tokens it issues at `/v1/x509` with one key held for
  the life of the process; that exchange is itself checked against the instance certificate (see
  [Compute](compute.md#instance-principals)). floci-oci issues resource principal tokens to
  [Functions](functions.md#resource-principals) the same way; OKE workloads get none yet, and in
  `strict` mode a resource principal token minted elsewhere is refused. In `known-keys` mode a
  principal token is checked against its `jwk` only.
- A user session token (`oci session authenticate`) in `strict` mode: the JWT's own RS256 signature
  must be by a key in `FLOCI_OCI_AUTH_TRUSTED_PUBLIC_KEYS`, and its `exp` must not have passed.
  floci-oci issues no session tokens and Oracle's issuer key is not available, so a session from
  `oci session authenticate` is refused with "the security token was not issued by a trusted key".
  Use an API key, or sign the session token yourself with a trusted key. In `known-keys` mode it is
  checked against its `jwk` only, so anyone can mint one naming any tenancy.

SigV4 on the Amazon S3 Compatibility API follows the same mode, verified with the Customer Secret
Key's stored secret: see [S3 Compatibility API authentication](object-storage.md#s3-compatibility-api-authentication).

**Not covered:** OCIR `docker login` checks the password against
the user's auth tokens in `strict` mode only, and takes any password otherwise. The Streaming Kafka
endpoint asks for SASL/PLAIN and an auth token in `strict` mode only, and takes clients without
SASL otherwise.

OKE's `generate-token` bearer tokens are verified the same way when the mode is not `off`: the
signature over `date (request-target) host`, with the URL's `date`, `get /cluster_request/<cluster-ocid>`
and the Container Engine host.

**Inferred** (no Oracle source states it):

- Real OCI's exact checks and messages are not public, so the reasons in the message are floci-oci's.
- `x-date` in place of `date`: none of the SDK signers in `local/oracle` sends it.
- A Signature with no `headers=` parameter covers `date` alone, the draft-cavage default.
- The 64 MiB cap on a signed body: the SDKs sign only JSON-sized bodies and stream uploads unsigned.
- Trying both PSS salt lengths (the hash length and the maximum): oci-go-sdk's `PSSSaltLengthAuto`
  signs with the maximum.

## Emulator choices

Behaviour that OCI's SDKs and documentation do not settle, and what floci-oci does:

- **Auth token values are 20 characters** from letters, digits and `-_.:()+`. OCI documents no
  format or length; this set needs no quoting in a shell, a Docker config or a Kafka JAAS line.
- **Auth token OCIDs are `ocid1.credential.<realm>..<unique>`.** No source in `local/oracle` shows
  an auth token OCID.
- **Uploading a key the user already has is `409 Conflict`.** No Oracle source names the error,
  so floci-oci uses the catalog's code for a request that conflicts with existing state.
- **Compartment names are unique per parent.** The SDK's `CreateCompartment` comment says a
  name must be unique across the tenancy, while the compartments documentation says two
  compartments within the same parent can't share a name. floci-oci follows the documentation.
- **`MoveCompartment` work requests use operation type `MOVE_COMPARTMENT`.** Identity's
  `WorkRequest` enum only lists `DELETE_COMPARTMENT` and `DELETE_TAG_DEFINITION`.
- **`ListRegions` lists the regions of the request's realm**, the realm of the region named by
  the `Host` header (or the home region), since a tenancy can only use regions in its realm.
- **Changes are immediate.** Region subscriptions are `READY` at once (OCI: `IN_PROGRESS` for
  several minutes), IAM changes are visible in every region at once (OCI: a few minutes to
  propagate from the home region), and compartment delete and move work requests finish at once.
- **Error codes OCI does not document** for a rule it does document: `400 InvalidParameter` for
  the compartment depth limit, `400 LimitExceeded` for the compartment count limit,
  `401 NotAuthenticated` for a region outside the realm, and a `Conflict` work-request error
  for a non-empty compartment.
