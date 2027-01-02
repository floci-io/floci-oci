# Base Database (DB systems)

OCI Base Database Service DB systems on the Database service, API version `20160918` (SDK package
`database`, client `DatabaseClient`, CLI `oci db system`). floci-oci serves the API on port 4599
under the `/20160918` root it shares with Autonomous Database, Identity and Networking.

**Management plane only.** No Oracle Database runs: a DB system is a record with a DB home, a
database, a node and connection strings, and nothing listens behind them. For a database that
clients can connect to, use [Autonomous Database](autonomous-database.md) in real mode.

`FLOCI_OCI_SERVICES_DATABASE_ENABLED` turns it on and off together with Autonomous Database.
`FLOCI_OCI_SERVICES_DATABASE_MOCK` changes nothing here.

## Supported operations

| Area | Operations |
|---|---|
| DB systems | LaunchDbSystem (`source` `NONE`), GetDbSystem, ListDbSystems, UpdateDbSystem, TerminateDbSystem, ChangeDbSystemCompartment |
| DB homes | GetDbHome, ListDbHomes |
| Databases | GetDatabase, ListDatabases, UpdateDatabase |
| DB nodes | GetDbNode, ListDbNodes, DbNodeAction |
| Data Guard | CreateDataGuardAssociation (`creationType` `NewDbSystem`), GetDataGuardAssociation, ListDataGuardAssociations, UpdateDataGuardAssociation, SwitchoverDataGuardAssociation, FailoverDataGuardAssociation, ReinstateDataGuardAssociation |
| Catalogue | ListDbSystemShapes, ListDbVersions |
| Work requests | GetWorkRequest on the core work-request client (`/20160918/workRequests/{id}`) |

Launching from a backup, a database, another DB system or for Data Guard, patching (`version` in an
update), moving a database to another DB home and a dry run (`opc-dry-run: true`) of a launch or an
update answer `501 MethodNotImplemented`. So do a standby database in an existing DB system or VM
cluster, a standby from a database software image or with keys in another place, and
MigrateDataGuardAssociationToMultiDataGuards. Backups, Data Guard groups (several standby databases
and snapshot standbys), pluggable databases, more DB homes or databases on a system, and Exadata are
not emulated.

## Terraform

