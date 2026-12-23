package io.floci.oci.core.storage;

import io.floci.core.storage.StorageFactory;
import io.floci.core.storage.StoreScoping;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.tenancy.TenancyRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.jboss.logging.Logger;

import java.util.Set;

/**
 * Produces floci-core's {@link StorageFactory}, which is not a bean of its own, from floci-oci's
 * configuration. Every store it creates is a {@link TenancyAwareStorageBackend} partitioned by
 * the tenancy OCID of the calling credential: {@link StorageFactory#create} returns a regional
 * store, partitioned by {@code <tenancy>:<region>}, so resources in one region are invisible from
 * another, as on real OCI; {@link StorageFactory#createGlobal} returns a store partitioned by
 * tenancy only, for resources that exist in every region of the realm (Identity's compartments,
 * users and policies). Entries a regional store held before region partitioning are moved into
 * the default region, once per file and again after every reload.
 *
 * <p>{@code EmulatorLifecycle} drives the factory's load, flush and shutdown; the disposer
 * releases the data directory when the application stops without a graceful shutdown.
 */
@ApplicationScoped
public class StorageFactoryProducer {

    private static final Logger LOG = Logger.getLogger(StorageFactoryProducer.class);

    @Produces
    @Singleton
    public StorageFactory storageFactory(EmulatorConfig config, OciContext ociContext) {
        String defaultTenancy = config.defaultTenancyId();
        String defaultRegion = config.defaultRegion();
        StoreScoping regional = (backend, file) -> TenancyAwareStorageBackend.partitioned(backend,
                () -> TenancyAwareStorageBackend.regionalPartition(ociContext.tenancyId(), ociContext.region()),
                TenancyAwareStorageBackend.regionalPartition(defaultTenancy, defaultRegion));
        StoreScoping global = (backend, file) -> TenancyAwareStorageBackend.partitioned(backend,
                ociContext::tenancyId, defaultTenancy);
        return new StorageFactory(new EmulatorStorageSettings(config),
                regional.onCreate((factory, view, file) -> factory.afterLoad(() -> migrateToDefaultRegion(
                        (TenancyAwareStorageBackend<?>) view, file.fileName(), defaultTenancy, defaultRegion,
                        TenancyRegistry.savedHomeRegions(factory)))),
                global);
    }

    void releaseDataDirectory(@Disposes StorageFactory storageFactory) {
        storageFactory.releaseDataDirectory();
    }

    private static void migrateToDefaultRegion(TenancyAwareStorageBackend<?> backend, String fileName,
                                               String defaultTenancy, String defaultRegion,
                                               Set<String> homeRegions) {
        int moved = backend.migrateToRegion(defaultTenancy, defaultRegion, homeRegions);
        if (moved > 0) {
            backend.flush();
            LOG.infov("Moved {0} {1} entries into region {2}", moved, fileName, defaultRegion);
        }
    }
}
