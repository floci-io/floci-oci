package io.floci.oci.services.oke;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.oke.model.StoredNodePool;
import io.floci.oci.services.oke.model.StoredOkeCluster;

/**
 * The events clusters and node pools emit (Events/Reference/eventsproducers.htm). Only the creation of a
 * cluster outlives its request, so only that one sends its {@code .begin} and {@code .end} apart.
 */
final class OkeEvents {

    private final OciEvents events;

    OkeEvents(OciEvents events) {
        this.events = events;
    }

    void clusterCreating(StoredOkeCluster cluster) {
        emit("createcluster.begin", cluster);
    }

    void clusterCreated(StoredOkeCluster cluster) {
        emit("createcluster.end", cluster);
    }

    void cluster(String operation, StoredOkeCluster cluster) {
        emit(operation + ".begin", cluster);
        emit(operation + ".end", cluster);
    }

    void nodePool(String operation, StoredNodePool pool) {
        emit(operation + ".begin", pool);
        emit(operation + ".end", pool);
    }

    private void emit(String operation, StoredOkeCluster cluster) {
        events.emit(new OciEvents.Event("com.oraclecloud.clustersapi." + operation, "ClustersAPI",
                cluster.getCompartmentId(), cluster.getName(), cluster.getId(), null, cluster.getFreeformTags(),
                cluster.getDefinedTags(), null));
    }

    private void emit(String operation, StoredNodePool pool) {
        events.emit(new OciEvents.Event("com.oraclecloud.clustersapi." + operation, "ClustersAPI",
                pool.getCompartmentId(), pool.getName(), pool.getId(), null, pool.getFreeformTags(),
                pool.getDefinedTags(), null));
    }
}
