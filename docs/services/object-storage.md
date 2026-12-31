# Object Storage

OCI Object Storage — unversioned paths under `/n/{namespace}/b/{bucket}/o/{object}`.

## Supported operations

| Area | Operations |
|---|---|
| Namespace | GetNamespace (`/n`), GetNamespaceMetadata |
| Buckets | Create, Get, Head, List, Update (including `versioning`), Delete (must hold no objects or object versions) |
| Objects | Put (Content-MD5 check, `opc-meta-*`, `Cache-Control`, `Content-Disposition`, `Content-Encoding`, `Content-Language`, conditional headers), Get (Range → 206), Head, Delete; `versionId` on Get, Head and Delete |
| Listing | ListObjects with `prefix`/`start`/`startAfter`/`end`/`delimiter`/`limit`/`fields`, `nextStartWith` truncation; ListObjectVersions (`/objectversions`), paged with `opc-next-page` |
| Actions | RenameObject; CopyObject (`sourceVersionId`, async, work request, terminal status `COMPLETED`); BatchDeleteObjects (per-object success/failure results, optional per-entry `ifMatch`, `isSkipDeletedResult`) |
| Multipart | CreateMultipartUpload, UploadPart, Commit, Abort, List, ListMultipartUploadParts (paged with `opc-next-page`) |
| Pre-authenticated requests | Create, Get, List, Delete; anonymous data path via `/p/{token}/…` |
| Lifecycle policies | PutObjectLifecyclePolicy, GetObjectLifecyclePolicy, DeleteObjectLifecyclePolicy (`/l`); see [below](#lifecycle-policies) |
| Replication | CreateReplicationPolicy, GetReplicationPolicy, ListReplicationPolicies, DeleteReplicationPolicy, ListReplicationSources, MakeBucketWritable |
| Work requests | Get, List, errors, logs (unversioned at `/workRequests`) |
| Amazon S3 Compatibility API | See [below](#amazon-s3-compatibility-api) |

## Quickstart

```bash
TENANCY=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000
E="--endpoint http://localhost:4599"

oci os ns get $E
oci os bucket create $E --compartment-id "$TENANCY" --namespace floci-local --name demo
echo "hello" > /tmp/hello.txt
oci os object put $E --namespace floci-local --bucket-name demo \
  --file /tmp/hello.txt --name hello.txt
oci os object get $E --namespace floci-local --bucket-name demo \
  --name hello.txt --file -
```

## Notes & limitations

- Each tenancy has its own namespace, the same in every region, as on real OCI. The default
  tenancy (unsigned requests, or `default-tenancy-id`) uses `floci-oci.default-namespace`
  (default `floci-local`); any other signing tenancy gets a stable 12 character namespace
  derived from its OCID. `GetNamespace` returns the caller's, and with `?compartmentId=<tenancy
  OCID>` that tenancy's (a compartment OCID resolves to the caller's namespace).
- A namespace in the path that is not the caller's is answered with `404 NamespaceNotFound`,
  as on real OCI. Ask `GetNamespace` for the namespace instead of hard-coding one.
- `CreatePreauthenticatedRequest` returns `accessUri`, the relative `/p/{token}/n/…` path, and
  `fullPath`, the absolute URL: the request's host when it names a region, otherwise
  `FLOCI_OCI_BASE_URL` (or `FLOCI_OCI_HOSTNAME`). As on real OCI, the URL is shown only at
  creation: Get and List return the summary, with neither field.
- Pre-authenticated request URLs work for every tenancy: the token is looked up across tenancies
  in the request's region, must match the namespace in the URL, and acts as the tenancy that
  created it.
- `CopyObject` honours `destinationRegion` (required, as on real OCI): the destination bucket
  must exist in that region and the copy lands there. The copy completes immediately; its work
  request (`COMPLETED`) is read from the source region.
- `Content-MD5` is verified on upload; `opc-content-md5` is returned.
- GetObject honours `httpResponseContentDisposition`, `httpResponseCacheControl`, `httpResponseContentType`,
  `httpResponseContentLanguage`, `httpResponseContentEncoding` and `httpResponseExpires`: each replaces that
  header in the one response. floci-oci accepts them on a pre-authenticated request URL too, and answers
  `400 InvalidParameter` to a value that cannot be a header. Neither is confirmed against a real tenancy.
- A `Range` that holds no byte of the object, such as one that starts past its end or any range of an
  empty object, answers `416 InvalidRange`. The code is not confirmed against a real tenancy. A malformed
  range answers `400 InvalidParameter`.
- Buckets emit `createbucket`, `updatebucket` and `deletebucket` events, and objects emit
  `createobject`, `updateobject` and `deleteobject` on buckets created or updated with
  `objectEventsEnabled: true`. Rules in [Events](events.md) deliver them to Functions and Streaming.
- `CommitMultipartUpload` returns `opc-multipart-md5`: the Base64 MD5 of the committed parts' binary
  MD5 digests in part-number order, followed by `-` and the part count. `GetObject` and `HeadObject`
  return the same value for multipart objects, in place of `content-md5`.
- `CreateBucket` takes `storageTier` `Standard` (the default) or `Archive`, spelled exactly so. Any
  other value answers `400 InvalidStorageTier`. The tier is stored and returned; archival itself is
  not emulated.
- Deleting a bucket that still holds objects, previous versions or delete markers answers
  `409 BucketNotEmpty`.
- Retention rules are not implemented yet.

## Access logs

An enabled [service log](logging.md#service-logs) with service `objectstorage`, category `read` or
`write` and the bucket's name as its resource receives an entry for each request to the bucket.

## Policy enforcement

With [policy enforcement](identity.md#policy-enforcement) on, IAM `Deny` statements are evaluated for
every operation above except GetNamespace and the work request operations. Each operation needs the
permissions Oracle lists in
[Details for Object Storage](https://docs.oracle.com/en-us/iaas/Content/Identity/Reference/objectstoragepolicyreference.htm),
on the resource-types `objectstorage-namespaces`, `buckets` and `objects` of the `object-family`.

- A bucket is judged in its own compartment. A refused request is answered the way real OCI masks
  it: `404 BucketNotFound` on a bucket, with the message of a bucket that does not exist, and
  `409 BucketAlreadyExists` for CreateBucket, with the message of a name that is taken. A refused
  ListBuckets is `404 NotAuthorizedOrNotFound`, which is not confirmed against a real tenancy.
- PutObject needs `OBJECT_CREATE` for a new object and `OBJECT_OVERWRITE` for an existing one.
  HeadObject, GetPreauthenticatedRequest and ListPreauthenticatedRequests are refused only when both
  of the permissions that allow them are denied.
- `target.bucket.name` and `target.object.name` are available to conditions, also for a name in the
  request body: the bucket of CreateBucket, both names of RenameObject, the source of CopyObject, the
  object of CreateMultipartUpload and each object of BatchDeleteObjects. One refused object refuses the
  whole batch, which is not confirmed against a real tenancy.
- GetNamespaceMetadata is judged in the tenancy.
- Not evaluated: the S3 Compatibility API, requests made with a pre-authenticated request, the
  destination bucket of CopyObject, the permissions of the `objectstorage-<region>` service principal
  and the Vault key permissions of an encrypted bucket. BatchDeleteObjects is not in Oracle's table and
  needs `OBJECT_DELETE` here.

## Versioning

A bucket's `versioning` is `Disabled` by default. Create a bucket with `"versioning": "Enabled"`, or
update it to `Enabled` or `Suspended`. As on real OCI:

- Versioning can be suspended but never disabled again: `"versioning": "Disabled"` on an update is
  `400 InvalidParameter`.
- Every object has a version ID, on unversioned buckets too. PutObject, GetObject, HeadObject,
  CommitMultipartUpload and RenameObject return it in the `version-id` header.
- On an `Enabled` bucket an upload keeps the object it replaces as a previous version, and a delete
  without `versionId` keeps the object and adds a delete marker. That DeleteObject answers
  `version-id` (the marker's) and `is-delete-marker: true`.
- A delete with `versionId` removes that version, object or delete marker, for good, and answers
  `last-modified` only. Deleting the delete marker brings the object back.
- A `Suspended` bucket uploads and deletes like a `Disabled` one and keeps its earlier versions.
- `GetObject` with `versionId` reads a previous version. `CopyObject` with `sourceVersionId` copies
  one, and the copy becomes the latest version at the destination.
- `ListObjectVersions` returns `{"items": [...], "prefixes": [...]}`, by name and then newest first.
  Every item has `name`, `timeModified`, `versionId` and `isDeleteMarker`; `fields` adds `size`,
  `etag`, `md5`, `timeCreated` and `storageTier` to object versions.
- Only the latest version is replicated, and a replication destination cannot be versioned.

floci-oci's own choices, where no OCI source states the behaviour:

- When the latest version is deleted by `versionId`, or deleted on a `Suspended` bucket, the newest
  previous version becomes the latest unless it is a delete marker.
- GetObject and HeadObject on a delete marker's `versionId` answer `404 ObjectNotFound`, and a delete
  without `versionId` on an object whose latest version is a marker does too.
- RenameObject deletes the source the way DeleteObject does, so on an `Enabled` bucket the source
  keeps its versions and gets a delete marker.
- Enabling versioning on a replication destination answers `409 Conflict`, and creating a policy
  towards a versioned bucket answers `409 ReplicationPolicyConflict`.
- `opc-next-page` names the last entry of the page, not an offset, so deleting a page of versions
  before asking for the next one skips nothing.

## Lifecycle policies

A bucket has at most one object lifecycle policy, replaced as a whole by every
`PUT /n/{namespace}/b/{bucket}/l`, as on real OCI.

- Put and Get answer `{timeCreated, items}` with an `etag`. Put honours `if-match` and
  `if-none-match: *`; Delete honours `if-match` and answers 204. A policy with no rules (`items: []`
  or no `items`) is accepted, which is what the Terraform provider sends first.
- A bucket with no policy answers `404 LifecyclePolicyNotFound` on Get and Delete.
- Rules need `name`, `action` (`ARCHIVE`, `INFREQUENT_ACCESS`, `DELETE`, `ABORT`), `timeAmount`,
  `timeUnit` (`DAYS` or `YEARS`) and `isEnabled`. `target` is `objects`, `previous-object-versions`
  or `multipart-uploads`; `ABORT` goes with `multipart-uploads` and only there. Every field reads back
  as it was sent, and a missing `target` stays missing.
- Limits from Oracle's lifecycle page: 1,000 rules a policy, 20 patterns a name filter, patterns of
  1 to 1,024 characters. Patterns use `*`, `?`, `\` and `[...]` (a set, or one `a-z` range); a group
  cannot start with `^` or `:`. Exclusions win over inclusions, and a name matching either an
  inclusion pattern or an inclusion prefix is included.
- `timeAmount` cannot be negative. Oracle documents no minimum, so `0` is accepted and means "at the
  next midnight UTC".
- An object's age counts from its last modification, rounded up to midnight UTC; a year is 365.2425
  days. A previous version's age counts from when it stopped being the latest version, even if the
  version that replaced it is deleted later, and an upload's from when it was created.
- What a rule does when it is due:
  - `DELETE` on `objects` deletes the latest version as DeleteObject does, so a bucket with versioning
    `Enabled` keeps it as a previous version under a delete marker. A rule with no `target` acts on
    objects.
  - `DELETE` on `previous-object-versions` deletes those versions for good. Delete markers are left.
  - `ABORT` drops uncommitted multipart uploads and their parts.
  - `ARCHIVE` and `INFREQUENT_ACCESS` are stored and validated but change nothing: storage tiers and
    archival are not emulated.
- Rules run every `FLOCI_OCI_SERVICES_OBJECTSTORAGE_LIFECYCLE_SWEEP_INTERVAL_SECONDS` (60 by
  default), not once a day as on real OCI, so a due object goes soon after it becomes due.
  Destinations of a replication policy are read-only and are skipped.

## Replication

A replication policy on a source bucket copies its writes into a destination bucket, in another
region or the same one. As on real OCI:

- A source has at most one policy (a second one is `409 ReplicationPolicyConflict`), a destination
  has at most one source, and a destination cannot also be a source.
- The destination bucket must exist first; policy creation does not create it.
- Only changes made after the policy exists are replicated: puts, multipart commits, renames,
  copies into the source, deletes and batch deletes. A replica keeps the source's name, data,
  metadata, ETag and MD5.
- The source reads `replicationEnabled: true` and cannot be deleted while it has a policy
  (`403 BucketReplicationEnabled`). The destination reads `isReadOnly: true`.
- The policy id is a UUID, and `timeLastSync` is `null` until the first change is replicated.
- `MakeBucketWritable` on the destination stops replication: the bucket becomes writable, and the
  source's policy moves to `CLIENT_ERROR` until it is deleted.
- Deleting the policy makes both buckets ordinary again.

floci-oci's own choices, where no OCI source states the behaviour:

- Replication is synchronous: a change reaches the destination before the source request answers.
  Real OCI replicates asynchronously with an unstated lag; a zero lag is one valid case of it.
- A write or delete on a read-only destination (including through a pre-authenticated request),
  and deleting a read-only destination bucket, answer `409 Conflict`.
- A destination that already has a source, or is itself a source, answers
  `409 ReplicationPolicyConflict`.
- `MakeBucketWritable` on a bucket that is not a destination answers `409 Conflict`.

## Amazon S3 Compatibility API

S3 clients reach the same buckets and objects on OCI's S3 host,
`<namespace>.compat.objectstorage.<region>.<domain>`, path style (`/<bucket>/<object>`).
Locally that is `http://<namespace>.compat.objectstorage.<region>.localhost.floci.io:4599`,
which resolves to 127.0.0.1. A request is recognised by that Host alone; every other request
reaches the native API as before.

| Area | Operations |
|---|---|
| Service | ListBuckets (GetService) |
| Buckets | PutBucket, HeadBucket, DeleteBucket, GetBucketLocation, GetBucketVersioning (`Status` from the bucket's `versioning`), Get/Put/DeleteBucketTagging (the bucket's freeform tags) |
| Objects | PutObject, GetObject (Range), HeadObject, DeleteObject, DeleteObjects, CopyObject (`x-amz-copy-source`, `x-amz-metadata-directive`); `versionId` on GetObject, HeadObject, DeleteObject and the copy source |
| Listing | ListObjects (v1, `marker`) and ListObjectsV2 (`continuation-token`, `start-after`), with `prefix`, `delimiter`, `max-keys` |
| Multipart | CreateMultipartUpload, UploadPart, CompleteMultipartUpload, AbortMultipartUpload, ListParts, ListMultipartUploads |

- Requests are signed with SigV4 and a Customer Secret Key (Identity
  `/20160918/users/{userId}/customerSecretKeys`). The access key decides the tenancy and user.
  See [S3 Compatibility API authentication](#s3-compatibility-api-authentication) for when the
  signature is checked.
- Buckets created over S3 land in the namespace's `defaultS3CompartmentId` (the root
  compartment), as on real OCI.
- ETags are the hex MD5 S3 clients expect; a multipart object's is the hex MD5 of the part
  MD5s followed by `-<parts>`. `x-amz-meta-*` maps to `opc-meta-*`.
- `Cache-Control`, `Content-Disposition`, `Content-Encoding` and `Content-Language` are kept and
  returned as on the native API. `aws-chunked` is left out of the stored `Content-Encoding`.
- `aws-chunked` uploads (`STREAMING-*` payloads, with or without trailing checksums) are
  decoded. When signature verification applies, the chunk and trailer signatures are checked too
  (see below); trailing checksum values are not checked. A body that ends early or breaks the
  framing is `400 IncompleteBody`, as S3 answers a body shorter than its declared length, and nothing
  is stored.
- Errors are S3 XML (`NoSuchBucket`, `NoSuchKey`, `BucketNotEmpty`, `NoSuchUpload`, ...).
- PutObject honours `If-None-Match: *` and `If-Match`, compared with the hex MD5 ETag
  (`412 PreconditionFailed`). CompleteMultipartUpload needs every part's ETag and the parts in
  ascending order (`InvalidPart`, `InvalidPartOrder`).
- GetObject and HeadObject honour `If-Match` (`412 PreconditionFailed`) and `If-None-Match`
  (`304 Not Modified`). CopyObject honours `x-amz-copy-source-if-match` and
  `x-amz-copy-source-if-none-match` against the source's ETag.
- ListObjects and ListObjectsV2 honour `encoding-type=url`. In ListObjectsV2 with a delimiter, a
  `start-after` inside a folder skips that folder's common prefix.
- A bucket subresource floci-oci does not serve (`?policy`, `?acl`, `?cors`, ...) answers
  `501 NotImplemented`; it never runs the plain bucket operation.
- SigV4 credentials only count on the S3 host, and on the internal `/_s3compat/<namespace>` root it is
  rewritten onto, which is held to the same signature rules. Deleting an Identity user deletes its Customer
  Secret Keys, and turning Object Storage off turns this API off too: an S3 host then answers 503
  and never reaches a native route. Customer Secret Key writes are accepted only in the home region.
- Version IDs are the native ones. PutObject, GetObject, HeadObject, CopyObject and
  CompleteMultipartUpload return `x-amz-version-id`; CopyObject also returns
  `x-amz-copy-source-version-id`. A DeleteObject that leaves a delete marker returns
  `x-amz-delete-marker: true` and the marker's version ID. `versionId=null` names the current
  version, since every Object Storage object has a real version ID. An unknown version ID answers
  `404 NoSuchKey`. Versioning is turned on or suspended through the native API: Oracle's supported
  list names neither PutBucketVersioning nor ListObjectVersions, so floci-oci does not serve them.
- Oracle's supported list does not name CopyObject or ListObjectsV2; floci-oci serves them
  because boto3, the AWS CLI and rclone use them. SSE-C and KMS headers, ACLs, policies and
  the virtual-host `vhcompat` endpoint are not implemented.

### S3 Compatibility API authentication

`floci-oci.auth.signature-verification` applies to SigV4 the way it applies to OCI signatures. There
is no separate setting. A Customer Secret Key's secret is stored, in plaintext like the rest of the
emulator's state, when the key is created, and is never returned again by list, get or update.

| Mode | SigV4 request |
|---|---|
| `off` (default) | The access key only names the tenancy and user. An access key no key owns reaches the default tenancy. Nothing is verified. |
| `known-keys` | A key with a stored secret must verify. An unknown key, and a key created before floci-oci stored secrets, pass unverified. |
| `strict` | The key must exist and verify. A key created before secrets were stored is `403 InvalidAccessKeyId`, with a message saying to create a new key; the startup log counts such keys. |

- Header-signed requests and presigned URLs (`X-Amz-Expires` from 1 to 604800 seconds) are both
  verified. The canonical request uses the raw path as sent, the sorted re-encoded query, the
  headers named in `SignedHeaders` (`host` must be one) and the `x-amz-content-sha256` value sent.
- Every `x-amz-*` header a verified request carries must be in `SignedHeaders`, or the request is
  `403 AccessDenied` ("There were headers present in the request which were not signed"), and the error
  XML names them in `HeadersNotSigned` (`x-amz-date, x-amz-meta-a`), as S3 does. A presigned
  URL that repeats one of its `X-Amz-*` authentication parameters is
  `400 AuthorizationQueryParametersError`.
- A request that carries both an `Authorization` header and a presigned `X-Amz-Algorithm` query is
  `400 InvalidArgument` ("Only one auth mechanism allowed; ...") with `ArgumentName` `Authorization`, as
  S3 answers it, in every mode but `off`. Any `Authorization` header counts, an OCI signature or a blank
  one included. S3 also echoes the header in `ArgumentValue`; floci-oci leaves
  it out because it holds the signature.
- The credential scope's region is not compared with the Host: clients may sign with `us-east-1`.
- A header-signed request more than 15 minutes from the emulator's clock is `403 RequestTimeTooSkewed`;
  an expired presigned URL is `403 AccessDenied`.
- A signature that does not verify is `403 SignatureDoesNotMatch`, an unknown key
  `403 InvalidAccessKeyId`, a malformed header `400 AuthorizationHeaderMalformed`, and a malformed
  presigned query `400 AuthorizationQueryParametersError`. The error XML carries `Code`, `Message`,
  `Resource` and `RequestId` (also in `x-amz-request-id`), plus `HeadersNotSigned` where it applies, never `StringToSign` or `CanonicalRequest`.
- When a verified request declares a hex payload digest (the `x-amz-content-sha256` header, or a
  presigned URL's `X-Amz-Content-Sha256` parameter), the body is hashed and a mismatch is
  `400 XAmzContentSHA256Mismatch`, with nothing stored. Operations that ignore the body, such as
  CreateBucket, CreateMultipartUpload and CopyObject, still check it before writing.
  `UNSIGNED-PAYLOAD` and the `STREAMING-*` values skip that check.
- With `require-signature: true`, or in `strict` mode, a request on the S3 host with no credentials
  is `403 AccessDenied` in S3 XML. An `Authorization` header or presigned query that names no access
  key counts as no credentials. A browser's CORS preflight (`OPTIONS` with `Origin` and
  `Access-Control-Request-Method`, no `Authorization` header) is answered without a signature, even
  when its query is a presigned URL signed for the follow-up request.
- A verified `STREAMING-AWS4-HMAC-SHA256-PAYLOAD` or `STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER` upload
  has every chunk signature checked, chained from the seed signature in the `Authorization` header and
  including the final empty chunk, and the `-TRAILER` form also its `x-amz-trailer-signature`, as OCI
  documents. A chunk or trailer signature that is missing or does not verify is
  `403 SignatureDoesNotMatch`, and nothing of the upload is stored. The same check covers requests whose
  XML body is parsed (tagging, multi-object delete, complete multipart upload) and requests that ignore
  their body. `STREAMING-UNSIGNED-PAYLOAD-TRAILER` carries no chunk signatures. The trailer section may be
  at most 16 KiB; a longer one is `400 IncompleteBody`.
- A verified presigned URL whose payload hash is `STREAMING-AWS4-HMAC-SHA256-PAYLOAD` or
  `STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER` is `400 InvalidRequest`: a presigned request has no seed
  signature for its chunk signatures to chain from. The status and code are inferred.
- Not verified: session tokens (`X-Amz-Security-Token`), which OCI does not issue for this API.

```python
import boto3
from botocore.config import Config

s3 = boto3.client("s3", region_name="us-ashburn-1",
                  endpoint_url="http://floci-local.compat.objectstorage.us-ashburn-1.localhost.floci.io:4599",
                  aws_access_key_id="<customer secret key id>", aws_secret_access_key="<key>",
                  config=Config(s3={"addressing_style": "path"}))
s3.put_object(Bucket="demo", Key="hello.txt", Body=b"hello")
```
