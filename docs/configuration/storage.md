# Storage Modes

floci-oci supports four storage modes, selected globally with
`floci-oci.storage.mode` (`FLOCI_OCI_STORAGE_MODE`) and overridable per service.

| Mode | Behaviour | Use case |
|---|---|---|
| `memory` (default) | Everything in memory, lost on restart | Fast tests, CI |
| `persistent` | Write-through JSON files on every change | Durability over speed |
| `hybrid` | In-memory with periodic flush to disk | Balanced local development |
| `wal` | Write-ahead log + periodic snapshot compaction | Durability with fast writes |

Persistent state is written under `floci-oci.storage.persistent-path` (default `./data`,
`/app/data` in the Docker image — mount a volume to keep it).

When a store cannot write its file during a request (a full disk, a read-only volume), the request
answers `500 InternalServerError` in the usual OCI error shape, with an `opc-request-id`; on the OCIR
registry protocol (`/v2/*`) it is a registry error with the code `UNKNOWN`, and on the S3 Compatibility
API it is an S3 `InternalError`. The file path and the cause
are logged, never returned. This covers writes made while the request runs: a write that happens
after the response, such as the periodic flush in `hybrid` mode, cannot change a response already sent.
Whether a client retries the 500 depends on its SDK and retry policy (the OCI SDKs' default policies
retry it).

## State reset

`POST /_floci/state/reset` clears every service, including the saved files of a service that has not been used
since floci-oci started. It keeps:

- the TLS certificate in `tls`, and any other directory or file that is not a service's saved state
- the files of a service in `memory` mode, such as [seed files](shared-core.md#memory-seed-files)
- WAL recovery archives

Unless every service is in `memory` mode, a reset fails with `500` and changes nothing when the directory also
holds the lock file of another Floci emulator, such as `.floci-gcp.lock`. The log names that file. Give each
emulator its own `floci-oci.storage.persistent-path`.

## WAL recovery archives

When a checkpoint or background compaction recovers pending removals after a failed WAL append, it can preserve the uncertain journal as a sibling `<name>.wal.recovery-<id>` file. These diagnostic archives are not replay inputs and can contain old or deleted values. Treat them like the original stored data and include them in your retention and secure cleanup procedures.

## Per-service overrides

```yaml
floci-oci:
  storage:
    mode: memory
    services:
      objectstorage:
        mode: wal
        flush-interval: 5s
```

## Multi-tenancy

Every storage key is transparently prefixed with the calling tenancy's OCID, so requests
signed with different tenancy OCIDs see fully isolated resources.
