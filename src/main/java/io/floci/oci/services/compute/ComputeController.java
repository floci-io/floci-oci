package io.floci.oci.services.compute;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.services.compute.model.StoredBlockVolumeReplica;
import io.floci.oci.services.compute.model.StoredBootVolume;
import io.floci.oci.services.compute.model.StoredBootVolumeAttachment;
import io.floci.oci.services.compute.model.StoredImage;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.compute.model.StoredVnicAttachment;
import io.floci.oci.services.compute.model.StoredVolume;
import io.floci.oci.services.compute.model.StoredVolumeAttachment;
import io.floci.oci.services.identity.CompartmentValidator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Core Services Compute and the boot volume reads of Block Storage, {@code /20160918}
 * (oci-go-sdk/core core_compute_client.go and core_blockstorage_client.go, BasePath
 * {@code 20160918}). LaunchInstance and UpdateInstance answer 200 with the Instance, its
 * {@code etag} and an {@code opc-work-request-id}; InstanceAction answers 200 with the Instance
 * and its {@code etag}; TerminateInstance answers 204 with only the work request (the status codes
 * are not pinned by the SDKs and are inferred). Every list is a bare JSON array with
 * {@code opc-next-page}.
 */
@Path("/20160918")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ComputeController {

    private static final String WORK_REQUEST_ID = "opc-work-request-id";

    private final ComputeService service;
    private final VolumeBackupPolicyService backupPolicies;
    private final VolumeBackupService backups;
    private final CompartmentValidator compartments;
    private final OciContext ociContext;

    @Inject
    public ComputeController(ComputeService service, VolumeBackupPolicyService backupPolicies,
                             VolumeBackupService backups,
                             CompartmentValidator compartments, OciContext ociContext) {
        this.service = service;
        this.backupPolicies = backupPolicies;
        this.backups = backups;
        this.compartments = compartments;
        this.ociContext = ociContext;
    }

    // ── Instances ──────────────────────────────────────────────────────────────

    @POST
    @Path("/instances")
    public Response launch(Map<String, Object> body) {
        try (CompartmentValidator.Use ignored = useAllInBody(LaunchVolumes.compartmentIds(body))) {
            ComputeService.Changed launched = service.launch(body);
            return Response.ok(instanceWire(launched.instance()))
                    .header("etag", launched.instance().getEtag())
                    .header(WORK_REQUEST_ID, launched.workRequestId())
                    .build();
        }
    }

    private CompartmentValidator.Use useAllInBody(List<String> compartmentIds) {
        List<CompartmentValidator.Use> held = new ArrayList<>(compartmentIds.size());
        try {
            for (String compartmentId : compartmentIds) {
                held.add(compartments.useInBody(compartmentId));
            }
        } catch (RuntimeException e) {
            for (int i = held.size() - 1; i >= 0; i--) {
                try {
                    held.get(i).close();
                } catch (RuntimeException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
            }
            throw e;
        }
        return () -> {
            for (int i = held.size() - 1; i >= 0; i--) {
                held.get(i).close();
            }
        };
    }

    @GET
    @Path("/instances/{instanceId}")
    public Response get(@PathParam("instanceId") String instanceId) {
        StoredInstance instance = service.get(instanceId);
        return Response.ok(instanceWire(instance)).header("etag", instance.getEtag()).build();
    }

    @GET
    @Path("/instances")
    public Response list(@QueryParam("compartmentId") String compartmentId,
                         @QueryParam("availabilityDomain") String availabilityDomain,
                         @QueryParam("displayName") String displayName,
                         @QueryParam("lifecycleState") String lifecycleState,
                         @QueryParam("sortBy") String sortBy,
                         @QueryParam("sortOrder") String sortOrder,
                         @QueryParam("limit") Integer limit,
                         @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        return paged(service.list(compartmentId, availabilityDomain, displayName, lifecycleState, sortBy, sortOrder)
                .stream().map(this::instanceWire).toList(), limit, page);
    }

    @PUT
    @Path("/instances/{instanceId}")
    public Response update(@PathParam("instanceId") String instanceId, @HeaderParam("if-match") String ifMatch,
                           Map<String, Object> body) {
        ComputeService.Changed updated = service.update(instanceId, body, ifMatch);
        return Response.ok(instanceWire(updated.instance()))
                .header("etag", updated.instance().getEtag())
                .header(WORK_REQUEST_ID, updated.workRequestId())
                .build();
    }

    @POST
    @Path("/instances/{instanceId}")
    @Consumes(MediaType.WILDCARD)
    public Response action(@PathParam("instanceId") String instanceId, @QueryParam("action") String action,
                           @HeaderParam("if-match") String ifMatch) {
        StoredInstance instance = service.action(instanceId, action, ifMatch);
        return Response.ok(instanceWire(instance)).header("etag", instance.getEtag()).build();
    }

    @DELETE
    @Path("/instances/{instanceId}")
    public Response terminate(@PathParam("instanceId") String instanceId, @HeaderParam("if-match") String ifMatch,
                              @QueryParam("preserveBootVolume") Boolean preserveBootVolume,
                              @QueryParam("preserveDataVolumesCreatedAtLaunch") Boolean preserveDataVolumesCreatedAtLaunch) {
        return Response.noContent()
                .header(WORK_REQUEST_ID, service.terminate(instanceId, ifMatch, preserveBootVolume,
                        preserveDataVolumesCreatedAtLaunch))
                .build();
    }

    /**
     * ChangeInstanceCompartment: 202 with the instance's new {@code etag} and the work request
     * (change_instance_compartment_request_response.go; the status code is inferred, as for the VCN
     * and subnet moves of Networking).
     */
    @POST
    @Path("/instances/{instanceId}/actions/changeCompartment")
    public Response changeCompartment(@PathParam("instanceId") String instanceId,
                                      @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        String compartmentId = ComputeRequests.string(body, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            ComputeService.Changed moved = service.changeCompartment(instanceId, compartmentId, ifMatch);
            return Response.accepted()
                    .header("etag", moved.instance().getEtag())
                    .header(WORK_REQUEST_ID, moved.workRequestId())
                    .build();
        }
    }

    // ── Attachments and boot volumes ───────────────────────────────────────────

    /** AttachVnic: 200 with the VnicAttachment and its {@code etag} (attach_vnic_request_response.go). */
    @POST
    @Path("/vnicAttachments")
    public Response attachVnic(Map<String, Object> body) {
        StoredVnicAttachment attachment = service.attachVnic(body);
        return Response.ok(vnicAttachmentWire(attachment)).header("etag", ComputeService.etagOf(attachment)).build();
    }

    /** DetachVnic: 204 (the SDKs declare no body; the status code is inferred). */
    @DELETE
    @Path("/vnicAttachments/{vnicAttachmentId}")
    public Response detachVnic(@PathParam("vnicAttachmentId") String id, @HeaderParam("if-match") String ifMatch) {
        service.detachVnic(id, ifMatch);
        return Response.noContent().build();
    }

    @GET
    @Path("/vnicAttachments/{vnicAttachmentId}")
    public Response getVnicAttachment(@PathParam("vnicAttachmentId") String id) {
        return Response.ok(vnicAttachmentWire(service.getVnicAttachment(id))).build();
    }

    @GET
    @Path("/vnicAttachments")
    public Response listVnicAttachments(@QueryParam("compartmentId") String compartmentId,
                                        @QueryParam("availabilityDomain") String availabilityDomain,
                                        @QueryParam("instanceId") String instanceId,
                                        @QueryParam("vnicId") String vnicId,
                                        @QueryParam("limit") Integer limit,
                                        @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        return paged(service.listVnicAttachments(compartmentId, availabilityDomain, instanceId, vnicId).stream()
                .map(ComputeController::vnicAttachmentWire).toList(), limit, page);
    }

    @GET
    @Path("/bootVolumeAttachments/{bootVolumeAttachmentId}")
    public Response getBootVolumeAttachment(@PathParam("bootVolumeAttachmentId") String id) {
        return Response.ok(bootVolumeAttachmentWire(service.getBootVolumeAttachment(id))).build();
    }

    @GET
    @Path("/bootVolumeAttachments")
    public Response listBootVolumeAttachments(@QueryParam("availabilityDomain") String availabilityDomain,
                                              @QueryParam("compartmentId") String compartmentId,
                                              @QueryParam("instanceId") String instanceId,
                                              @QueryParam("bootVolumeId") String bootVolumeId,
                                              @QueryParam("limit") Integer limit,
                                              @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        return paged(service.listBootVolumeAttachments(availabilityDomain, compartmentId, instanceId, bootVolumeId)
                .stream().map(ComputeController::bootVolumeAttachmentWire).toList(), limit, page);
    }

    @GET
    @Path("/bootVolumes/{bootVolumeId}")
    public Response getBootVolume(@PathParam("bootVolumeId") String id) {
        StoredBootVolume volume = service.getBootVolume(id);
        return Response.ok(bootVolumeWire(volume)).header("etag", ComputeService.etagOf(volume)).build();
    }

    @GET
    @Path("/bootVolumes")
    public Response listBootVolumes(@QueryParam("availabilityDomain") String availabilityDomain,
                                    @QueryParam("compartmentId") String compartmentId,
                                    @QueryParam("limit") Integer limit,
                                    @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        return paged(service.listBootVolumes(availabilityDomain, compartmentId).stream()
                .map(ComputeController::bootVolumeWire).toList(), limit, page);
    }

    @PUT
    @Path("/bootVolumes/{bootVolumeId}")
    public Response updateBootVolume(@PathParam("bootVolumeId") String id, @HeaderParam("if-match") String ifMatch,
                                     Map<String, Object> body) {
        StoredBootVolume volume = service.updateBootVolume(id, body, ifMatch);
        return Response.ok(bootVolumeWire(volume)).header("etag", ComputeService.etagOf(volume)).build();
    }

    @DELETE
    @Path("/bootVolumes/{bootVolumeId}")
    public Response deleteBootVolume(@PathParam("bootVolumeId") String id, @HeaderParam("if-match") String ifMatch) {
        service.deleteBootVolume(id, ifMatch);
        backupPolicies.forgetTerminated();
        return Response.noContent().build();
    }

    // ── Block volumes ──────────────────────────────────────────────────────────

    /**
     * A volume made from a source is still hydrating when OCI answers its create. It is hydrated as soon as it is
     * AVAILABLE here, so only this answer and the PROVISIONING ones say so.
     */
    @POST
    @Path("/volumes")
    public Response createVolume(Map<String, Object> body) {
        String compartmentId = ComputeRequests.string(body, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            String backupPolicyId = ComputeRequests.string(body, "backupPolicyId");
            if (backupPolicyId != null) {
                backupPolicies.getPolicy(backupPolicyId);
            }
            StoredVolume volume = backups.createVolume(body);
            if (backupPolicyId != null) {
                try {
                    backupPolicies.assign(Map.of("assetId", volume.getId(), "policyId", backupPolicyId));
                } catch (RuntimeException e) {
                    throw service.undoingCreate(volume, e);
                }
            }
            return Response.ok(volumeWire(volume, service.replicasOf(volume.getId()),
                            volume.getSourceDetails() == null))
                    .header("etag", volume.getEtag()).build();
        }
    }

    @GET
    @Path("/volumes/{volumeId}")
    public Response getVolume(@PathParam("volumeId") String id) {
        StoredVolume volume = service.getVolume(id);
        return Response.ok(volumeWire(volume, service.replicasOf(id))).header("etag", volume.getEtag()).build();
    }

    @GET
    @Path("/volumes")
    public Response listVolumes(@QueryParam("compartmentId") String compartmentId,
                                @QueryParam("availabilityDomain") String availabilityDomain,
                                @QueryParam("displayName") String displayName,
                                @QueryParam("lifecycleState") String lifecycleState,
                                @QueryParam("sortBy") String sortBy,
                                @QueryParam("sortOrder") String sortOrder,
                                @QueryParam("limit") Integer limit,
                                @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        Map<String, List<StoredBlockVolumeReplica>> replicas = service.replicasByVolume();
        return paged(service.listVolumes(compartmentId, availabilityDomain, displayName, lifecycleState, sortBy,
                sortOrder).stream().map(v -> volumeWire(v, replicas.getOrDefault(v.getId(), List.of()))).toList(),
                limit, page);
    }

    @PUT
    @Path("/volumes/{volumeId}")
    public Response updateVolume(@PathParam("volumeId") String id, @HeaderParam("if-match") String ifMatch,
                                 Map<String, Object> body) {
        ComputeService.VolumeAnswer answer = service.updateVolume(id, body, ifMatch);
        return Response.ok(volumeWire(answer.volume(), answer.replicas()))
                .header("etag", answer.volume().getEtag()).build();
    }

    @DELETE
    @Path("/volumes/{volumeId}")
    public Response deleteVolume(@PathParam("volumeId") String id, @HeaderParam("if-match") String ifMatch) {
        service.deleteVolume(id, ifMatch);
        backupPolicies.forgetTerminated();
        return Response.noContent().build();
    }

    // ── Block volume replicas ──────────────────────────────────────────────────

    /** GetBlockVolumeReplica, with its {@code etag} header (get_block_volume_replica_request_response.go). */
    @GET
    @Path("/blockVolumeReplicas/{blockVolumeReplicaId}")
    public Response getBlockVolumeReplica(@PathParam("blockVolumeReplicaId") String id) {
        StoredBlockVolumeReplica replica = service.getBlockVolumeReplica(id);
        return Response.ok(blockVolumeReplicaWire(replica)).header("etag", ComputeService.etagOf(replica)).build();
    }

    /** ListBlockVolumeReplicas: a bare array (list_block_volume_replicas_request_response.go). */
    @GET
    @Path("/blockVolumeReplicas")
    public Response listBlockVolumeReplicas(@QueryParam("compartmentId") String compartmentId,
                                            @QueryParam("availabilityDomain") String availabilityDomain,
                                            @QueryParam("volumeGroupReplicaId") String volumeGroupReplicaId,
                                            @QueryParam("displayName") String displayName,
                                            @QueryParam("lifecycleState") String lifecycleState,
                                            @QueryParam("sortBy") String sortBy,
                                            @QueryParam("sortOrder") String sortOrder,
                                            @QueryParam("limit") Integer limit,
                                            @QueryParam("page") String page) {
        ComputeService.requireReplicaListCompartment(compartmentId, availabilityDomain, volumeGroupReplicaId);
        compartments.requireInQuery(compartmentId);
        return paged(service.listBlockVolumeReplicas(compartmentId, availabilityDomain, volumeGroupReplicaId,
                displayName, lifecycleState, sortBy, sortOrder).stream()
                .map(ComputeController::blockVolumeReplicaWire).toList(), limit, page);
    }

    // ── Volume attachments ─────────────────────────────────────────────────────

    @POST
    @Path("/volumeAttachments")
    public Response attachVolume(Map<String, Object> body) {
        ComputeService.AttachmentChange attached = service.attachVolume(body);
        return Response.ok(volumeAttachmentWire(attached.attachment()))
                .header("etag", ComputeService.etagOf(attached.attachment()))
                .header(WORK_REQUEST_ID, attached.workRequestId())
                .build();
    }

    @GET
    @Path("/volumeAttachments/{volumeAttachmentId}")
    public Response getVolumeAttachment(@PathParam("volumeAttachmentId") String id) {
        StoredVolumeAttachment attachment = service.getVolumeAttachment(id);
        return Response.ok(volumeAttachmentWire(attachment)).header("etag", ComputeService.etagOf(attachment)).build();
    }

    @GET
    @Path("/volumeAttachments")
    public Response listVolumeAttachments(@QueryParam("compartmentId") String compartmentId,
                                          @QueryParam("availabilityDomain") String availabilityDomain,
                                          @QueryParam("instanceId") String instanceId,
                                          @QueryParam("volumeId") String volumeId,
                                          @QueryParam("limit") Integer limit,
                                          @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        return paged(service.listVolumeAttachments(compartmentId, availabilityDomain, instanceId, volumeId).stream()
                .map(ComputeController::volumeAttachmentWire).toList(), limit, page);
    }

    @DELETE
    @Path("/volumeAttachments/{volumeAttachmentId}")
    public Response detachVolume(@PathParam("volumeAttachmentId") String id, @HeaderParam("if-match") String ifMatch) {
        return Response.noContent().header(WORK_REQUEST_ID, service.detachVolume(id, ifMatch)).build();
    }

    // ── Images and shapes ──────────────────────────────────────────────────────

    /**
     * CreateImage: 200 with the Image, its {@code etag} and the work request
     * (create_image_request_response.go; the status code is inferred).
     */
    @POST
    @Path("/images")
    public Response createImage(Map<String, Object> body) {
        String compartmentId = ComputeRequests.string(body, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            ComputeService.ImageChange created = service.createImage(body);
            return Response.ok(customImageWire(created.image()))
                    .header("etag", created.image().getEtag())
                    .header(WORK_REQUEST_ID, created.workRequestId())
                    .build();
        }
    }

    /** GetImage; a custom image carries its {@code etag}, a platform image none. */
    @GET
    @Path("/images/{imageId}")
    public Response getImage(@PathParam("imageId") String imageId) {
        ComputeService.CatalogImage image = service.getImage(imageId);
        Response.ResponseBuilder builder = Response.ok(catalogImageWire(image));
        if (image.custom() != null) {
            builder.header("etag", image.custom().getEtag());
        }
        return builder.build();
    }

    @PUT
    @Path("/images/{imageId}")
    public Response updateImage(@PathParam("imageId") String imageId, @HeaderParam("if-match") String ifMatch,
                                Map<String, Object> body) {
        StoredImage image = service.updateImage(imageId, body, ifMatch);
        return Response.ok(customImageWire(image)).header("etag", image.getEtag()).build();
    }

    /** DeleteImage: 204 (the SDKs declare no body; the status code is inferred). */
    @DELETE
    @Path("/images/{imageId}")
    public Response deleteImage(@PathParam("imageId") String imageId, @HeaderParam("if-match") String ifMatch) {
        service.deleteImage(imageId, ifMatch);
        return Response.noContent().build();
    }

    /** ChangeImageCompartment: 200 with the image's new {@code etag} and no body (inferred). */
    @POST
    @Path("/images/{imageId}/actions/changeCompartment")
    public Response changeImageCompartment(@PathParam("imageId") String imageId,
                                           @HeaderParam("if-match") String ifMatch, Map<String, Object> body) {
        String compartmentId = ComputeRequests.string(body, "compartmentId");
        try (CompartmentValidator.Use ignored = compartments.useInBody(compartmentId)) {
            StoredImage image = service.changeImageCompartment(imageId, compartmentId, ifMatch);
            return Response.ok().header("etag", image.getEtag()).build();
        }
    }

    @GET
    @Path("/images")
    public Response listImages(@QueryParam("compartmentId") String compartmentId,
                               @QueryParam("displayName") String displayName,
                               @QueryParam("operatingSystem") String operatingSystem,
                               @QueryParam("operatingSystemVersion") String operatingSystemVersion,
                               @QueryParam("shape") String shape,
                               @QueryParam("lifecycleState") String lifecycleState,
                               @QueryParam("sortBy") String sortBy,
                               @QueryParam("sortOrder") String sortOrder,
                               @QueryParam("limit") Integer limit,
                               @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        return paged(service.listImages(compartmentId, displayName, operatingSystem, operatingSystemVersion, shape,
                lifecycleState, sortBy, sortOrder).stream().map(this::catalogImageWire).toList(), limit, page);
    }

    @GET
    @Path("/shapes")
    public Response listShapes(@QueryParam("compartmentId") String compartmentId,
                               @QueryParam("availabilityDomain") String availabilityDomain,
                               @QueryParam("imageId") String imageId,
                               @QueryParam("shape") String shape,
                               @QueryParam("limit") Integer limit,
                               @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        return paged(service.listShapes(compartmentId, imageId, shape).stream()
                .map(ComputeCatalog.Shape::toWire).toList(), limit, page);
    }

    // ── Wire projection ────────────────────────────────────────────────────────

    /**
     * Instance (instance.go). {@code region} is the short code for us-phoenix-1 and us-ashburn-1
     * and the full name otherwise, as the field's documentation says.
     */
    Map<String, Object> instanceWire(StoredInstance instance) {
        Map<String, Object> a = instance.getAttributes();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", instance.getId());
        json.put("availabilityDomain", instance.getAvailabilityDomain());
        json.put("compartmentId", instance.getCompartmentId());
        json.put("displayName", instance.getDisplayName());
        json.put("faultDomain", instance.getFaultDomain());
        json.put("lifecycleState", instance.getLifecycleState());
        json.put("region", wireRegion(instance.getRegion()));
        json.put("shape", instance.getShape());
        json.put("shapeConfig", a.get("shapeConfig"));
        json.put("sourceDetails", a.get("sourceDetails"));
        json.put("imageId", instance.getImageId());
        json.put("launchMode", "PARAVIRTUALIZED");
        for (String block : ComputeService.ECHOED_BLOCKS) {
            if (a.get(block) != null) {
                json.put(block, a.get(block));
            }
        }
        json.put("metadata", instance.getMetadata());
        json.put("extendedMetadata", instance.getExtendedMetadata());
        json.put("freeformTags", instance.getFreeformTags());
        json.put("definedTags", instance.getDefinedTags());
        json.put("systemTags", Map.of());
        // Terraform reads a missing map as a value still to be computed and plans an update.
        json.put("securityAttributes", instance.getAttributes().getOrDefault("securityAttributes", Map.of()));
        json.put("timeCreated", instance.getTimeCreated());
        return json;
    }

    static String wireRegion(String region) {
        return switch (region) {
            case "us-phoenix-1" -> "phx";
            case "us-ashburn-1" -> "iad";
            default -> region;
        };
    }

    /** VnicAttachment (vnic_attachment.go). */
    static Map<String, Object> vnicAttachmentWire(StoredVnicAttachment attachment) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", attachment.id());
        json.put("availabilityDomain", attachment.availabilityDomain());
        json.put("compartmentId", attachment.compartmentId());
        if (attachment.displayName() != null) {
            json.put("displayName", attachment.displayName());
        }
        json.put("instanceId", attachment.instanceId());
        json.put("lifecycleState", attachment.lifecycleState());
        json.put("nicIndex", attachment.nicIndex());
        json.put("subnetId", attachment.subnetId());
        json.put("vnicId", attachment.vnicId());
        json.put("timeCreated", attachment.timeCreated());
        return json;
    }

    /** BootVolumeAttachment (boot_volume_attachment.go). */
    static Map<String, Object> bootVolumeAttachmentWire(StoredBootVolumeAttachment attachment) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", attachment.id());
        json.put("availabilityDomain", attachment.availabilityDomain());
        json.put("bootVolumeId", attachment.bootVolumeId());
        json.put("compartmentId", attachment.compartmentId());
        json.put("displayName", attachment.displayName());
        json.put("instanceId", attachment.instanceId());
        json.put("lifecycleState", attachment.lifecycleState());
        json.put("isPvEncryptionInTransitEnabled", false);
        json.put("timeCreated", attachment.timeCreated());
        json.put("timeUpdated", attachment.timeUpdated());
        return json;
    }

    /** BootVolume (boot_volume.go). */
    static Map<String, Object> bootVolumeWire(StoredBootVolume volume) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", volume.id());
        json.put("availabilityDomain", volume.availabilityDomain());
        json.put("compartmentId", volume.compartmentId());
        json.put("displayName", volume.displayName());
        json.put("imageId", volume.imageId());
        json.put("isHydrated", true);
        json.put("lifecycleState", volume.lifecycleState());
        json.put("sizeInGBs", volume.sizeInGBs());
        json.put("sizeInMBs", volume.sizeInGBs() * 1024);
        json.put("vpusPerGB", volume.vpusPerGB());
        json.put("isAutoTuneEnabled", false);
        json.put("freeformTags", volume.freeformTags());
        json.put("definedTags", volume.definedTags());
        json.put("systemTags", Map.of());
        json.put("timeCreated", volume.timeCreated());
        return json;
    }

    /**
     * Volume (volume.go). {@code blockVolumeReplicas} is null, not empty, when the volume has no
     * replica, as OCI answers it.
     */
    static Map<String, Object> volumeWire(StoredVolume volume, List<StoredBlockVolumeReplica> replicas) {
        return volumeWire(volume, replicas, !"PROVISIONING".equals(volume.getLifecycleState()));
    }

    /** Volume, with {@code isHydrated} as given. */
    static Map<String, Object> volumeWire(StoredVolume volume, List<StoredBlockVolumeReplica> replicas,
                                          boolean hydrated) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", volume.getId());
        json.put("availabilityDomain", volume.getAvailabilityDomain());
        json.put("compartmentId", volume.getCompartmentId());
        json.put("displayName", volume.getDisplayName());
        json.put("isHydrated", hydrated);
        if (volume.getKmsKeyId() != null) {
            json.put("kmsKeyId", volume.getKmsKeyId());
        }
        json.put("lifecycleState", volume.getLifecycleState());
        json.put("sizeInGBs", volume.getSizeInGBs());
        json.put("sizeInMBs", volume.getSizeInGBs() * 1024);
        json.put("vpusPerGB", volume.getVpusPerGB());
        json.put("isAutoTuneEnabled", Boolean.TRUE.equals(volume.getAutoTuneEnabled()));
        json.put("blockVolumeReplicas", replicas.isEmpty() ? null
                : replicas.stream().map(ComputeController::blockVolumeReplicaInfoWire).toList());
        if (volume.getSourceDetails() != null) {
            json.put("sourceDetails", volume.getSourceDetails());
        }
        json.put("autotunePolicies", List.of());
        json.put("freeformTags", volume.getFreeformTags());
        json.put("definedTags", volume.getDefinedTags());
        json.put("systemTags", Map.of());
        json.put("timeCreated", volume.getTimeCreated());
        return json;
    }

    /** BlockVolumeReplicaInfo (block_volume_replica_info.go): a replica as its volume lists it. */
    static Map<String, Object> blockVolumeReplicaInfoWire(StoredBlockVolumeReplica replica) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("availabilityDomain", replica.availabilityDomain());
        json.put("blockVolumeReplicaId", replica.id());
        json.put("displayName", replica.displayName());
        if (replica.kmsKeyId() != null) {
            json.put("kmsKeyId", replica.kmsKeyId());
        }
        return json;
    }

    /**
     * BlockVolumeReplica (block_volume_replica.go). Nothing is copied, so no data was transferred;
     * floci-oci has no volume group replicas.
     */
    static Map<String, Object> blockVolumeReplicaWire(StoredBlockVolumeReplica replica) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", replica.id());
        json.put("availabilityDomain", replica.availabilityDomain());
        json.put("blockVolumeId", replica.blockVolumeId());
        json.put("compartmentId", replica.compartmentId());
        json.put("displayName", replica.displayName());
        if (replica.kmsKeyId() != null) {
            json.put("kmsKeyId", replica.kmsKeyId());
        }
        json.put("lifecycleState", replica.lifecycleState());
        json.put("sizeInGBs", replica.sizeInGBs());
        json.put("timeCreated", replica.timeCreated());
        json.put("timeLastSynced", replica.timeLastSynced());
        json.put("totalDataTransferredInGBs", 0);
        json.put("freeformTags", replica.freeformTags());
        json.put("definedTags", replica.definedTags());
        return json;
    }

    /**
     * VolumeAttachment (volume_attachment.go), by {@code attachmentType}. An iSCSI attachment's
     * mandatory {@code ipv4}, {@code iqn} and {@code port} describe no real target; their values are
     * inferred.
     */
    static Map<String, Object> volumeAttachmentWire(StoredVolumeAttachment attachment) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("attachmentType", attachment.attachmentType());
        json.put("id", attachment.id());
        json.put("availabilityDomain", attachment.availabilityDomain());
        json.put("compartmentId", attachment.compartmentId());
        json.put("instanceId", attachment.instanceId());
        json.put("volumeId", attachment.volumeId());
        json.put("device", attachment.device());
        if (attachment.displayName() != null) {
            json.put("displayName", attachment.displayName());
        }
        json.put("isReadOnly", attachment.readOnly());
        json.put("isShareable", attachment.shareable());
        json.put("isPvEncryptionInTransitEnabled", attachment.pvEncryptionInTransitEnabled());
        json.put("isMultipath", false);
        json.put("isVolumeCreatedDuringLaunch", attachment.volumeCreatedDuringLaunch());
        json.put("lifecycleState", attachment.lifecycleState());
        json.put("timeCreated", attachment.timeCreated());
        if ("iscsi".equals(attachment.attachmentType())) {
            json.put("ipv4", "169.254.2.2");
            json.put("iqn", "iqn.2015-12.com.oracleiaas:" + attachment.id().substring(attachment.id().lastIndexOf('.') + 1));
            json.put("port", 3260);
            json.put("isAgentAutoIscsiLoginEnabled", false);
        }
        return json;
    }

    /**
     * Image (image.go). A platform image carries no {@code compartmentId}: the Terraform provider
     * guards that field because "the service doesn't return it for official images".
     */
    Map<String, Object> imageWire(ComputeCatalog.Image image) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", image.id(ociContext.realm(), ociContext.regionCode()));
        json.put("displayName", image.displayName());
        json.put("operatingSystem", image.operatingSystem());
        json.put("operatingSystemVersion", image.operatingSystemVersion());
        json.put("createImageAllowed", true);
        json.put("lifecycleState", "AVAILABLE");
        json.put("launchMode", "NATIVE");
        json.put("listingType", "NONE");
        json.put("sizeInMBs", image.sizeInMBs());
        json.put("billableSizeInGBs", 0);
        json.put("agentFeatures", Map.of("isMonitoringSupported", true, "isManagementSupported", true));
        json.put("freeformTags", Map.of());
        json.put("definedTags", Map.of());
        json.put("timeCreated", image.timeCreated());
        return json;
    }

    private Map<String, Object> catalogImageWire(ComputeService.CatalogImage image) {
        return image.platform() != null ? imageWire(image.platform()) : customImageWire(image.custom());
    }

    /**
     * A custom Image (image.go): it carries its {@code compartmentId} and {@code baseImageId}. Its
     * size is the platform image's and its billable size that size in whole GB (inferred).
     */
    static Map<String, Object> customImageWire(StoredImage image) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", image.getId());
        json.put("compartmentId", image.getCompartmentId());
        json.put("displayName", image.getDisplayName());
        json.put("operatingSystem", image.getOperatingSystem());
        json.put("operatingSystemVersion", image.getOperatingSystemVersion());
        json.put("baseImageId", image.getBaseImageId());
        json.put("createImageAllowed", true);
        json.put("lifecycleState", image.getLifecycleState());
        json.put("launchMode", image.getLaunchMode());
        json.put("listingType", "NONE");
        json.put("sizeInMBs", image.getSizeInMBs());
        json.put("billableSizeInGBs", Math.ceilDiv(image.getSizeInMBs(), 1024L));
        json.put("agentFeatures", Map.of("isMonitoringSupported", true, "isManagementSupported", true));
        json.put("freeformTags", image.getFreeformTags());
        json.put("definedTags", image.getDefinedTags());
        json.put("timeCreated", image.getTimeCreated());
        return json;
    }

    private static <T> Response paged(List<T> all, Integer limit, String page) {
        OciPage.Page<T> result = OciPage.paginate(all, limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }
}
