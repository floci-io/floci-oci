"""Network Load Balancer management plane validated through the real oci Python SDK."""

import oci
import pytest

from conftest import ENDPOINT, TENANCY

models = oci.network_load_balancer.models


@pytest.fixture(scope="module")
def network_load_balancer(sdk_config):
    return oci.network_load_balancer.NetworkLoadBalancerClient(sdk_config, service_endpoint=ENDPOINT)


def test_catalogs_are_listed(network_load_balancer):
    policies = network_load_balancer.list_network_load_balancers_policies().data.items
    protocols = network_load_balancer.list_network_load_balancers_protocols().data.items
    assert policies == ["TWO_TUPLE", "THREE_TUPLE", "FIVE_TUPLE"]
    assert "TCP_AND_UDP" in protocols


def test_network_load_balancer_lifecycle(network_load_balancer, network):
    created = network_load_balancer.create_network_load_balancer(
        models.CreateNetworkLoadBalancerDetails(
            compartment_id=TENANCY,
            display_name="py-compat-nlb",
            subnet_id=network["subnet_id"],
        )
    )
    nlb_id = created.data.id

    # Every check sits inside the try, so a failure still deletes the network load balancer it created.
    try:
        work_request = network_load_balancer.get_work_request(created.headers["opc-work-request-id"]).data
        assert work_request.status == "SUCCEEDED"
        assert work_request.operation_type == "CREATE_NETWORK_LOAD_BALANCER"
        assert [(r.action_type, r.identifier) for r in work_request.resources] == [("CREATED", nlb_id)]

        network_load_balancer.create_backend_set(
            nlb_id,
            models.CreateBackendSetDetails(
                name="dns",
                policy="THREE_TUPLE",
                health_checker=models.HealthCheckerDetails(
                    protocol="DNS",
                    port=53,
                    dns=models.DnsHealthCheckerDetails(domain_name="example.com"),
                ),
            ),
        )
        network_load_balancer.create_backend(
            nlb_id, models.CreateBackendDetails(ip_address="10.0.0.3", port=53), "dns"
        )
        network_load_balancer.create_listener(
            nlb_id,
            models.CreateListenerDetails(
                name="dns", default_backend_set_name="dns", port=53, protocol="TCP_AND_UDP"
            ),
        )

        nlb = network_load_balancer.get_network_load_balancer(nlb_id).data
        assert nlb.lifecycle_state == "ACTIVE"
        assert nlb.is_private is True
        assert nlb.listeners["dns"].udp_idle_timeout == 120
        assert nlb.backend_sets["dns"].health_checker.dns.rcodes == ["NOERROR"]
        assert network_load_balancer.get_backend(nlb_id, "dns", "10.0.0.3:53").data.weight == 1
        assert [item.name for item in network_load_balancer.list_backends(nlb_id, "dns").data.items] == ["10.0.0.3:53"]
        # 10.0.0.3 answers nothing: UNKNOWN until its first health check, CRITICAL after.
        assert network_load_balancer.get_backend_set_health(nlb_id, "dns").data.status in ("UNKNOWN", "CRITICAL")
        assert nlb_id in [
            item.id
            for item in network_load_balancer.list_network_load_balancers(compartment_id=TENANCY).data.items
        ]

        with pytest.raises(oci.exceptions.ServiceError) as in_use:
            network_load_balancer.delete_backend_set(nlb_id, "dns")
        assert in_use.value.status == 409
    finally:
        deleted = network_load_balancer.delete_network_load_balancer(nlb_id)
        assert network_load_balancer.get_work_request(deleted.headers["opc-work-request-id"]).data.status == "SUCCEEDED"
    assert network_load_balancer.get_network_load_balancer(nlb_id).data.lifecycle_state == "DELETED"
