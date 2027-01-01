# MySQL HeatWave

OCI MySQL HeatWave DB systems, API version `20190415` (SDK package `mysql`, clients
`DbSystemClient`, `DbBackupsClient`, `MysqlaasClient` and `WorkRequestsClient`, CLI `oci mysql`). Each DB system is
backed by a real MySQL container, so the endpoint `GetDbSystem` returns is one an application can
connect to with the admin user it was created with. Real OCI serves the API on
`mysql.{region}.ocp.{domain}`; floci-oci serves it on port 4599 with the other services.

## Supported operations

| Area | Operations |
|---|---|
| DB systems | `CreateDbSystem`, `GetDbSystem`, `ListDbSystems`, `UpdateDbSystem`, `DeleteDbSystem` |
| Runtime | `StartDbSystem`, `StopDbSystem`, `RestartDbSystem` |
| Backups | `CreateBackup`, `GetBackup`, `ListBackups`, `UpdateBackup`, `DeleteBackup`, `ChangeBackupCompartment`; restore through `CreateDbSystem` with `source.sourceType` `BACKUP` |
| Catalog | `ListShapes`, `ListVersions` |
| Configurations | `CreateConfiguration`, `GetConfiguration`, `ListConfigurations`, `UpdateConfiguration`, `DeleteConfiguration` |
| Work requests | `GetWorkRequest`, `ListWorkRequests`, `ListWorkRequestErrors`, `ListWorkRequestLogs`, `CancelWorkRequest` |

## How a DB system runs

- **One container per DB system.** `CreateDbSystem` returns the system `CREATING` with an
  `IN_PROGRESS` work request and starts a `mysql:<version>` container in the background. Once
  MySQL answers on TCP the system becomes `ACTIVE` and the work request `SUCCEEDED`. Terraform
  waits on the lifecycle state, `oci mysql db-system create --wait-for-state` on the work request.
  A container that exits, or one that is not ready within
  `FLOCI_OCI_SERVICES_MYSQL_READY_TIMEOUT_SECONDS` (default 180), marks the system `FAILED` (MySQL
  has no `NEEDS_ATTENTION` state) and its work request `FAILED`, with the reason listed by
  `ListWorkRequestErrors`.
