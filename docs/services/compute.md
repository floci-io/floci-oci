# Compute

OCI Compute instances, API version `20160918` (SDK package `core`, clients `ComputeClient` and,
for boot volume reads, `BlockstorageClient`; CLI `oci compute`). Each instance runs for real as a
Docker container you can SSH into, with its `user_data` run at first boot and the instance
metadata service on `169.254.169.254`. Real OCI serves the API on `iaas.{region}.{domain}`;
floci-oci serves it on port 4599 with the other services.

## Supported operations

| Area | Operations |
|---|---|
| Instances | `LaunchInstance`, `GetInstance`, `ListInstances`, `UpdateInstance`, `TerminateInstance` |
| Power | `InstanceAction` with `START`, `STOP`, `SOFTSTOP`, `RESET`, `SOFTRESET` |
| Attachments | `GetVnicAttachment`, `ListVnicAttachments`, `GetBootVolumeAttachment`, `ListBootVolumeAttachments` |
| Block Storage | `GetBootVolume` |
| Catalog | `GetImage`, `ListImages`, `ListShapes` |
| Work requests | `GetWorkRequest`, `ListWorkRequestErrors`, `ListWorkRequestLogs` on `/20160918/workRequests/{id}`, `/errors` and `/logs` (logs are always empty) |
| Metadata service | `GET /opc/v1/...` and `/opc/v2/...`: `instance/`, `instance/<field>`, `instance/metadata/<key>`, `instance/regionInfo/<key>`, `vnics/` |

