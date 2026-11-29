package io.floci.oci.services.apigateway;

import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.services.apigateway.model.StoredDeployment;
import io.floci.oci.services.apigateway.model.StoredGateway;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The oci-go-sdk/apigateway wire shapes of gateways, deployments and work requests. */
final class ApiGatewayWire {

    /** GatewaySummary has these settings of Gateway, and not the others. */
    private static final List<String> SUMMARY_SETTINGS = List.of("certificateId", "ipMode");

    private ApiGatewayWire() {
    }

    /** Gateway, or GatewaySummary when {@code summary}. */
    static Map<String, Object> gateway(StoredGateway gateway, boolean summary) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", gateway.getId());
        wire.put("compartmentId", gateway.getCompartmentId());
        wire.put("endpointType", gateway.getEndpointType());
        wire.put("displayName", gateway.getDisplayName());
        wire.put("subnetId", gateway.getSubnetId());
        wire.put("networkSecurityGroupIds", gateway.getNetworkSecurityGroupIds());
        wire.put("timeCreated", gateway.getTimeCreated());
        wire.put("timeUpdated", gateway.getTimeUpdated());
        wire.put("lifecycleState", gateway.getLifecycleState());
        wire.put("locks", gateway.getLocks());
        wire.put("hostname", gateway.getHostname());
        gateway.getSettings().forEach((key, value) -> {
            if (value != null && (!summary || SUMMARY_SETTINGS.contains(key))) {
                wire.put(key, value);
            }
        });
        if (!summary) {
            wire.put("ipAddresses", List.of(Map.of("ipAddress", "127.0.0.1")));
        }
        wire.put("freeformTags", gateway.getFreeformTags());
        wire.put("definedTags", gateway.getDefinedTags());
        wire.put("systemTags", Map.of());
        return wire;
    }

    /** Deployment, or DeploymentSummary (no specification) when {@code summary}. */
    static Map<String, Object> deployment(StoredDeployment deployment, boolean summary) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", deployment.getId());
        wire.put("gatewayId", deployment.getGatewayId());
        wire.put("compartmentId", deployment.getCompartmentId());
        wire.put("pathPrefix", deployment.getPathPrefix());
        wire.put("endpoint", deployment.getEndpoint());
        if (!summary) {
            wire.put("specification", deployment.getSpecification());
        }
        wire.put("displayName", deployment.getDisplayName());
        wire.put("timeCreated", deployment.getTimeCreated());
        wire.put("timeUpdated", deployment.getTimeUpdated());
        wire.put("lifecycleState", deployment.getLifecycleState());
        wire.put("locks", deployment.getLocks());
        wire.put("freeformTags", deployment.getFreeformTags());
        wire.put("definedTags", deployment.getDefinedTags());
        wire.put("systemTags", Map.of());
        return wire;
    }

    /** WorkRequestSummary: the work request's OCID is {@code workRequestId}, and it has no resources. */
    static Map<String, Object> workRequestSummary(StoredWorkRequest workRequest) {
        Map<String, Object> full = workRequest.toWire();
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("operationType", full.get("operationType"));
        wire.put("status", full.get("status"));
        wire.put("workRequestId", full.get("id"));
        wire.put("compartmentId", full.get("compartmentId"));
        wire.put("percentComplete", full.get("percentComplete"));
        wire.put("timeAccepted", full.get("timeAccepted"));
        if (full.get("timeStarted") != null) {
            wire.put("timeStarted", full.get("timeStarted"));
        }
        if (full.get("timeFinished") != null) {
            wire.put("timeFinished", full.get("timeFinished"));
        }
        return wire;
    }
}
