# Networking (VCN)

OCI Core Virtual Network, API version `20160918`. Real OCI serves it on the
`iaas.<region>` host under the same version prefix as Identity; floci-oci serves both on
port 4599. Resources are kept as state only: no Docker network is created for a VCN.

## Supported operations

| Area | Operations |
|---|---|
| VCNs | CreateVcn, GetVcn, ListVcns, UpdateVcn, DeleteVcn, ChangeVcnCompartment, GetVcnDnsResolverAssociation |
| Subnets | CreateSubnet, GetSubnet, ListSubnets, UpdateSubnet, DeleteSubnet, ChangeSubnetCompartment |
| Gateways | Internet, NAT and service gateways: Create, Get, List, Update, Delete, ChangeCompartment; AttachServiceId, DetachServiceId |
| Services | ListServices, GetService |
| Route tables | Create, Get, List, Update, Delete, ChangeCompartment |
| DRGs | CreateDrg, GetDrg, ListDrgs, UpdateDrg, DeleteDrg, ChangeDrgCompartment, GetDrgRedundancyStatus |
| DRG attachments | CreateDrgAttachment, GetDrgAttachment, ListDrgAttachments, UpdateDrgAttachment, DeleteDrgAttachment (VCN attachments only) |
| Security lists | Create, Get, List, Update, Delete, ChangeCompartment |
| Network security groups | Create, Get, List, Update, Delete, ChangeCompartment; AddNetworkSecurityGroupSecurityRules, UpdateNetworkSecurityGroupSecurityRules, RemoveNetworkSecurityGroupSecurityRules, ListNetworkSecurityGroupSecurityRules, ListNetworkSecurityGroupVnics |
| VNICs | GetVnic, UpdateVnic (VNICs are created by the services that attach them: Container Instances, and Compute, whose VNIC attachments are on [Compute](compute.md)) |
| DHCP options | Create, Get, List, Update, Delete, ChangeCompartment |
| Private IPs | CreatePrivateIp, GetPrivateIp, ListPrivateIps, UpdatePrivateIp, DeletePrivateIp, PrivateIpVnicDetach |
| IPv6 | ListIpv6s (always empty), GetIpv6 (always `404`) |

## Wire notes

- Create, get and update return the resource with an `etag` header (CreateServiceGateway
  returns none); delete returns `204`. Lists are **bare JSON arrays** paginated with
  `opc-next-page`. `sortBy=TIMECREATED` sorts newest first, `DISPLAYNAME` A to Z.
- Every resource is `AVAILABLE` (a DRG attachment `ATTACHED`) as soon as it is created. A deleted resource reads as
  `404 NotAuthorizedOrNotFound`, which Terraform accepts as gone.
- **CreateVcn makes three defaults** and returns their OCIDs as
  `defaultRouteTableId`, `defaultSecurityListId` and `defaultDhcpOptionsId`:
  `Default Route Table for <name>` (no rules), `Default Security List for <name>`
  (ingress TCP 22 and ICMP 3/4 from anywhere, ICMP 3 from the VCN, all egress) and
  `Default DHCP Options for <name>` (`VcnLocalPlusInternet`, plus a
  `<dnsLabel>.oraclevcn.com` search domain when the VCN has a DNS label). Defaults cannot be
  deleted on their own; they go with the VCN.
- A subnet without `routeTableId`, `securityListIds` or `dhcpOptionsId` uses the VCN's
  defaults. `virtualRouterIp` is the first host address of the subnet.
- Route rules come back with both `cidrBlock` and `destination`, `destinationType`
  (`CIDR_BLOCK` by default) and `routeType: STATIC`, as Terraform expects.
- ListServices returns `All <CODE> Services In Oracle Services Network` and
  `OCI <CODE> Object Storage` for the region; their OCIDs are stable across restarts.
- VCN, subnet and DRG compartment moves return `202` with `opc-work-request-id`, polled at
  `/20160918/workRequests/{id}` (the path the Core work-request client uses). The other
  compartment moves return `200`.

## Dynamic routing gateways

A DRG joins VCNs to each other. floci-oci keeps DRGs and their VCN attachments as state: no traffic is
routed between VCNs. The statuses and error codes below were recorded from real OCI except where they are
marked inferred.

