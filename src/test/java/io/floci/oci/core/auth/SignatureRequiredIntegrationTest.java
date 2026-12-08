package io.floci.oci.core.auth;

import io.floci.oci.testing.SecurityTokens;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/**
 * {@code require-signature=true}: service APIs refuse unsigned requests, while the health probe,
 * the {@code /_floci} and {@code /_floci-oci} control plane, the OKE token webhook and pre-authenticated
 * requests still answer without one.
 */
@QuarkusTest
@TestProfile(SignatureRequiredIntegrationTest.RequireSignatureProfile.class)
class SignatureRequiredIntegrationTest {

    private static final String TENANCY =
            "ocid1.tenancy.oc1..flocitesttenancy00000000000000000000000000000000000000000";

    private static String signed() {
        return "Signature version=\"1\",keyId=\"" + TENANCY + "/ocid1.user.oc1..siguser/aa:bb\","
                + "algorithm=\"rsa-sha256\",headers=\"date (request-target) host\","
                + "signature=\"ZmFrZXNpZ25hdHVyZQ==\"";
    }

    private static String sessionSigned(String tenancyId) {
        return "Signature version=\"1\",keyId=\"ST$"
                + SecurityTokens.session(tenancyId, "ocid1.user.oc1..sessionuser") + "\","
                + "algorithm=\"rsa-sha256\",headers=\"date (request-target) host\","
                + "signature=\"ZmFrZXNpZ25hdHVyZQ==\"";
    }

    @Test
    void s3CredentialsDoNotExemptANativeRoute() {
        given().queryParam("X-Amz-Credential", "anything/20261118/us-ashburn-1/s3/aws4_request")
            .when().get("/20160918/users")
            .then()
                .statusCode(401)
                .body("code", equalTo("NotAuthenticated"));
        given().header("Authorization", "AWS4-HMAC-SHA256 Credential=anything/20261118/us-ashburn-1/s3/aws4_request,"
                        + " SignedHeaders=host, Signature=00")
            .when().get("/20160918/users")
            .then()
                .statusCode(401)
                .body("code", equalTo("NotAuthenticated"));
    }

