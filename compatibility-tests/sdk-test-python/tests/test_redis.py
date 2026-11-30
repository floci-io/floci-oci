"""OCI Cache clusters validated through the real oci Python SDK."""

import time

import oci
import pytest

from conftest import ENDPOINT, TENANCY


@pytest.fixture(scope="module")
def clusters(sdk_config):
    return oci.redis.RedisClusterClient(sdk_config, service_endpoint=ENDPOINT)


def wait_for_work_request(clusters, work_request_id, timeout=300):
    """Polls until the work request carries time_finished, as Terraform's wait does."""
    deadline = time.time() + timeout
    work_request = clusters.get_work_request(work_request_id).data
    while work_request.time_finished is None and time.time() < deadline:
        time.sleep(1)
        work_request = clusters.get_work_request(work_request_id).data
    return work_request


def test_cluster_lifecycle(clusters, network):
    created = clusters.create_redis_cluster(
        oci.redis.models.CreateRedisClusterDetails(
            compartment_id=TENANCY,
            display_name="py-compat-cache",
            node_count=2,
            node_memory_in_gbs=2.0,
            software_version="VALKEY_7_2",
            subnet_id=network["subnet_id"],
        )
    )
    cluster_id = created.data.id
    try:
        assert created.headers["opc-work-request-id"]
        assert created.headers["etag"]

        work_request = wait_for_work_request(clusters, created.headers["opc-work-request-id"])
        assert work_request.status == "SUCCEEDED"
        assert work_request.operation_type == "CREATE_REDIS_CLUSTER"
        resource = work_request.resources[0]
        assert "cluster" in resource.entity_type.lower()
        assert resource.action_type == "CREATED"
        assert resource.identifier == cluster_id

        cluster = clusters.get_redis_cluster(cluster_id).data
        assert cluster.lifecycle_state == "ACTIVE"
        assert cluster.cluster_mode == "NONSHARDED"
        assert cluster.primary_fqdn
        assert len(cluster.node_collection.items) == 2

        listed = clusters.list_redis_clusters(compartment_id=TENANCY, display_name="py-compat-cache").data
        assert [summary.id for summary in listed.items] == [cluster_id]

        nodes = clusters.list_redis_cluster_nodes(cluster_id).data
        assert {node.redis_cluster_id for node in nodes.items} == {cluster_id}

        update = clusters.update_redis_cluster(
            cluster_id, oci.redis.models.UpdateRedisClusterDetails(node_count=3)
        )
        assert wait_for_work_request(clusters, update.headers["opc-work-request-id"]).status == "SUCCEEDED"
        assert clusters.get_redis_cluster(cluster_id).data.node_count == 3
    finally:
        delete = clusters.delete_redis_cluster(cluster_id)
        wait_for_work_request(clusters, delete.headers["opc-work-request-id"])

    with pytest.raises(oci.exceptions.ServiceError) as missing:
        clusters.get_redis_cluster(cluster_id)
    assert missing.value.status == 404
    assert missing.value.code == "NotAuthorizedOrNotFound"


def test_unknown_software_version_is_invalid_parameter(clusters, network):
    with pytest.raises(oci.exceptions.ServiceError) as error:
        clusters.create_redis_cluster(
            oci.redis.models.CreateRedisClusterDetails(
                compartment_id=TENANCY,
                display_name="py-compat-bad",
                node_count=1,
                node_memory_in_gbs=2.0,
                software_version="VALKEY_9_9",
                subnet_id=network["subnet_id"],
            )
        )
    assert error.value.status == 400
    assert error.value.code == "InvalidParameter"