- A new DRG has two default DRG route tables, one for VCN attachments (`defaultDrgRouteTables.vcn`)
  and one shared by the other three types, and a `defaultExportDrgRouteDistributionId`. Only their
  OCIDs are served: the operations on DRG route tables, their rules and route distributions are not
  implemented. `UpdateDrg` can point a default at the DRG's other table.
- `GetDrgRedundancyStatus` is always `NOT_AVAILABLE`, OCI's answer for a DRG without IPSec tunnels or
  virtual circuits.
- `CreateDrgAttachment` names the VCN in `networkDetails` or in the deprecated `vcnId`, not in both.
  `vcnRouteType` is `SUBNET_CIDRS` and `drgRouteTableId` the DRG's `vcn` default unless given. Both the
  current and the deprecated members come back. The attachment is in the VCN's compartment
  and moves with the VCN (inferred).
- A VCN has one attachment, a DRG many. VCNs with overlapping CIDR blocks can share a DRG.
- The VCN route table of an attachment can be replaced, not removed: `routeTableId: null` changes nothing.
- A route rule can target any existing DRG, attached to the VCN or not. A rule holds neither the
  attachment nor the DRG: both can be deleted, and the rule stays (that it outlives the DRG is inferred).
- `ListDrgAttachments` returns VCN attachments; `attachmentType=ALL` returns the same, and any other
  type an empty list.

| Request | Result |
|---|---|
| Create, list or move DRGs without a compartment | `404 NotAuthorizedOrNotFound` |
| `if-match` with another etag, on a DRG or an attachment (on a compartment move: inferred) | `400 InvalidParameter` |
| Move a DRG to the compartment it is in | `409 IncorrectState` |
| Delete a DRG or a VCN that is attached, or attach a VCN twice | `409 IncorrectState` |
| Attach without `drgId`, without a network, or with both `vcnId` and `networkDetails` | `400 InvalidParameter` |
| Attach an unknown DRG or VCN | `404 NotAuthorizedOrNotFound` |
| `networkDetails` without `type` or with an unknown one, or an unknown `vcnRouteType` | `400 InvalidParameter` |
| A DRG route table of another DRG, or a VCN route table of another VCN | `400 InvalidParameter` |
| A VCN route table with a rule to anything but a local peering gateway, service gateway or private IP, or such a rule added while an attachment uses the table | `400 InvalidParameter` |
| Route rule to a DRG that does not exist | `400 InvalidParameter` |
| Attach an IPSec tunnel, virtual circuit or remote peering connection | `400 InvalidParameter` (OCI creates these with their network; the message is floci-oci's own) |
| Loopback attachments, `drgNatPolicyId`, `exportDrgRouteDistributionId`, `doesPreserveOriginalRoutesWithNat: true` | `501 MethodNotImplemented` |

Real OCI takes 10 to 20 seconds over a create or delete, through `PROVISIONING`, `ATTACHING`,
`TERMINATING` and `DETACHING`; floci-oci finishes at once. OCI also sends an `opc-work-request-id`
on those four calls, which the SDKs do not declare and floci-oci leaves out.

## DNS resolver association

Every VCN gets a VCN-dedicated DNS resolver with a protected default view, created by the
[DNS](dns.md) service when the VCN is created and removed when it is deleted.
`GET /20160918/vcns/{vcnId}/dnsResolverAssociation` answers `vcnId`, `dnsResolverId` and
`lifecycleState: AVAILABLE`, with the VCN's `etag`. A VCN created while DNS was disabled gets its
resolver the first time the association is read; with DNS disabled the association has no
`dnsResolverId`.

## Validation

| Request | Result |
|---|---|
| VCN CIDR outside `/16` to `/30`, or overlapping CIDR blocks | `400 InvalidParameter` |
| Subnet CIDR outside the VCN, or overlapping another subnet | `400 InvalidParameter` |
| `dnsLabel` not a letter followed by letters and digits (15 max), or reused in the VCN | `400 InvalidParameter` |
| Route rule with different `cidrBlock` and `destination` | `400 InvalidParameter` |
| Unknown `vcnId`, route table, security list, DHCP options, gateway or service in a body | `400 RelatedResourceNotAuthorizedOrNotFound` |
| Delete a VCN that still has subnets, gateways or non-default resources | `409 Conflict` |
| Delete a route table, security list or DHCP options a subnet uses, or a gateway a route rule targets | `409 Conflict` |
| Delete a VCN, subnet or network security group another service's resource still uses (an OKE cluster or node pool, a function application, a PostgreSQL, MySQL or Base Database DB system, an Autonomous Database, a container instance's VNIC, a Compute instance) | `409 Conflict` |

