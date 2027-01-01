# Oracle Integration

The management plane of Oracle Integration, API version `20190131`: Integration instances and
their work requests. Real OCI serves it on `integration.{region}.ocp.{domain}`; floci-oci serves
it on port 4599 with the other services. No integration runs, and nothing answers on an
instance's URL.

## Supported operations

| Area | Operations |
|---|---|
| Integration instances | CreateIntegrationInstance, GetIntegrationInstance, ListIntegrationInstances, UpdateIntegrationInstance, DeleteIntegrationInstance, StartIntegrationInstance, StopIntegrationInstance, ChangeIntegrationInstanceCompartment, ChangeIntegrationInstanceNetworkEndpoint, ExtendDataRetention |
| Work requests | GetWorkRequest, ListWorkRequests, ListWorkRequestErrors, ListWorkRequestLogs (`/20190131/workRequests`) |

The other actions on an instance answer `501 MethodNotImplemented`: `failover`,
`convertInstance`, `enableProcessAutomation`, `disableProcessAutomation`,
`changePrivateEndpointOutboundConnection`, and adding or removing an Oracle managed custom
endpoint or a Log Analytics log group. So does a create with `isDisasterRecoveryEnabled`.

## Wire notes

Recorded on real OCI (`us-ashburn-1`, Integration 3, mostly a Standard instance) on 2026-12-31
and 2027-01-01, except for what is listed under [Inferred behavior](#inferred-behavior).

- Create, update, delete and every action return `202` with an `opc-work-request-id` and no body.
  A client learns the new instance's OCID from the work request.
- `displayName`, `compartmentId`, `integrationInstanceType`, `isByol` and `messagePacks` are
  required, and so is an identity domain, as `domainId` or `idcsAt`, although the SDK marks both
  as optional. A blank one counts as none. What is missing is `400 MissingParameter`, except a
  missing `compartmentId`, which is `400 InvalidParameter`. An unknown compartment is
  `404 NotAuthorizedOrNotFound`.
- Without them in the create, `shape` is `PRODUCTION`, `consumptionModel` `UCM` and
  `dataRetentionPeriod` `MONTHS_1`, or `MONTHS_6` for a `HEALTHCARE` instance.
- Names need not be unique. The list filters by `displayName` exactly, case included.
- Lists are bare JSON arrays, not `{"items":[…]}`, paged with `opc-next-page`, and their entries
  have neither the tags nor `idcsInfo`. An unknown `sortBy` or a `limit` of 0 is a `404`, and an
  unknown `lifecycleState` a `400`.
- Every change reports the action `UPDATED` in its work request, a stop included; a create and a
  delete report `CREATED` and `DELETED`.
- An allow list reads back with each plain address as a `/32`, and what was not sent as `null`. A
  change of network endpoint without `networkEndpointDetails` is a `400`, although the SDK says
  that it clears the configuration. A `PUBLIC` endpoint without any list does clear it.
- An instance that is not `ACTIVE` cannot be updated (`409 Conflict`), but can be deleted.
- Moving an instance to the compartment it is in is a `400`.
- A wrong `if-match` is `412 NoEtagMatch`, except on a delete, where it is
  `400 RelatedResourceNotAuthorizedOrNotFound`.
- Data retention can be changed on a Standard instance as on an Enterprise one, to a shorter period
  too, although Oracle's documentation allows it only for Enterprise. A change between
  these two editions keeps the period. A Healthcare instance cannot have less than `MONTHS_6`
  (`400 InvalidParameter`).
- The errors and logs of a work request are the same whatever `compartmentId` is sent: another one,
  an unknown one or none, although the SDK requires it.
- A deleted instance is gone: get answers `404`, and no list has it, not even one for `DELETED`.

From the Terraform provider:

- It finds an instance in the work request by an entity type containing `integration`.
- It requires `dns_zone_name` in a `custom_endpoint` block but does not send it, so it never reads
  back and the plan keeps showing it. `alternate_custom_endpoints` has no such field and works.
- As on OCI, a plain address in `allowlisted_http_ips` reads back as a `/32`; write it that way to
  keep the plan empty.

## Inferred behavior

These were not recorded, so they may differ from OCI:

- Starting an instance that is not `INACTIVE`, or stopping one that is not `ACTIVE`, is
  `409 Conflict`, like an update of a stopped one. OCI answered a second stop with
  `400 LimitExceeded`, as it limits how often an instance is started and stopped. floci-oci does not.
- A start reports `UPDATED`, as a stop does, and so does a change of compartment to another one. A
  change of compartment is an `UPDATE_INTEGRATION_INSTANCE`.
- The changes of network endpoint, compartment and data retention are accepted on a stopped instance.
- An instance changed to or from `HEALTHCARE` keeps its data retention too. Oracle documents that a
  Healthcare instance cannot be changed to another edition; floci-oci does not check that.
- A `displayName` can have 255 characters. OCI refused 300.
- An unknown `sortOrder` is a `404`, like an unknown `sortBy`. `TIMECREATED` sorts newest first and
  `DISPLAYNAME` alphabetically unless `sortOrder` says otherwise.
- A custom endpoint reads back as `CUSTOMER_MANAGED`, with the instance's own hostname as
  `alias`.

## Emulator choices

- **Operations complete at once.** On OCI an instance passes through `CREATING`, `UPDATING` or
  `DELETING` while its work request runs. floci-oci goes straight to the final state, with the
  work request already `SUCCEEDED`.
- All types can be created. OCI refused `STANDARD` (Integration Generation 2) in the tenancy it was
  tried in, with `400 RelatedResourceNotAuthorizedOrNotFound`.
- `messagePacks` must be at least 1. Oracle's upper limits, which depend on the license, are not
  checked.
- A work request names only the instance. On OCI it has a second resource, of type `workflowId`, and
  its logs say when the operation started and ended; here they are empty.
- OCI can add default tags, such as `Oracle-Tags`. floci-oci does not.
- One of `idcsAt` and `domainId` is required but not checked, and no application is created in an
  identity domain. The VCNs in an allow list and the certificate secret of a custom endpoint are
  not checked either.
- A compartment that holds an instance cannot be deleted until the instance is.
- OCIDs: `ocid1.integrationinstance.<realm>.<region>…`.

## Quickstart

```bash
E="--endpoint http://localhost:4599"

oci integration integration-instance create $E --compartment-id "$COMPARTMENT" \
  --display-name oic --type STANDARDX --is-byol false --message-packs 1 --domain-id "$DOMAIN"
oci integration integration-instance list $E --compartment-id "$COMPARTMENT"
oci integration integration-instance stop $E --id "$INSTANCE"
```
