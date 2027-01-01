package io.floci.oci.testing;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/**
 * Every service disabled. Shared by the {@code *DisabledRestIntegrationTest} classes, because each distinct
 * profile keeps its own Quarkus application in the test JVM until the run ends. The enabled check resolves the
 * owning service from the matched resource class, so each test still asserts its own service's 503 message.
 */
public final class AllServicesDisabledProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.ofEntries(
                Map.entry("floci-oci.services.apigateway.enabled", "false"),
                Map.entry("floci-oci.services.artifacts.enabled", "false"),
                Map.entry("floci-oci.services.compute.enabled", "false"),
                Map.entry("floci-oci.services.connectorhub.enabled", "false"),
                Map.entry("floci-oci.services.containerinstances.enabled", "false"),
                Map.entry("floci-oci.services.database.enabled", "false"),
                Map.entry("floci-oci.services.dns.enabled", "false"),
                Map.entry("floci-oci.services.events.enabled", "false"),
                Map.entry("floci-oci.services.functions.enabled", "false"),
                Map.entry("floci-oci.services.governancerules.enabled", "false"),
                Map.entry("floci-oci.services.identity.enabled", "false"),
                Map.entry("floci-oci.services.kms.enabled", "false"),
                Map.entry("floci-oci.services.loadbalancer.enabled", "false"),
                Map.entry("floci-oci.services.networkloadbalancer.enabled", "false"),
                Map.entry("floci-oci.services.logging.enabled", "false"),
                Map.entry("floci-oci.services.monitoring.enabled", "false"),
                Map.entry("floci-oci.services.mysql.enabled", "false"),
                Map.entry("floci-oci.services.networking.enabled", "false"),
                Map.entry("floci-oci.services.nosql.enabled", "false"),
                Map.entry("floci-oci.services.notifications.enabled", "false"),
                Map.entry("floci-oci.services.objectstorage.enabled", "false"),
                Map.entry("floci-oci.services.oke.enabled", "false"),
                Map.entry("floci-oci.services.organizations.enabled", "false"),
                Map.entry("floci-oci.services.psql.enabled", "false"),
                Map.entry("floci-oci.services.queue.enabled", "false"),
                Map.entry("floci-oci.services.recovery.enabled", "false"),
                Map.entry("floci-oci.services.integration.enabled", "false"),
                Map.entry("floci-oci.services.redis.enabled", "false"),
                Map.entry("floci-oci.services.streaming.enabled", "false"),
                Map.entry("floci-oci.services.vault.enabled", "false"));
    }
}