A resource that another service holds a reference to stays until that resource is deleted: the
`409 Conflict` names each one (`application ocid1.fnapp...`). A deleted resource no longer
counts, but one that is still `DELETING` does, as in OCI, where the Terraform provider retries a
subnet delete on `Conflict` while its dependants are torn down. The status and code follow OCI;
the message wording is floci-oci's own (inferred, no source shows OCI's text).
A resource that is still being created or updated with the VCN, subnet or NSG counts too, from
the moment its references are checked until it is saved (an OKE cluster starts its k3s sidecar
in between), so a delete in that window is refused rather than leaving it pointing at a deleted
network.

## Quickstart

```bash
E="--endpoint http://localhost:4599"
TENANCY=ocid1.tenancy.oc1..flocilocaltenancy0000000000000000000000000000000000000000

VCN=$(oci network vcn create $E --compartment-id "$TENANCY" --cidr-blocks '["10.0.0.0/16"]' \
  --dns-label main --query data.id --raw-output)
oci network subnet create $E --compartment-id "$TENANCY" --vcn-id "$VCN" \
  --cidr-block 10.0.1.0/24 --dns-label app
oci network internet-gateway create $E --compartment-id "$TENANCY" --vcn-id "$VCN" --is-enabled true
```

With Terraform, add `oci_core.VirtualNetworkClient` to `client_host_overrides` in the
provider block.

## VNICs

