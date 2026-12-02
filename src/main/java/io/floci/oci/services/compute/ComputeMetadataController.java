package io.floci.oci.services.compute;

import io.floci.oci.core.common.JacksonConfig;
import io.floci.oci.core.common.Regions;
import io.floci.oci.core.common.RequestContext;
import io.floci.oci.services.compute.model.StoredInstance;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The instance metadata service, {@code http://169.254.169.254/opc/v2} (the Go SDK's
 * {@code defaultMetadataBaseURL}, overridable with {@code OCI_METADATA_BASE_URL};
 * oci-go-sdk/common/auth/instance_principal_key_provider.go), served on floci-oci's own port and
 * relayed into each instance container. v2 requires {@code Authorization: Bearer Oracle}
 * (oci-go-sdk/common/auth/utils.go); v1 does not. The caller is the instance whose primary VNIC
 * has the request's source address. {@code instance/}, {@code instance/<field>},
 * {@code instance/metadata/<key>}, {@code instance/regionInfo/<key>} and {@code vnics/} are served;
 * the JSON field names beyond {@code metadata}, {@code region} and the {@code regionInfo} keys the
 * Go SDK reads (oci-go-sdk/common/common.go) are inferred from Oracle's documentation, as are the
 * 401 and 404 answers. {@code identity/cert.pem}, {@code identity/key.pem} and
 * {@code identity/intermediate.pem} serve instance principals ({@link ComputeInstancePrincipals}).
 */
@Path("/opc")
@ApplicationScoped
public class ComputeMetadataController {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final ComputeService service;
    private final ComputeVnics vnics;
    private final RequestContext requestContext;
    private final ComputeInstancePrincipals principals;

    @Inject
    public ComputeMetadataController(ComputeService service, ComputeVnics vnics, RequestContext requestContext,
                                     ComputeInstancePrincipals principals) {
        this.service = service;
        this.vnics = vnics;
        this.requestContext = requestContext;
        this.principals = principals;
    }

    @GET
    @Path("/v1/{path: .*}")
    public Response v1(@PathParam("path") String path, @Context HttpServerRequest request) {
        return answer(path, request);
    }

    @GET
    @Path("/v2/{path: .*}")
    public Response v2(@PathParam("path") String path, @HeaderParam("Authorization") String authorization,
                       @Context HttpServerRequest request) {
        if (!"Bearer Oracle".equals(authorization)) {
            return plain(401, "Authorization: Bearer Oracle is required by the v2 metadata endpoint");
        }
        return answer(path, request);
    }

    private Response answer(String path, HttpServerRequest request) {
        String address = request.remoteAddress() == null ? "" : request.remoteAddress().hostAddress();
        Optional<StoredInstance> caller = service.instanceAt(address);
        if (caller.isEmpty()) {
            return plain(404, "No compute instance has the address " + address);
        }
        StoredInstance instance = caller.get();
        // The request is unsigned: it addresses the caller's own tenancy and region.
        requestContext.setTenancyId(instance.getTenancyId());
        requestContext.setRegion(instance.getRegion());
        Object value = render(instance, path);
        if (value == null) {
            return plain(404, "Not found: " + path);
        }
        if (value instanceof String text) {
            return plain(200, text);
        }
        try {
            return Response.ok(MAPPER.writeValueAsString(value), MediaType.APPLICATION_JSON_TYPE).build();
        } catch (JacksonException e) {
            return plain(500, "Could not render " + path);
        }
    }

    /** The value at {@code path}, a String, Number, Boolean, Map or List; null when there is none. */
    Object render(StoredInstance instance, String path) {
        List<String> parts = new ArrayList<>();
        for (String part : path.split("/")) {
            if (!part.isEmpty()) {
                parts.add(part);
            }
        }
        if (parts.isEmpty()) {
            return null;
        }
        if ("identity".equals(parts.get(0))) {
            return parts.size() == 2 ? identity(instance, parts.get(1)) : null;
        }
        Object root = switch (parts.get(0)) {
            case "instance" -> instanceDocument(instance);
            case "vnics" -> service.attachedVnicIds(instance).stream().map(vnics::metadata).toList();
            default -> null;
        };
        Object node = root;
        for (String part : parts.subList(1, parts.size())) {
            if (node instanceof Map<?, ?> map) {
                node = map.get(part);
            } else if (node instanceof List<?> list && part.matches("\\d+") && Integer.parseInt(part) < list.size()) {
                node = list.get(Integer.parseInt(part));
            } else {
                return null;
            }
        }
        return node instanceof Number || node instanceof Boolean ? String.valueOf(node) : node;
    }

    /** The instance principal certificates (oci-go-sdk instance_principal_key_provider.go paths). */
    private String identity(StoredInstance instance, String file) {
        return switch (file) {
            case "cert.pem" -> principals.leaf(instance).certificatePem();
            case "key.pem" -> principals.leaf(instance).privateKeyPem();
            case "intermediate.pem" -> principals.intermediatePem();
            default -> null;
        };
    }

    static Map<String, Object> instanceDocument(StoredInstance instance) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("availabilityDomain", instance.getAvailabilityDomain());
        json.put("faultDomain", instance.getFaultDomain());
        json.put("compartmentId", instance.getCompartmentId());
        json.put("displayName", instance.getDisplayName());
        json.put("hostname", instance.getDisplayName());
        json.put("id", instance.getId());
        json.put("image", instance.getImageId());
        json.put("metadata", instance.getMetadata());
        json.put("region", Regions.code(instance.getRegion()));
        json.put("canonicalRegionName", instance.getRegion());
        json.put("ociAdName", instance.getAvailabilityDomain());
        Map<String, Object> regionInfo = new LinkedHashMap<>();
        regionInfo.put("realmKey", Regions.byName(instance.getRegion()).map(Regions.Region::realm).orElse("oc1"));
        regionInfo.put("realmDomainComponent", "oraclecloud.com");
        regionInfo.put("regionKey", Regions.key(instance.getRegion()));
        regionInfo.put("regionIdentifier", instance.getRegion());
        json.put("regionInfo", regionInfo);
        json.put("shape", instance.getShape());
        Object shapeConfig = instance.getAttributes().get("shapeConfig");
        if (shapeConfig != null) {
            json.put("shapeConfig", shapeConfig);
        }
        json.put("state", instance.getLifecycleState());
        json.put("timeCreated", Instant.parse(instance.getTimeCreated()).toEpochMilli());
        json.put("tenantId", instance.getTenancyId());
        json.put("freeformTags", instance.getFreeformTags());
        json.put("definedTags", instance.getDefinedTags());
        return json;
    }

    private static Response plain(int status, String text) {
        return Response.status(status).entity(text).type(MediaType.TEXT_PLAIN_TYPE).build();
    }
}
