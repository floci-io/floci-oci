# Events

OCI Events, API version `20181201`. Rules match the events floci-oci services emit and
deliver them to Functions, Streaming and Notifications. Served on port 4599 beside the Functions API,
which shares the same version prefix.

## Supported operations

| Area | Operations |
|---|---|
| Rules | CreateRule, GetRule, ListRules, UpdateRule, DeleteRule, ChangeRuleCompartment |

## Wire notes

- Every operation is synchronous. Create, get and update return the rule with an `etag`;
  delete returns `204`. ListRules returns a **bare array** of RuleSummary (no `actions`)
  with `opc-next-page`; `sortBy` is `TIME_CREATED`, `ID` or `DISPLAY_NAME`.
- A rule is `ACTIVE` at once, or `INACTIVE` when `isEnabled` is false. Each action carries
  an `id`, `lifecycleState` `ACTIVE` and an empty `lifecycleMessage`.
- `condition` is stored exactly as sent, so Terraform reads back the string it wrote.
  It must parse as a JSON object (`400 InvalidParameter` otherwise, `null` included).
- UpdateRule with `actions` replaces the whole list. Every supplied field is validated first,
  so a rejected update leaves the rule unchanged.
- An OSS action needs a `streamId`. A `functionId`, `streamId` or `topicId` that does not exist is
  `400 RelatedResourceNotAuthorizedOrNotFound` while that service is enabled.
- Rule OCIDs use the `eventrule` resource type. No local Oracle source shows a real rule
  OCID, so treat the type as unconfirmed.

## Matching

Conditions follow Oracle's filter rules:

- `{}` matches every event.
- Every field the condition names must exist in the event with the same nesting, and must
  match. Fields the condition does not name are ignored.
- An array matches when any of its values matches.
- `*` is a wildcard anywhere in a string value, and a lone `*` matches any value except
  null. The period has no special meaning.

A rule receives events from its own compartment and every child compartment.

## Events emitted