A VNIC is created by the service that places something on a subnet, today
[Container Instances](container-instances.md) and [Compute](compute.md), and deleted with it;
there is no CreateVnic.
`GetVnic` returns the `Vnic` shape of oci-go-sdk/core/vnic.go: `subnetId`, `availabilityDomain`,
`privateIp`, `hostnameLabel`, `nsgIds`, `skipSourceDestCheck`, `isPrimary` (`false` only for a
Compute instance's secondary VNICs, from `AttachVnic`), a synthetic
`macAddress`, and `publicIp` only when one was asked for. The private IP is the one requested, the
address the workload really got (a container instance or a Compute instance in real mode), or else the next free one in
the subnet, skipping the first two and the last address, which OCI keeps for the network, the
virtual router and the broadcast. A requested address outside the subnet, or one of those three
reserved addresses, is `400 InvalidParameter`, one already in use `409 Conflict`. Oracle's VCN
overview documents the reservation; the error code for requesting a reserved address is inferred.
A workload address changes with the workload (a restarted pod can get another); a requested or
allocated one never does. A public IP, when asked for, comes from
`203.0.113.0/24` (documentation addresses, RFC 5737): nothing floci-oci hands out is publicly
routable. `UpdateVnic` changes the display name, hostname label, NSGs, `skipSourceDestCheck` and
tags, and checks `if-match`. On attach and on update every NSG must be in the subnet's VCN, or the
request is `400 InvalidParameter` (`nsgIds <id> belongs to another VCN`, the rule subnets already
apply to route tables and security lists; inferred, as no source states the error). `ListNetworkSecurityGroupVnics` lists the VNICs in a group, each with the `resourceId` of the container instance it is attached to. VNIC OCIDs are regional. A subnet
with VNICs cannot be deleted (`409 Conflict`).

## Private IPs

Every VNIC with an address has a primary private IP. It is a view of the VNIC, as private_ip.go
describes it ("Only ListPrivateIps and GetPrivateIp work with primary private IPs"): its OCID is the
VNIC's under the `privateip` type, and its `ipAddress`, `hostnameLabel`, `displayName`, tags and
`etag` are the VNIC's. A VNIC whose address its workload has not reported yet has none.

`CreatePrivateIp` adds a secondary private IP to `vnicId`, with the requested `ipAddress` or the
next free address of the VNIC's subnet, checked as a VNIC's address is (outside the subnet or
reserved: `400 InvalidParameter`; in use by a VNIC or another private IP: `409 Conflict`), in the
VNIC's compartment. A VNIC holds at most 64 secondary private IPs, the documented limit of one primary
and 64 secondary private IPv4 addresses per VNIC (`400 LimitExceeded`, inferred). An address written
with leading zeros (`10.0.0.010`) is stored as `10.0.0.10`, so it conflicts with that spelling. It is `lifetime: EPHEMERAL` unless the request asks for
`RESERVED` (any other value is `400 InvalidParameter`).

A reserved private IP (`lifetime: RESERVED`) can also be created with only `subnetId`: it holds the
address on that subnet with no VNIC (`ipState: AVAILABLE`, no `vnicId`), in the subnet's
compartment, because CreatePrivateIpDetails has no `compartmentId`. A reserved IP with neither
`subnetId` nor `vnicId` is `400 MissingParameter`. `UpdatePrivateIp` with a `vnicId` assigns it
(`ipState: ASSIGNED`), and `PrivateIpVnicDetach` (`POST /privateIps/{id}/actions/detach`) takes it
off its VNIC again and returns it, with an `etag`. Detaching an ephemeral private IP is
`400 InvalidParameter`, and detaching one that is already AVAILABLE returns it unchanged (both
inferred). OCI has no operation to move a private IP to another compartment, so a reserved IP follows
whatever holds it: the VNIC's compartment while assigned, and the subnet's when it is unassigned,
detached or left behind by a deleted VNIC, or when its subnet moves (inferred). A compartment it left
can then be deleted. This is the flow terraform-provider-oci's `oci_core_private_ip` runs for
`lifetime = "RESERVED"`.

- `ListPrivateIps` needs `subnetId`, `vnicId` or `vlanId` (`400 MissingParameter`, inferred) and
  filters on `ipAddress`, `ipState` and `lifetime`; each VNIC's primary private IP comes first, and
  a subnet's unassigned reserved private IPs come last. It
  is a bare array with `opc-next-page`. No VLAN is emulated, so a `vlanId` lists nothing.
- `UpdatePrivateIp` changes a secondary private IP's display name, hostname label, tags and
  `lifetime` (an unassigned one can only be `RESERVED`: `400 InvalidParameter`, inferred), and
  `vnicId` moves or assigns it to a VNIC on the same subnet (`400 InvalidParameter` otherwise, inferred)
  that holds fewer than 64 secondary private IPs (`400 LimitExceeded`, inferred).
  A primary private IP is changed with `UpdateVnic` (`400 InvalidParameter`, inferred).
- `DeletePrivateIp` answers `204`, for a reserved private IP whether or not a VNIC holds it; a
  primary private IP goes only with its VNIC (`409 Conflict`, inferred). Deleting a VNIC deletes its
  ephemeral secondary private IPs and leaves its reserved ones AVAILABLE on the subnet. A subnet that
  still holds reserved private IPs cannot be deleted (`409 Conflict`, inferred).
- `routeTableId`, `cidrPrefixLength`, `vlanId` and `ipv4SubnetCidrAtCreation` are
  `501 MethodNotImplemented`.
- Nothing on Docker answers on a secondary private IP.

No subnet has an IPv6 prefix (`ipv6CidrBlocks` is always empty), so no VNIC has an IPv6 address:
`ListIpv6s` is an empty bare array, which the Terraform provider reads on every VNIC attachment
refresh, and `GetIpv6` is `404 NotAuthorizedOrNotFound`.

## Notes and limitations

VCN and subnet CIDR changes (add, modify and remove CIDR, IPv6), VLANs, DRG route tables, route
distributions and NAT policies, `GetAllDrgAttachments`, `UpgradeDrg`, `GetUpgradeStatus`, local
peering gateways, public IP objects (so a reserved private IP cannot be the target of a public IP)
and the IPv6 address operations other than `ListIpv6s` and `GetIpv6` are not implemented.

OKE (clusters and node pools), Functions and Database with PostgreSQL check every VCN, subnet and
network security group OCID they receive against this service: one that does not exist in the
caller's tenancy and region is rejected with `400 RelatedResourceNotAuthorizedOrNotFound`. With Networking disabled
(`FLOCI_OCI_SERVICES_NETWORKING_ENABLED=false`) they accept any OCID.
