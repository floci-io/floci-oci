# Container Registry (OCIR)

OCI Container Registry: the Artifacts management API (version `20160918`, under
`/20160918/container`) and a Docker Registry V2 data plane, both on port 4599. Images are
stored in one shared `registry:2` sidecar container.

## Supported operations

| Area | Operations |
|---|---|
| Repositories | CreateContainerRepository, GetContainerRepository, ListContainerRepositories, UpdateContainerRepository, DeleteContainerRepository, ChangeContainerRepositoryCompartment |
| Images | ListContainerImages, GetContainerImage, DeleteContainerImage, RemoveContainerVersion, RestoreContainerImage |
| Configuration | GetContainerConfiguration, UpdateContainerConfiguration |
| Data plane | `docker login`, `docker push`, `docker pull`, and every repository operation of the Registry HTTP API V2 (`/v2/<namespace>/<repository>/manifests`, `blobs`, `tags`) |

## Wire notes

- Every management operation is synchronous. Lists return collection objects:
  `ContainerRepositoryCollection` (`items`, `repositoryCount`, `imageCount`, `layerCount`,
  `layersSizeInBytes`, `remainingItemsCount`) and `ContainerImageCollection`
  (`items`, `remainingItemsCount`), paginated with `opc-next-page`.
- Repository names follow the registry grammar (lowercase letters, digits, `.`, `_`, `-`
  and `/` separators) and are unique per tenancy and region; a duplicate is
  `409 NotAuthorizedOrResourceAlreadyExists`. New repositories are private and mutable
  unless `isPublic` or `isImmutable` say otherwise.
- `readme` is returned only when it was set.
- Image counts, layers and sizes are read from the registry, so they always match what
  was pushed. An image is one manifest digest; its tags are its `versions`. Image OCIDs are
  derived from the repository and the digest, so they stay the same across restarts.
- An image whose tag moved to a newer push stays listed, untagged, as
  `<repository>:unknown@<digest>`, until it is deleted. An image whose versions were all removed
  is named after the last one instead, `<repository>:<version>@<digest>`.
- A multi-platform image (an OCI image index or Docker manifest list) is one image. Its layers
  and `layersSizeInBytes` are those of its platform manifests, which are not listed on their
  own and are deleted with it when the repository is deleted.
- When the registry cannot be reached or answers with an error, image reads and deletes fail
  with `503 ExternalServerUnreachable` or `503 ExternalServerInvalidResponse`, and a repository
  whose images could not be deleted is kept.
- RemoveContainerVersion untags one version of an image. The registry API cannot delete a tag,
  so the tag stays in the registry sidecar but is hidden: it is gone from the image's `versions`,
  from `/v2/.../tags/list` (whose `n` and `last` paging counts only visible tags), and a manifest
  request by that tag answers `404 MANIFEST_UNKNOWN`.
  Pushing the tag again brings it back. A version the image does not have is
  `404 NotAuthorizedOrNotFound`.
- DeleteContainerImage is a soft delete. The image becomes `DELETED` and its tags are hidden the
  same way, and a manifest request by its digest answers `404 MANIFEST_UNKNOWN`. GetContainerImage
  still returns it; ListContainerImages leaves it out unless asked for `lifecycleState=DELETED`,
  and repository image counts and sizes leave it out. Its manifest, layers and tags stay in the
  sidecar. Deleting the repository deletes its manifests, but the sidecar runs no garbage
  collection, so layer disk space comes back only when the emulator state is reset. Pushing the same
  manifest again makes it `AVAILABLE`, with the pushed tag and the tags the delete hid, as a restore
  would.
- While an image is `DELETED`, the registry keeps what a restore needs. A manifest `DELETE` by its
  digest, its hidden tags or the platform manifests of a deleted image index answers
  `404 MANIFEST_UNKNOWN`, and an image index that refers to a deleted image is refused with
  `400 MANIFEST_BLOB_UNKNOWN`, as the registry refuses an index whose manifest is missing. Restore
  the image, or push it again, first. Manifest pushes and deletes take turns with the image
  actions, so an action never acts on a push that is still being recorded.
- The hiding applies to workloads too. A container instance whose image is a removed tag or a
  deleted image fails (`FAILED`, with the reason in `lifecycleDetails`), and invoking such a
  function answers `500` naming the image, as a failed pull would. OKE nodes are the exception:
  their containerd pulls straight from the registry sidecar through a mirror, so a pod can still
  pull a removed tag or a deleted image's digest.
- A `DELETED` image can be restored for 48 hours. After that it is permanently removed, as in
  OCI: GetContainerImage and RestoreContainerImage answer `404 NotAuthorizedOrNotFound` and
  `lifecycleState=DELETED` listings leave it out.
- RestoreContainerImage brings a `DELETED` image back as `AVAILABLE` with the tags the delete hid,
  as long as they were not pushed elsewhere since; with `version`, the manifest is also tagged as
  that version in the registry. Restoring an image that is not `DELETED` is `409 IncorrectState`.
- GetContainerImage, RemoveContainerVersion and RestoreContainerImage return an `etag` derived from
  the image's digest, state and versions, and for a `DELETED` image the time it was deleted; DeleteContainerImage, RemoveContainerVersion and
  RestoreContainerImage honor `if-match` (`412 NoEtagMatch`).

## Pushing and pulling

The registry host is `<region-key>.ocir.localhost.floci.io:4599`, for example
`iad.ocir.localhost.floci.io:4599` for `us-ashburn-1`. `localhost.floci.io` resolves to
127.0.0.1 and the registry speaks plain HTTP. Docker Engine 29 with the containerd image store
uses plain HTTP only for `localhost` and `127.0.0.1` names, so if a push fails with an HTTPS
error, add `iad.ocir.localhost.floci.io:4599` to the daemon's `insecure-registries`. Image
references follow OCIR's shape, `<host>/<namespace>/<repository>:<tag>`, where the
namespace is the tenancy's Object Storage namespace (`floci-local` for the default
tenancy).

