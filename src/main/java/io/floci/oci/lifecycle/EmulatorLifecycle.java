package io.floci.oci.lifecycle;

import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.BannerContributor;
import io.floci.core.lifecycle.HttpStartedHook;
import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.InitializationHooksRunner;
import io.floci.core.lifecycle.LifecycleSequence;
import io.floci.core.lifecycle.LifecycleStep;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import io.floci.core.storage.PersistentPathValidator;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.Regions;
import io.floci.oci.core.common.ServiceRegistry;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.http.HttpServerStart;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Optional;

/**
 * Emulator boot and shutdown orchestration. Services own their sidecars and pollers;
 * this class only drives the generic phases: init hooks, storage load/flush, banner.
 */
@ApplicationScoped
public class EmulatorLifecycle {

    private static final Logger LOG = Logger.getLogger(EmulatorLifecycle.class);
    private static final int HTTP_PORT = 4599;
    private static final int TLS_HTTP_BACKEND_PORT = 4510;

    @ConfigProperty(name = "quarkus.application.version", defaultValue = "")
    Optional<String> appVersion = Optional.empty();

    private final ServiceRegistry serviceRegistry;
    private final EmulatorConfig config;
    private final LifecycleSequence sequence;

    @Inject
    public EmulatorLifecycle(StorageFactory storageFactory,
                             ServiceRegistry serviceRegistry,
                             EmulatorConfig config,
                             InitializationHooksRunner initializationHooksRunner,
                             InitLifecycleState initLifecycleState,
                             PersistentPathValidator persistentPathValidator,
                             Instance<ContainerTeardown> containerTeardowns,
                             Instance<BannerContributor> bannerContributors,
                             Instance<StartupHook> startupHooks,
                             Instance<HttpStartedHook> httpStartedHooks,
                             Instance<ShutdownHook> shutdownHooks) {
        this.serviceRegistry = serviceRegistry;
        this.config = config;
        this.sequence = new LifecycleSequence(LOG, storageFactory, persistentPathValidator, initializationHooksRunner,
                initLifecycleState, containerTeardowns, bannerContributors, startupHooks, httpStartedHooks,
                shutdownHooks, this::logReady);
    }

    void onStart(@Observes StartupEvent ignored) {
        LOG.infof("=== OCI Local Emulator %s Starting ===", appVersion.orElse(""));
        LOG.infof("Endpoint:  http://0.0.0.0:%d", config.port());
        LOG.infof("Region:    %s  Tenancy: %s", config.defaultRegion(), config.defaultTenancyId());
        Regions.byName(config.defaultRegion())
                .filter(region -> !region.realm().equals(config.defaultRealm()))
                .ifPresent(region -> LOG.warnf("default-realm %s does not match region %s, which"
                        + " is in realm %s: OCIDs use %s", config.defaultRealm(), region.name(),
                        region.realm(), region.realm()));
        LOG.infov("Namespace: {0}", config.defaultNamespace());
        LOG.infov("Storage:   {0}  Path: {1}", config.storage().mode(), config.storage().persistentPath());
        LOG.infov("TLS:       {0}", config.tls().enabled()
                ? "enabled (HTTPS + HTTP dual mode)" : "disabled (HTTP only)");

        sequence.start(List.of(new LifecycleStep(StartupOrder.BOOT + 30, "enabled services",
                serviceRegistry::logEnabledServices)));
    }

    void onHttpStart(@ObservesAsync HttpServerStart event) {
        int expectedPort = config.tls().enabled() ? TLS_HTTP_BACKEND_PORT : HTTP_PORT;
        if (event.config().getTcpPort() != expectedPort) {
            return;
        }
        sequence.httpStarted();
    }

    /**
     * Testcontainers-style wait strategies poll the log for a line ending in "Ready." —
     * emit it alongside the banner so such tooling works out of the box.
     */
    private void logReady() {
        LOG.info("=== OCI Local Emulator Ready ===");
        LOG.info("Ready.");
    }

    void onPreShutdown(@Observes ShutdownDelayInitiatedEvent ignored) {
        LOG.info("=== OCI Local Emulator Shutting Down ===");
        sequence.beginShutdown();
    }

    void onStop(@Observes ShutdownEvent ignored) {
        sequence.stop();
        LOG.info("=== OCI Local Emulator Stopped ===");
    }
}