- **Version and image.** `mysqlVersion` takes a version from `ListVersions` (`8.4.4`) or a family
  (`8.4`, its newest version); without one a DB system runs `8.4.4`. The version picks the image
  through `FLOCI_OCI_SERVICES_MYSQL_IMAGE` (default `mysql:{version}`). A new `mysqlVersion` on
  `UpdateDbSystem` restarts the server on the new image. Going from 8.0 to 9 in one step is refused with
  `InvalidParameter`, because MySQL only [upgrades through 8.4](https://dev.mysql.com/doc/refman/8.4/en/upgrade-paths.html);
  a stopped DB system has to start on 8.4 in between. A version older than the data's is refused with
  `InvalidParameter` too, because a DB system
  [cannot be downgraded](https://docs.oracle.com/en-us/iaas/mysql-database/doc/mysql-server-upgrades.html).
- **Admin user.** `adminUsername` and `adminPassword` are required when the sidecar runs. The admin
  is created with every privilege on the first start; the password is not stored. A new
  `adminUsername` or `adminPassword` on `UpdateDbSystem` is accepted and not applied to the server.
- **Endpoint.** MySQL's port is published on a host port from
  `FLOCI_OCI_SERVICES_MYSQL_BASE_PORT`..`MAX_PORT` (default `13306..13405`), one per DB system,
  and `endpoints[0]` carries the host and port to connect to: `localhost` and that port when
  floci-oci runs on the host, the container's name and `3306` when it runs in a container (clients
  on the same Docker network). The top-level `port` and `portX` stay as requested (default `3306`
  and `33060`), since Terraform replaces a DB system whose `port` changes. The X Protocol port is
  not published.
- **Stop, start and restart** keep the data volume. `StopDbSystem` and `RestartDbSystem` require
  `shutdownType` (`IMMEDIATE`, `FAST` or `SLOW`); the container is stopped the same way for each.
- **Delete** removes the container. The data volume goes with it in `memory` storage mode or when
  `FLOCI_OCI_STORAGE_PRUNE_VOLUMES_ON_DELETE` is set. The system stays readable as `DELETED`.
  A container that is already gone counts as removed; when Docker cannot remove it, the system
  is `FAILED` with the error in `lifecycleDetails`, its work request `FAILED`, and it keeps its
  container, volume and host port, so the delete can be sent again (inferred).
- **Mock mode** (`FLOCI_OCI_SERVICES_MYSQL_MOCK=true`) starts nothing: DB systems become
  `ACTIVE` at once, with an endpoint nothing listens on, and the admin credentials are optional.

## Backups

- **Create.** An `ACTIVE` or `INACTIVE` DB system can be backed up. Its data volume is copied to a volume
  of its own (`floci-oci-mysql-backup-<id>`), and the DB system is `UPDATING` until the copy is done, then
  goes back to the state it was in. A running server is paused for the copy, not stopped: clients
  wait, usually for a second or two, and keep their connections. The backup is what InnoDB recovers to at that
  moment; other storage engines, such as MyISAM, have no such guarantee. Its `mysqlVersion` is the one that
  wrote the data, also when a stopped DB system was set to another version and not started since.
- **Restore.** `CreateDbSystem` with `source` `{"sourceType": "BACKUP", "backupId": "..."}` starts the new DB
  system on a copy of that data. As in
  [Oracle's guide](https://docs.oracle.com/en-us/iaas/mysql-database/doc/restoring-from-backup.html), it keeps
  the administrator credentials, the version and the storage size of the original. `adminUsername` and
  `adminPassword` are not needed and are ignored. A higher `mysqlVersion` and a larger
  `dataStorageSizeInGBs` are accepted. An older version, one that
  [skips 8.4](https://dev.mysql.com/doc/refman/8.4/en/upgrade-paths.html) (8.0 to 9), a smaller size, or an
  Always Free shape is `400 InvalidParameter`, and so is a backup taken in mock mode, which has no data.
- **Delete** removes the copy, whatever `prune-volumes-on-delete` says, and the backup stays readable as `DELETED`. Deleting the DB system
  keeps its backups. In `memory` storage mode they end with the emulator.
- **Defaults** are the documented ones: `INCREMENTAL`, 365 days of retention (1 to 365), soft delete
  `ENABLED`, a display name of `mysqlbackup<timestamp>`. Every backup holds all the data whatever its type,
  so deleting one never affects another, and `backupSizeInGBs` is the size of the whole copy.
- **Not acted on.** Retention and soft delete are stored, but no backup expires. The backup policy
  and `deletionPolicy.finalBackup` take no backup.
- A DB system deleted while it is being backed up leaves the backup `FAILED`, and so does a restart of floci-oci.
- An Always Free DB system cannot be backed up manually (`400 InvalidParameter`; the code is inferred).
- **Mock mode** records the backup as `ACTIVE` at once. It holds no data.

## Wire notes

- Every list returns a bare JSON array (`[]DbSystemSummary`, `[]ShapeSummary`,
  `[]VersionSummary`, `[]ConfigurationSummary`, `[]WorkRequestSummary`), paged with
  `opc-next-page` where the SDK pages it; `ListShapes` and `ListVersions` are not paged. Every
  list requires `compartmentId`.
- `ListDbSystems` takes `isUpToDate`, which the SDKs describe as filtering DB systems on whether
  they use the latest revision of their configuration. `UpdateConfiguration` cannot change a
  configuration's variables (the SDK's `UpdateConfigurationDetails` carries only names and tags),
  so each configuration has one revision and every DB system uses it: `isUpToDate=true` filters
  nothing out and `isUpToDate=false` finds no DB system. That reading is inferred; OCI documents
  no other way for a configuration to gain a revision.
- `CreateDbSystem` answers `200` with the DbSystem, `etag`, `location` and `opc-work-request-id`.
  Update, delete, start, stop and restart answer `202` with only `opc-work-request-id`. The SDKs
  record no status codes; these follow the other floci-oci services with work requests.
- `adminUsername` and `adminPassword` never appear in a response, as in the SDK model.
- `source` is `{"sourceType": "NONE"}`, or the backup the DB system was created from.
- `CreateBackup` answers `200` with the Backup, `etag` and `opc-work-request-id`; `UpdateBackup` answers `200` with
  the Backup and has no work request, as in the SDK.
- `subnetId` and `nsgIds` must exist in Networking, otherwise
  `400 RelatedResourceNotAuthorizedOrNotFound`. Nothing is attached to a real network.

## Emulator choices

These defaults are floci-oci's own; no Oracle source in the reference corpus states them.

- When omitted: `dataStorageSizeInGBs` 50, fault domain `FAULT-DOMAIN-1`, maintenance window
  `SUN 00:00`, a backup policy enabled with window `00:00` and 7 days of retention,
  `deletionPolicy` `DELETE` / `SKIP_FINAL_BACKUP` / not protected, `crashRecovery` `ENABLED`,
  `databaseManagement` `DISABLED`, `READ_WRITE` / `UNRESTRICTED`, and system-generated
  certificates. A display name defaults to `mysqldbsystem<timestamp>`.
- The maintenance window comes back exactly as sent (`sun 01:00` stays lowercase), since Terraform
  compares it as a string.
- A DB system with `deletionPolicy.isDeleteProtected` true answers `DeleteDbSystem` with
  `409 Conflict` until the protection is turned off.
- A `FAILED` DB system still takes an `UpdateDbSystem` that changes only `deletionPolicy`,
  `displayName`, `description` or tags, so a protected system whose container never started can be
  unprotected and deleted. Any other field answers `409 Conflict`. OCI does not document
  updates in `FAILED`; this rule is inferred.
- `CancelWorkRequest` answers `409 Conflict`: operations are not cancellable.
- An operation the DB system's state does not allow is refused with `409`. A refusal while the system is `CREATING`, `UPDATING` or `DELETING` is
  `409 IncorrectState`, which OCI SDKs retry until the operation finishes; in any other state a retry
  cannot succeed, so it is `409 Conflict`, which they do not retry. Two requests that arrive
  together are decided one at a time: each sees the state the one before it left. A second
  lifecycle operation is then refused while the first is under way, except a delete, which
  cancels the operation in progress. Either way no work request is left `IN_PROGRESS`.
- `dataStorageSizeInGBs` may grow, never shrink (`400 InvalidParameter`). Storage limits, backup
  policies and maintenance windows are recorded, not acted on.

## Shapes, versions and configurations

- **Shapes** and their CPU and memory sizes come from Oracle's
  [Supported Shapes](https://docs.oracle.com/en-us/iaas/mysql-database/doc/supported-shapes.html)
  page: the ECPU shapes (`MySQL.Free`, `MySQL.2` to `MySQL.384`), a subset of the OCPU shapes
  (`MySQL.VM.Standard.E3.*`, `E4.*`, `Standard3.*`) and the `MySQL.HeatWave.*` shapes.
  `isSupportedFor` lists `HEATWAVECLUSTER` for the shapes that page says support one. A shape
  changes nothing about the container.
- **Versions** are a subset of Oracle's
  [MySQL Server Versions](https://docs.oracle.com/en-us/iaas/mysql-database/doc/mysql-server-versions.html),
  picked so each one exists as a `mysql` image tag: `8.0.39` to `8.0.41`, `8.4.2` to `8.4.4`,
  `9.1.0` and `9.2.0`. The family labels (`8.4 - Long Term Support release`) are floci-oci's.
- **Default configurations** are `<shape>.Standalone` and `<shape>.HA` for every shape, the names
  Oracle's page gives. Their OCIDs are stable across restarts, they belong to the tenancy, and
  they carry no variables. A DB system created without `configurationId` gets the Standalone (or,
  with `isHighlyAvailable`, the HA) default of its shape.
- **Custom configurations** take a `shapeName`, an optional `parentConfigurationId` whose variables
  they start from, and `variables`. The variables are stored and returned but not applied to the
  server. A configuration a DB system uses cannot be deleted (`409 Conflict`), and a DB system's
  configuration must be for its shape (`400 InvalidParameter`).

## Not emulated

Automatic and final backups, copying a backup to another region, validating, preparing and exporting one,
point-in-time recovery, HeatWave clusters, read replicas, channels, blue-green deployments, maintenance
events and DB system status reports. Creating a DB system from a source other than `NONE` or `BACKUP`
answers `400 InvalidParameter`. `isHighlyAvailable` is recorded; there is one server either
way.

## Quickstart

The subnet has to exist first: create one as in the [Networking quickstart](networking.md#quickstart).

```bash
E="--endpoint http://localhost:4599"
TENANCY=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000

# Create a DB system and wait for it
oci mysql db-system create $E --compartment-id "$TENANCY" --shape-name MySQL.2 \
  --subnet-id <subnetId> --admin-username admin_user --admin-password 'BEstrO0ng_#11' \
  --wait-for-state SUCCEEDED

# Where to connect
oci mysql db-system get $E --db-system-id <dbSystemId> --query 'data.endpoints[0]'
mysql -h 127.0.0.1 -P <port> -u admin_user -p

# Back it up, then create a second DB system from the backup
oci mysql backup create $E --db-system-id <dbSystemId> --wait-for-state SUCCEEDED
oci mysql db-system create $E --compartment-id "$TENANCY" --shape-name MySQL.2 --subnet-id <subnetId> \
  --source '{"sourceType": "BACKUP", "backupId": "<backupId>"}' --wait-for-state SUCCEEDED
```
