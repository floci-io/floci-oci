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

From Oracle's SDK models and Terraform provider. This service has not been compared with real OCI
yet; what is inferred is listed below.

- Create, update, delete and every action return `202` with an `opc-work-request-id` and no body.
  A client learns the new instance's OCID from the work request.
- Lists are bare JSON arrays, not `{"items":[…]}`, paged with `opc-next-page`. `compartmentId` is
  required (`400 MissingParameter`), and instances can be filtered by `displayName` and
  `lifecycleState`. `sortBy` takes `TIMECREATED` (newest first by default) or `DISPLAYNAME`
  (alphabetical by default), and `sortOrder` `ASC` or `DESC`.
- `displayName`, `compartmentId`, `integrationInstanceType`, `isByol` and `messagePacks` are
  required. `idcsAt` and `domainId` cannot be sent together.
- `integrationInstanceType` is `STANDARD`, `ENTERPRISE`, `STANDARDX`, `ENTERPRISEX` or
  `HEALTHCARE`, `shape` `DEVELOPMENT` or `PRODUCTION`, and `consumptionModel` `UCM`, `GOV` or
  `OIC4SAAS`.
- An invalid IP address or CIDR block in an allow list is a `400`. ChangeIntegrationInstanceNetworkEndpoint
  with an empty payload clears the configuration.
- Every work request has one resource, whose entity type contains `integration`, with action
  `CREATED`, `UPDATED`, `STARTED`, `STOPPED` or `DELETED`. That is what the Terraform provider
  waits on. ListWorkRequests takes an `integrationInstanceId`.

- The Terraform provider requires `dns_zone_name` in a `custom_endpoint` block but does not send
  it, so it never reads back and the plan keeps showing it. `alternate_custom_endpoints` has no
  such field and works.

## Inferred behavior

Neither the SDK nor the provider says these, so they may differ from OCI:

- The entity type is `integrationInstance`, and changes of compartment and of network endpoint
  are `UPDATE_INTEGRATION_INSTANCE`, as the API has no operation type of their own.
- Without a `shape` an instance is `PRODUCTION`, and without a `consumptionModel` it is `UCM`.
- Starting an instance that is not `INACTIVE`, or stopping one that is not `ACTIVE`, is
  `409 IncorrectState`. An `INACTIVE` instance can still be updated.
- A deleted instance is still returned by get and list, as `DELETED`; any change to it is
  `404 NotAuthorizedOrNotFound`.
- The form of `instanceUrl` and `instanceDesignTimeUrl`, and the values in `idcsInfo`.
- A custom endpoint reads back as `CUSTOMER_MANAGED`, with the instance's own hostname as
  `alias`.

## Emulator choices

- **Operations complete at once.** On OCI an instance passes through `CREATING`, `UPDATING` or
  `DELETING` while its work request runs. floci-oci goes straight to the final state, with the
  work request already `SUCCEEDED`.
- All types can be created, `STANDARD` and `ENTERPRISE` (Integration Generation 2) included, though
  Oracle no longer offers those for new instances.
- `messagePacks` must be at least 1. Oracle's upper limits, which depend on the license, are not
  checked.
- `idcsAt` and `domainId` are accepted and not checked, and no application is created in an
  identity domain. The VCNs in an allow list and the certificate secret of a custom endpoint are
  not checked either.
- A compartment that holds an instance cannot be deleted until the instance is.
- OCIDs: `ocid1.integrationinstance.<realm>.<region>…`.

## Quickstart

```bash
E="--endpoint http://localhost:4599"

oci integration integration-instance create $E --compartment-id "$COMPARTMENT" \
  --display-name oic --type STANDARDX --is-byol false --message-packs 1
oci integration integration-instance list $E --compartment-id "$COMPARTMENT"
oci integration integration-instance stop $E --id "$INSTANCE"
```
