package io.floci.oci.compat;

import com.oracle.bmc.core.ComputeClient;
import com.oracle.bmc.core.VirtualNetworkClient;
import com.oracle.bmc.core.model.CreateVnicDetails;
import com.oracle.bmc.core.model.Image;
import com.oracle.bmc.core.model.Instance;
import com.oracle.bmc.core.model.InstanceSourceViaImageDetails;
import com.oracle.bmc.core.model.LaunchInstanceDetails;
import com.oracle.bmc.core.model.LaunchInstanceShapeConfigDetails;
import com.oracle.bmc.core.model.Shape;
import com.oracle.bmc.core.model.VnicAttachment;
import com.oracle.bmc.core.model.Vnic;
import com.oracle.bmc.core.requests.GetInstanceRequest;
import com.oracle.bmc.core.requests.GetVnicRequest;
import com.oracle.bmc.core.requests.InstanceActionRequest;
import com.oracle.bmc.core.requests.LaunchInstanceRequest;
import com.oracle.bmc.core.requests.ListImagesRequest;
import com.oracle.bmc.core.requests.ListShapesRequest;
import com.oracle.bmc.core.requests.ListVnicAttachmentsRequest;
import com.oracle.bmc.core.requests.TerminateInstanceRequest;
import com.oracle.bmc.core.responses.LaunchInstanceResponse;
import com.oracle.bmc.identity.IdentityClient;
import com.oracle.bmc.identity.requests.ListAvailabilityDomainsRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;

/** Validates Compute against the real oci-java-sdk: images, shapes, launch, VNIC, stop, terminate. */
class ComputeCompatibilityTest {

    private static ComputeClient compute;

    @BeforeAll
    static void setUp() {
        compute = EmulatorFixture.compute();
    }

    @AfterAll
    static void tearDown() {
        compute.close();
    }

    @Test
    void imagesAndShapesAreBareLists() {
        List<Image> images = compute.listImages(ListImagesRequest.builder().compartmentId(TENANCY)
                .operatingSystem("Oracle Linux").operatingSystemVersion("9").build()).getItems();
        assertThat(images).extracting(Image::getOperatingSystemVersion).containsExactly("9");
        List<Shape> shapes = compute.listShapes(ListShapesRequest.builder().compartmentId(TENANCY).build()).getItems();
        assertThat(shapes).extracting(Shape::getShape).contains("VM.Standard.E4.Flex", "VM.Standard.A1.Flex");
    }

    @Test
    void instanceLifecycle() throws Exception {
        String availabilityDomain;
        try (IdentityClient identity = EmulatorFixture.identity()) {
            availabilityDomain = identity.listAvailabilityDomains(ListAvailabilityDomainsRequest.builder()
                    .compartmentId(TENANCY).build()).getItems().get(0).getName();
        }
        String subnetId = CompatNetworks.create(TENANCY, "java-compute").subnetId();
        String imageId = compute.listImages(ListImagesRequest.builder().compartmentId(TENANCY)
                .operatingSystem("Oracle Linux").operatingSystemVersion("9").build()).getItems().get(0).getId();
        LaunchInstanceResponse launched = compute.launchInstance(LaunchInstanceRequest.builder()
                .launchInstanceDetails(LaunchInstanceDetails.builder()
                        .compartmentId(TENANCY)
                        .availabilityDomain(availabilityDomain)
                        .displayName("java-sdk-instance")
                        .shape("VM.Standard.E4.Flex")
                        .shapeConfig(LaunchInstanceShapeConfigDetails.builder().ocpus(1f).memoryInGBs(2f).build())
                        .sourceDetails(InstanceSourceViaImageDetails.builder().imageId(imageId).build())
                        .createVnicDetails(CreateVnicDetails.builder().subnetId(subnetId).assignPublicIp(false).build())
                        .metadata(Map.of("ssh_authorized_keys", "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHf1oCi6xaRyEY4sgbTVdgDkPVYvpOOUW4Ne4QGbVD5l java"))
                        .build())
                .build());
        String id = launched.getInstance().getId();
        try {
            assertThat(launched.getEtag()).isNotBlank();
            assertThat(launched.getOpcWorkRequestId()).isNotBlank();
            assertThat(launched.getInstance().getShapeConfig().getMemoryInGBs()).isEqualTo(2f);
            assertThat(awaitState(id, Instance.LifecycleState.Running).getLifecycleState())
                    .isEqualTo(Instance.LifecycleState.Running);

            List<VnicAttachment> attachments = compute.listVnicAttachments(ListVnicAttachmentsRequest.builder()
                    .compartmentId(TENANCY).instanceId(id).build()).getItems();
            assertThat(attachments).extracting(VnicAttachment::getLifecycleState)
                    .containsExactly(VnicAttachment.LifecycleState.Attached);
            try (VirtualNetworkClient network = EmulatorFixture.virtualNetwork()) {
                Vnic vnic = network.getVnic(GetVnicRequest.builder().vnicId(attachments.get(0).getVnicId()).build())
                        .getVnic();
                assertThat(vnic.getIsPrimary()).isTrue();
                assertThat(vnic.getSubnetId()).isEqualTo(subnetId);
                assertThat(vnic.getPrivateIp()).isNotBlank();
            }

            compute.instanceAction(InstanceActionRequest.builder().instanceId(id)
                    .action("STOP").build());
            assertThat(awaitState(id, Instance.LifecycleState.Stopped).getLifecycleState())
                    .isEqualTo(Instance.LifecycleState.Stopped);
        } finally {
            assertThat(compute.terminateInstance(TerminateInstanceRequest.builder().instanceId(id).build())
                    .getOpcWorkRequestId()).isNotBlank();
        }
        assertThat(awaitState(id, Instance.LifecycleState.Terminated).getLifecycleState())
                .isEqualTo(Instance.LifecycleState.Terminated);
    }

    private static Instance awaitState(String id, Instance.LifecycleState state) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofMinutes(10));
        Instance instance = compute.getInstance(GetInstanceRequest.builder().instanceId(id).build()).getInstance();
        while (instance.getLifecycleState() != state && Instant.now().isBefore(deadline)) {
            Thread.sleep(2000);
            instance = compute.getInstance(GetInstanceRequest.builder().instanceId(id).build()).getInstance();
        }
        return instance;
    }
}
