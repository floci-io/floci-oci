package io.floci.oci.services.nosql;

import io.floci.oci.core.common.OciEvents;
import io.floci.oci.services.nosql.model.StoredNosqlTable;

import java.util.Map;

/**
 * The events tables and indexes emit (nosql-cloud/fnsxl). An index event names its table: an index has no
 * OCID of its own.
 */
final class NosqlEvents {

    private final OciEvents events;

    NosqlEvents(OciEvents events) {
        this.events = events;
    }

    void table(String operation, StoredNosqlTable table) {
        emit(operation + ".begin", table, table.getCompartmentId());
        emit(operation + ".end", table, table.getCompartmentId());
    }

    /** {@code .begin} carries the compartment the table leaves and {@code .end} the one it is in now. */
    void moved(StoredNosqlTable table, String from) {
        emit("changecompartment.begin", table, from);
        emit("changecompartment.end", table, table.getCompartmentId());
    }

    private void emit(String operation, StoredNosqlTable table, String compartmentId) {
        events.emit(new OciEvents.Event("com.oraclecloud.nosql." + operation, "nosql", compartmentId,
                table.getName(), table.getId(), null, table.getFreeformTags(), table.getDefinedTags(), Map.of()));
    }
}
