package io.floci.oci.services.compute;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.BackendTargets;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.PartitionRunner;
import io.floci.oci.core.common.RequestContextPropagation;
import io.floci.oci.services.compute.model.StoredInstance;
import io.floci.oci.services.networking.NetworkingService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Finds the instance behind an instance or private IP OCID. It is reached at its container, which is not where
 * its VNIC says: an instance without a container, and a private IP no instance has, answer with the address in
 * the VCN.
 */
@ApplicationScoped
public class ComputeBackendTargets implements BackendTargets {

    private static final String INSTANCE = "instance";
    private static final String PRIVATE_IP = "privateip";

    private final EmulatorConfig config;
    private final ComputeService compute;
    private final NetworkingService networking;
    private final PartitionRunner partitions;

    @Inject
    public ComputeBackendTargets(EmulatorConfig config, ComputeService compute, NetworkingService networking,
                                 RequestContextPropagation partitions) {
        this.config = config;
        this.compute = compute;
        this.networking = networking;
        this.partitions = partitions::runAs;
    }

    @Override
    public void requireTarget(String tenancyId, String region, String targetId) {
        boolean known = switch (kind(targetId)) {
            case INSTANCE -> !config.services().compute().enabled()
                    || instance(tenancyId, region, targetId).isPresent();
            case PRIVATE_IP -> !config.services().networking().enabled() || privateIp(targetId).isPresent();
            default -> false;
        };
        if (!known) {
            throw OciException.relatedResourceNotAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: " + targetId);
        }
    }

    @Override
    public Optional<String> address(String tenancyId, String region, String targetId) {
        if (INSTANCE.equals(kind(targetId))) {
            return instance(tenancyId, region, targetId).flatMap(ComputeBackendTargets::address);
        }
        AtomicReference<Optional<Map<String, Object>>> found = new AtomicReference<>(Optional.empty());
        partitions.runAs(tenancyId, region, () -> found.set(privateIp(targetId)));
        return found.get().flatMap(ip -> Optional.ofNullable(ip.get("vnicId"))
                .flatMap(vnicId -> compute.liveInstanceOfVnic(tenancyId, vnicId.toString()))
                .map(StoredInstance::getContainerIp)
                .or(() -> Optional.ofNullable(ip.get("ipAddress")).map(Object::toString)));
    }

    private static Optional<String> address(StoredInstance instance) {
        return Optional.ofNullable(instance.getContainerIp()).or(() -> Optional.ofNullable(instance.getPrivateIp()));
    }

    private Optional<StoredInstance> instance(String tenancyId, String region, String instanceId) {
        return compute.liveInstance(tenancyId, instanceId).filter(instance -> region.equals(instance.getRegion()));
    }

    private Optional<Map<String, Object>> privateIp(String privateIpId) {
        try {
            return Optional.of(networking.getPrivateIp(privateIpId).getAttributes());
        } catch (OciException notFound) {
            return Optional.empty();
        }
    }

    private static String kind(String targetId) {
        return Ocids.parse(targetId).map(Ocids.Ocid::resourceType).orElse("");
    }
}
