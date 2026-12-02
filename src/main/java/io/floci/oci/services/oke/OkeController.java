package io.floci.oci.services.oke;

import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.OciPage;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.oke.model.StoredNodePool;
import io.floci.oci.services.oke.model.StoredOkeCluster;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * JAX-RS REST Controller for OCI Container Engine for Kubernetes (OKE) API (version 20180222).
 */
@Path("/20180222")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class OkeController {

    static final List<String> KUBECONFIG_ENDPOINTS =
            List.of("LEGACY_KUBERNETES", "PUBLIC_ENDPOINT", "PRIVATE_ENDPOINT", "VCN_HOSTNAME");

    private final OkeService service;
    private final CompartmentValidator compartments;
    private final OkeKubeconfigGenerator kubeconfigGenerator;
    private final WorkRequestService workRequests;

    @Inject
    public OkeController(OkeService service, OkeKubeconfigGenerator kubeconfigGenerator,
                         WorkRequestService workRequests, CompartmentValidator compartments) {
        this.service = service;
        this.compartments = compartments;
        this.kubeconfigGenerator = kubeconfigGenerator;
        this.workRequests = workRequests;
    }

    // ── Clusters ─────────────────────────────────────────────────────────────

    @POST
    @Path("/clusters")
    public Response createCluster(CreateClusterDetails details) {
        CreateClusterDetails req = details != null ? details : new CreateClusterDetails();
        try (CompartmentValidator.Use ignored = compartments.useInBody(req.compartmentId)) {
            OkeService.CreateClusterResult result = service.createCluster(
                req.compartmentId,
                req.name,
                req.vcnId,
                req.kubernetesVersion,
                req.kmsKeyId,
                req.freeformTags,
                req.definedTags,
                new OkeService.ClusterSettings(req.type, req.endpointConfig, req.options, req.imagePolicyConfig,
                        req.clusterPodNetworkOptions)
            );

            // CreateCluster has no response body: clients find the cluster through the work request.
            return Response.status(Response.Status.ACCEPTED)
                    .header("opc-work-request-id", result.workRequestId())
                    .build();
        }
    }

    @GET
    @Path("/clusters/{clusterId}")
    public Response getCluster(@PathParam("clusterId") String clusterId) {
        StoredOkeCluster cluster = service.getCluster(clusterId);
        return Response.ok(cluster.toWire()).header("etag", cluster.getEtag()).build();
    }

    @GET
    @Path("/clusters")
    public Response listClusters(@QueryParam("compartmentId") String compartmentId) {
        compartments.requireInQuery(compartmentId);
        List<Map<String, Object>> clusters = service.listClusters(compartmentId).stream()
                .map(StoredOkeCluster::toWire)
                .toList();
        return Response.ok(clusters).build();
    }

    @PUT
    @Path("/clusters/{clusterId}")
    public Response updateCluster(@PathParam("clusterId") String clusterId,
                                  @HeaderParam("if-match") String ifMatch,
                                  UpdateClusterDetails details) {
        UpdateClusterDetails req = details != null ? details : new UpdateClusterDetails();
        String workRequestId = service.updateCluster(clusterId, req.name, req.kubernetesVersion, req.freeformTags,
                req.definedTags, new OkeService.ClusterSettings(req.type, null, req.options, req.imagePolicyConfig,
                        null), ifMatch);
        return accepted(workRequestId);
    }

    @POST
    @Path("/clusters/{clusterId}/actions/updateEndpointConfig")
    public Response updateClusterEndpointConfig(@PathParam("clusterId") String clusterId,
                                                @HeaderParam("if-match") String ifMatch,
                                                Map<String, Object> details) {
        return accepted(service.updateClusterEndpointConfig(clusterId, details, ifMatch));
    }

    @POST
    @Path("/clusters/{clusterId}/actions/migrateToNativeVcn")
    public Response clusterMigrateToNativeVcn(@PathParam("clusterId") String clusterId,
                                              @HeaderParam("if-match") String ifMatch,
                                              Map<String, Object> details) {
        return accepted(service.migrateClusterToNativeVcn(clusterId, details, ifMatch));
    }

    private static Response accepted(String workRequestId) {
        return Response.status(Response.Status.ACCEPTED)
                .header("opc-work-request-id", workRequestId)
                .build();
    }

    @DELETE
    @Path("/clusters/{clusterId}")
    public Response deleteCluster(@PathParam("clusterId") String clusterId) {
        String workRequestId = service.deleteCluster(clusterId);
        return Response.status(Response.Status.ACCEPTED)
                .header("opc-work-request-id", workRequestId)
                .build();
    }

    // ── Kubeconfig ───────────────────────────────────────────────────────────

    @POST
    @Path("/clusters/{clusterId}/kubeconfig/content")
    @Produces("application/x-yaml")
    public Response createKubeconfig(@PathParam("clusterId") String clusterId,
                                     CreateKubeconfigDetails details) {
        if (details != null && details.endpoint != null
                && !KUBECONFIG_ENDPOINTS.contains(details.endpoint.toUpperCase(Locale.ROOT))) {
            throw OciException.invalidParameter("Invalid endpoint: " + details.endpoint
                    + ". Allowed values: " + String.join(", ", KUBECONFIG_ENDPOINTS));
        }
        StoredOkeCluster cluster = service.getCluster(clusterId);
        String kubeconfigYaml = kubeconfigGenerator.generateKubeconfig(cluster);
        return Response.ok(kubeconfigYaml)
                .header("Content-Type", "application/x-yaml")
                .build();
    }

    // ── Node Pools ────────────────────────────────────────────────────────────

    @POST
    @Path("/nodePools")
    public Response createNodePool(CreateNodePoolDetails details) {
        CreateNodePoolDetails req = details != null ? details : new CreateNodePoolDetails();
        try (CompartmentValidator.Use ignored = compartments.useInBody(req.compartmentId)) {
            OkeService.CreateNodePoolResult result = service.createNodePool(
                req.compartmentId,
                req.clusterId,
                req.name,
                req.kubernetesVersion,
                req.nodeShape,
                req.quantityPerSubnet,
                req.freeformTags,
                req.definedTags,
                new OkeService.NodePoolNetwork(req.subnetIds, req.nodeConfigDetails)
            );

            // CreateNodePool has no response body either.
            return Response.status(Response.Status.ACCEPTED)
                    .header("opc-work-request-id", result.workRequestId())
                    .build();
        }
    }

    @GET
    @Path("/nodePools/{nodePoolId}")
    public Response getNodePool(@PathParam("nodePoolId") String nodePoolId) {
        StoredNodePool pool = service.getNodePool(nodePoolId);
        return Response.ok(pool).build();
    }

    @GET
    @Path("/nodePools")
    public Response listNodePools(@QueryParam("compartmentId") String compartmentId,
                                  @QueryParam("clusterId") String clusterId) {
        compartments.requireInQuery(compartmentId);
        List<StoredNodePool> pools = service.listNodePools(compartmentId, clusterId);
        return Response.ok(pools).build();
    }

    @PUT
    @Path("/nodePools/{nodePoolId}")
    public Response updateNodePool(@PathParam("nodePoolId") String nodePoolId, UpdateNodePoolDetails details) {
        UpdateNodePoolDetails req = details != null ? details : new UpdateNodePoolDetails();
        String workRequestId = service.updateNodePool(
            nodePoolId,
            req.name,
            req.kubernetesVersion,
            req.quantityPerSubnet,
            new OkeService.NodePoolNetwork(req.subnetIds, req.nodeConfigDetails)
        );
        return Response.status(Response.Status.ACCEPTED)
                .header("opc-work-request-id", workRequestId)
                .build();
    }

    @DELETE
    @Path("/nodePools/{nodePoolId}")
    public Response deleteNodePool(@PathParam("nodePoolId") String nodePoolId) {
        String workRequestId = service.deleteNodePool(nodePoolId);
        return Response.status(Response.Status.ACCEPTED)
                .header("opc-work-request-id", workRequestId)
                .build();
    }

    // ── Options ───────────────────────────────────────────────────────────────

    @GET
    @Path("/clusterOptions/{clusterOptionId}")
    public Response getClusterOptions(@PathParam("clusterOptionId") String clusterOptionId) {
        Map<String, Object> options = Map.of(
            "kubernetesVersions", List.of("v1.30.1", "v1.29.1", "v1.28.2")
        );
        return Response.ok(options).build();
    }

    @GET
    @Path("/nodePoolOptions/{nodePoolOptionId}")
    public Response getNodePoolOptions(@PathParam("nodePoolOptionId") String nodePoolOptionId) {
        Map<String, Object> options = Map.of(
            "shapes", List.of("VM.Standard.E4.Flex", "VM.Standard2.1", "VM.Standard3.Flex"),
            "kubernetesVersions", List.of("v1.30.1", "v1.29.1", "v1.28.2")
        );
        return Response.ok(options).build();
    }

    // ── Work Requests ─────────────────────────────────────────────────────────

    @GET
    @Path("/workRequests/{workRequestId}")
    public Response getWorkRequest(@PathParam("workRequestId") String workRequestId) {
        StoredWorkRequest wr = workRequests.get("oke", workRequestId);
        return Response.ok(workRequestWire(wr)).build();
    }

    @GET
    @Path("/workRequests")
    public Response listWorkRequests(@QueryParam("compartmentId") String compartmentId,
                                      @QueryParam("limit") Integer limit,
                                      @QueryParam("page") String page) {
        compartments.requireInQuery(compartmentId);
        OciPage.Page<Map<String, Object>> result = OciPage.paginate(
                workRequests.list("oke", compartmentId).stream()
                        .map(OkeController::workRequestWire).toList(), limit, page);
        Response.ResponseBuilder builder = Response.ok(result.items());
        if (result.hasNextPage()) {
            builder.header(OciPage.OPC_NEXT_PAGE, result.nextPage());
        }
        return builder.build();
    }

    @GET
    @Path("/workRequests/{workRequestId}/errors")
    public Response listWorkRequestErrors(@PathParam("workRequestId") String workRequestId) {
        StoredWorkRequest workRequest = workRequests.get("oke", workRequestId);
        List<Map<String, Object>> errors = workRequest.getErrors().stream().map(error -> {
            Map<String, Object> wire = new LinkedHashMap<>();
            wire.put("code", error.getCode());
            wire.put("message", error.getMessage());
            wire.put("timestamp", workRequest.getTimeFinished());
            return wire;
        }).toList();
        return Response.ok(errors).build();
    }

    /** The OKE WorkRequest has no errors field: they are served by the errors operation. */
    private static Map<String, Object> workRequestWire(StoredWorkRequest workRequest) {
        Map<String, Object> wire = workRequest.toWire();
        wire.remove("errors");
        return wire;
    }

    @GET
    @Path("/workRequests/{workRequestId}/logs")
    public Response listWorkRequestLogs(@PathParam("workRequestId") String workRequestId) {
        workRequests.get("oke", workRequestId);
        return Response.ok(List.of()).build();
    }

    // ── DTOs ──────────────────────────────────────────────────────────────────

    public static class CreateClusterDetails {
        public String compartmentId;
        public String name;
        public String vcnId;
        public String kubernetesVersion;
        public String kmsKeyId;
        public Map<String, String> freeformTags;
        public Map<String, Map<String, Object>> definedTags;
        public String type;
        public Map<String, Object> endpointConfig;
        public Map<String, Object> options;
        public Map<String, Object> imagePolicyConfig;
        public List<Map<String, Object>> clusterPodNetworkOptions;
    }

    /** {@code UpdateClusterDetails}: no endpoint config or pod network options, which cannot change. */
    public static class UpdateClusterDetails {
        public String name;
        public String kubernetesVersion;
        public Map<String, String> freeformTags;
        public Map<String, Map<String, Object>> definedTags;
        public String type;
        public Map<String, Object> options;
        public Map<String, Object> imagePolicyConfig;
    }

    /**
     * {@code CreateClusterKubeconfigContentDetails} (oci-go-sdk containerengine). Every field is
     * optional. {@code expiration} is accepted and ignored: the SDK documents it as "Deprecated.
     * This field is no longer used." floci-oci has a single reachable API address, so every
     * {@code endpoint} value resolves to it.
     */
    public static class CreateKubeconfigDetails {
        public String tokenVersion;
        public Integer expiration;
        public String endpoint;
    }

    public static class CreateNodePoolDetails {
        public String compartmentId;
        public String clusterId;
        public String name;
        public String kubernetesVersion;
        public String nodeShape;
        public int quantityPerSubnet;
        /** Deprecated in favour of {@code nodeConfigDetails}; a list of subnet OCIDs. */
        public Object subnetIds;
        public Map<String, Object> nodeConfigDetails;
        public Map<String, String> freeformTags;
        public Map<String, Map<String, Object>> definedTags;
    }

    public static class UpdateNodePoolDetails {
        public String name;
        public String kubernetesVersion;
        public Integer quantityPerSubnet;
        public Object subnetIds;
        public Map<String, Object> nodeConfigDetails;
    }
}
