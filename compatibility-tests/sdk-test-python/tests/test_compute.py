"""Compute instances validated through the real oci Python SDK."""

import time

import oci
import pytest

from conftest import ENDPOINT, TENANCY


@pytest.fixture(scope="module")
def compute(sdk_config):
    return oci.core.ComputeClient(sdk_config, service_endpoint=ENDPOINT)


@pytest.fixture(scope="module")
def virtual_network(sdk_config):
    return oci.core.VirtualNetworkClient(sdk_config, service_endpoint=ENDPOINT)


@pytest.fixture(scope="module")
def block_storage(sdk_config):
    return oci.core.BlockstorageClient(sdk_config, service_endpoint=ENDPOINT)


def wait_for_state(compute, instance_id, state, timeout=600):
    deadline = time.time() + timeout
    instance = compute.get_instance(instance_id).data
    while instance.lifecycle_state != state and time.time() < deadline:
        time.sleep(2)
        instance = compute.get_instance(instance_id).data
    return instance


def test_images_and_shapes_are_bare_lists(compute):
    images = compute.list_images(TENANCY, operating_system="Oracle Linux", operating_system_version="9").data
    assert [image.operating_system_version for image in images] == ["9"]
    shapes = compute.list_shapes(TENANCY).data
    assert "VM.Standard.E4.Flex" in [shape.shape for shape in shapes]


def test_instance_lifecycle(compute, virtual_network, block_storage, identity, network):
    availability_domain = identity.list_availability_domains(TENANCY).data[0].name
    image_id = compute.list_images(TENANCY, operating_system="Oracle Linux", operating_system_version="9").data[0].id
    launched = compute.launch_instance(
        oci.core.models.LaunchInstanceDetails(
            compartment_id=TENANCY,
            availability_domain=availability_domain,
            display_name="py-sdk-instance",
            shape="VM.Standard.E4.Flex",
            shape_config=oci.core.models.LaunchInstanceShapeConfigDetails(ocpus=1, memory_in_gbs=2),
            source_details=oci.core.models.InstanceSourceViaImageDetails(image_id=image_id),
            create_vnic_details=oci.core.models.CreateVnicDetails(subnet_id=network["subnet_id"],
                                                                  assign_public_ip=False),
            launch_volume_attachments=[
                oci.core.models.LaunchAttachParavirtualizedVolumeDetails(
                    display_name="py-sdk-launch-volume-attachment",
                    launch_create_volume_details=oci.core.models.LaunchCreateVolumeFromAttributes(
                        size_in_gbs=50,
                        display_name="py-sdk-launch-volume",
                    ),
                )
            ],
            metadata={"ssh_authorized_keys": "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHf1oCi6xaRyEY4sgbTVdgDkPVYvpOOUW4Ne4QGbVD5l py"},
        )
    )
    instance_id = launched.data.id
    launch_volume_id = None
    try:
        assert launched.headers["etag"]
        assert launched.headers["opc-work-request-id"]
        assert wait_for_state(compute, instance_id, "RUNNING").lifecycle_state == "RUNNING"

        volume_attachments = compute.list_volume_attachments(TENANCY, instance_id=instance_id).data
        assert len(volume_attachments) == 1
        assert volume_attachments[0].lifecycle_state == "ATTACHED"
        assert volume_attachments[0].is_volume_created_during_launch is True
        launch_volume_id = volume_attachments[0].volume_id

        attachments = compute.list_vnic_attachments(TENANCY, instance_id=instance_id).data
        assert [attachment.lifecycle_state for attachment in attachments] == ["ATTACHED"]
        vnic = virtual_network.get_vnic(attachments[0].vnic_id).data
        assert vnic.is_primary
        assert vnic.private_ip

        stopped = compute.instance_action(instance_id, "STOP").data
        assert stopped.lifecycle_state in ("STOPPING", "STOPPED")
        assert wait_for_state(compute, instance_id, "STOPPED", 120).lifecycle_state == "STOPPED"
    finally:
        terminated = compute.terminate_instance(instance_id, preserve_data_volumes_created_at_launch=False)
        assert terminated.headers["opc-work-request-id"]
    assert wait_for_state(compute, instance_id, "TERMINATED", 120).lifecycle_state == "TERMINATED"
    assert launch_volume_id is not None
    assert block_storage.get_volume(launch_volume_id).data.lifecycle_state == "TERMINATED"
