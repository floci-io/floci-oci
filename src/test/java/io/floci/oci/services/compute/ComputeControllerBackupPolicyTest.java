package io.floci.oci.services.compute;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.mockito.Mockito.*;

/** The records behind the API are not visible over REST, so the wiring is checked here. */
class ComputeControllerBackupPolicyTest {

    private final ComputeService service = mock(ComputeService.class);
    private final VolumeBackupPolicyService backupPolicies = mock(VolumeBackupPolicyService.class);
    private final ComputeController controller = new ComputeController(service, backupPolicies, null, null, null);

    @Test
    void deletingAVolumeDropsItsAssignmentRecord() {
        controller.deleteVolume("ocid1.volume.oc1.iad.x", null);

        InOrder order = inOrder(service, backupPolicies);
        order.verify(service).deleteVolume("ocid1.volume.oc1.iad.x", null);
        order.verify(backupPolicies).forgetTerminated();
    }

    @Test
    void deletingABootVolumeDropsItsAssignmentRecord() {
        controller.deleteBootVolume("ocid1.bootvolume.oc1.iad.x", null);

        InOrder order = inOrder(service, backupPolicies);
        order.verify(service).deleteBootVolume("ocid1.bootvolume.oc1.iad.x", null);
        order.verify(backupPolicies).forgetTerminated();
    }
}