    @Test
    void s3CredentialsCountOnTheS3CompatibilityHost() {
        given().header("Host", "floci-test.compat.objectstorage.us-ashburn-1.localhost.floci.io")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=anything/20261118/us-ashburn-1/s3/aws4_request,"
                        + " SignedHeaders=host, Signature=00")
            .when().get("/")
            .then().statusCode(200);
    }

    @Test
    void credentialsThatNameNoAccessKeyAreRefusedOnTheS3CompatibilityHost() {
        String host = "floci-test.compat.objectstorage.us-ashburn-1.localhost.floci.io";
        given().header("Host", host).header("Authorization", "x")
            .when().get("/")
            .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        given().header("Host", host).queryParam("X-Amz-Algorithm", "foo")
            .when().get("/")
            .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
        given().when().get("/_s3compat/floci-test")
            .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    void anUnsignedPreflightIsAnsweredByTheCorsFilter() {
        given().header("Origin", "http://app.example").header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "authorization, x-content-sha256")
            .when().options("/20160918/compartments")
            .then()
                .statusCode(204)
                .header("Access-Control-Allow-Origin", equalTo("http://app.example"))
                .header("Access-Control-Allow-Methods", containsString("POST"))
                .header("Access-Control-Allow-Headers", containsString("x-content-sha256"));
        given().header("Host", "floci-test.compat.objectstorage.us-ashburn-1.localhost.floci.io")
                .header("Origin", "http://app.example").header("Access-Control-Request-Method", "PUT")
            .when().options("/bucket/key")
            .then()
                .statusCode(204)
                .header("Access-Control-Allow-Origin", equalTo("http://app.example"));
    }

    @Test
    void anUnsignedPreflightToAnotherTenancysNamespaceIsAnsweredToo() {
        given().header("Origin", "http://app.example").header("Access-Control-Request-Method", "PUT")
            .when().options("/n/anothertenancyns/b/bucket/o/key")
            .then()
                .statusCode(204)
                .header("Access-Control-Allow-Origin", equalTo("http://app.example"));
    }

    @Test
    void aPreflightWithAnEmptyAuthorizationHeaderIsVerified() {
        given().header("Origin", "http://app.example").header("Access-Control-Request-Method", "POST")
                .header("Authorization", "")
            .when().options("/20160918/compartments")
            .then().statusCode(401).body("code", equalTo("NotAuthenticated"));
    }

    @Test
    void anOptionsThatIsNotAPreflightStillNeedsASignature() {
        given().header("Origin", "http://app.example")
            .when().options("/20160918/compartments")
            .then().statusCode(401).body("code", equalTo("NotAuthenticated"));
        given().header("Host", "floci-test.compat.objectstorage.us-ashburn-1.localhost.floci.io")
                .header("Origin", "http://app.example")
            .when().options("/bucket/key")
            .then().statusCode(403).body("Error.Code", equalTo("AccessDenied"));
    }

    @Test
    void aPreflightFromAnOriginCorsDoesNotAllowReadsNothing() {
        given().header("Origin", "http://other.example").header("Access-Control-Request-Method", "GET")
                .queryParam("compartmentId", TENANCY)
            .when().options("/20160918/compartments")
            .then()
                .statusCode(not(401))
                .header("Access-Control-Allow-Origin", nullValue())
                .body(not(containsString("compartmentId")));
    }

    @Test
    void healthAnswersUnsigned() {
        given()
            .when().get("/health")
            .then().statusCode(200);
    }

    @Test
    void anApiGatewayHostnameAnswersUnsigned() {
        given().header("Host", "aaaaaaaaaaaaaaaaaaaaaaaaaa.apigateway.us-ashburn-1.oci.localhost.floci.io")
            .when().get("/v1/hello")
            .then()
                .statusCode(404)
                .body("code", equalTo(404))
                .body("message", equalTo("Not Found"));
    }

    @Test
    void theControlPlaneAnswersUnsigned() {
        given()
            .when().get("/_floci-oci/health")
            .then().statusCode(200);
        given()
            .when().get("/_floci-oci/info")
            .then().statusCode(200);
    }

    @Test
    void theSharedControlPlaneAnswersUnsigned() {
        given()
            .when().get("/_floci/health")
            .then().statusCode(200);
        given()
            .when().get("/_floci/info")
            .then().statusCode(200);
        given()
            .when().get("/_floci/nope")
            .then()
                .statusCode(404)
                .body("error", equalTo("NotFound"));
    }

    @Test
    void theOkeTokenWebhookAnswersUnsignedOnBothPaths() {
        // k3s never signs its TokenReview: an unknown cluster is the webhook's own authenticated=false.
        for (String prefix : new String[] {"/_floci", "/_floci-oci"}) {
            given()
                .contentType("application/json")
                .body(Map.of("apiVersion", "authentication.k8s.io/v1", "kind", "TokenReview",
                        "spec", Map.of("token", "unknown")))
                .when().post(prefix + "/oke/token-webhook/{tenancy}/{cluster}", TENANCY, "ocid1.cluster.oc1.iad.unknown")
                .then()
                    .statusCode(200)
                    .body("kind", equalTo("TokenReview"))
                    .body("status.authenticated", equalTo(false));
        }
    }

    @Test
    void aLookalikeOfTheSharedControlPlaneStillNeedsASignature() {
        given()
            .when().get("/_flociX")
            .then()
                .statusCode(401)
                .body("code", equalTo("NotAuthenticated"));
    }

    @Test
    void aPreAuthenticatedRequestIsNotRefusedForMissingASignature() {
        // An unknown token is the PAR controller's own 404, not the auth filter's 401.
        given()
            .when().get("/p/unknown-token/n/floci-local/b/bucket/o/object")
            .then()
                .statusCode(404)
                .body("code", equalTo("NotAuthorizedOrNotFound"))
                .header("opc-request-id", notNullValue());
    }

    @Test
    void notificationsSubscriptionLinksAnswerUnsigned() {
        // An unknown token is the Notifications handler's own 404, not the auth filter's 401.
        for (String action : new String[] {"confirmation", "unsubscription"}) {
            given()
                .queryParam("token", "unknown.token").queryParam("protocol", "HTTPS")
                .when().get("/20181201/subscriptions/ocid1.onssubscription.oc1.iad.unknown/" + action)
                .then()
                    .statusCode(404)
                    .body("code", equalTo("NotAuthorizedOrNotFound"))
                    .header("opc-request-id", notNullValue());
        }
        given()
            .when().get("/20181201/subscriptions/ocid1.onssubscription.oc1.iad.unknown")
            .then()
                .statusCode(401)
                .body("code", equalTo("NotAuthenticated"));
    }

    @Test
    void anUnsignedServiceRequestIsNotAuthenticated() {
        given()
            .queryParam("compartmentId", TENANCY)
            .when().get("/20160918/compartments")
            .then()
                .statusCode(401)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("NotAuthenticated"));
    }

    @Test
    void aLookalikeOfTheControlPlaneStillNeedsASignature() {
        given()
            .when().get("/_floci-ociX")
            .then()
                .statusCode(401)
                .body("code", equalTo("NotAuthenticated"));
    }

    @Test
    void aSignedServiceRequestIsServed() {
        given()
            .header("Authorization", signed())
            .queryParam("compartmentId", TENANCY)
            .when().get("/20160918/compartments")
            .then().statusCode(200);
    }

    @Test
    void aSessionTokenSignedServiceRequestIsServedForTheTokensTenancy() {
        String name = "session-visible-" + System.nanoTime();
        String compartmentId = given()
            .header("Authorization", signed())
            .contentType("application/json")
            .body(Map.of("compartmentId", TENANCY, "name", name, "description", "seen through a session token"))
            .when().post("/20160918/compartments")
            .then().statusCode(200)
                .extract().path("id");

        given()
            .header("Authorization", sessionSigned(TENANCY))
            .when().get("/20160918/compartments/{id}", compartmentId)
            .then()
                .statusCode(200)
                .body("name", equalTo(name));

        given()
            .header("Authorization", sessionSigned("ocid1.tenancy.oc1..sessionothertenancy"))
            .when().get("/20160918/compartments/{id}", compartmentId)
            .then()
                .statusCode(404)
                .body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void aSecurityTokenWithoutACallerIsNotAuthenticated() {
        given()
            .header("Authorization", "Signature version=\"1\",keyId=\"ST$eyJhbGciOi\","
                    + "algorithm=\"rsa-sha256\",headers=\"date (request-target) host\","
                    + "signature=\"ZmFrZXNpZ25hdHVyZQ==\"")
            .queryParam("compartmentId", TENANCY)
            .when().get("/20160918/compartments")
            .then()
                .statusCode(401)
                .body("code", equalTo("NotAuthenticated"));
    }

    public static class RequireSignatureProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci-oci.auth.require-signature", "true",
                    "floci-oci.security.extra-cors-allowed-origins", "http://app.example");
        }
    }
}
