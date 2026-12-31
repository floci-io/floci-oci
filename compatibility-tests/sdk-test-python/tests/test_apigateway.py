"""API Gateway gateways, deployments and the data plane, validated through the real oci Python SDK."""

import urllib.error
import urllib.request

import oci
import pytest

from conftest import ENDPOINT, TENANCY


@pytest.fixture(scope="module")
def gateways(sdk_config):
    return oci.apigateway.GatewayClient(sdk_config, service_endpoint=ENDPOINT)


@pytest.fixture(scope="module")
def deployments(sdk_config):
    return oci.apigateway.DeploymentClient(sdk_config, service_endpoint=ENDPOINT)


@pytest.fixture(scope="module")
def work_requests(sdk_config):
    return oci.apigateway.WorkRequestsClient(sdk_config, service_endpoint=ENDPOINT)


def guarded_route():
    """A route that needs a header and renames one of its answer's."""
    models = oci.apigateway.models
    return models.ApiSpecificationRoute(
        path="/guarded",
        methods=["GET"],
        backend=models.StockResponseBackend(
            status=200, body="in", headers=[models.HeaderFieldSpecification(name="X-Old", value="1")]
        ),
        request_policies=models.ApiSpecificationRouteRequestPolicies(
            header_validations=models.HeaderValidationRequestPolicy(
                headers=[models.HeaderValidationItem(name="X-Username", required=True)]
            )
        ),
        response_policies=models.ApiSpecificationRouteResponsePolicies(
            header_transformations=models.HeaderTransformationPolicy(
                rename_headers=models.RenameHeaderPolicy(
                    items=[models.RenameHeaderPolicyItem(_from="X-Old", to="X-New")]
                )
            )
        ),
    )


def test_gateway_and_deployment_lifecycle(gateways, deployments, work_requests, network):
    created = gateways.create_gateway(
        oci.apigateway.models.CreateGatewayDetails(
            compartment_id=TENANCY,
            endpoint_type="PUBLIC",
            subnet_id=network["subnet_id"],
            display_name="py-compat-gateway",
        )
    )
    gateway = created.data
    assert gateway.lifecycle_state == "ACTIVE"
    assert gateway.hostname.endswith(".apigateway.us-ashburn-1.oci.localhost.floci.io")
    assert gateway.ip_addresses[0].ip_address == "127.0.0.1"
    assert created.headers["etag"]

    work_request = work_requests.get_work_request(created.headers["opc-work-request-id"]).data
    assert work_request.status == "SUCCEEDED"
    assert [r.identifier for r in work_request.resources if "gateway" in r.entity_type.lower()] == [gateway.id]

    deployment = None
    try:
        specification = oci.apigateway.models.ApiSpecification(
            routes=[
                oci.apigateway.models.ApiSpecificationRoute(
                    path="/hello",
                    methods=["GET"],
                    backend=oci.apigateway.models.StockResponseBackend(status=200, body="hello from python"),
                ),
                guarded_route(),
            ]
        )
        deployment = deployments.create_deployment(
            oci.apigateway.models.CreateDeploymentDetails(
                gateway_id=gateway.id,
                compartment_id=TENANCY,
                path_prefix="/py",
                specification=specification,
            )
        ).data
        assert deployment.lifecycle_state == "ACTIVE"
        assert gateway.hostname in deployment.endpoint
        assert deployment.endpoint.endswith("/py")
        fetched = deployments.get_deployment(deployment.id).data
        backend = fetched.specification.routes[0].backend
        assert isinstance(backend, oci.apigateway.models.StockResponseBackend)
        assert backend.body == "hello from python"

        listed = deployments.list_deployments(compartment_id=TENANCY, gateway_id=gateway.id).data
        assert [summary.id for summary in listed.items] == [deployment.id]
        assert gateway.id in [summary.id for summary in
                              gateways.list_gateways(compartment_id=TENANCY).data.items]

        request = urllib.request.Request(ENDPOINT + "/py/hello", headers={"Host": gateway.hostname})
        with urllib.request.urlopen(request, timeout=10) as answer:
            assert answer.status == 200
            assert answer.read().decode("utf-8") == "hello from python"

        guarded = urllib.request.Request(ENDPOINT + "/py/guarded", headers={"Host": gateway.hostname})
        with pytest.raises(urllib.error.HTTPError) as refused:
            urllib.request.urlopen(guarded, timeout=10)
        assert refused.value.code == 400
        guarded.add_header("X-Username", "ana")
        with urllib.request.urlopen(guarded, timeout=10) as answer:
            assert answer.headers["X-New"] == "1"
            assert answer.headers["X-Old"] is None
    finally:
        if deployment is not None:
            deployments.delete_deployment(deployment.id)
            assert deployments.get_deployment(deployment.id).data.lifecycle_state == "DELETED"
        gateways.delete_gateway(gateway.id)
    assert gateways.get_gateway(gateway.id).data.lifecycle_state == "DELETED"


def test_unknown_gateway_is_not_found(gateways):
    with pytest.raises(oci.exceptions.ServiceError) as raised:
        gateways.get_gateway("ocid1.apigateway.oc1.iad.doesnotexist")
    assert raised.value.status == 404
    assert raised.value.code == "NotAuthorizedOrNotFound"
