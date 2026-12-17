package io.floci.oci.core.storage;

import io.floci.core.storage.StoredServices;
import io.floci.oci.core.common.ServiceConfigAccess;
import io.floci.oci.core.common.ServiceRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/** floci-oci's stores for floci-core's persistent path check: every enabled service with storage, in its mode. */
@ApplicationScoped
public class OciStoredServices implements StoredServices {

    private final ServiceRegistry registry;
    private final ServiceConfigAccess serviceConfigAccess;

    @Inject
    public OciStoredServices(ServiceRegistry registry, ServiceConfigAccess serviceConfigAccess) {
        this.registry = registry;
        this.serviceConfigAccess = serviceConfigAccess;
    }

    @Override
    public List<StoredService> storedServices() {
        return registry.all().stream()
                .filter(descriptor -> descriptor.enabled() && descriptor.supportsStorage())
                .map(descriptor -> new StoredService(descriptor.storageKey(),
                        serviceConfigAccess.storageMode(descriptor.storageKey())))
                .toList();
    }
}
