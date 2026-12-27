package io.floci.oci.services.artifacts;

import io.floci.oci.testing.TestCompartments;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.hamcrest.Matchers.*;

/** The management plane in mock mode (the test profile sets artifacts.mock=true). */
@QuarkusTest
class ArtifactsRestIntegrationTest {

    private static String compartment;

    @BeforeEach
    void createTestCompartment() {
        if (compartment == null) {
            compartment = TestCompartments.create("itartifacts");
        }
    }

    @Test
    void repositoryCrudRoundtrip() {
        String name = "it/app-" + System.nanoTime();
        String repositoryId = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "displayName", name))
            .when().post("/20160918/container/repositories")
            .then().statusCode(200)
                .header("etag", notNullValue())
                .header("opc-request-id", notNullValue())
                .body("id", startsWith("ocid1.containerrepo."))
                .body("lifecycleState", equalTo("AVAILABLE"))
                .body("isPublic", equalTo(false))
                .body("isImmutable", equalTo(false))
                .body("imageCount", equalTo(0))
                .body("namespace", notNullValue())
                .body("readme", nullValue())
                .body("multiRegionPeers", empty())
                .extract().path("id");

        given().queryParam("compartmentId", compartment)
            .when().get("/20160918/container/repositories")
            .then().statusCode(200)
                .body("repositoryCount", greaterThanOrEqualTo(1))
                .body("remainingItemsCount", equalTo(0))
                .body("items.find { it.id == '" + repositoryId + "' }.displayName", equalTo(name));

        given().contentType("application/json").body(Map.of("isPublic", true))
            .when().put("/20160918/container/repositories/" + repositoryId)
            .then().statusCode(200).body("isPublic", equalTo(true));

        given().when().delete("/20160918/container/repositories/" + repositoryId).then().statusCode(204);
        given().when().get("/20160918/container/repositories/" + repositoryId)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void remainingItemsCountIsZeroOnTheLastPage() {
        String pagedCompartment = TestCompartments.create("itartifactspaged");
        for (int i = 0; i < 3; i++) {
            given().contentType("application/json")
                    .body(Map.of("compartmentId", pagedCompartment,
                            "displayName", "paged/app-" + i + "-" + System.nanoTime()))
                .when().post("/20160918/container/repositories")
                .then().statusCode(200);
        }
        String page = null;
        for (int expectedRemaining = 2; expectedRemaining >= 0; expectedRemaining--) {
            Response response = given().queryParam("compartmentId", pagedCompartment)
                    .queryParam("limit", 1).queryParam("page", page == null ? "" : page)
                .when().get("/20160918/container/repositories");
            response.then().statusCode(200)
                .body("items", hasSize(1))
                .body("repositoryCount", equalTo(3))
                .body("remainingItemsCount", equalTo(expectedRemaining));
            page = response.getHeader("opc-next-page");
        }
        assertNull(page);
    }

    @Test
    void imagesAreAnEmptyCollectionInMockMode() {
        given().queryParam("compartmentId", compartment)
            .when().get("/20160918/container/images")
            .then().statusCode(200)
                .body("items", empty())
                .body("remainingItemsCount", equalTo(0));
    }

    @Test
    void removeVersionWithoutAVersionIsMissingParameter() {
        given().contentType("application/json").body(Map.of())
            .when().post("/20160918/container/images/ocid1.containerimage.oc1.iad.0.missing/actions/removeVersion")
            .then().statusCode(400)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("MissingParameter"));
    }

    @Test
    void restoreWithABlankOrNonStringVersionIsInvalidParameter() {
        String path = "/20160918/container/images/ocid1.containerimage.oc1.iad.0.missing/actions/restore";
        for (Object version : new Object[] {"", " ", 42, List.of("v1"), true}) {
            given().contentType("application/json").body(Map.of("version", version))
                .when().post(path)
                .then().statusCode(400)
                    .header("opc-request-id", notNullValue())
                    .body("code", equalTo("InvalidParameter"));
        }
    }

    @Test
    void imageActionsAreNotFoundInMockMode() {
        String path = "/20160918/container/images/ocid1.containerimage.oc1.iad.0.missing";
        given().contentType("application/json").body(Map.of("version", "v1"))
            .when().post(path + "/actions/removeVersion")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().contentType("application/json").body(Map.of())
            .when().post(path + "/actions/restore")
            .then().statusCode(404)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("NotAuthorizedOrNotFound"));
        given().queryParam("compartmentId", compartment).queryParam("lifecycleState", "DELETED")
            .when().get("/20160918/container/images")
            .then().statusCode(200).body("items", empty());
    }

    @Test
    void configurationRoundtrip() {
        given().queryParam("compartmentId", compartment)
            .when().get("/20160918/container/configuration")
            .then().statusCode(200)
                .body("namespace", notNullValue())
                .body("isRepositoryCreatedOnFirstPush", equalTo(false));

        given().contentType("application/json").queryParam("compartmentId", compartment)
                .body(Map.of("isRepositoryCreatedOnFirstPush", true))
            .when().put("/20160918/container/configuration")
            .then().statusCode(200).body("isRepositoryCreatedOnFirstPush", equalTo(true));

        given().contentType("application/json").queryParam("compartmentId", compartment)
                .body(Map.of("isRepositoryCreatedOnFirstPush", false))
            .when().put("/20160918/container/configuration")
            .then().statusCode(200).body("isRepositoryCreatedOnFirstPush", equalTo(false));
    }

    @Test
    void invalidNameIsInvalidParameter() {
        given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "displayName", "UPPER"))
            .when().post("/20160918/container/repositories")
            .then().statusCode(400).body("code", equalTo("InvalidParameter"));
    }

    @Test
    void listWithoutCompartmentIsMissingParameter() {
        given().when().get("/20160918/container/repositories")
            .then().statusCode(400).body("code", equalTo("MissingParameter"));
    }

    @Test
    void dataPlaneIsUnavailableInMockMode() {
        given().header("Host", "iad.ocir.localhost.floci.io")
            .when().get("/v2/")
            .then().statusCode(503).body("errors[0].code", equalTo("UNAVAILABLE"));
    }

    @Test
    void dataPlaneIgnoresHostsWithoutAnOcirLabel() {
        given().when().get("/v2/")
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }

    @Test
    void tokenEndpointIssuesAToken() {
        given().when().get("/20180419/docker/token")
            .then().statusCode(200).body("token", notNullValue()).body("access_token", notNullValue());
    }

    @Test
    void aMirrorPullIsServedForTheRegistryItNamesAndOnlyForReads() {
        String manifest = "/v2/floci-local/app/manifests/v1";
        given().header("Host", "host.docker.internal:4599").queryParam("ns", "iad.ocir.localhost.floci.io:4599")
            .when().get(manifest)
            .then().statusCode(503).body("errors[0].code", equalTo("UNAVAILABLE"));
        given().header("Host", "host.docker.internal:4599").queryParam("ns", "docker.io")
            .when().get(manifest)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
        given().header("Host", "host.docker.internal:4599").queryParam("ns", "iad.ocir.localhost.floci.io:4599")
            .when().delete(manifest)
            .then().statusCode(404).body("code", equalTo("NotAuthorizedOrNotFound"));
    }
}
