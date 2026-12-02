package io.floci.oci.services.compute;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.networking.NetworkKind;
import io.floci.oci.services.networking.NetworkingService;
import io.floci.oci.services.networking.model.StoredNetworkResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * What Compute reads back from the Networking service about an instance's VNIC: the private IP
 * it was given, and the {@code /vnics/} view of the metadata service. Empty when Networking is not
 * deployed or does not hold the VNIC. Runs in the instance's request context, since VNICs live in
 * the partition of their tenancy and region.
 */
@ApplicationScoped
public class ComputeVnics {

    private final Instance<NetworkingService> networking;

    @Inject
    public ComputeVnics(Instance<NetworkingService> networking) {
        this.networking = networking;
    }

    String privateIp(String vnicId) {
        return vnic(vnicId).map(vnic -> vnic.getAttributes().get("privateIp"))
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .orElse(null);
    }

    /**
     * One entry of {@code /opc/v2/vnics/}: the field names are inferred from Oracle's instance
     * metadata documentation, which local/oracle does not snapshot.
     */
    Map<String, Object> metadata(String vnicId) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("vnicId", vnicId);
        Optional<StoredNetworkResource> found = vnic(vnicId);
        if (found.isEmpty()) {
            return json;
        }
        Map<String, Object> a = found.get().getAttributes();
        json.put("privateIp", a.get("privateIp"));
        json.put("vlanTag", 0);
        json.put("macAddr", a.get("macAddress"));
        Optional<StoredNetworkResource> subnet = resource(NetworkKind.SUBNET, String.valueOf(a.get("subnetId")));
        subnet.ifPresent(s -> {
            json.put("virtualRouterIp", s.getAttributes().get("virtualRouterIp"));
            json.put("subnetCidrBlock", s.getAttributes().get("cidrBlock"));
        });
        return json;
    }

    private Optional<StoredNetworkResource> vnic(String vnicId) {
        return resource(NetworkKind.VNIC, vnicId);
    }

    private Optional<StoredNetworkResource> resource(NetworkKind kind, String id) {
        if (id == null || !networking.isResolvable()) {
            return Optional.empty();
        }
        try {
            return Optional.of(networking.get().get(kind, id));
        } catch (OciException expected) {
            // Not found: Networking is disabled or the resource is gone, which callers treat as unknown.
            return Optional.empty();
        }
    }
}
