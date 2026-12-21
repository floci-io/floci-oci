# Shared Core Settings

This emulator uses floci-core 0.4.0. Shared settings live under `floci-oci.*` and use the same environment-variable prefix as the emulator's other settings.

## Canonical settings

Use these names for new configuration. Defaults below include bundled `application.yml` values, which can override the core mapping defaults. Container images and launch configuration can override them again.

| Property | Environment variable | Default | Purpose |
|---|---|---|---|
| `floci-oci.storage.mode` | `FLOCI_OCI_STORAGE_MODE` | `memory` | Storage backend: memory, persistent, hybrid or wal. |
| `floci-oci.storage.persistent-path` | `FLOCI_OCI_STORAGE_PERSISTENT_PATH` | `./data` | Directory for persisted state. |
| `floci-oci.storage.memory.load-on-start` | `FLOCI_OCI_STORAGE_MEMORY_LOAD_ON_START` | `false` | Load existing JSON seed files when memory stores open; memory writes remain in memory. |
| `floci-oci.storage.prune-volumes-on-delete` | `FLOCI_OCI_STORAGE_PRUNE_VOLUMES_ON_DELETE` | `false` | Remove named Docker volumes on resource deletion in persistent modes. Memory mode always removes them, regardless of this flag. |
| `floci-oci.storage.wal.compaction-interval-ms` | `FLOCI_OCI_STORAGE_WAL_COMPACTION_INTERVAL_MS` | `30000` | WAL compaction interval in milliseconds. |
| `floci-oci.storage.hybrid.flush-interval` | `FLOCI_OCI_STORAGE_HYBRID_FLUSH_INTERVAL` | `PT5S` | Fallback hybrid flush interval for stores without a per-service interval, as a duration. |
| `floci-oci.docker.host-override` | `FLOCI_OCI_DOCKER_HOST_OVERRIDE` | `(unset)` | Address sidecar containers use to reach the emulator. |
| `floci-oci.docker.network` | `FLOCI_OCI_DOCKER_NETWORK` | `(unset)` | Docker network used by sidecar containers. |
| `floci-oci.docker.api-timeout` | `FLOCI_OCI_DOCKER_API_TIMEOUT` | `PT5M` | Docker API timeout, as a duration. |
| `floci-oci.tls.enabled` | `FLOCI_OCI_TLS_ENABLED` | `false` | Enable TLS. |
| `floci-oci.tls.https-port` | `FLOCI_OCI_TLS_HTTPS_PORT` | `443` | Additional HTTPS port; 0 disables it. |
| `floci-oci.jackson.max-string-length` | `FLOCI_OCI_JACKSON_MAX_STRING_LENGTH` | `100000000` | JSON string-length limit for core-configured request mappers; see scope below. |

## Memory seed files

With `storage.mode=memory`, enable `storage.memory.load-on-start` to read an existing `<name>.json` file once when a store opens. Missing files start empty; unreadable or invalid seeds fail store initialization. Memory changes are not written back, and reset preserves the seed for a fresh process or factory to load again. WAL snapshots and journals are not seed inputs.

## WAL recovery archives

Core 0.4.0 can retain `<name>.wal.recovery-<id>` diagnostic archives while recovering pending removals after a failed WAL append. These files can contain old or deleted data and are not replay inputs. See [WAL recovery archives](storage.md#wal-recovery-archives) for retention and cleanup guidance.

## Jackson string length

Set `FLOCI_OCI_JACKSON_MAX_STRING_LENGTH` before startup to change the JSON string-length limit for the Quarkus-managed request mapper and large-payload mappers that read this setting. Its effective default is `100000000`. The shared core default is `100000000`; Azure's bundled configuration retains `536870912`.

For example, to allow longer JSON strings on those mapper paths:

```sh
export FLOCI_OCI_JACKSON_MAX_STRING_LENGTH=600000000
```

The equivalent application configuration is:

```yaml
floci-oci:
  jackson:
    max-string-length: 600000000
```

This setting applies to those configured mappers. Ordinary standalone mapper builders retain their own defaults, so it is not an emulator-wide override for every JSON reader. HTTP request-body size limits are configured separately. Increasing it can increase memory use; choose a limit appropriate for the payloads and memory available. Restart the emulator after changing it because request mappers capture constraints when they are constructed.

## Legacy aliases

Existing names below remain accepted. Prefer the canonical names for new deployments. At equal configuration-source priority, the canonical value wins. A higher-priority legacy value, such as an environment variable, can override a lower-priority bundled canonical default. Expressions are expanded before numeric conversion.

| Legacy property | Legacy environment variable | Canonical property | Canonical environment variable | Conversion |
|---|---|---|---|---|
| `floci-oci.services.docker-network` | `FLOCI_OCI_SERVICES_DOCKER_NETWORK` | `floci-oci.docker.network` | `FLOCI_OCI_DOCKER_NETWORK` | Value unchanged |
| `floci-oci.storage.services.*.flush-interval-ms` | `FLOCI_OCI_STORAGE_SERVICES_*_FLUSH_INTERVAL_MS` | `floci-oci.storage.services.*.flush-interval` | `FLOCI_OCI_STORAGE_SERVICES_*_FLUSH_INTERVAL` | Numeric milliseconds to duration |

A `*` marks a service map entry, not a literal environment-variable name. For map entries with ambiguous names, declare the matching property name in another configuration source so SmallRye can resolve its environment variable. Canonical durations accept values such as `5s` or `PT5S`; legacy numeric millisecond/second aliases retain their original units.

The shared settings include storage, Docker, TLS, Jackson and lifecycle groups. Emulator-specific settings remain in this emulator's configuration reference. For every mapped key, declared and bundled defaults, and source locations, see the [shared configuration inventory](https://github.com/floci-io/floci-core/blob/main/contract/config-keys/config-keys.md) and [accepted alias inventory](https://github.com/floci-io/floci-core/blob/main/contract/config-keys/legacy-keys.md).
