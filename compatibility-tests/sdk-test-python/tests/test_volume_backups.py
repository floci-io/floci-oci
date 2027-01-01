"""Block volume backups validated through the real oci Python SDK."""

import oci
import pytest

from conftest import ENDPOINT, TENANCY


@pytest.fixture(scope="module")
def block_storage(sdk_config):
    return oci.core.BlockstorageClient(sdk_config, service_endpoint=ENDPOINT)


@pytest.fixture(scope="module")
def availability_domain(sdk_config):
    identity = oci.identity.IdentityClient(sdk_config, service_endpoint=ENDPOINT)
    return identity.list_availability_domains(TENANCY).data[0].name


def test_backup_and_restore_of_a_volume(block_storage, availability_domain):
    composite = oci.core.BlockstorageClientCompositeOperations(block_storage)
    volumes = []
    backup = None
    try:
        volume = composite.create_volume_and_wait_for_state(
            oci.core.models.CreateVolumeDetails(
                compartment_id=TENANCY,
                availability_domain=availability_domain,
                display_name="py-compat-volume",
                size_in_gbs=60,
            ),
            wait_for_states=["AVAILABLE"],
            waiter_kwargs={"max_interval_seconds": 1},
        ).data
        volumes.append(volume.id)

        backup = composite.create_volume_backup_and_wait_for_state(
            oci.core.models.CreateVolumeBackupDetails(volume_id=volume.id, display_name="py-compat-backup"),
            wait_for_states=["AVAILABLE", "FAULTY"],
            waiter_kwargs={"max_interval_seconds": 1},
        ).data
        assert backup.lifecycle_state == "AVAILABLE"
        assert backup.volume_id == volume.id
        assert backup.size_in_gbs == 60
        assert backup.source_type == "MANUAL"
        assert backup.type == "INCREMENTAL"
        listed = block_storage.list_volume_backups(compartment_id=TENANCY, volume_id=volume.id).data
        assert [b.id for b in listed] == [backup.id]

        renamed = block_storage.update_volume_backup(
            backup.id, oci.core.models.UpdateVolumeBackupDetails(display_name="py-compat-renamed")
        ).data
        assert renamed.display_name == "py-compat-renamed"

        restored = composite.create_volume_and_wait_for_state(
            oci.core.models.CreateVolumeDetails(
                compartment_id=TENANCY,
                availability_domain=availability_domain,
                size_in_gbs=80,
                source_details=oci.core.models.VolumeSourceFromVolumeBackupDetails(id=backup.id),
            ),
            wait_for_states=["AVAILABLE", "FAULTY"],
            waiter_kwargs={"max_interval_seconds": 1},
        ).data
        volumes.append(restored.id)
        assert restored.lifecycle_state == "AVAILABLE"
        assert restored.is_hydrated
        assert restored.size_in_gbs == 80
        assert restored.source_details.id == backup.id
    finally:
        if backup is not None:
            block_storage.delete_volume_backup(backup.id)
        for volume_id in volumes:
            block_storage.delete_volume(volume_id)
    assert block_storage.get_volume_backup(backup.id).data.lifecycle_state == "TERMINATED"
