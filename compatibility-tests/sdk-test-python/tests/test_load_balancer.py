"""Load Balancer management plane validated through the real oci Python SDK."""

import oci
import pytest

from conftest import ENDPOINT, TENANCY


@pytest.fixture(scope="module")
def load_balancer(sdk_config):
    return oci.load_balancer.LoadBalancerClient(sdk_config, service_endpoint=ENDPOINT)


def test_catalogs_are_listed(load_balancer):
    assert "flexible" in [shape.name for shape in load_balancer.list_shapes(compartment_id=TENANCY).data]
    assert "ROUND_ROBIN" in [policy.name for policy in load_balancer.list_policies(compartment_id=TENANCY).data]
    assert "HTTP" in [protocol.name for protocol in load_balancer.list_protocols(compartment_id=TENANCY).data]


def test_load_balancer_lifecycle(load_balancer, network):
    created = load_balancer.create_load_balancer(
        oci.load_balancer.models.CreateLoadBalancerDetails(
            compartment_id=TENANCY,
            display_name="py-compat-lb",
            shape_name="flexible",
            shape_details=oci.load_balancer.models.ShapeDetails(
                minimum_bandwidth_in_mbps=10, maximum_bandwidth_in_mbps=100
            ),
            subnet_ids=[network["subnet_id"]],
        )
    )
    work_request = load_balancer.get_work_request(created.headers["opc-work-request-id"]).data
    assert work_request.lifecycle_state == "SUCCEEDED"
    load_balancer_id = work_request.load_balancer_id

    # Every check sits inside the try, so a failure still deletes the load balancer it created.
    try:
        load_balancer.create_backend_set(
            oci.load_balancer.models.CreateBackendSetDetails(
                name="web",
                policy="ROUND_ROBIN",
                health_checker=oci.load_balancer.models.HealthCheckerDetails(protocol="TCP", port=8080),
            ),
            load_balancer_id,
        )
        load_balancer.create_backend(
            oci.load_balancer.models.CreateBackendDetails(ip_address="10.0.0.3", port=8080),
            load_balancer_id,
            "web",
        )
        load_balancer.create_listener(
            oci.load_balancer.models.CreateListenerDetails(
                name="tcp", default_backend_set_name="web", port=443, protocol="TCP"
            ),
            load_balancer_id,
        )

        lb = load_balancer.get_load_balancer(load_balancer_id).data
        assert lb.lifecycle_state == "ACTIVE"
        assert lb.listeners["tcp"].port == 443
        assert [backend.name for backend in lb.backend_sets["web"].backends] == ["10.0.0.3:8080"]
        assert load_balancer.get_backend(load_balancer_id, "web", "10.0.0.3:8080").data.weight == 1
        # 10.0.0.3 answers nothing: UNKNOWN until its first health check, CRITICAL after.
        assert load_balancer.get_backend_set_health(load_balancer_id, "web").data.status in ("UNKNOWN", "CRITICAL")
        assert load_balancer_id in [
            summary.id for summary in load_balancer.list_load_balancers(compartment_id=TENANCY).data
        ]
    finally:
        deleted = load_balancer.delete_load_balancer(load_balancer_id)
        assert load_balancer.get_work_request(deleted.headers["opc-work-request-id"]).data.lifecycle_state == "SUCCEEDED"
    assert load_balancer.get_load_balancer(load_balancer_id).data.lifecycle_state == "DELETED"
