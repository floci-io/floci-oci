package io.floci.oci.core.common;

/**
 * Runs background work in the tenancy and region of the stored resource it is for, so what it reads, writes and
 * emits lands in that partition. {@link RequestContextPropagation#runAs} is the one the services run with.
 */
@FunctionalInterface
public interface PartitionRunner {

    void runAs(String tenancyId, String region, Runnable task);
}
