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
registry protocol (`/v2/*`) it is a registry error with the code `UNKNOWN`. The file path and the cause
are logged, never returned. This covers writes made while the request runs: a write that happens
after the response, such as the periodic flush in `hybrid` mode, cannot change a response already sent.
Whether a client retries the 500 depends on its SDK and retry policy (the OCI SDKs' default policies
retry it).

## Per-service overrides

```yaml
floci-oci:
  storage:
    mode: memory
    services:
      objectstorage:
        mode: wal
        flush-interval-ms: 5000
```

## Multi-tenancy

Every storage key is transparently prefixed with the calling tenancy's OCID, so requests
signed with different tenancy OCIDs see fully isolated resources.