Every instance gets one primary VNIC on the subnet in `createVnicDetails` (or the top-level
`subnetId`). Networking serves it on `GetVnic` and `UpdateVnic` (see
[Networking](networking.md#vnics)), which is what the Terraform provider reads back for
`private_ip`, `public_ip`, `hostname_label` and `create_vnic_details`.

## How an instance runs

- **One container per instance.** The image's family picks the Docker image:
  `oraclelinux:{version}` for Oracle Linux and `ubuntu:{version}` for Ubuntu (config
  `oracle-linux-image` and `ubuntu-image`). PID 1 is `tail -f /dev/null`; there is no systemd.
  The container is on the shared Docker network, with a memory limit of the shape config's
  `memoryInGBs` and a CPU limit of its `vcpus`, capped at the Docker host's CPUs.
- **The VNIC address is the container's address.** `privateIp` on the VNIC is the container's IP
  on its Docker network, recorded at each start. A `privateIp` given in `createVnicDetails` is kept
  as sent, and nothing on Docker answers on it. On macOS, the host cannot reach container IPs; use
  the SSH host port or a container on the same network.
- **SSH.** floci-oci installs `openssh-server` (and `sudo`, `iproute`, `socat`) with the image's
  package manager if the image lacks them, so the first boot needs network access to the package
  repositories. It creates the image's default user, `opc` on Oracle Linux and `ubuntu` on
  Ubuntu (Oracle's Platform Images page), with passwordless `sudo` and
  `metadata.ssh_authorized_keys` in its `~/.ssh/authorized_keys`, then starts `sshd`. Port 22 is
  published on a host port from `ssh-base-port`..`ssh-max-port` (`12200..12299`). The port is not
  part of the OCI `Instance` shape; floci-oci logs it when the instance starts:

  ```
  Compute instance ocid1.instance.oc1.iad... runs in container floci-oci-compute-...: SSH as opc on host port 12200
  ```

  `docker port <container> 22` shows it too. Then `ssh -p 12200 opc@localhost`.
- **User data.** `metadata.user_data` is base64, as `LaunchInstanceDetails` documents. A script
  that starts with `#!` runs once as root after the instance is `RUNNING`, its output appended to
  `/var/log/cloud-init-output.log`, for at most `user-data-timeout-seconds` (600). The limit is
  enforced inside the guest with `timeout`: the script and every process in its group get `TERM`,
  then `KILL` 5 seconds later (exit `124` or `137` in the log). `#cloud-config`
  and MIME multipart user data are not applied (logged as a warning): the images have no
  cloud-init.
- **The metadata service.** floci-oci serves `/opc/v1` and `/opc/v2` on its own port and tells
  callers apart by their source address, which must be the current address of a `RUNNING`
  instance's container. A stopped instance has no address there, since Docker hands it to the
  next container it starts, and an address two instances claim is answered with `404`. Inside each
  instance, `169.254.169.254` is added to the loopback interface with a `socat` relay to that
  endpoint, for which the container gets the `NET_ADMIN` capability and is never privileged
  (config `metadata-proxy`, on by default).
  `OCI_METADATA_BASE_URL` is set in the container too, as a fallback the OCI SDKs read. When
  floci-oci runs on the host of Docker Desktop, a container's requests reach it from the VM's
  address, not the container's, and the metadata service answers `404`; run floci-oci in a
  container on the same network.
- **Power actions.** `STOP` and `SOFTSTOP` stop the container (`STOPPING`, then `STOPPED`),
  `START` starts it again and restarts `sshd` and the relay (`STARTING`, then `RUNNING`), and
  `RESET` and `SOFTRESET` restart it. A container that is gone is created again on `START`; its
  `user_data` does not run again.
- **Launch failures.** An image pull or a container start that fails terminates the instance
  (`TERMINATED`, with the work request `FAILED` and its error on `ListWorkRequestErrors`). OCI has
  no `FAILED` instance state; the mapping is inferred.
- **Terminate.** The instance is `TERMINATING` until its container and SSH port are gone, then
  `TERMINATED`. Its VNIC is deleted, its attachments are `DETACHED` and its boot volume is
  `TERMINATED`, or stays `AVAILABLE` with `preserveBootVolume=true`. When Docker refuses to remove
  the container, the instance stays `TERMINATING` with the Docker error in `lifecycleDetails`,
  keeps its VNIC and SSH port, and the work request is `FAILED` with that error; sending
  `TerminateInstance` again retries. A container that is already gone terminates cleanly. A `TERMINATED` instance stays
  readable for `terminated-retention-seconds` (3600), as the Terraform provider's destroy waits for
  that state, and is then forgotten.
- **Restarts of floci-oci.** The SSH host port of every instance that is not `TERMINATED`,
  `STOPPED` ones included, is reserved before anything else, so a new launch cannot take it. A
  launch that was running terminates the instance; a `RUNNING` instance has its container started
  (or created) again, on its old SSH port; a terminate that was running finishes.
- **State reset.** `POST /_floci-oci/state/reset` removes every instance container, including one
  a power action still in flight starts after the reset.

With `FLOCI_OCI_SERVICES_COMPUTE_MOCK=true` nothing touches Docker: instances are `RUNNING` as
soon as they are launched, power actions and terminate take effect at once, and the VNIC gets the
next free address of its subnet.

## Wire notes

- `LaunchInstance` and `UpdateInstance` answer `200` with the `Instance`, its `etag` and
  `opc-work-request-id`; `InstanceAction` answers `200` with the `Instance` and its `etag`;
  `TerminateInstance` answers `204` with `opc-work-request-id`. The SDKs record no status codes;
  these are inferred.
- Every list is a bare JSON array with `opc-next-page` (unlike Container Instances' `{"items"}`).
  `ListBootVolumeAttachments` requires both `availabilityDomain` and `compartmentId`.
- `region` on an `Instance` is `iad` or `phx` for us-ashburn-1 and us-phoenix-1 and the full name
  otherwise, as the field's documentation says.
- `metadata` and `extendedMetadata` are echoed as sent, and so are `launchOptions`, `agentConfig`,
  `availabilityConfig`, `instanceOptions`, `platformConfig` and `preemptibleInstanceConfig`.
  `sourceDetails` is echoed with `sourceType: image`; with only the deprecated top-level `imageId`,
  it is built from it.
- The work request resource has `entityType: instance` (`CREATED`, `UPDATED` or `DELETED`).
  Launch's work request finishes when the instance is `RUNNING`; update's is `SUCCEEDED` at once.
- Platform images carry no `compartmentId`, which the Terraform provider expects of official
  images.
- An instance action that is not emulated (`SENDDIAGNOSTICINTERRUPT`, `DIAGNOSTICREBOOT`,
  `REBOOTMIGRATE`) is `501 MethodNotImplemented`; one outside the enum is `400 InvalidParameter`.

## Validation

- `availabilityDomain` must be one of the tenancy's, `faultDomain` one of `FAULT-DOMAIN-1` to `3`
  (`FAULT-DOMAIN-1` when left out).
- `shape` must be in the catalog below and `shapeConfig` within its range; a fixed shape takes no
  other size.
- The image must be one of the platform images (`400 RelatedResourceNotAuthorizedOrNotFound`).
  `sourceType: bootVolume` is `501 MethodNotImplemented`.
- The subnet and NSGs must exist in Networking (`400 RelatedResourceNotAuthorizedOrNotFound`), the
  NSGs in the subnet's VCN.
- `if-match` is checked on update, instance actions and terminate (`412 NoEtagMatch`).
- An action on a `TERMINATING` or `TERMINATED` instance, `START` of one that is not `STOPPED`,
  `STOP` of one that is not `RUNNING` and `RESET` of one that is not `RUNNING` are
  `409 IncorrectState`. `START` of a running instance and `STOP` of a stopped one change nothing
  (inferred).
- A subnet, VCN or NSG an instance still uses cannot be deleted (`409 Conflict`), nor a
  compartment that holds an instance or a preserved boot volume.

## Images and shapes

Images (`ListImages` filters on `operatingSystem`, `operatingSystemVersion`, `displayName` and
`shape`; each image runs on every shape):

| Display name | `operatingSystem` | `operatingSystemVersion` | Docker image | User |
|---|---|---|---|---|
| `Oracle-Linux-9.5-2025.01.31-0` | `Oracle Linux` | `9` | `oraclelinux:9` | `opc` |
| `Oracle-Linux-8.10-2025.01.31-0` | `Oracle Linux` | `8` | `oraclelinux:8` | `opc` |
| `Canonical-Ubuntu-24.04-2025.01.31-0` | `Canonical Ubuntu` | `24.04` | `ubuntu:24.04` | `ubuntu` |
| `Canonical-Ubuntu-22.04-2025.01.31-0` | `Canonical Ubuntu` | `22.04` | `ubuntu:22.04` | `ubuntu` |

Image OCIDs are derived from the region and the name, so they are the same on every run.

Shapes (the series come from the Compute service limits; the processor descriptions and the
bounds are inferred):

| Shape | Flexible | OCPUs | Memory |
|---|---|---|---|
| `VM.Standard.E4.Flex` | yes | 1 to 64 | 1 GB to 64 GB per OCPU, at most 1024 GB; 16 GB per OCPU by default |
| `VM.Standard.E5.Flex` | yes | 1 to 94 | at most 1049 GB; 12 GB per OCPU by default |
| `VM.Standard.A1.Flex` | yes | 1 to 80 | at most 512 GB; 6 GB per OCPU by default |
| `VM.Standard3.Flex` | yes | 1 to 32 | at most 512 GB; 16 GB per OCPU by default |
| `VM.Standard.E2.1.Micro` | no | 1 | 1 GB |
| `VM.Standard2.1` | no | 1 | 15 GB |

A flexible shape launched without `shapeConfig` gets 1 OCPU (inferred). A boot volume is 47 GB
unless `sourceDetails.bootVolumeSizeInGBs` says otherwise (inferred); nothing backs it, since the
container's filesystem plays its part.

## Quickstart

```bash
export OCI_CLI_ENDPOINT=http://localhost:4599
IMAGE=$(oci compute image list -c "$COMPARTMENT" --operating-system "Oracle Linux" \
  --operating-system-version 9 --query 'data[0].id' --raw-output)
oci compute instance launch -c "$COMPARTMENT" --availability-domain "$AD" \
  --shape VM.Standard.E4.Flex --shape-config '{"ocpus": 1, "memoryInGBs": 4}' \
  --image-id "$IMAGE" --subnet-id "$SUBNET" \
  --ssh-authorized-keys-file ~/.ssh/id_ed25519.pub \
  --user-data-file ./init.sh --wait-for-state RUNNING
```

## Notes and limitations

- Shape changes on `UpdateInstance` are recorded and returned; the running container keeps the
  limits it was started with.
- The Terraform provider waits on an update's work request through its shared work request
  client, which has no host override: an update that changes `shape`, `shape_config` or
  `fault_domain` reaches real OCI. Display name, tags and metadata changes do not wait.
- Not emulated: block volumes and their attachments, boot volume CRUD and launches from a boot
  volume, instance configurations and pools, console connections and history, instance
  principals (`/opc/v2/identity/*` is `404`), secondary VNICs, custom images, `ChangeInstanceCompartment`,
  `#cloud-config` user data, IPv6.
