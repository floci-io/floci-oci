package io.floci.oci.testing;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/**
 * {@code signature-verification=strict} with signatures still optional. Shared by every test class that
 * needs only that override, because each distinct profile keeps its own Quarkus application in the test
 * JVM until the run ends.
 */
public final class StrictSignatureVerificationProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("floci-oci.auth.signature-verification", "strict");
    }
}
