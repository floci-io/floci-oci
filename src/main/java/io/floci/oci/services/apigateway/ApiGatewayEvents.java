package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.apigateway.model.StoredDeployment;
import io.floci.oci.services.apigateway.model.StoredGateway;

/**
 * The events gateways and deployments emit (Events/Reference/eventsproducers.htm). Oracle gives every
 * operation a {@code .begin} and an {@code .end}; the work is done when the request returns, so both follow it.
 */
final class ApiGatewayEvents {

    private static final String PRODUCER = "apigateway";

    private final OciEvents events;

    ApiGatewayEvents(OciEvents events) {
        this.events = events;
    }

    void gateway(String operation, StoredGateway gateway) {
        gatewayMoved(operation, gateway, gateway.getCompartmentId());
    }

    /** {@code .begin} carries the compartment the gateway leaves and {@code .end} the one it is in now. */
    void gatewayMoved(String operation, StoredGateway gateway, String from) {
        emit(operation + ".begin", gateway, from);
        emit(operation + ".end", gateway, gateway.getCompartmentId());
    }

    void deployment(String operation, StoredDeployment deployment) {
        deploymentMoved(operation, deployment, deployment.getCompartmentId());
    }

    void deploymentMoved(String operation, StoredDeployment deployment, String from) {
        emit(operation + ".begin", deployment, from);
        emit(operation + ".end", deployment, deployment.getCompartmentId());
    }

    private void emit(String operation, StoredGateway gateway, String compartmentId) {
        events.emit(new OciEvents.Event("com.oraclecloud." + PRODUCER + "." + operation, PRODUCER, compartmentId,
                gateway.getDisplayName(), gateway.getId(), null, gateway.getFreeformTags(),
                gateway.getDefinedTags(), null));
    }

    private void emit(String operation, StoredDeployment deployment, String compartmentId) {
        events.emit(new OciEvents.Event("com.oraclecloud." + PRODUCER + "." + operation, PRODUCER, compartmentId,
                deployment.getDisplayName(), deployment.getId(), null, deployment.getFreeformTags(),
                deployment.getDefinedTags(), null));
    }
}