```bash
docker login iad.ocir.localhost.floci.io:4599 -u floci-local/user -p anything
docker tag alpine:3.20 iad.ocir.localhost.floci.io:4599/floci-local/project/app:v1
docker push iad.ocir.localhost.floci.io:4599/floci-local/project/app:v1
```

- Any `<namespace>/<user>` and password is accepted, and the registry takes any Bearer token,
  unless signature verification is `strict` (see [Docker login in strict mode](#docker-login-in-strict-mode)).
- A push into a repository that does not exist is refused with `NAME_UNKNOWN`, unless the
  tenancy's container configuration has `isRepositoryCreatedOnFirstPush: true`. Then a
  private repository is created in the root compartment.
- An immutable repository refuses manifest pushes with `DENIED`, and a RestoreContainerImage there
  that names a `version` with `409 Conflict` (a restore without one still works).
- A cross-repository blob mount (`POST .../blobs/uploads/?mount=<digest>&from=<namespace>/<repository>`)
  is performed when the login may read `from`'s namespace, which in `strict` mode means the same
  tenancy as the destination. Otherwise the mount is ignored and a plain upload session is opened
  (`202` with a `Location`), the fallback the
  [Registry HTTP API V2](https://distribution.github.io/distribution/spec/api/#cross-repository-blob-mount)
  defines, so `docker push` uploads the layer instead. `from` is always read as an OCIR repository
  in the request's region.
- A namespace is known to the data plane once its tenancy has used the management API
  (created a repository or read the container configuration).
- The data plane only answers on a Host with an `ocir` label. Hosts of the form
  `<region-key>.ocir.<domain>`, `<region>.ocir.<domain>` and
  `ocir.<region>.oci.<domain>` are recognised.

### Docker login in strict mode

With `FLOCI_OCI_AUTH_SIGNATURE_VERIFICATION=strict`, `docker login` works as OCI documents it
([Pushing Images Using the Docker CLI](https://docs.oracle.com/en-us/iaas/Content/Registry/Tasks/registrypushingimagesusingthedockercli.htm)):
the username is `<tenancy-namespace>/<username>`, and the password is an
[auth token](identity.md#notes-limitations) of that user.

```bash
token=$(oci iam auth-token create --user-id "$USER_OCID" --description docker \
    --query 'data.token' --raw-output)
docker login iad.ocir.localhost.floci.io:4599 -u "floci-local/jdoe" -p "$token"
```

- The federated form `<tenancy-namespace>/<domain-name>/<username>` (for example
  `floci-local/oracleidentitycloudservice/jdoe`) is accepted too. floci-oci has no identity
  domains, so the domain segment is not checked.
- A wrong username or token, or no Basic credentials at all, is `401` with a registry error body
  (`{"errors":[{"code":"UNAUTHORIZED",...}]}`), which Docker reports as a failed login.
- The registry then accepts only the Bearer tokens it issued, for one hour. Any other token gets
  the login challenge again. A token issued to one tenancy's user is refused with `DENIED` on
  another tenancy's namespace, and a blob mount from another tenancy's repository falls back to
  an upload. Issued tokens live in memory, so after a restart Docker logs in
  again with the credentials it saved.
- Real OCIR's error bodies for a failed login are not public: the code and messages are
  floci-oci's, in the Registry HTTP API V2 error format.

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `FLOCI_OCI_SERVICES_ARTIFACTS_ENABLED` | `true` | Enable/disable Container Registry |
| `FLOCI_OCI_SERVICES_ARTIFACTS_MOCK` | `false` | Skip the registry sidecar: repositories and configuration work, image lists are empty, `/v2/` answers 503 |
| `FLOCI_OCI_SERVICES_ARTIFACTS_REGISTRY_IMAGE` | `registry:2` | Docker Distribution image |
| `FLOCI_OCI_SERVICES_ARTIFACTS_REGISTRY_BASE_PORT` | `5200` | First host port for the registry sidecar |
| `FLOCI_OCI_SERVICES_ARTIFACTS_REGISTRY_MAX_PORT` | `5299` | Last host port for the registry sidecar |

The sidecar starts on the first data-plane request, or on the first image read of a
repository that has had a push. Its images live in a Docker volume that outlives the container,
so they survive a restart of the sidecar or of floci-oci. `POST /_floci/state/reset`
removes the sidecar with its volume.

## Running pushed images

A function whose image is in this registry runs as it is: create it with the OCIR reference,
for example `iad.ocir.localhost.floci.io/floci-local/project/app:v1`, and floci-oci hands
fnserver `localhost:<registry port>/iad/floci-local/project/app:v1` instead. The registry
publishes its port on the Docker daemon's host, so the daemon pulls from its own `localhost`,
which works for a remote daemon too. The function's `image` keeps the OCIR reference.

An image is rewritten only when its namespace belongs to a tenancy this emulator knows, so a
reference to real OCIR (`iad.ocir.io/<real namespace>/...`) is passed through unchanged. With
`FLOCI_OCI_SERVICES_ARTIFACTS_MOCK=true` nothing is rewritten.

A pod in an OKE cluster runs an image from this registry by the same OCIR reference: the k3s
sidecar gets a registry mirror for its region's OCIR host names. See
[Container Engine for Kubernetes](containerengine.md) for how it is wired.

## Notes and limitations

Pull-through cache and multi-region
repositories, image signatures, and `_catalog` are not implemented.
