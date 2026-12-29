package io.floci.oci.services.psql;

import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.NetworkReferences;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.oci.core.tls.CertificateGenerator;
import io.floci.oci.core.tls.CertificateGenerator.GeneratedCertificate;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.psql.model.StoredBackup;
import io.floci.oci.services.psql.model.StoredDbSystem;
import io.floci.oci.services.vault.VaultSecretsService;
import io.floci.oci.services.vault.model.StoredVaultSecret;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PsqlServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..psqltesttenancy";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..psqltestcompartment";
    private static final String PASSWORD = "BEstrO0ng_#11";

    private EmulatorConfig config;
    private InMemoryStorage<String, StoredDbSystem> systems;
    private WorkRequestService workRequests;
    private PsqlContainerManager containers;
    private VaultSecretsService vaultSecrets;
    private MutableClock clock;
    private CertificateGenerator certificates;
    private PsqlConfigurationsService configurations;
    private PsqlBackupsService backups;
    private PsqlService mock;
    private PsqlService real;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        lenient().when(config.services().psql().basePort()).thenReturn(15432);
        lenient().when(config.services().psql().readyTimeoutSeconds()).thenReturn(120);
        systems = new InMemoryStorage<>();
        workRequests = new WorkRequestService(new InMemoryStorage<>(), config);
        vaultSecrets = mock(VaultSecretsService.class);
        clock = new MutableClock();
        // The real generator needs the BouncyCastle provider, which only the running emulator installs.
        certificates = mock(CertificateGenerator.class);
        lenient().when(certificates.generateSelfSignedCertificate(any(), any(), any()))
                .thenReturn(new GeneratedCertificate("-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----\n",
                        "-----BEGIN PRIVATE KEY-----\ntest\n-----END PRIVATE KEY-----\n", "1",
                        Instant.EPOCH, Instant.EPOCH, "CN=test", "CN=test", "SHA256withRSA"));

        containers = mock(PsqlContainerManager.class);
        lenient().when(containers.containerName(any())).thenAnswer(call -> "floci-oci-psql-" + call.getArgument(0));
        lenient().when(containers.volumeName(any())).thenAnswer(call -> "floci-oci-psql-vol-" + call.getArgument(0));
        lenient().when(containers.clientEndpoint(any())).thenReturn(new EndpointInfo("localhost", 15432));
        lenient().when(containers.serverVersion(any())).thenReturn(Optional.of("15.8"));
        lenient().when(containers.isRunning(any())).thenReturn(true);

        configurations = new PsqlConfigurationsService(new InMemoryStorage<>(), OciContext.fromConfig(config), clock);
        backups = new PsqlBackupsService(new InMemoryStorage<>(), workRequests, containers, OciContext.fromConfig(config),
                config, clock, Runnable::run);

        // Mock mode has no manager at all; real mode runs its Docker work inline.
        mock = service(null);
        real = service(containers);
    }

    @Test
    void listDbSystems_fractionWidthsDiffer_ordersByInstantNotText() {
        systems.put("earlier", storedDbSystem("earlier", "2026-01-01T00:00:00Z"));
        systems.put("later", storedDbSystem("later", "2026-01-01T00:00:00.001Z"));

        List<String> ids = mock.listDbSystems(COMPARTMENT, null, null, null, null, null, null).stream()
                .map(StoredDbSystem::getId).toList();

        assertEquals(List.of("later", "earlier"), ids);
    }

    private static StoredDbSystem storedDbSystem(String id, String timeCreated) {
        StoredDbSystem system = new StoredDbSystem();
        system.setId(id);
        system.setCompartmentId(COMPARTMENT);
        system.setDisplayName(id);
        system.setLifecycleState("ACTIVE");
        system.setTimeCreated(timeCreated);
        return system;
    }

    private PsqlService service(PsqlContainerManager manager) {
        return new PsqlService(systems, config, null, workRequests, manager, OciContext.fromConfig(config),
                certificates, vaultSecrets, configurations, backups, clock, Runnable::run);
    }

    private static Map<String, Object> createDetails() {
        Map<String, Object> details = new HashMap<>();
        details.put("displayName", "orders-db");
        details.put("compartmentId", COMPARTMENT);
        details.put("dbVersion", "15");
        details.put("shape", "PostgreSQL.VM.Standard.E4.Flex.2.32GB");
        details.put("storageDetails", Map.of("systemType", "OCI_OPTIMIZED_STORAGE", "isRegionallyDurable", true));
        details.put("networkDetails", Map.of("subnetId", "ocid1.subnet.oc1.iad.psqltestsubnet"));
        details.put("credentials", Map.of("username", "adminUser",
                "passwordDetails", Map.of("passwordType", "PLAIN_TEXT", "password", PASSWORD)));
        return details;
    }

    private static Map<String, Object> without(String key) {
        Map<String, Object> details = createDetails();
        details.remove(key);
        return details;
    }

    private static Map<String, Object> with(String key, Object value) {
        Map<String, Object> details = createDetails();
        details.put(key, value);
        return details;
    }

    private StoredWorkRequest workRequest(String id) {
        return workRequests.get(PsqlService.WR_SERVICE, id);
    }

    // ── Create, in mock mode ───────────────────────────────────────────────────

    @Test
    void createInMockModeIsActiveAtOnceWithEveryFieldClientsRead() {
        PsqlService.Created created = mock.createDbSystem(createDetails());

        Map<String, Object> wire = created.system().toWire();
        assertTrue(wire.get("id").toString().startsWith("ocid1.postgresqldbsystem.oc1.iad."));
        assertEquals("ACTIVE", wire.get("lifecycleState"));
        assertEquals("OCI_OPTIMIZED_STORAGE", wire.get("systemType"));
        assertEquals("STANDALONE_DB_SYSTEM", wire.get("systemRole"));
        assertEquals("15", wire.get("dbVersion"));
        // Terraform rebuilds "PostgreSQL.<shape>.<ocpu>.<mem>GB" from these three.
        assertEquals("VM.Standard.E4.Flex", wire.get("shape"));
        assertEquals(2, wire.get("instanceOcpuCount"));
        assertEquals(32, wire.get("instanceMemorySizeInGBs"));
        assertEquals(1, wire.get("instanceCount"));
        assertEquals("adminUser", wire.get("adminUsername"));
        assertEquals(Map.of("sourceType", "NONE"), wire.get("source"));
        // A sized shape gets a fixed configuration; Terraform derives the shape name from it.
        assertEquals(PsqlCatalog.defaultConfigurationId("15", new PsqlCatalog.Shape("VM.Standard.E4.Flex", 2, 32),
                "oc1", "iad"), wire.get("configId"));
        assertEquals("SUN 00:00", ((Map<?, ?>) wire.get("managementPolicy")).get("maintenanceWindowStart"));
        assertEquals(Map.of("kind", "NONE"), ((Map<?, ?>) wire.get("managementPolicy")).get("backupPolicy"));
        assertEquals(75000L, ((Map<?, ?>) wire.get("storageDetails")).get("iops"));
        assertEquals(1, ((List<?>) wire.get("instances")).size());
        // Terraform plans a change for every computed attribute the response leaves out.
        for (String computed : List.of("instanceCount", "instanceOcpuCount", "instanceMemorySizeInGBs", "configId",
                "systemType", "managementPolicy", "source", "systemTags", "freeformTags", "definedTags")) {
            assertNotNull(wire.get(computed), computed);
        }

        StoredWorkRequest wr = workRequest(created.workRequestId());
        assertEquals("CREATE_POSTGRESQL_DB_SYSTEM", wr.getOperationType());
        assertEquals("SUCCEEDED", wr.getStatus());
        assertNotNull(wr.getTimeFinished());
        // Terraform looks for an entity type containing "dbsystem" and takes its identifier.
        assertTrue(wr.getResources().getFirst().getEntityType().toLowerCase().contains("dbsystem"));
        assertEquals(created.system().getId(), wr.getResources().getFirst().getIdentifier());
    }

    @Test
    void theMasterPasswordIsNeitherReturnedNorStored() throws Exception {
        PsqlService.Created created = mock.createDbSystem(createDetails());

        ObjectMapper mapper = CoreJackson.jsonMapper();
        assertFalse(mapper.writeValueAsString(created.system().toWire()).contains(PASSWORD));
        assertFalse(mapper.writeValueAsString(created.system()).contains(PASSWORD));
        assertFalse(created.system().toWire().containsKey("credentials"));
    }

    @Test
    void internalFieldsNeverReachTheWire() {
        Map<String, Object> wire = mock.createDbSystem(createDetails()).system().toWire();

        for (String internal : List.of("tenancyId", "region", "hostPort", "containerName", "volumeName",
                "workRequestId", "certificatePem", "privateKeyPem", "endpointHost", "endpointPort", "etag")) {
            assertFalse(wire.containsKey(internal), internal);
        }
    }

    @Test
    void aFlexibleShapeTakesItsSizeFromTheRequest() {
        Map<String, Object> details = with("shape", "PostgreSQL.VM.Standard.E5.Flex");
        details.put("instanceOcpuCount", 4);
        details.put("instanceMemorySizeInGBs", 64);

        StoredDbSystem system = mock.createDbSystem(details).system();

        assertEquals("VM.Standard.E5.Flex", system.getShape());
        assertEquals(4, system.getInstanceOcpuCount());
        assertEquals(64, system.getInstanceMemorySizeInGBs());
        assertEquals(PsqlCatalog.defaultConfigurationId("15", null, "oc1", "iad"), system.getConfigId());
    }

    @Test
    void severalInstancesAreModelledAsSeveralNodes() {
        Map<String, Object> details = with("instanceCount", 3);
        details.put("instancesDetails", List.of(Map.of("displayName", "a"), Map.of("displayName", "b"),
                Map.of("displayName", "c")));

        StoredDbSystem system = mock.createDbSystem(details).system();

        assertEquals(3, system.getInstances().size());
        assertEquals("b", system.getInstances().get(1).getDisplayName());
        assertEquals(system.getInstances().getFirst().getId(),
                mock.primaryDbInstance(system.getId()).get("dbInstanceId"));
        assertEquals(3, ((List<?>) mock.connectionDetails(system.getId()).get("instanceEndpoints")).size());
    }

    // ── Create, validation ─────────────────────────────────────────────────────

    @Test
    void mandatoryFieldsAreMissingParameter() {
        for (String field : List.of("displayName", "compartmentId", "dbVersion", "shape", "storageDetails",
                "networkDetails", "credentials")) {
            OciException e = assertThrows(OciException.class, () -> mock.createDbSystem(without(field)), field);
            assertEquals(400, e.getHttpStatus(), field);
            assertEquals("MissingParameter", e.getCode(), field);
        }
    }

    @Test
    void storageNeedsAnAvailabilityDomainExactlyWhenItIsNotRegionallyDurable() {
        Map<String, Object> zonalWithoutAd = with("storageDetails",
                Map.of("systemType", "OCI_OPTIMIZED_STORAGE", "isRegionallyDurable", false));
        Map<String, Object> regionalWithAd = with("storageDetails", Map.of("systemType", "OCI_OPTIMIZED_STORAGE",
                "isRegionallyDurable", true, "availabilityDomain", "Floc:US-ASHBURN-AD-1"));
        Map<String, Object> zonal = with("storageDetails", Map.of("systemType", "OCI_OPTIMIZED_STORAGE",
                "isRegionallyDurable", false, "availabilityDomain", "Floc:US-ASHBURN-AD-1", "iops", 300000));

        assertEquals("InvalidParameter",
                assertThrows(OciException.class, () -> mock.createDbSystem(zonalWithoutAd)).getCode());
        assertEquals("InvalidParameter",
                assertThrows(OciException.class, () -> mock.createDbSystem(regionalWithAd)).getCode());
        StoredDbSystem system = mock.createDbSystem(zonal).system();
        assertEquals(300000L, system.getStorageDetails().get("iops"));
        assertEquals("Floc:US-ASHBURN-AD-1", system.getInstances().getFirst().getAvailabilityDomain());
    }

    @Test
    void unsupportedInputsAreRejected() {
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.createDbSystem(with("dbVersion", "9.6"))).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.createDbSystem(with("shape", "VM.Standard2.1"))).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.createDbSystem(with("instanceCount", 0))).getCode());

        OciException fromUnknownBackup = assertThrows(OciException.class, () -> mock.createDbSystem(
                with("source", Map.of("sourceType", "BACKUP", "backupId", "ocid1.postgresqlbackup.oc1.iad.x"))));
        assertEquals(400, fromUnknownBackup.getHttpStatus());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", fromUnknownBackup.getCode());

        OciException fromUnknownDbSystem = assertThrows(OciException.class, () -> mock.createDbSystem(
                with("source", Map.of("sourceType", "DB_SYSTEM", "primaryDbSystemId", "ocid1.postgresqldbsystem.oc1.iad.x"))));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", fromUnknownDbSystem.getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.createDbSystem(
                with("source", Map.of("sourceType", "SNAPSHOT")))).getCode());

        OciException unknownConfig = assertThrows(OciException.class, () -> mock.createDbSystem(
                with("configId", "ocid1.postgresqlconfiguration.oc1.iad.custom")));
        assertEquals(400, unknownConfig.getHttpStatus());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", unknownConfig.getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.createDbSystem(
                with("configId", PsqlCatalog.defaultConfigurationId("14", null, "oc1", "iad")))).getCode());
    }

    @Test
    void aVaultSecretSuppliesTheMasterPassword() {
        StoredVaultSecret.StoredSecretVersion version = new StoredVaultSecret.StoredSecretVersion();
        version.setContent(Base64.getEncoder().encodeToString("from-the-vault".getBytes(StandardCharsets.UTF_8)));
        when(vaultSecrets.getBundle("ocid1.vaultsecret.oc1.iad.s", 2L, null))
                .thenReturn(new VaultSecretsService.Bundle(new StoredVaultSecret(), version));
        Map<String, Object> details = with("credentials", Map.of("username", "adminUser", "passwordDetails",
                Map.of("passwordType", "VAULT_SECRET", "secretId", "ocid1.vaultsecret.oc1.iad.s",
                        "secretVersion", "2")));

        real.createDbSystem(details);

        verify(containers).start(any(), eq("from-the-vault"));
    }

    @Test
    void aMissingVaultSecretIsARelatedResourceError() {
        when(vaultSecrets.getBundle(any(), any(), any()))
                .thenThrow(OciException.notAuthorizedOrNotFound("no such secret"));
        Map<String, Object> details = with("credentials", Map.of("username", "adminUser", "passwordDetails",
                Map.of("passwordType", "VAULT_SECRET", "secretId", "ocid1.vaultsecret.oc1.iad.gone",
                        "secretVersion", "1")));

        OciException e = assertThrows(OciException.class, () -> mock.createDbSystem(details));
        assertEquals(400, e.getHttpStatus());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", e.getCode());
    }

    // ── Lifecycle, with a container ────────────────────────────────────────────

    @Test
    void createStaysCreatingUntilPostgresAcceptsConnections() {
        PsqlService.Created created = real.createDbSystem(createDetails());
        String id = created.system().getId();

        assertEquals("CREATING", real.getDbSystem(id).getLifecycleState());
        assertEquals("IN_PROGRESS", workRequest(created.workRequestId()).getStatus());
        assertNull(workRequest(created.workRequestId()).getTimeFinished());
        verify(containers).start(any(), eq(PASSWORD));
        assertEquals("IncorrectState", assertThrows(OciException.class, () -> real.connectionDetails(id)).getCode());

        when(containers.probeReady(any())).thenReturn(false);
        real.pollReadiness();
        assertEquals("CREATING", real.getDbSystem(id).getLifecycleState());

        when(containers.probeReady(any())).thenReturn(true);
        real.pollReadiness();

        StoredDbSystem active = real.getDbSystem(id);
        assertEquals("ACTIVE", active.getLifecycleState());
        assertEquals("ACTIVE", active.getInstances().getFirst().getLifecycleState());
        assertEquals("15.8", active.getDbVersion());
        StoredWorkRequest wr = workRequest(created.workRequestId());
        assertEquals("SUCCEEDED", wr.getStatus());
        assertNotNull(wr.getTimeFinished());

        Map<String, Object> connection = real.connectionDetails(id);
        assertTrue(connection.get("caCertificate").toString().startsWith("-----BEGIN CERTIFICATE-----"));
        assertEquals(Map.of("fqdn", "localhost", "port", 15432), connection.get("primaryDbEndpoint"));
    }

    @Test
    void aContainerThatExitsFailsTheCreateAndExplainsWhy() {
        PsqlService.Created created = real.createDbSystem(createDetails());
        when(containers.probeReady(any())).thenReturn(false);
        when(containers.isRunning(any())).thenReturn(false);

        real.pollReadiness();

        StoredDbSystem failed = real.getDbSystem(created.system().getId());
        assertEquals("FAILED", failed.getLifecycleState());
        assertEquals("The PostgreSQL container exited before it accepted connections", failed.getLifecycleDetails());
        StoredWorkRequest wr = workRequest(created.workRequestId());
        assertEquals("FAILED", wr.getStatus());
        assertEquals("The PostgreSQL container exited before it accepted connections",
                wr.getErrors().getFirst().getMessage());
        // Once before the start, to clear any leftover, and once more to clean up after the failure.
        verify(containers, times(2)).stop(any());
    }

    @Test
    void aStartThatNeverBecomesReadyFailsAfterTheTimeout() {
        PsqlService.Created created = real.createDbSystem(createDetails());
        when(containers.probeReady(any())).thenReturn(false);

        clock.advance(Duration.ofSeconds(119));
        real.pollReadiness();
        assertEquals("CREATING", real.getDbSystem(created.system().getId()).getLifecycleState());

        clock.advance(Duration.ofSeconds(2));
        real.pollReadiness();
        assertEquals("FAILED", real.getDbSystem(created.system().getId()).getLifecycleState());
        assertEquals("FAILED", workRequest(created.workRequestId()).getStatus());
    }

    @Test
    void aContainerThatCannotStartFailsTheCreate() {
        doThrow(new IllegalStateException("no free port")).when(containers).start(any(), any());

        PsqlService.Created created = real.createDbSystem(createDetails());

        StoredDbSystem failed = real.getDbSystem(created.system().getId());
        assertEquals("FAILED", failed.getLifecycleState());
        assertTrue(failed.getLifecycleDetails().contains("no free port"));
        assertEquals("FAILED", workRequest(created.workRequestId()).getStatus());
    }

    private StoredDbSystem activeRealSystem() {
        PsqlService.Created created = real.createDbSystem(createDetails());
        when(containers.probeReady(any())).thenReturn(true);
        real.pollReadiness();
        return real.getDbSystem(created.system().getId());
    }

    @Test
    void stopAndStartKeepTheSystemAndItsVolume() {
        StoredDbSystem system = activeRealSystem();

        String stop = real.stopDbSystem(system.getId(), null);
        assertEquals("INACTIVE", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(stop).getStatus());
        verify(containers, never()).remove(any());

        String start = real.startDbSystem(system.getId(), null);
        assertEquals("UPDATING", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("IN_PROGRESS", workRequest(start).getStatus());
        real.pollReadiness();
        assertEquals("ACTIVE", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(start).getStatus());
    }

    @Test
    void actionsAreRefusedInTheWrongState() {
        StoredDbSystem system = activeRealSystem();

        OciException startActive = assertThrows(OciException.class, () -> real.startDbSystem(system.getId(), null));
        assertEquals(409, startActive.getHttpStatus());
        assertEquals("Conflict", startActive.getCode());

        real.stopDbSystem(system.getId(), null);
        assertEquals("Conflict",
                assertThrows(OciException.class, () -> real.stopDbSystem(system.getId(), null)).getCode());
    }

    @Test
    void restartNeedsOneOfTheSystemsInstances() {
        StoredDbSystem system = activeRealSystem();
        String instanceId = system.getInstances().getFirst().getId();

        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> real.restartDbInstance(system.getId(),
                        Map.of("dbInstanceId", "ocid1.postgresqldbinstance.oc1.iad.other", "restartType", "NORMAL"),
                        null)).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> real.restartDbInstance(system.getId(),
                        Map.of("dbInstanceId", instanceId, "restartType", "GENTLY"), null)).getCode());

        String restart = real.restartDbInstance(system.getId(),
                Map.of("dbInstanceId", instanceId, "restartType", "NORMAL"), null);
        real.pollReadiness();
        assertEquals("ACTIVE", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(restart).getStatus());
    }

    @Test
    void resettingThePasswordChangesItInTheDatabase() {
        StoredDbSystem system = activeRealSystem();

        String reset = real.resetMasterUserPassword(system.getId(),
                Map.of("passwordDetails", Map.of("passwordType", "PLAIN_TEXT", "password", "N3w_passw0rd#")), null);

        verify(containers).resetPassword(any(), eq("N3w_passw0rd#"));
        assertEquals("ACTIVE", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(reset).getStatus());
    }

    @Test
    void aRejectedPasswordFailsTheWorkRequestAndLeavesTheSystemRunning() {
        StoredDbSystem system = activeRealSystem();
        doThrow(new IllegalStateException("PostgreSQL rejected the password change (exit 3): boom"))
                .when(containers).resetPassword(any(), any());

        String reset = real.resetMasterUserPassword(system.getId(),
                Map.of("passwordDetails", Map.of("passwordType", "PLAIN_TEXT", "password", "x")), null);

        assertEquals("ACTIVE", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("FAILED", workRequest(reset).getStatus());
        assertTrue(workRequest(reset).getErrors().getFirst().getMessage().contains("rejected the password change"));
    }

    @Test
    void aDeleteDockerRefusesNeedsAttentionAndCanBeRetried() {
        StoredDbSystem system = activeRealSystem();
        doThrow(new IllegalStateException("Docker refused")).doNothing().when(containers).remove(any());

        String refused = real.deleteDbSystem(system.getId(), null);

        StoredDbSystem failed = real.getDbSystem(system.getId());
        assertEquals("NEEDS_ATTENTION", failed.getLifecycleState());
        assertTrue(failed.getLifecycleDetails().contains("Docker refused"));
        assertEquals("FAILED", failed.getInstances().getFirst().getLifecycleState());
        assertEquals("FAILED", workRequest(refused).getStatus());
        assertTrue(workRequest(refused).getErrors().getFirst().getMessage().contains("Docker refused"));
        // The removal is not retried behind the caller's back: the retry is the next delete.
        verify(containers, times(1)).stop(any());

        String retried = real.deleteDbSystem(system.getId(), null);

        assertEquals("DELETED", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(retried).getStatus());
        verify(containers, times(2)).remove(any());
    }

    @Test
    void aReplicaDeleteDockerRefusesKeepsItsPrimaryAPrimary() {
        StoredDbSystem primary = activeRealSystem();
        Map<String, Object> details = createDetails();
        details.remove("credentials");
        details.put("source", Map.of("sourceType", "DB_SYSTEM", "primaryDbSystemId", primary.getId()));
        String replicaId = real.createDbSystem(details).system().getId();
        real.pollReadiness();
        doThrow(new IllegalStateException("Docker refused")).doNothing().when(containers).remove(any());

        real.deleteDbSystem(replicaId, null);

        assertEquals("NEEDS_ATTENTION", real.getDbSystem(replicaId).getLifecycleState());
        assertEquals("PRIMARY_DB_SYSTEM", real.getDbSystem(primary.getId()).getSystemRole());
        assertEquals("Conflict", assertThrows(OciException.class,
                () -> real.deleteDbSystem(primary.getId(), null)).getCode(),
                "the replica the refused delete left behind still holds its primary");

        real.deleteDbSystem(replicaId, null);

        assertEquals("DELETED", real.getDbSystem(replicaId).getLifecycleState());
        assertEquals("STANDALONE_DB_SYSTEM", real.getDbSystem(primary.getId()).getSystemRole());
    }

    @Test
    void aReplicaDeletedWhileAnotherIsStillDeletingKeepsItsPrimaryAPrimary() {
        StoredDbSystem primary = activeRealSystem();
        Map<String, Object> details = createDetails();
        details.remove("credentials");
        details.put("source", Map.of("sourceType", "DB_SYSTEM", "primaryDbSystemId", primary.getId()));
        String first = real.createDbSystem(details).system().getId();
        String second = real.createDbSystem(details).system().getId();
        real.pollReadiness();
        // The second replica is deleted while the first one's removal is still under way; that
        // removal then fails, leaving the first replica attached.
        doAnswer(invocation -> {
            real.deleteDbSystem(second, null);
            throw new IllegalStateException("Docker refused");
        }).doNothing().when(containers).remove(argThat(system -> system != null && first.equals(system.getId())));

        real.deleteDbSystem(first, null);

        assertEquals("DELETED", real.getDbSystem(second).getLifecycleState());
        assertEquals("NEEDS_ATTENTION", real.getDbSystem(first).getLifecycleState());
        assertEquals("PRIMARY_DB_SYSTEM", real.getDbSystem(primary.getId()).getSystemRole());
    }

    @Test
    void aDeletedSystemIsStillReturnedAsDeleted() {
        StoredDbSystem system = activeRealSystem();

        String delete = real.deleteDbSystem(system.getId(), null);

        verify(containers).remove(any());
        assertEquals("DELETED", real.getDbSystem(system.getId()).getLifecycleState());
        StoredWorkRequest wr = workRequest(delete);
        assertEquals("DELETE_POSTGRESQL_DB_SYSTEM", wr.getOperationType());
        assertEquals("SUCCEEDED", wr.getStatus());
        assertEquals("Conflict",
                assertThrows(OciException.class, () -> real.deleteDbSystem(system.getId(), null)).getCode());
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> real.updateDbSystem(system.getId(), Map.of("displayName", "x"), null)).getCode());
        assertTrue(real.resourcesIn(TENANCY, COMPARTMENT).isEmpty());
    }

    @Test
    void deletingASystemThatIsStillStartingCancelsTheCreate() {
        PsqlService.Created created = real.createDbSystem(createDetails());

        real.deleteDbSystem(created.system().getId(), null);
        real.pollReadiness();

        assertEquals("CANCELED", workRequest(created.workRequestId()).getStatus());
        assertEquals("DELETED", real.getDbSystem(created.system().getId()).getLifecycleState());
    }

    // ── Reads and metadata ─────────────────────────────────────────────────────

    @Test
    void anUnknownSystemIsNotAuthorizedOrNotFound() {
        OciException e = assertThrows(OciException.class,
                () -> mock.getDbSystem("ocid1.postgresqldbsystem.oc1.iad.missing"));
        assertEquals(404, e.getHttpStatus());
        assertEquals("NotAuthorizedOrNotFound", e.getCode());
    }

    @Test
    void updateChangesMetadataAndTheEtag() {
        StoredDbSystem system = mock.createDbSystem(createDetails()).system();
        String etag = system.getEtag();

        String update = mock.updateDbSystem(system.getId(), Map.of("displayName", "renamed",
                "shape", "PostgreSQL.VM.Standard.E5.Flex.4.64GB",
                "managementPolicy", Map.of("maintenanceWindowStart", "THU 15:00"),
                "freeformTags", Map.of("env", "test")), etag);

        StoredDbSystem updated = mock.getDbSystem(system.getId());
        assertEquals("renamed", updated.getDisplayName());
        assertEquals("VM.Standard.E5.Flex", updated.getShape());
        assertEquals(4, updated.getInstanceOcpuCount());
        assertEquals("THU 15:00", updated.getManagementPolicy().get("maintenanceWindowStart"));
        assertEquals(Map.of("kind", "NONE"), updated.getManagementPolicy().get("backupPolicy"));
        assertEquals(Map.of("env", "test"), updated.getFreeformTags());
        assertNotEquals(etag, updated.getEtag());
        assertEquals("UPDATE_POSTGRESQL_DB_SYSTEM", workRequest(update).getOperationType());

        OciException stale = assertThrows(OciException.class,
                () -> mock.updateDbSystem(system.getId(), Map.of("displayName", "again"), etag));
        assertEquals(412, stale.getHttpStatus());
    }

    @Test
    void changeCompartmentMovesTheSystem() {
        StoredDbSystem system = mock.createDbSystem(createDetails()).system();

        String move = mock.changeCompartment(system.getId(), "ocid1.compartment.oc1..other", null);

        assertEquals("ocid1.compartment.oc1..other", mock.getDbSystem(system.getId()).getCompartmentId());
        assertEquals("MOVE_POSTGRESQL_DB_SYSTEM", workRequest(move).getOperationType());
        assertEquals(List.of("DB system " + system.getId()),
                mock.resourcesIn(TENANCY, "ocid1.compartment.oc1..other"));
    }

    @Test
    void listFiltersAndSorts() {
        StoredDbSystem first = mock.createDbSystem(with("displayName", "b-first")).system();
        clock.advance(Duration.ofSeconds(1));
        StoredDbSystem second = mock.createDbSystem(with("displayName", "a-second")).system();

        assertEquals(List.of(second.getId(), first.getId()),
                mock.listDbSystems(COMPARTMENT, null, null, null, null, null, null).stream()
                        .map(StoredDbSystem::getId).toList());
        assertEquals(List.of(second.getId(), first.getId()),
                mock.listDbSystems(COMPARTMENT, null, null, null, "displayName", null, null).stream()
                        .map(StoredDbSystem::getId).toList());
        assertEquals(List.of(first.getId()),
                mock.listDbSystems(COMPARTMENT, "ACTIVE", "b-first", null, null, null, null).stream()
                        .map(StoredDbSystem::getId).toList());
        assertTrue(mock.listDbSystems("ocid1.compartment.oc1..empty", null, null, null, null, null, null).isEmpty());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.listDbSystems(COMPARTMENT, "SLEEPING", null, null, null, null, null)).getCode());
    }

    @Test
    void resetRemovesEverySidecarAndEverySystem() {
        StoredDbSystem system = activeRealSystem();

        real.clear();

        // Purged, not removed: the volume goes even when prune-volumes-on-delete is off.
        verify(containers).purge(any());
        verify(containers, never()).remove(any());
        assertThrows(OciException.class, () -> real.getDbSystem(system.getId()));
    }

    // ── Late outcomes and interrupted operations ───────────────────────────────

    /** Shares the store with {@link #real} but never runs its Docker work, as if it were cut off. */
    private PsqlService interrupted() {
        return new PsqlService(systems, config, null, workRequests, containers, OciContext.fromConfig(config),
                certificates, vaultSecrets, configurations, backups, clock, task -> { });
    }

    @Test
    void aStartThatFinishesAfterADeleteDoesNotBringTheSystemBack() {
        doAnswer(call -> {
            real.deleteDbSystem(call.<StoredDbSystem>getArgument(0).getId(), null);
            return null;
        }).when(containers).start(any(), any());

        PsqlService.Created created = real.createDbSystem(createDetails());
        when(containers.isRunning(any())).thenReturn(false);
        real.pollReadiness();

        assertEquals("DELETED", real.getDbSystem(created.system().getId()).getLifecycleState());
        assertEquals("CANCELED", workRequest(created.workRequestId()).getStatus());
    }

    @Test
    void aStartThatFinishesAfterAResetRemovesWhatItStarted() {
        doAnswer(call -> {
            real.clear();
            return null;
        }).when(containers).start(any(), any());

        PsqlService.Created created = real.createDbSystem(createDetails());
        real.pollReadiness();

        assertThrows(OciException.class, () -> real.getDbSystem(created.system().getId()));
        assertTrue(systems.keys().isEmpty());
        // Once by the reset itself, once for the container the late start brought up.
        verify(containers, times(2)).purge(any());
    }

    @Test
    void aRestartFailsAnInterruptedPasswordResetAndBringsTheSystemBack() {
        StoredDbSystem system = activeRealSystem();
        String reset = interrupted().resetMasterUserPassword(system.getId(),
                Map.of("passwordDetails", Map.of("passwordType", "PLAIN_TEXT", "password", "N3w_passw0rd#")), null);

        real.restartPersistedSystems();
        real.pollReadiness();

        assertEquals("FAILED", workRequest(reset).getStatus());
        assertEquals(PsqlService.INTERRUPTED, workRequest(reset).getErrors().getFirst().getMessage());
        assertEquals("ACTIVE", real.getDbSystem(system.getId()).getLifecycleState());
        verify(containers, never()).resetPassword(any(), any());
    }

    @Test
    void aRestartFailsAnInterruptedCreate() {
        PsqlService.Created created = interrupted().createDbSystem(createDetails());

        real.restartPersistedSystems();

        assertEquals("FAILED", real.getDbSystem(created.system().getId()).getLifecycleState());
        assertEquals("FAILED", workRequest(created.workRequestId()).getStatus());
        verify(containers, never()).start(any(), any());
    }

    @Test
    void aRestartFinishesAnInterruptedDelete() {
        StoredDbSystem system = activeRealSystem();
        String delete = interrupted().deleteDbSystem(system.getId(), null);
        assertEquals("DELETING", real.getDbSystem(system.getId()).getLifecycleState());

        real.restartPersistedSystems();

        assertEquals("DELETED", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(delete).getStatus());
        verify(containers).remove(any());
    }

    @Test
    void aRejectedUpdateChangesNothing() {
        StoredDbSystem system = mock.createDbSystem(createDetails()).system();
        String etag = system.getEtag();

        assertThrows(OciException.class, () -> mock.updateDbSystem(system.getId(),
                Map.of("displayName", "renamed", "shape", "NotAShape"), null));
        OciException badIops = assertThrows(OciException.class, () -> mock.updateDbSystem(system.getId(),
                Map.of("displayName", "renamed", "storageDetails", Map.of("iops", "fast")), null));

        assertEquals("InvalidParameter", badIops.getCode());
        StoredDbSystem unchanged = mock.getDbSystem(system.getId());
        assertEquals("orders-db", unchanged.getDisplayName());
        assertEquals(etag, unchanged.getEtag());
    }

    @Test
    void theCertificateNamesARemoteDockerHost() {
        when(containers.daemonHost()).thenReturn("docker.example");

        real.createDbSystem(createDetails());

        ArgumentCaptor<List<String>> names = ArgumentCaptor.captor();
        verify(certificates).generateSelfSignedCertificate(any(), names.capture(), any());
        assertTrue(names.getValue().contains("docker.example"), names.getValue().toString());
        assertTrue(names.getValue().contains("localhost"), names.getValue().toString());
    }

    // ── Custom configurations ──────────────────────────────────────────────────

    private String customConfiguration(String dbVersion, String key, String value) {
        return configurations.createConfiguration(Map.of("displayName", "tuned-" + key, "compartmentId", COMPARTMENT,
                "dbVersion", dbVersion, "isFlexible", true, "dbConfigurationOverrides",
                Map.of("items", List.of(Map.of("configKey", key, "overridenConfigValue", value))))).getId();
    }

    @Test
    void aSystemCreatedWithACustomConfigurationCarriesItsOverrides() {
        String configId = customConfiguration("15", "work_mem", "16MB");

        StoredDbSystem system = mock.createDbSystem(with("configId", configId)).system();

        assertEquals(configId, system.getConfigId());
        assertEquals(Map.of("work_mem", "16MB"), system.getConfigOverrides());
        assertTrue(mock.usesConfiguration(configId));
    }

    @Test
    void aConfigurationMustBeActiveAndForTheSameMajor() {
        String forSixteen = customConfiguration("16", "work_mem", "16MB");
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.createDbSystem(with("configId", forSixteen))).getCode());

        String deleted = customConfiguration("15", "work_mem", "16MB");
        configurations.deleteConfiguration(deleted, null, id -> false);
        OciException e = assertThrows(OciException.class, () -> mock.createDbSystem(with("configId", deleted)));
        assertEquals(400, e.getHttpStatus());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", e.getCode());
    }

    @Test
    void readinessAppliesTheReloadableSettings() {
        StoredDbSystem system = activeRealSystem();

        verify(containers).applySettings(any());
        assertEquals("ACTIVE", system.getLifecycleState());
    }

    @Test
    void reloadAppliesANewConfigurationWithoutARestart() {
        StoredDbSystem system = activeRealSystem();
        String configId = customConfiguration("15", "work_mem", "16MB");

        String workRequestId = real.updateDbSystem(system.getId(), Map.of("dbConfigurationParams",
                Map.of("configId", configId, "applyConfig", "RELOAD")), null);

        verify(containers, times(2)).applySettings(any());
        verify(containers, times(1)).start(any(), any());
        StoredDbSystem updated = real.getDbSystem(system.getId());
        assertEquals("ACTIVE", updated.getLifecycleState());
        assertEquals(Map.of("work_mem", "16MB"), updated.getConfigOverrides());
        assertEquals("SUCCEEDED", workRequests.get(workRequestId).getStatus());
    }

    @Test
    void restartRelaunchesTheContainerWithTheNewConfiguration() {
        StoredDbSystem system = activeRealSystem();
        String configId = customConfiguration("15", "max_connections", "300");

        real.updateDbSystem(system.getId(), Map.of("dbConfigurationParams",
                Map.of("configId", configId, "applyConfig", "RESTART")), null);

        verify(containers, times(2)).start(any(), any());
        assertEquals("UPDATING", real.getDbSystem(system.getId()).getLifecycleState());
        real.pollReadiness();
        assertEquals("ACTIVE", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> real.updateDbSystem(system.getId(),
                Map.of("dbConfigurationParams", Map.of("configId", configId, "applyConfig", "NOW")), null)).getCode());
    }

    @Test
    void aSettingThePostgresServerRejectsFailsTheStart() {
        doThrow(new IllegalStateException("invalid value")).when(containers).applySettings(any());
        PsqlService.Created created = real.createDbSystem(with("configId", customConfiguration("15", "work_mem", "huge")));
        when(containers.probeReady(any())).thenReturn(true);

        real.pollReadiness();

        StoredDbSystem system = real.getDbSystem(created.system().getId());
        assertEquals("FAILED", system.getLifecycleState());
        assertTrue(system.getLifecycleDetails().contains("configuration"));
    }

    @Test
    void aReloadPostgresRejectsKeepsThePreviousConfigurationRunning() {
        StoredDbSystem system = activeRealSystem();
        String kept = customConfiguration("15", "work_mem", "16MB");
        real.updateDbSystem(system.getId(), Map.of("dbConfigurationParams",
                Map.of("configId", kept, "applyConfig", "RELOAD")), null);
        String rejected = customConfiguration("15", "work_mem", "huge");
        doAnswer(call -> {
            assertTrue(real.usesConfiguration(kept), "the reload can still go back to it");
            throw new IllegalStateException("invalid value");
        }).doNothing().when(containers).applySettings(any());

        String workRequestId = real.updateDbSystem(system.getId(), Map.of("dbConfigurationParams",
                Map.of("configId", rejected, "applyConfig", "RELOAD")), null);

        StoredDbSystem updated = real.getDbSystem(system.getId());
        assertEquals("ACTIVE", updated.getLifecycleState());
        assertEquals("ACTIVE", updated.getInstances().get(0).getLifecycleState());
        assertEquals(kept, updated.getConfigId());
        assertEquals(Map.of("work_mem", "16MB"), updated.getConfigOverrides());
        assertEquals("FAILED", workRequests.get(workRequestId).getStatus());
        // Create, the first reload, the rejected reload, and the previous settings put back.
        verify(containers, times(4)).applySettings(any());
        verify(containers, times(1)).stop(any());
        assertFalse(real.usesConfiguration(rejected));
    }

    @Test
    void aReloadThatCannotBeUndoneNeedsAttention() {
        StoredDbSystem system = activeRealSystem();
        String previous = system.getConfigId();
        String rejected = customConfiguration("15", "work_mem", "huge");
        doThrow(new IllegalStateException("server gone")).when(containers).applySettings(any());

        String workRequestId = real.updateDbSystem(system.getId(), Map.of("dbConfigurationParams",
                Map.of("configId", rejected, "applyConfig", "RELOAD")), null);

        StoredDbSystem updated = real.getDbSystem(system.getId());
        assertEquals("NEEDS_ATTENTION", updated.getLifecycleState());
        assertEquals(previous, updated.getConfigId());
        assertEquals("FAILED", workRequests.get(workRequestId).getStatus());
    }

    @Test
    void aSystemThatNeedsAttentionRestartsWithACorrectedConfiguration() {
        StoredDbSystem system = needingAttention();
        String corrected = customConfiguration("15", "shared_buffers", "256MB");

        String workRequestId = real.updateDbSystem(system.getId(), Map.of("dbConfigurationParams",
                Map.of("configId", corrected, "applyConfig", "RELOAD")), null);

        assertEquals("UPDATING", real.getDbSystem(system.getId()).getLifecycleState());
        when(containers.isRunning(any())).thenReturn(true);
        when(containers.probeReady(any())).thenReturn(true);
        real.pollReadiness();
        StoredDbSystem recovered = real.getDbSystem(system.getId());
        assertEquals("ACTIVE", recovered.getLifecycleState());
        assertNull(recovered.getLifecycleDetails());
        assertEquals(Map.of("shared_buffers", "256MB"), recovered.getConfigOverrides());
        assertEquals("SUCCEEDED", workRequests.get(workRequestId).getStatus());
    }

    @Test
    void aSystemThatNeedsAttentionCanBeStartedAgain() {
        StoredDbSystem system = needingAttention();

        real.startDbSystem(system.getId(), null);

        when(containers.isRunning(any())).thenReturn(true);
        when(containers.probeReady(any())).thenReturn(true);
        real.pollReadiness();
        assertEquals("ACTIVE", real.getDbSystem(system.getId()).getLifecycleState());
    }

    @Test
    void aContainerThatExitedIsNoticedEvenThoughItCannotBeProbed() {
        StoredDbSystem system = activeRealSystem();
        String unstartable = customConfiguration("15", "shared_buffers", "huge");
        String workRequestId = real.updateDbSystem(system.getId(), Map.of("dbConfigurationParams",
                Map.of("configId", unstartable, "applyConfig", "RESTART")), null);
        when(containers.probeReady(any())).thenThrow(new IllegalStateException("container is not running"));
        when(containers.isRunning(any())).thenReturn(false);

        real.pollReadiness();

        assertEquals("NEEDS_ATTENTION", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("FAILED", workRequests.get(workRequestId).getStatus());
    }

    @Test
    void aProbeThatKeepsFailingStillTimesOut() {
        StoredDbSystem system = activeRealSystem();
        real.updateDbSystem(system.getId(), Map.of("dbConfigurationParams",
                Map.of("configId", customConfiguration("15", "work_mem", "16MB"), "applyConfig", "RESTART")), null);
        when(containers.probeReady(any())).thenThrow(new IllegalStateException("daemon busy"));
        clock.advance(Duration.ofSeconds(121));

        real.pollReadiness();

        assertEquals("NEEDS_ATTENTION", real.getDbSystem(system.getId()).getLifecycleState());
    }

    /** Restarted with a setting that keeps Postgres from starting. */
    private StoredDbSystem needingAttention() {
        StoredDbSystem system = activeRealSystem();
        String unstartable = customConfiguration("15", "shared_buffers", "huge");
        real.updateDbSystem(system.getId(), Map.of("dbConfigurationParams",
                Map.of("configId", unstartable, "applyConfig", "RESTART")), null);
        when(containers.probeReady(any())).thenReturn(false);
        when(containers.isRunning(any())).thenReturn(false);
        real.pollReadiness();
        StoredDbSystem stuck = real.getDbSystem(system.getId());
        assertEquals("NEEDS_ATTENTION", stuck.getLifecycleState());
        return stuck;
    }

    @Test
    void anAttachWaitsForADeleteUnderWayAndThenSeesItsResult() throws Exception {
        String configId = customConfiguration("15", "work_mem", "16MB");
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<?> delete = threads.submit(() -> configurations.deleteConfiguration(configId, null, id -> {
                checking.countDown();
                await(release);
                return mock.usesConfiguration(id);
            }));
            assertTrue(checking.await(5, TimeUnit.SECONDS));

            Future<PsqlService.Created> create = threads.submit(() -> mock.createDbSystem(with("configId", configId)));

            assertThrows(TimeoutException.class, () -> create.get(300, TimeUnit.MILLISECONDS),
                    "the create waits while the delete has checked and not yet finished");
            release.countDown();
            delete.get(5, TimeUnit.SECONDS);
            ExecutionException failure = assertThrows(ExecutionException.class, () -> create.get(5, TimeUnit.SECONDS));
            assertEquals("RelatedResourceNotAuthorizedOrNotFound", ((OciException) failure.getCause()).getCode());
        } finally {
            release.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    void aDeleteWaitsForAnAttachUnderWayAndThenSeesTheDbSystem() throws Exception {
        String configId = customConfiguration("15", "work_mem", "16MB");
        CountDownLatch attaching = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<StoredDbSystem> attach = threads.submit(() -> configurations.attachingConfiguration(() -> {
                attaching.countDown();
                await(release);
                return mock.createDbSystem(with("configId", configId)).system();
            }));
            assertTrue(attaching.await(5, TimeUnit.SECONDS));

            Future<?> delete = threads.submit(() ->
                    configurations.deleteConfiguration(configId, null, mock::usesConfiguration));

            assertThrows(TimeoutException.class, () -> delete.get(300, TimeUnit.MILLISECONDS),
                    "the delete waits while the DB system is being recorded");
            release.countDown();
            assertEquals(configId, attach.get(5, TimeUnit.SECONDS).getConfigId());
            ExecutionException failure = assertThrows(ExecutionException.class, () -> delete.get(5, TimeUnit.SECONDS));
            assertEquals("Conflict", ((OciException) failure.getCause()).getCode());
        } finally {
            release.countDown();
            threads.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        }

    // ── Backups and restore ────────────────────────────────────────────────────

    private StoredBackup backupOf(StoredDbSystem system) {
        backups.createBackup(real.backupSource(system.getId()), Map.of("displayName", "nightly",
                "compartmentId", COMPARTMENT, "dbSystemId", system.getId()));
        return backups.listBackups(null, null, null, null, null, null, system.getId(), null, null, null).getFirst();
    }

    @Test
    void aSystemCreatedFromABackupLoadsItBeforeTurningActive() {
        StoredBackup backup = backupOf(activeRealSystem());

        PsqlService.Created created = real.createDbSystem(with("source",
                Map.of("sourceType", "BACKUP", "backupId", backup.getId())));
        real.pollReadiness();

        StoredDbSystem restored = real.getDbSystem(created.system().getId());
        verify(containers).restore(any(), eq(backup.getDumpId()));
        assertEquals("ACTIVE", restored.getLifecycleState());
        assertEquals(Map.of("sourceType", "BACKUP", "backupId", backup.getId()), restored.getSource());
        assertEquals(null, restored.getRestoreBackupId());
    }

    @Test
    void aPointInTimeSourceRestoresTheBackupBeforeIt() {
        StoredDbSystem original = activeRealSystem();
        StoredBackup backup = backupOf(original);

        PsqlService.Created created = real.createDbSystem(with("source", Map.of("sourceType",
                "POINT_IN_TIME_DB_SYSTEM", "dbSystemId", original.getId(), "timeToRestore", "2099-01-01T00:00:00Z")));
        real.pollReadiness();

        verify(containers).restore(any(), eq(backup.getDumpId()));
        assertEquals("POINT_IN_TIME_DB_SYSTEM", created.system().getSource().get("sourceType"));
    }

    @Test
    void restoreDbSystemLoadsTheBackupInPlace() {
        StoredDbSystem system = activeRealSystem();
        StoredBackup backup = backupOf(system);

        String workRequestId = real.restoreDbSystem(system.getId(), Map.of("backupId", backup.getId()), null);

        verify(containers).restore(any(), eq(backup.getDumpId()));
        assertEquals("ACTIVE", real.getDbSystem(system.getId()).getLifecycleState());
        assertEquals("SUCCEEDED", workRequests.get(workRequestId).getStatus());
        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> real.restoreDbSystem(system.getId(), Map.of(), null)).getCode());
    }

    @Test
    void aFailedRestoreNeedsAttention() {
        StoredDbSystem system = activeRealSystem();
        StoredBackup backup = backupOf(system);
        doThrow(new IllegalStateException("dump missing")).when(containers).restore(any(), any());

        real.restoreDbSystem(system.getId(), Map.of("backupId", backup.getId()), null);

        assertEquals("NEEDS_ATTENTION", real.getDbSystem(system.getId()).getLifecycleState());
    }

    @Test
    void aBackupOfAnotherMajorCannotBeRestored() {
        StoredBackup backup = backupOf(activeRealSystem());

        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> real.createDbSystem(
                withAll(Map.of("dbVersion", "16", "source", Map.of("sourceType", "BACKUP", "backupId", backup.getId())))))
                .getCode());
    }

    private static Map<String, Object> withAll(Map<String, Object> overrides) {
        Map<String, Object> details = createDetails();
        details.putAll(overrides);
        return details;
    }

    // ── Instances and replicas ─────────────────────────────────────────────────

    private StoredDbSystem replicaOf(StoredDbSystem primary) {
        Map<String, Object> details = createDetails();
        details.remove("credentials");
        details.put("source", Map.of("sourceType", "DB_SYSTEM", "primaryDbSystemId", primary.getId()));
        return mock.createDbSystem(details).system();
    }

    @Test
    void patchInsertsAndRemovesInstances() {
        StoredDbSystem system = mock.createDbSystem(createDetails()).system();

        mock.patchDbSystem(system.getId(), Map.of("items", List.of(Map.of("operation", "INSERT",
                "selection", "instances", "value", Map.of("displayName", "standby")))), null);
        StoredDbSystem patched = mock.getDbSystem(system.getId());
        assertEquals(2, patched.getInstanceCount());
        assertEquals("standby", patched.getInstances().get(1).getDisplayName());
        assertEquals("ACTIVE", patched.getInstances().get(1).getLifecycleState());

        String standbyId = patched.getInstances().get(1).getId();
        mock.patchDbSystem(system.getId(), Map.of("items", List.of(Map.of("operation", "REMOVE",
                "selection", "instances[?id == '" + standbyId + "']"))), null);
        assertEquals(1, mock.getDbSystem(system.getId()).getInstanceCount());

        String onlyId = mock.getDbSystem(system.getId()).getInstances().getFirst().getId();
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.patchDbSystem(system.getId(),
                Map.of("items", List.of(Map.of("operation", "REMOVE",
                        "selection", "instances[?id == '" + onlyId + "']"))), null)).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.patchDbSystem(system.getId(),
                Map.of("items", List.of(Map.of("operation", "MERGE", "selection", "instances"))), null)).getCode());
        assertEquals("SUCCEEDED", workRequests.get(mock.patchDbSystem(system.getId(), Map.of(), null)).getStatus());
    }

    @Test
    void failoverMakesAStandbyThePrimaryInstance() {
        StoredDbSystem system = mock.createDbSystem(with("instanceCount", 3)).system();
        String third = system.getInstances().get(2).getId();

        mock.failoverDbSystem(system.getId(), Map.of("dbInstanceId", third), null);
        assertEquals(third, mock.primaryDbInstance(system.getId()).get("dbInstanceId"));

        mock.failoverDbSystem(system.getId(), Map.of(), null);
        assertNotEquals(third, mock.primaryDbInstance(system.getId()).get("dbInstanceId"));

        StoredDbSystem single = mock.createDbSystem(createDetails()).system();
        assertEquals("Conflict", assertThrows(OciException.class,
                () -> mock.failoverDbSystem(single.getId(), Map.of(), null)).getCode());
    }

    @Test
    void aReplicaMakesItsSourceAPrimary() {
        StoredDbSystem primary = mock.createDbSystem(createDetails()).system();

        StoredDbSystem replica = replicaOf(primary);

        assertEquals("WARM_STANDBY_DB_SYSTEM", replica.getSystemRole());
        assertEquals(primary.getAdminUsername(), replica.getAdminUsername());
        assertEquals(Map.of("sourceType", "DB_SYSTEM", "primaryDbSystemId", primary.getId()), replica.getSource());
        assertEquals("PRIMARY_DB_SYSTEM", mock.getDbSystem(primary.getId()).getSystemRole());
        assertEquals(List.of(Map.of("id", replica.getId(), "region", "us-ashburn-1")),
                mock.listReplicas(primary.getId()));
        assertEquals(List.of(replica.getId()), mock.listDbSystems(null, null, null, null, null, null,
                "WARM_STANDBY_DB_SYSTEM").stream().map(StoredDbSystem::getId).toList());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.listDbSystems(null, null, null,
                null, null, null, "REPLICA")).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> replicaOf(replica)).getCode(),
                "a replica cannot be a primary");
        assertEquals("Conflict", assertThrows(OciException.class,
                () -> mock.deleteDbSystem(primary.getId(), null)).getCode());

        mock.deleteDbSystem(replica.getId(), null);
        assertEquals("STANDALONE_DB_SYSTEM", mock.getDbSystem(primary.getId()).getSystemRole());
        assertEquals(List.of(), mock.listReplicas(primary.getId()));
    }

    @Test
    void switchoverSwapsThePrimaryAndItsReplica() {
        StoredDbSystem primary = mock.createDbSystem(createDetails()).system();
        StoredDbSystem replica = replicaOf(primary);
        StoredDbSystem other = replicaOf(primary);

        mock.switchOver(primary.getId(), Map.of("replicaDbSystemId", replica.getId()), null);

        assertEquals("PRIMARY_DB_SYSTEM", mock.getDbSystem(replica.getId()).getSystemRole());
        assertEquals("WARM_STANDBY_DB_SYSTEM", mock.getDbSystem(primary.getId()).getSystemRole());
        assertEquals(replica.getId(), mock.getDbSystem(primary.getId()).getSource().get("primaryDbSystemId"));
        assertEquals(replica.getId(), mock.getDbSystem(other.getId()).getSource().get("primaryDbSystemId"));
        assertEquals(2, mock.listReplicas(replica.getId()).size());
        assertEquals("Conflict", assertThrows(OciException.class, () -> mock.switchOver(primary.getId(),
                Map.of("replicaDbSystemId", replica.getId()), null)).getCode());
    }

    @Test
    void rolesChangeBetweenStandaloneAndReplica() {
        StoredDbSystem primary = mock.createDbSystem(createDetails()).system();
        StoredDbSystem standalone = mock.createDbSystem(createDetails()).system();

        mock.changeRoleToReplica(standalone.getId(), Map.of("primaryDbSystemId", primary.getId()), null);
        assertEquals("WARM_STANDBY_DB_SYSTEM", mock.getDbSystem(standalone.getId()).getSystemRole());
        assertEquals("PRIMARY_DB_SYSTEM", mock.getDbSystem(primary.getId()).getSystemRole());

        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.changeRoleToStandalone(
                standalone.getId(), Map.of("changeMode", "LATER"), null)).getCode());
        mock.changeRoleToStandalone(standalone.getId(), Map.of("changeMode", "IMMEDIATELY"), null);
        assertEquals("STANDALONE_DB_SYSTEM", mock.getDbSystem(standalone.getId()).getSystemRole());
        assertEquals(Map.of("sourceType", "NONE"), mock.getDbSystem(standalone.getId()).getSource());
        assertEquals("STANDALONE_DB_SYSTEM", mock.getDbSystem(primary.getId()).getSystemRole());
        assertEquals("Conflict", assertThrows(OciException.class, () -> mock.changeRoleToStandalone(
                standalone.getId(), Map.of("changeMode", "IMMEDIATELY"), null)).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.changeRoleToReplica(
                standalone.getId(), Map.of("primaryDbSystemId", standalone.getId()), null)).getCode());
    }

    @Test
    void replicationConfigDefaultsItsMandatoryFields() {
        StoredDbSystem system = mock.createDbSystem(with("replicationConfig", Map.of("isRpoEnforced", true)))
                .system();
        assertEquals(Map.of("isRpoEnforced", true, "rpoInSeconds", 0L), system.getReplicationConfig());

        mock.updateDbSystem(system.getId(), Map.of("replicationConfig", Map.of("rpoInSeconds", 60)), null);
        assertEquals(Map.of("isRpoEnforced", true, "rpoInSeconds", 60L),
                mock.getDbSystem(system.getId()).getReplicationConfig());
    }

    @Test
    void aDeleteWaitsForAReplicaBeingAttachedAndThenSeesIt() throws Exception {
        StoredDbSystem primary = mock.createDbSystem(createDetails()).system();
        CountDownLatch attaching = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<StoredDbSystem> attach = threads.submit(() -> configurations.attachingConfiguration(() -> {
                attaching.countDown();
                await(release);
                return replicaOf(primary);
            }));
            assertTrue(attaching.await(5, TimeUnit.SECONDS));

            Future<String> delete = threads.submit(() -> mock.deleteDbSystem(primary.getId(), null));

            assertThrows(TimeoutException.class, () -> delete.get(300, TimeUnit.MILLISECONDS),
                    "the delete waits while the replica is being recorded");
            release.countDown();
            assertEquals(primary.getId(), attach.get(5, TimeUnit.SECONDS).getSource().get("primaryDbSystemId"));
            ExecutionException failure = assertThrows(ExecutionException.class, () -> delete.get(5, TimeUnit.SECONDS));
            assertEquals("Conflict", ((OciException) failure.getCause()).getCode());
            assertEquals("ACTIVE", mock.getDbSystem(primary.getId()).getLifecycleState());
        } finally {
            release.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    void aRoleChangeToReplicaTakesTheLockADeleteHolds() throws Exception {
        StoredDbSystem primary = mock.createDbSystem(createDetails()).system();
        StoredDbSystem standalone = mock.createDbSystem(createDetails()).system();
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = threads.submit(() -> configurations.attachingConfiguration(() -> {
                holding.countDown();
                await(release);
                return null;
            }));
            assertTrue(holding.await(5, TimeUnit.SECONDS));

            Future<String> change = threads.submit(() -> mock.changeRoleToReplica(standalone.getId(),
                    Map.of("primaryDbSystemId", primary.getId()), null));

            assertThrows(TimeoutException.class, () -> change.get(300, TimeUnit.MILLISECONDS));
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            change.get(5, TimeUnit.SECONDS);
            assertEquals("WARM_STANDBY_DB_SYSTEM", mock.getDbSystem(standalone.getId()).getSystemRole());
        } finally {
            release.countDown();
            threads.shutdownNow();
        }
    }

    // ── Kerberos and insights ──────────────────────────────────────────────────

    @Test
    void kerberosIsRecordedOnUpdateWithAnExistingKeytab() {
        StoredDbSystem system = mock.createDbSystem(createDetails()).system();
        Map<String, Object> credential = Map.of("realmName", "EXAMPLE.COM",
                "keytabSecretId", "ocid1.vaultsecret.oc1.iad.keytab", "keytabSecretVersion", 1);

        mock.updateDbSystem(system.getId(), Map.of("kerberosAuthDetails",
                Map.of("kind", "ENABLED", "credentials", List.of(credential))), null);

        assertEquals(Map.of("kind", "ENABLED", "credentials", List.of(Map.of("realmName", "EXAMPLE.COM",
                        "keytabSecretId", "ocid1.vaultsecret.oc1.iad.keytab", "keytabSecretVersion", 1L))),
                mock.getDbSystem(system.getId()).getKerberosAuthDetails());
        assertEquals("MissingParameter", assertThrows(OciException.class, () -> mock.updateDbSystem(system.getId(),
                Map.of("kerberosAuthDetails", Map.of("kind", "ENABLED")), null)).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.updateDbSystem(system.getId(),
                Map.of("kerberosAuthDetails", Map.of("kind", "ON")), null)).getCode());

        when(vaultSecrets.getSecretVersion("ocid1.vaultsecret.oc1.iad.missing", 1L))
                .thenThrow(OciException.notAuthorizedOrNotFound("no such secret"));
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> mock.updateDbSystem(system.getId(), Map.of("kerberosAuthDetails", Map.of("kind", "ENABLED",
                        "credentials", List.of(Map.of("realmName", "EXAMPLE.COM",
                                "keytabSecretId", "ocid1.vaultsecret.oc1.iad.missing", "keytabSecretVersion", 1)))),
                        null)).getCode());

        mock.updateDbSystem(system.getId(), Map.of("kerberosAuthDetails", Map.of("kind", "DISABLED")), null);
        assertEquals(Map.of("kind", "DISABLED"), mock.getDbSystem(system.getId()).getKerberosAuthDetails());
    }

    @Test
    void aKeytabVersionMustBeAWholeNumber() {
        StoredDbSystem system = mock.createDbSystem(createDetails()).system();
        Map<String, Object> fractional = Map.of("realmName", "EXAMPLE.COM",
                "keytabSecretId", "ocid1.vaultsecret.oc1.iad.keytab", "keytabSecretVersion", 1.9);

        OciException e = assertThrows(OciException.class, () -> mock.updateDbSystem(system.getId(),
                Map.of("kerberosAuthDetails", Map.of("kind", "ENABLED", "credentials", List.of(fractional))), null));

        assertEquals("InvalidParameter", e.getCode());
        verify(vaultSecrets, never()).getSecretVersion(any(), anyLong());
        assertNull(mock.getDbSystem(system.getId()).getKerberosAuthDetails());
        assertEquals(7L, PsqlRequests.wholeNumber(7.0, "v"), "a whole number written with a fraction is still whole");
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> PsqlRequests.wholeNumber(1e30, "v")).getCode(), "too big for an int64");
    }

    @Test
    void anEntryThatIsNotAnObjectIsABadParameter() {
        StoredDbSystem system = mock.createDbSystem(createDetails()).system();
        List<Object> withNull = new ArrayList<>();
        withNull.add(null);

        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.updateDbSystem(system.getId(),
                Map.of("kerberosAuthDetails", Map.of("kind", "ENABLED", "credentials", List.of("bad"))), null))
                .getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.updateDbSystem(system.getId(),
                Map.of("odspInsightDetails", Map.of("kind", "ENABLED", "odspInsightList", withNull)), null))
                .getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> mock.createDbSystem(with("instancesDetails", List.of(42)))).getCode());
    }

    @Test
    void insightsAreRecordedOnCreateAndUpdate() {
        StoredDbSystem system = mock.createDbSystem(with("odspInsightDetails", Map.of("kind", "ENABLED",
                "odspInsightList", List.of(Map.of("insightType", "QUERY_INSIGHT", "retentionPeriodInDays", 7)))))
                .system();
        assertEquals(Map.of("kind", "ENABLED", "odspInsightList",
                        List.of(Map.of("insightType", "QUERY_INSIGHT", "retentionPeriodInDays", 7))),
                system.getOdspInsightDetails());

        mock.updateDbSystem(system.getId(), Map.of("odspInsightDetails", Map.of("kind", "DISABLED")), null);
        assertEquals(Map.of("kind", "DISABLED"), mock.getDbSystem(system.getId()).getOdspInsightDetails());
        assertEquals("InvalidParameter", assertThrows(OciException.class, () -> mock.createDbSystem(
                with("odspInsightDetails", Map.of("kind", "ENABLED",
                        "odspInsightList", List.of(Map.of("insightType", "LOCK_INSIGHT")))))).getCode());
    }

    @Test
    void onlyEightDbSystemsPerTenancyAndRegion() {
        List<StoredDbSystem> created = new ArrayList<>();
        for (int i = 0; i < PsqlService.LIMIT; i++) {
            created.add(mock.createDbSystem(createDetails()).system());
        }

        OciException e = assertThrows(OciException.class, () -> mock.createDbSystem(createDetails()));
        assertEquals("LimitExceeded", e.getCode());
        assertEquals(400, e.getHttpStatus());

        mock.deleteDbSystem(created.getFirst().getId(), null);
        mock.createDbSystem(createDetails());
    }

    @Test
    void aDbSystemReportsItsSubnetUntilItIsDeleted() {
        StoredDbSystem system = mock.createDbSystem(createDetails()).system();
        String subnet = "ocid1.subnet.oc1.iad.psqltestsubnet";

        assertEquals(List.of("DB system " + system.getId()), mock.resourcesUsing(subnet));

        mock.deleteDbSystem(system.getId(), null);
        assertEquals(List.of(), mock.resourcesUsing(subnet));
    }

    // ── Concurrent state changes ───────────────────────────────────────────────

    /**
     * Holds the first caller between its state check and its transition, which is where it asks
     * whether real mode is on, and lets a second caller try the same change meanwhile.
     */
    @Test
    void twoConcurrentStartsAcceptOneAndEveryWorkRequestFinishes() throws Exception {
        String id = activeRealSystem().getId();
        real.stopDbSystem(id, null);
        List<Runnable> queued = Collections.synchronizedList(new ArrayList<>());
        PsqlService deferred = new PsqlService(systems, config, null, workRequests, containers,
                OciContext.fromConfig(config), certificates, vaultSecrets, configurations, backups, clock, queued::add);
        AtomicBoolean armed = new AtomicBoolean();
        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(config.services().psql().mock()).thenAnswer(call -> {
            if (armed.compareAndSet(true, false)) {
                checked.countDown();
                release.await(5, TimeUnit.SECONDS);
            }
            return false;
        });
        List<String> accepted = Collections.synchronizedList(new ArrayList<>());
        List<String> refusals = Collections.synchronizedList(new ArrayList<>());
        Runnable start = () -> {
            try {
                accepted.add(deferred.startDbSystem(id, null));
            } catch (OciException e) {
                refusals.add(e.getHttpStatus() + " " + e.getCode());
            }
        };

        armed.set(true);
        Thread first = new Thread(start);
        first.start();
        assertTrue(checked.await(5, TimeUnit.SECONDS));
        Thread second = new Thread(start);
        second.start();
        // The second start waits for the lock the first holds; without one it would get through.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (second.isAlive() && second.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        release.countDown();
        first.join(5000);
        second.join(5000);

        assertEquals(1, accepted.size(), refusals.toString());
        assertEquals(List.of("409 IncorrectState"), refusals);
        for (Runnable task : List.copyOf(queued)) {
            task.run();
        }
        deferred.pollReadiness();
        assertEquals("ACTIVE", deferred.getDbSystem(id).getLifecycleState());
        assertEquals("SUCCEEDED", workRequest(accepted.getFirst()).getStatus());
        assertEquals(List.of(), workRequests.list(PsqlService.WR_SERVICE, null).stream()
                .filter(workRequest -> !Set.of("SUCCEEDED", "FAILED", "CANCELED").contains(workRequest.getStatus()))
                .map(StoredWorkRequest::getId)
                .toList());
    }

    // ── Events ─────────────────────────────────────────────────────────────────

    private PsqlService emitting(PsqlContainerManager manager, List<OciEvents.Event> events, List<String> partitions) {
        return new PsqlService(systems, config, null, workRequests, manager, OciContext.fromConfig(config),
                certificates, vaultSecrets, configurations, backups, clock, Runnable::run, NetworkReferences.NONE,
                events::add, (tenancy, region, task) -> {
                    partitions.add(tenancy + "/" + region);
                    task.run();
                });
    }

    @Test
    void aMockDbSystemEmitsTheEventsOfItsOperations() {
        List<OciEvents.Event> events = new ArrayList<>();
        PsqlService service = emitting(null, events, new ArrayList<>());

        StoredDbSystem system = service.createDbSystem(with("freeformTags", Map.of("team", "data"))).system();
        service.updateDbSystem(system.getId(), Map.of("displayName", "renamed"), null);
        service.changeCompartment(system.getId(), "ocid1.compartment.oc1..other", null);
        service.deleteDbSystem(system.getId(), null);

        assertEquals(beginAndEnd("createdbsystem", "updatedbsystem", "deletedbsystem"), types(events),
                "Oracle's reference has no event for a move");
        assertEquals(new OciEvents.Event("com.oraclecloud.postgresql.createdbsystem.end", "postgresql", COMPARTMENT,
                "orders-db", system.getId(), null, Map.of("team", "data"), system.getDefinedTags(), null),
                events.get(1));
    }

    @Test
    void theEndEventFollowsWhenTheContainerAnswersInThePartitionOfTheSystem() {
        List<OciEvents.Event> events = new ArrayList<>();
        List<String> partitions = new ArrayList<>();
        PsqlService service = emitting(containers, events, partitions);
        when(containers.probeReady(any())).thenReturn(false);

        service.createDbSystem(createDetails());
        service.pollReadiness();
        assertEquals(List.of("com.oraclecloud.postgresql.createdbsystem.begin"), types(events));
        assertEquals(List.of(), partitions);

        when(containers.probeReady(any())).thenReturn(true);
        service.pollReadiness();
        assertEquals(beginAndEnd("createdbsystem"), types(events));
        assertEquals(List.of(TENANCY + "/us-ashburn-1"), partitions);
    }

    @Test
    void anOperationThatFailsHasNoEndEvent() {
        List<OciEvents.Event> events = new ArrayList<>();
        PsqlService service = emitting(containers, events, new ArrayList<>());
        doThrow(new IllegalStateException("no such image")).when(containers).start(any(), any());

        PsqlService.Created created = service.createDbSystem(createDetails());

        assertEquals("FAILED", workRequest(created.workRequestId()).getStatus());
        assertEquals(List.of("com.oraclecloud.postgresql.createdbsystem.begin"), types(events));
    }

    private static List<String> beginAndEnd(String... operations) {
        return Arrays.stream(operations).map(operation -> "com.oraclecloud.postgresql." + operation)
                .flatMap(type -> Stream.of(type + ".begin", type + ".end"))
                .toList();
    }

    private static List<String> types(List<OciEvents.Event> events) {
        return events.stream().map(OciEvents.Event::eventType).toList();
    }
}
