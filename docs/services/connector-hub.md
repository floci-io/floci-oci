# Connector Hub

Connector Hub moves data between services: a connector reads a source and writes to a target. The API is version
`20200909` (SDK `oci.sch`, CLI `oci sch`, Terraform `oci_sch_service_connector`). Real OCI serves it on
`service-connector-hub.{region}.oci.{domain}`; floci-oci serves it on port 4599 with the other services.

## Supported operations

| Area | Operations |
|---|---|
| Connectors | CreateServiceConnector, GetServiceConnector, ListServiceConnectors, UpdateServiceConnector, DeleteServiceConnector, ActivateServiceConnector, DeactivateServiceConnector, ChangeServiceConnectorCompartment |
| Work requests | GetWorkRequest, ListWorkRequests, ListWorkRequestErrors, ListWorkRequestLogs (`/20200909/workRequests`) |

| Source | Tasks | Targets |
|---|---|---|
| `streaming` | none | `objectStorage`, `functions`, `streaming` |
| `logging` | `logRule` | `objectStorage`, `functions`, `streaming` |

## Moving data

- **Streaming source.** The `LATEST` cursor moves what is published after the connector is created, `TRIM_HORIZON`
  everything in the stream. All partitions are read.
- **Logging source.** Moves the entries stored after the connector is created, of the logs in each `logSources`
  item: one log, a log group, or every log of the compartment. An entry counts from when it was stored, not from its
  own `time`. Entries that could not be moved for 24 hours are left out, the
  [retention period](https://docs.oracle.com/en-us/iaas/Content/connector-hub/overview.htm) of this source.
- **`logRule` task.** `condition` is the expression of a `where` in the
  [Logging query language](logging.md), such as `data.level = 'ERROR'` or `logContent = '*ERR*'`. With several
  tasks an entry must match all of them.
- **Object Storage target.** A gzip object with one JSON item per line, named
  `<objectNamePrefix>/<connector OCID>/<first time>_<last time>.<sequence>.<type>.gz`. The type is `log` for a
  Logging source and `data` for a stream.
- **Functions target.** The function is invoked with a JSON list of the items, at most 6 MB. An invocation that
  fails is a failed delivery; what the function returns is not read.
- **Streaming target.** One message per item. A message of a stream keeps its key and value; a log entry becomes
  the value of a message without a key. A message the stream does not take (over 1 MiB) is dropped with a warning.
- **Items.** A message of a stream looks as GetMessages returns it, with `key` and `value` in base64. A log entry is
  its `logContent`, with `data`, `oracle`, `time` and the other fields of the
  [logging format](https://docs.oracle.com/en-us/iaas/Content/Logging/Reference/top_level_logging_format.htm).
- **Batches.** `batchRolloverSizeInMBs` and `batchRolloverTimeInMs` (Object Storage), or `batchSizeInKbs` or
  `batchSizeInNum` and `batchTimeInSec` (Functions): the first limit reached sends the batch.
- **Loops.** A stream can be the target of a connector that reads it, itself or through other connectors: the docs do
  not forbid it and floci-oci does not refuse it. The same messages then go round, and the stream grows, until a
  connector of the loop is deactivated.
- **At least once.** A batch that fails is sent again, after 2 seconds and then up to 60, before any later one. The
  log shows a warning with the reason. Items that still fail after the
  [retention period](https://docs.oracle.com/en-us/iaas/Content/connector-hub/overview.htm) of the source (24 hours
  for logs, `retentionInHours` for a stream) are dropped with a warning, and the connector goes on with later ones.
  After a restart in a persistent storage mode a connector goes on after the last batch it delivered.
- **Updates.** A new source, task or target resets the connector as if it were new, as on OCI. A new name,
  description or tags do not. Deactivating keeps the place where it stopped.

## Wire notes

- Create, update, delete, activate, deactivate and change compartment answer `202` with `opc-work-request-id` and no
  body. The work request is already `SUCCEEDED`, and its resource has entity type `serviceConnector` and action
  `CREATED`, `UPDATED` or `DELETED`.
- The connector is `ACTIVE` at once. A deleted one is still returned by get and list, as `DELETED`; changing it is
  `404 NotAuthorizedOrNotFound`.
- Activating a connector that is not `INACTIVE`, or deactivating one that is not `ACTIVE`, is `409 IncorrectState`.
- The stream, logs, bucket or function need not exist at create. The run fails until they do.
- ListServiceConnectors is `{"items": [...]}` without `source`, `tasks` and `target`, and needs `compartmentId`. It
  sorts by `timeCreated`, newest first, or by `displayName`.

## Emulator choices

- **Batch time.** OCI documents 7 minutes for Object Storage when the target sets none. floci-oci waits 5 seconds
  (`FLOCI_OCI_SERVICES_CONNECTORHUB_DEFAULT_BATCH_TIME_SECONDS`). A time the target sets is kept to.
- Connectors look for new data every second (`FLOCI_OCI_SERVICES_CONNECTORHUB_POLL_INTERVAL_SECONDS`).
- Oracle documents object names for a Monitoring source only. floci-oci uses the same pattern without the metric
  parts.
- No policy is needed for a connector to reach its source and target, and a failing connector is never deactivated.

## Not emulated

Answered with `501 MethodNotImplemented`: the `monitoring` and `plugin` (Queue) sources, the `_Audit` log group, the
`function` task, and the `notifications`, `monitoring` and `loggingAnalytics` targets. The connector plugins API, the
service logs and the metrics of connectors do not exist.

## Quickstart

```bash
E="--endpoint http://localhost:4599"
TENANCY=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000

oci os bucket create $E --compartment-id "$TENANCY" --name archive
STREAM=$(oci streaming admin stream create $E --compartment-id "$TENANCY" --name orders --partitions 1 \
  --query data.id --raw-output)

oci sch service-connector create $E --compartment-id "$TENANCY" --display-name archive-orders \
  --source "{\"kind\": \"streaming\", \"streamId\": \"$STREAM\"}" \
  --target '{"kind": "objectStorage", "bucketName": "archive"}' --wait-for-state SUCCEEDED

oci streaming stream message put $E --stream-id "$STREAM" \
  --messages "[{\"key\": null, \"value\": \"$(echo -n hello | base64)\"}]"

# About 5 seconds later
oci os object list $E --bucket-name archive
```
