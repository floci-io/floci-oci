package io.floci.oci.core.common;

import jakarta.enterprise.inject.Instance;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Receives the log entries other services write about their own resources, so the Logging service can store them
 * in the {@code SERVICE} logs that ask for them without those services depending on it. A log asks by the
 * {@code service}, {@code category} and {@code resource} of its {@code OCISERVICE} source, with the values of Oracle's
 * <a href="https://docs.oracle.com/en-us/iaas/Content/Logging/Reference/service_log_reference.htm">Service Log
 * Reference</a>. Writing never fails the request that caused the entry.
 */
public interface ServiceLogs {

    /** Drops every entry: the Logging service is not there. */
    ServiceLogs NONE = new ServiceLogs() {
        @Override
        public boolean receives(String service, String category, String resource) {
            return false;
        }

        @Override
        public void write(String service, String category, String resource, List<Entry> entries) {
        }
    };

    /** Whether an enabled log takes these entries. Ask first when an entry costs work to build. */
    boolean receives(String service, String category, String resource);

    void write(String service, String category, String resource, List<Entry> entries);

    /** The resolvable implementation, or {@link #NONE}. */
    static ServiceLogs of(Instance<ServiceLogs> instance) {
        return instance != null && instance.isResolvable() ? instance.get() : NONE;
    }

    /**
     * One entry, before it is wrapped in the
     * <a href="https://docs.oracle.com/en-us/iaas/Content/Logging/Reference/top_level_logging_format.htm">logging
     * format</a>. {@code source} is the name of the resource and {@code subject} the part of it that wrote the
     * entry, or null.
     */
    record Entry(String type, String source, String subject, Instant time, Map<String, Object> data) {
    }
}
