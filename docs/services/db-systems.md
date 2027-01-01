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
| Catalogue | ListDbSystemShapes, ListDbVersions |
| Work requests | GetWorkRequest on the core work-request client (`/20160918/workRequests/{id}`) |

Launching from a backup, a database, another DB system or for Data Guard, patching (`version` in an
update), moving a database to another DB home and a dry run (`opc-dry-run: true`) of a launch or an
update answer `501 MethodNotImplemented`. Backups, Data Guard associations, pluggable databases,
more DB homes or databases on a system, and Exadata are not emulated.

## Terraform

`oci_database_db_system` creates, updates, imports and destroys, with no drift in the plans
between, and the data sources `oci_database_db_homes`, `oci_database_databases`,
`oci_database_db_nodes` and `oci_database_db_versions` read what it made. An imported system plans
an update of `admin_password`, which the API never returns. The provider waits on its core
work-request client, which has no host override, see
[how the IaC suites reach the emulator](https://github.com/floci-io/floci-oci/tree/main/compatibility-tests#how-the-iac-suites-reach-the-emulator).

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
```