| Source | Event types | When |
|---|---|---|
| Object Storage buckets | `com.oraclecloud.objectstorage.createbucket`, `updatebucket`, `deletebucket` | Always |
| Object Storage objects | `com.oraclecloud.objectstorage.createobject`, `updateobject`, `deleteobject` | Only on buckets with `objectEventsEnabled: true` |
| Compute instances | `com.oraclecloud.computeapi.launchinstance`, `instanceaction`, `changeinstancecompartment` and `terminateinstance`, each with `.begin` and `.end`, and `updateinstance` | Always |
| Volume and VNIC attachments | `com.oraclecloud.computeapi.attachvolume`, `detachvolume`, `attachvnic` and `detachvnic`, each with `.begin` and `.end` | Always |
| Compute images | `com.oraclecloud.computeapi.createimage` with `.begin` and `.end`, `updateimage`, `moveimage` and `deleteimage` | Always |
| Block volumes | `com.oraclecloud.blockvolumes.createvolume`, `updatevolume`, `deletevolume`, `createvolumebackup` and `deletevolumebackup`, each with `.begin` and `.end`, and `updatevolumebackup` and `changevolumebackupcompartment` | Always |
| Boot volumes | `com.oraclecloud.blockvolumes.updatebootvolume` and `deletebootvolume`, each with `.begin` and `.end` | Always |
| Networking | `com.oraclecloud.virtualnetwork.create<type>`, `update<type>` and `delete<type>` for `vcn`, `subnet`, `internetgateway`, `routetable`, `securitylist`, `networksecuritygroup`, `dhcpoptions`, `drg`, `drgattachment` and `privateip`, and `updatevnic` | Always |
| Networking moves | `com.oraclecloud.virtualnetwork.change<type>compartment` for `internetgateway`, `routetable`, `securitylist`, `networksecuritygroup` and `dhcpoptions` | Always |
| NAT gateways | `com.oraclecloud.natgateway.createnatgateway`, `updatenatgateway`, `changenatgatewaycompartment` and `deletenatgateway` | Always |
| Service gateways | `com.oraclecloud.servicegateway.createservicegateway`, `updateservicegateway`, `changeservicegatewaycompartment`, `attachserviceid`, `detachserviceid`, and `deleteservicegateway` with `.begin` and `.end` | Always |
| Identity resources | `com.oraclecloud.identityControlPlane.CreateUser`, `UpdateUser`, `DeleteUser`, `CreateGroup`, `UpdateGroup`, `DeleteGroup`, `AddUserToGroup`, `RemoveUserFromGroup`, `CreatePolicy`, `UpdatePolicy` and `DeletePolicy` | Always |
| Identity credentials | `com.oraclecloud.identityControlPlane.UploadApiKey`, `DeleteApiKey`, and `Create`, `Update` and `Delete` of `AuthToken` and `CustomerSecretKey` | Always |
| Functions | `com.oraclecloud.functions.createapplication`, `updateapplication`, `changeapplicationcompartment`, `deleteapplication`, `createfunction`, `updatefunction` and `deletefunction` | Always |
| Notifications | `com.oraclecloud.notification.createtopic`, `updatetopic`, `movetopic`, `deletetopic`, `createsubscription`, `updatesubscription`, `movesubscription`, `resendsubscriptionconfirmation` and `deletesubscription` | Always |
| API Gateway | `com.oraclecloud.apigateway.create<type>`, `update<type>`, `change<type>compartment` and `delete<type>` for `gateway` and `deployment`, each with `.begin` and `.end` | Always |
| Kubernetes Engine | `com.oraclecloud.clustersapi.create<type>`, `update<type>` and `delete<type>` for `cluster` and `nodepool`, each with `.begin` and `.end` | Always |
| Container repositories | `com.oraclecloud.artifacts.createcontainerrepository`, `updatecontainerrepository`, `changecontainerrepositorycompartment` and `deletecontainerrepository`, and `updatecontainerconfiguration` | Always |
| Container images | `com.oraclecloud.artifacts.uploaddockerimage`, `readdockerrepositorymanifest`, `removecontainerversion`, `deletecontainerimage` and `restorecontainerimage` | Always |
| Vaults | `com.oraclecloud.keymanagementservice.createvault`, `changevaultcompartment`, `schedulevaultdeletion` and `cancelvaultdeletion`, each with `.begin` and `.end` | Always |
| Keys | `com.oraclecloud.keymanagementservice.createkey`, `createkeyversion`, `enablekey`, `disablekey`, `schedulekeydeletion` and `cancelkeydeletion`, each with `.begin` and `.end` | Always |
| PostgreSQL | `com.oraclecloud.postgresql.createdbsystem`, `updatedbsystem`, `deletedbsystem`, `createbackup` and `deletebackup`, each with `.begin` and `.end` | Always |
| MySQL HeatWave | `com.oraclecloud.mysqlaas.createdbsystem`, `updatedbsystem`, `upgradedbsystem`, `startdbsystem`, `stopdbsystem`, `restartdbsystem`, `deletedbsystem`, `createbackup` and `deletebackup`, each with `.begin` and `.end`, and `updatebackup` | Always |
| Autonomous Database | `com.oraclecloud.databaseservice.autonomous.database.instance.create`, and `updateautonomousdatabase`, `startautonomousdatabase`, `stopautonomousdatabase`, `restartautonomousdatabase`, `deleteautonomousdatabase`, `changeautonomousdatabasename`, `updateautonomousdatabaseacl` and `updateautonomousdatabaseopenmode`, each with `.begin` and `.end`, and `autonomousdatabaseautoscaleenabled`, `autonomousdatabaseautoscaledisabled` and `generateautonomousdatabasewallet` | Always |
| NoSQL Database | `com.oraclecloud.nosql.createtable`, `altertable`, `droptable`, `changecompartment`, `createindex` and `dropindex`, each with `.begin` and `.end` | Always |

Object events fire on PutObject, CommitMultipartUpload, CopyObject (when the destination is
in the same region), RenameObject (a delete for the old name and a create or update for the
new one), DeleteObject and BatchDeleteObjects.

An instance's `.begin` event fires when the request is accepted and its `.end` event when the work
has succeeded: the instance is `RUNNING`, `STOPPED` or `TERMINATED`. An operation that fails has no
`.end` event, and an action on an instance already in that state has no event at all (inferred). Every
accepted UpdateInstance and ChangeInstanceCompartment has its events, even when the values it sends are
the current ones (inferred). `updateinstance` follows a change of shape once the container has its new
limits, and one that Docker refuses has none unless the request changed something else. The payload
follows Oracle's instance examples: `source` is `ComputeApi`, `availabilityDomain` is the instance's, and
`additionalDetails` holds `imageId`, `shape` and `type`, plus `instanceActionType` for an action.
Oracle's example shows `start`; the other actions are lowercased the same way (inferred). On a move,
`.begin` carries the old compartment and `.end` the new one (inferred).

An attachment's events name the instance as the resource, as in Oracle's VNIC example; a volume
attachment has no `additionalDetails` and a VNIC attachment carries `subnetId`. Attaching a volume
to a running instance creates its container again, and `.end` follows once that has worked. The boot
volume, VNICs and attachments that a launch creates and a terminate removes have no events of their
own (inferred).

`moveimage` has no `resourceName` or `availabilityDomain`, as Oracle documents.