`oci_database_db_system` creates, updates, imports and destroys, with no drift in the plans
between, and the data sources `oci_database_db_homes`, `oci_database_databases`,
`oci_database_db_nodes` and `oci_database_db_versions` read what it made. An imported system plans
an update of `admin_password`, which the API never returns. The provider waits on its core
work-request client, which has no host override, see
[how the IaC suites reach the emulator](https://github.com/floci-io/floci-oci/tree/main/compatibility-tests#how-the-iac-suites-reach-the-emulator).

`oci_database_data_guard_association` with `creation_type = "NewDbSystem"` creates and destroys
without drift, and `oci_database_data_guard_associations` lists it. The provider destroys it by
terminating the DB system of the standby.

!!! warning "Updates that keep the compute count fail, as on OCI"
    Provider 9.12.1 sends the current `compute_count` with every `UpdateDbSystem`. For
    `VM.BaseDB.x86`, OCI refuses a count the system already has (`400 InvalidParameter`, `DbSystem
    already contains 4 CPU Core Count`), even when the request also changes something else, so a
    change of tags alone fails on OCI and here. A change goes through when it also changes
    `compute_count`.

## Wire notes

Recorded from OCI in `us-ashburn-1` on 2027-01-01, in a tenancy with one `VM.BaseDB.x86` system.

- **Work requests.** `Create DB System` names the `dbSystem`, `dbHome`, `database` and `node`, each
  `CREATED`. A change of storage is `Scale Storage`, any other update `Update DB System`. An
  update with an empty body and an update of a database's tags have no work request.
- **Required fields.** Without `compartmentId` or `availabilityDomain`, or `computeCount` for
  `VM.BaseDB.x86`, the answer is `400 CannotParseRequest`, which names no field. For the others it
  is `400 InvalidParameter`, such as `shape cannot be null.`
- **An unknown `source` is ignored**, and a system with a new database is launched.
- **Compute.** `VM.BaseDB.x86` takes ECPUs in multiples of 4. Every 4 ECPUs are 1 `cpuCoreCount` and
  8 GB of memory. An update needs `computeModel` next to `computeCount`.
- **Storage** is one of 256, 512, 1024, 2048, 4096, 8192, 16384, 24576, 32768 or 40960 GB and only
  grows. `recoStorageSizeInGB` stays as it is when the data storage grows.
- **Versions.** `19.0.0.0` gives a DB home of `19.33.0.0.0`.
- **Names.** `hostname` has at most 30 letters, digits and hyphens, `dbName` at most 8 letters and
  digits, starting with a letter. `dbUniqueName` is the `dbName`, three characters and the region
  key. The system's `domain` is the domain name of its subnet.
- **Passwords** must have 9 to 30 characters. They are never stored or returned.
- **An `if-match` with another etag** is `409 Conflict`, not the `412 NoEtagMatch` of other
  services.
- **Nodes.** `START` needs a `STOPPED` node and `STOP` an `AVAILABLE` one (`409 IncorrectState`).
  The system stays `AVAILABLE` and can be updated while its node is stopped.
- **Lists** are bare arrays. ListDatabases needs `dbHomeId` or `systemId`, ListDbNodes `dbSystemId`
  or `vmClusterId` (`400 MissingParameter`). `displayName` ignores case.
- **Deletes** answer `204`. The work request, `Terminate DB System`, names the `dbSystem`, `dbHome`,
  `database` and `node`. Deleting the system again is `204` without a work request, and an update
  of it is `409 IncorrectState`. A `TERMINATED` system is still returned.
- **Network.** Each node has a VNIC on the subnet, so the subnet cannot be deleted while the system
  exists (`409 Conflict`).

## Data Guard

A Data Guard association pairs a primary database with a standby. Creating one launches a second DB
system. Nothing is replicated, as no database runs: the association has roles and settings only.

The rules come from Oracle's
[Base Database guide](https://docs.oracle.com/en/cloud/paas/base-database/guide/dg-about.html) and
API reference. What a create needs, its refusals and its work request were recorded from OCI on
2027-01-02. There the standby was still `PROVISIONING` after four hours, when the recording ended, so
what follows a create is inferred: the messages, error codes and work requests of a change, and what
the association answers once it is `AVAILABLE`.

- **Compute model.** The request has to send `computeModel` for `VM.BaseDB.x86`, also when it names no
  shape. The primary's is not used, and a launch does not need it.
- **Editions.** `STANDARD_EDITION` has no Data Guard. `isActiveDataGuardEnabled` needs
  `ENTERPRISE_EDITION_EXTREME_PERFORMANCE`.
- **The standby's DB system** goes to the compartment of the primary and has its edition, version,
  storage and SSH keys, its `dbName`, and a `dbUniqueName` of its own. `shape`, the compute count,
  `nodeCount` and `licenseModel` are those of the primary unless the request names others. An Arm
  shape does not pair with another kind, which also holds for a later resize of either DB system.
- **Network.** The subnet of the standby must be in the VCN of the primary. Another region is not
  emulated.
- **Protection.** `MAXIMUM_PERFORMANCE` goes with `ASYNC`, `MAXIMUM_AVAILABILITY` with `SYNC` or
  `FASTSYNC`. `MAXIMUM_PROTECTION` is refused. Both can be changed later.
- **One standby.** A database that has an association, as primary or as standby, gets no second one
  (`409 Conflict`).
- **Both databases have the association**, each under an OCID of its own that names the other as
  `peerDataGuardAssociationId`.
- **Roles.** A switchover reverses them, and either database can be named in the request. A failover
  is sent to the standby, which becomes `PRIMARY`; the old primary becomes `DISABLED_STANDBY` until a
  reinstate is sent to it.
- **The end.** The DB system of the standby is terminated first, which makes the association
  `TERMINATED` on both sides. Before that, terminating the system of the primary is `409 Conflict`. A
  new standby then replaces the ended association, whose OCID is no longer found on the primary.
  That order is documented. OCI took the delete of both systems, the primary first, while the
  association was still `PROVISIONING`.
- **The admin password** is checked for its length only. OCI also compares it with that of the
  primary, which floci-oci does not store.
- `applyLag`, `applyRate` and the `dataGuardGroup` of a database are not returned.

## Emulator choices

- **Operations complete at once.** On OCI a create took 48 minutes, a resize 14 and a change of
  storage 5, in `PROVISIONING` or `UPDATING`. floci-oci answers with the system already
  `AVAILABLE` or `TERMINATED` and the work request `SUCCEEDED`.
- **Older shapes.** OCI refused `VM.Standard2.1`, `VM.Standard3.Flex`, `VM.Standard.A1.Flex`,
  `VM.Standard.E4.Flex` and `VM.Standard.E5.Flex` in the recorded tenancy and lists only
  `VM.BaseDB.x86` for virtual machines. floci-oci takes the `VM.Standard` shapes too, so that
  configurations written for them can be tested. They count OCPUs in `cpuCoreCount`.
- A missing `databaseEdition` is `400 InvalidParameter`. OCI answers `500 InternalError`.
- `availabilityDomain` is not checked. OCI refuses an unknown one.
- There are no service limits, but `VM.BaseDB.x86` takes at most 256 ECPUs, the count its shape
  reports, and a system at most two nodes. The messages of those two refusals are inferred.
- ListDbSystemShapes returns `VM.BaseDB.x86` only, without the Exadata shapes.
- **Inferred, not recorded:** the refusal of other characters in `dbName`, the full versions
  behind releases other than 19, `recoStorageSizeInGB` for other initial sizes, ASM storage (the
  same sizes as LVM), two-node systems and their SCAN name, the default `displayName`, the answer
  to a successful compartment move (the VNICs of the nodes stay in their compartment, as Oracle
  documents it for compute instances), `RESET` and `SOFTRESET`, and the work request of a changed
  password or backup configuration.

## Quickstart

```bash
E="--endpoint http://localhost:4599"

oci db system launch $E --compartment-id "$COMPARTMENT" --subnet-id "$SUBNET" \
  --availability-domain "$AD" --shape VM.BaseDB.x86 --compute-model ECPU --compute-count 4 \
  --hostname dbhost --database-edition STANDARD_EDITION --initial-data-storage-size-in-gb 256 \
  --storage-management LVM --db-version 19.0.0.0 --db-name ORCL --admin-password "$PASSWORD" \
  --ssh-authorized-keys-file ~/.ssh/id_rsa.pub
oci db node list $E --compartment-id "$COMPARTMENT" --db-system-id "$DB_SYSTEM"

# A standby needs a primary of another edition, such as ENTERPRISE_EDITION.
oci db data-guard-association create with-new-db-system $E --database-id "$DATABASE" \
  --creation-type NewDbSystem --database-admin-password "$PASSWORD" \
  --protection-mode MAXIMUM_PERFORMANCE --transport-type ASYNC --availability-domain "$AD" \
  --subnet-id "$SUBNET" --hostname dbstandby --display-name standby
oci db data-guard-association list $E --database-id "$DATABASE"
```
