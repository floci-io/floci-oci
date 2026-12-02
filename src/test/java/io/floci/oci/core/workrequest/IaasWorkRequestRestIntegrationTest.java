package io.floci.oci.core.workrequest;

import io.floci.oci.testing.TestCompartments;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

/** ListWorkRequestErrors and ListWorkRequestLogs on the core work-request paths (oci-go-sdk/workrequests). */
@QuarkusTest
class IaasWorkRequestRestIntegrationTest {

    @Test
    void errorsAndLogsAreBareArrays() {
        String compartment = TestCompartments.create("itiaaswr");
        String target = TestCompartments.create("itiaaswrtarget");
        String vcnId = given().contentType("application/json")
                .body(Map.of("compartmentId", compartment, "cidrBlocks", List.of("10.81.0.0/16")))
            .when().post("/20160918/vcns")
            .then().statusCode(200).extract().path("id");
        String workRequestId = given().contentType("application/json")
                .body(Map.of("compartmentId", target))
            .when().post("/20160918/vcns/" + vcnId + "/actions/changeCompartment")
            .then().statusCode(202).extract().header("opc-work-request-id");

        given().when().get("/20160918/workRequests/" + workRequestId + "/errors")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("$", hasSize(0));
        given().queryParam("sortOrder", "DESC").when().get("/20160918/workRequests/" + workRequestId + "/logs")
            .then().statusCode(200)
                .header("opc-request-id", notNullValue())
                .body("$", hasSize(0));
    }

    @Test
    void errorsOfAnUnknownWorkRequestAreNotFound() {
        given().when().get("/20160918/workRequests/ocid1.coreservicesworkrequest.oc1..nope/errors")
            .then().statusCode(404)
                .header("opc-request-id", notNullValue())
                .body("code", equalTo("NotAuthorizedOrNotFound"));
    }
}