Oracle's reference lists no event for moving a VCN, a subnet or a DRG to another compartment or for
changing the rules of a network security group, so there is none. The defaults that CreateVcn makes and
DeleteVcn removes have no events of their own (inferred). `availabilityDomain` is `all` for a resource of
the whole region (inferred).

Oracle's table spells the identity types `identityControlPlane` and some of its examples
`identitycontrolplane`. floci-oci sends the table's spelling, and conditions are case-sensitive. A
membership event names the group and a credential event the user, with the OCID or id of the
membership or credential as `resourceId`. The `actor*` and host details in Oracle's examples come
from an identity domain and are left out. Compartments have no events in Oracle's reference.

A cluster's `createcluster.end` follows once its Kubernetes API answers. Every manifest a push uploads or
a pull downloads has its own event, so a multi-platform image has one for the index and one for each
platform, and a HEAD request has none (inferred). The types Oracle marks as legacy, such as
`deletedockerrepository`, are not sent next to the ones that replaced them.

Importing a key or a key version sends the same events as creating one (inferred). A key's
`additionalDetails` hold `vaultId`, and a key version's `keyId` and `keyversionId` too; the `lsn`, `state`
and `lastModifiedTimestamp` of Oracle's examples are left out. Oracle lists no events for updating a
vault or a key, or for secrets.

A database's `.end` event follows once its container answers, and an operation whose work request fails
or is canceled has none, except that a failed MySQL backup ends with `createbackup.end` and the `lifecycleState`
`FAILED`, as Oracle documents. Moving a MySQL backup has no event. Every PostgreSQL operation on a DB system other than create and delete sends
`updatedbsystem`, and a new MySQL version sends `upgradedbsystem` instead of `updatedbsystem` (inferred).
An Autonomous Database update that changes the name, access control list, open mode or auto scaling sends
their events next to its own (inferred), and its `additionalDetails` hold `cpuCoreCount`,
`lifecycleState`, `dataStorageSizeInTBs`, `timeCreated` and `autonomousDatabaseType`; the other details of
Oracle's examples are left out. A NoSQL index event names its table. Oracle lists no event for moving a
PostgreSQL DB system or backup, and copying a backup to another region sends none.

A volume backup, or a volume made from one, that ends `FAULTY` has no `.end` event (inferred).

The payload is the CloudEvents 0.1 envelope from Oracle's examples:

```json
{
  "cloudEventsVersion": "0.1",
  "eventID": "<uuid>",
  "eventType": "com.oraclecloud.objectstorage.createobject",
  "source": "objectstorage",
  "eventTypeVersion": "2.0",
  "eventTime": "2026-11-18T13:37:11Z",
  "contentType": "application/json",
  "extensions": { "compartmentId": "ocid1.compartment..." },
  "data": {
    "compartmentId": "ocid1.compartment...",
    "compartmentName": "apps",
    "resourceName": "uploads/a.txt",
    "resourceId": "",
    "availabilityDomain": "all",
    "additionalDetails": {
      "eTag": "...", "namespace": "floci-local", "archivalState": null,
      "bucketName": "uploads", "bucketId": "ocid1.bucket..."
    }
  }
}
```

## Delivery

| Action | Delivery |
|---|---|
| `FAAS` | The function is invoked with the envelope as its JSON body (a synthetic result in Functions mock mode) |
| `OSS` | The envelope is put on the stream as one message, base64-encoded in `value` |
| `ONS` | The envelope is published to the topic as a JSON message (see [Notifications](notifications.md)) |

Delivery runs in the background after the request that caused the event has returned. A
failed delivery is logged and never fails that request. Each delivery runs on its own, so
events close together can arrive in another order; `eventTime` has the real one. Events are not
stored: one that floci-oci was about to emit or deliver when it stopped is lost, so an instance action
that a restart completes can have its `.end` without its `.begin`. An action whose target service
(Functions, Streaming or Notifications) is disabled is skipped.

## Quickstart

```bash
E="--endpoint http://localhost:4599"
TENANCY=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000

oci os bucket create $E --compartment-id "$TENANCY" --name uploads --object-events-enabled true
oci events rule create $E --compartment-id "$TENANCY" --display-name on-upload --is-enabled true \
  --condition '{"eventType":"com.oraclecloud.objectstorage.createobject"}' \
  --actions '{"actions":[{"actionType":"OSS","isEnabled":true,"streamId":"<streamId>"}]}'
```

## Notes and limitations

The services in the table above emit events; the others, such as Load Balancer, DNS, Queue and
Streaming, do not. `getunsubscription`, for an opened unsubscribe link, is not emitted. Delivery has no
retries and no dead-letter handling.
