# Autonomous Recovery Service

The Database Autonomous Recovery Service control plane, API version `20210216`: Recovery
Service subnets, the subnets of a VCN that Recovery Service traffic for protected databases
uses. Real OCI serves it on `recovery.{region}.oci.{domain}`; floci-oci serves it on port 4599
with the other services.

## Supported operations

| Area | Operations |
|---|---|
| Recovery Service subnets | CreateRecoveryServiceSubnet, GetRecoveryServiceSubnet, ListRecoveryServiceSubnets, UpdateRecoveryServiceSubnet, DeleteRecoveryServiceSubnet, ChangeRecoveryServiceSubnetCompartment |
| Work requests | GetWorkRequest, ListWorkRequests, ListWorkRequestErrors, ListWorkRequestLogs (`/20210216/workRequests`) |

Protected databases, protection policies and long-term backups, the rest of the API, are not
emulated.

## Wire notes

Checked against real OCI in `us-ashburn-1` as well as the SDK models.

- `CreateRecoveryServiceSubnet` returns `201` with the subnet, an `etag`, an
  `opc-work-request-id` and a `location`. OCI's `location` is absolute and has no API version
  prefix (`https://recovery.us-ashburn-1.oci.oraclecloud.com/recoveryServiceSubnets/<id>`);
  floci-oci builds the same path on its own address. Update, delete and change compartment
  return `202` with an `opc-work-request-id`, no `etag` and no body.
- Every work request has one resource of entity type `recoveryServiceSubnet`, with action
  `CREATED`, `UPDATED` (update and change compartment) or `DELETED`. That is what the Terraform
  provider waits on.
- `compartmentId`, `displayName` and `vcnId` are required, and so is a subnet: `subnets` or the
  deprecated `subnetId` (`400 MissingParameter` without one). A request with only `subnets`
  gets the first of them as `subnetId`, and an update of `subnets` moves `subnetId` to the
  new first subnet. An update with an empty `subnets` is `400 InvalidParameter`.
- The VCN, each subnet and each network security group must exist (`400
  RelatedResourceNotAuthorizedOrNotFound`), and each subnet must be in the VCN (`400
  InvalidParameter`). The compartment is checked like any other.
- At most 5 unique network security groups, as the `nsgIds` documentation says (`400
  InvalidParameter`).
- A VCN has a single Recovery Service subnet: a second create for a VCN whose subnet is not
  `DELETED` is `409 Conflict`, refused at once, with no work request.
- `lifecycleDetails` reads `RecoveryServiceSubnet was created successfully`, and
  `RecoveryServiceSubnet was deleted successfully` once deleted.
- A deleted subnet is still returned by get and list, as `DELETED`. Deleting it again is
  `405 MethodNotAllowed`.
- Lists are wrapped (`{"items":[…]}`) and paged with `opc-next-page`, filtered by
  `compartmentId`, `lifecycleState`, `displayName`, `id` and `vcnId`. `sortBy` takes
  `timeCreated` (newest first by default) or `displayName` (alphabetical by default), and
  `sortOrder` `ASC` or `DESC`.
- Update replaces the fields the request names: `displayName`, `subnets`, `nsgIds`, tags and
  `securityAttributes`. An `if-match` that does not match the current `etag` is
  `412 NoEtagMatch`.

## Emulator choices

- **Operations complete at once.** On OCI a subnet passes through `CREATING`, `UPDATING` or
  `DELETING` while its work request runs, and the create response shows it `CREATING`.
  floci-oci goes straight to `ACTIVE` or `DELETED`, with the work request already `SUCCEEDED`.
- `subnetId` with no `subnets` gives `subnets` of that one subnet, and a `subnetId` sent with
  `subnets` must be one of them (`400 InvalidParameter`).
- Each network security group must be in the VCN (`400 InvalidParameter`), as for a VNIC.
- Update and change compartment on a deleted subnet are `404 NotAuthorizedOrNotFound`.
- A VCN, subnet or network security group that a Recovery Service subnet names cannot be
  deleted until that Recovery Service subnet is (`409 Conflict` from Networking).
- OCIDs: `ocid1.recoveryservicesubnet.<realm>.<region>…`.

## Quickstart

```bash
E="--endpoint http://localhost:4599"

oci recovery recovery-service-subnet create $E --compartment-id "$COMPARTMENT" \
  --display-name rss --vcn-id "$VCN" --subnets "[\"$SUBNET\"]"
oci recovery recovery-service-subnet-collection list-recovery-service-subnets $E --compartment-id "$COMPARTMENT"
```
