package io.floci.oci.services.identity;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.model.StoredCompartment;
import io.floci.oci.services.identity.model.StoredGroup;
import io.floci.oci.services.identity.model.StoredPolicy;
import io.floci.oci.services.identity.model.StoredRegionSubscription;
import io.floci.oci.services.identity.model.StoredUser;
import io.floci.oci.services.identity.model.StoredUserGroupMembership;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class IdentityServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..testtenancy";

    private static final String OTHER_TENANCY = "ocid1.tenancy.oc1..othertenancy";

    private EmulatorConfig config;
    private IdentityService service;
    private WorkRequestService workRequests;
    private StorageBackend<String, StoredWorkRequest> workRequestStore;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        workRequestStore = new InMemoryStorage<>();
        workRequests = new WorkRequestService(workRequestStore, config);
        service = new IdentityService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), config, workRequests);
    }

    @Test
    void createAndGetCompartment() {
        StoredCompartment c = service.createCompartment(null, "dev", "Development", null, null);
        assertTrue(c.getId().startsWith("ocid1.compartment.oc1.."));
        assertEquals(TENANCY, c.getCompartmentId());
        assertEquals("ACTIVE", c.getLifecycleState());
        assertNotNull(c.getEtag());
        assertEquals("dev", service.getCompartment(c.getId()).getName());
    }

    @Test
    void duplicateCompartmentNameIsConflict() {
        service.createCompartment(null, "dev", "Development", null, null);
        OciException e = assertThrows(OciException.class,
                () -> service.createCompartment(null, "dev", "Again", null, null));
        assertEquals(409, e.getHttpStatus());
    }

    @Test
    void tenancyIdResolvesToRootCompartment() {
        StoredCompartment root = service.getCompartment(TENANCY);
        assertEquals(TENANCY, root.getId());
        assertEquals("root", root.getName());
    }

    @Test
    void listCompartmentsSubtree() {
        StoredCompartment parent = service.createCompartment(null, "parent", "p", null, null);
        StoredCompartment child = service.createCompartment(parent.getId(), "child", "c", null, null);

        List<StoredCompartment> direct = service.listCompartments(null, false);
        assertEquals(1, direct.size());

        List<StoredCompartment> subtree = service.listCompartments(null, true);
        assertEquals(2, subtree.size());

        assertEquals(child.getId(), service.listCompartments(parent.getId(), false).get(0).getId());
        OciException e = assertThrows(OciException.class,
                () -> service.listCompartments(parent.getId(), true));
        assertEquals("InvalidParameter", e.getCode());
    }

    @Test
    void deleteCompartmentRecordsSucceededWorkRequest() {
        StoredCompartment c = service.createCompartment(null, "gone", "d", null, null);
        String workRequestId = service.deleteCompartment(c.getId(), null);
        StoredCompartment deleted = service.getCompartment(c.getId());
        assertEquals("DELETED", deleted.getLifecycleState());
        assertTrue(deleted.getName().matches("gone\\.[A-Za-z0-9]{8}"), deleted.getName());
        StoredWorkRequest wr = workRequests.get(workRequestId);
        assertEquals("SUCCEEDED", wr.getStatus());
        assertEquals("DELETE_COMPARTMENT", wr.getOperationType());
        assertTrue(wr.getErrors().isEmpty());
    }

    @Test
    void compartmentsNestAtMostSixLevels() {
        String parent = null;
        for (int level = 1; level <= IdentityService.MAX_DEPTH; level++) {
            parent = service.createCompartment(parent, "level" + level, "d", null, null).getId();
        }
        String sixth = parent;
        OciException e = assertThrows(OciException.class,
                () -> service.createCompartment(sixth, "level7", "d", null, null));
        assertEquals(400, e.getHttpStatus());
        assertEquals("InvalidParameter", e.getCode());
        assertEquals("Compartments can be nested at most 6 levels below the tenancy; this would place"
                + " one at level 7.", e.getMessage());
    }

    @Test
    void moveCountsTheDepthOfTheMovedSubtree() {
        StoredCompartment a = service.createCompartment(null, "a", "d", null, null);
        StoredCompartment b = service.createCompartment(a.getId(), "b", "d", null, null);
        service.createCompartment(b.getId(), "c", "d", null, null);
        StoredCompartment d = service.createCompartment(null, "d", "d", null, null);
        StoredCompartment e = service.createCompartment(d.getId(), "e", "d", null, null);
        StoredCompartment f = service.createCompartment(e.getId(), "f", "d", null, null);
        StoredCompartment g = service.createCompartment(f.getId(), "g", "d", null, null);

        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.moveCompartment(a.getId(), g.getId(), null)).getCode());
        assertEquals("SUCCEEDED", workRequests.get(service.moveCompartment(a.getId(), e.getId(), null)).getStatus());
    }

    @Test
    void aTenancyHoldsAtMostAThousandCompartments() {
        String first = null;
        for (int i = 0; i < IdentityService.MAX_COMPARTMENTS; i++) {
            String id = service.createCompartment(null, "c" + i, "d", null, null).getId();
            if (first == null) {
                first = id;
            }
        }
        OciException e = assertThrows(OciException.class,
                () -> service.createCompartment(null, "one-too-many", "d", null, null));
        assertEquals(400, e.getHttpStatus());
        assertEquals("LimitExceeded", e.getCode());
        assertTrue(e.getMessage().startsWith("Maximum number of compartments"), e.getMessage());

        service.deleteCompartment(first, null);
        assertDoesNotThrow(() -> service.createCompartment(null, "after-delete", "d", null, null));
    }

    @Test
    void deleteCompartmentWithAChildFailsItsWorkRequest() {
        StoredCompartment parent = service.createCompartment(null, "parent", "p", null, null);
        StoredCompartment child = service.createCompartment(parent.getId(), "child", "c", null, null);

        StoredWorkRequest wr = workRequests.get(service.deleteCompartment(parent.getId(), null));

        assertEquals("FAILED", wr.getStatus());
        assertEquals("DELETE_COMPARTMENT", wr.getOperationType());
        assertEquals("Conflict", wr.getErrors().getFirst().getCode());
        assertEquals("The compartment must be empty before you can delete it. It still holds: compartment "
                + child.getId() + ".", wr.getErrors().getFirst().getMessage());
        StoredCompartment kept = service.getCompartment(parent.getId());
        assertEquals("ACTIVE", kept.getLifecycleState());
        assertEquals("parent", kept.getName());
    }

    @Test
    void deleteCompartmentChecksPoliciesAndOtherServices() {
        StorageBackend<String, StoredCompartment> compartments = new InMemoryStorage<>();
        StorageBackend<String, StoredPolicy> policies = new InMemoryStorage<>();
        List<String> queuesLeft = new ArrayList<>();
        CompartmentUsage queues = (tenancy, compartment) -> List.copyOf(queuesLeft);
        IdentityService identity = new IdentityService(compartments, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), policies, new InMemoryStorage<>(),
                config, workRequests, signedAs(TENANCY), List.of(queues));
        StoredCompartment dev = identity.createCompartment(null, "dev", "d", null, null);

        StoredPolicy policy = identity.createPolicy(dev.getId(), "p", "d",
                List.of("Allow group admins to read all-resources in compartment dev"), null, null, null);
        StoredWorkRequest blockedByPolicy = workRequests.get(identity.deleteCompartment(dev.getId(), null));
        assertEquals("FAILED", blockedByPolicy.getStatus());
        assertTrue(blockedByPolicy.getErrors().getFirst().getMessage().contains("policy " + policy.getId()));
        identity.deletePolicy(policy.getId(), null);

        queuesLeft.add("queue ocid1.queue.oc1.phx.q1");
        StoredWorkRequest blockedByQueue = workRequests.get(identity.deleteCompartment(dev.getId(), null));
        assertEquals("FAILED", blockedByQueue.getStatus());
        assertTrue(blockedByQueue.getErrors().getFirst().getMessage().contains("queue ocid1.queue.oc1.phx.q1"));
        assertEquals("ACTIVE", identity.getCompartment(dev.getId()).getLifecycleState());

        queuesLeft.clear();
        assertEquals("SUCCEEDED", workRequests.get(identity.deleteCompartment(dev.getId(), null)).getStatus());
    }

    @Test
    void userLifecycle() {
        StoredUser u = service.createUser("alice", "Alice", "alice@example.com", null, null);
        assertTrue(u.getId().startsWith("ocid1.user.oc1.."));
        assertEquals(Boolean.FALSE, u.getIsMfaActivated());

        StoredUser updated = service.updateUser(u.getId(), "Alice Updated", null, null, null, null);
        assertEquals("Alice Updated", updated.getDescription());

        service.deleteUser(u.getId(), null, id -> { });
        assertThrows(OciException.class, () -> service.getUser(u.getId()));
    }

    @Test
    void staleIfMatchOnUpdateIs412() {
        StoredUser u = service.createUser("bob", "Bob", null, null, null);
        OciException e = assertThrows(OciException.class,
                () -> service.updateUser(u.getId(), "x", null, null, null, "wrong-etag"));
        assertEquals(412, e.getHttpStatus());
    }

    @Test
    void membershipLifecycleAndCleanupOnUserDelete() {
        StoredUser u = service.createUser("carol", "Carol", null, null, null);
        StoredGroup g = service.createGroup("admins", "Admins", null, null);
        StoredUserGroupMembership m = service.addUserToGroup(u.getId(), g.getId());
        assertEquals(1, service.listMemberships(u.getId(), null).size());
        assertEquals(1, service.listMemberships(null, g.getId()).size());

        assertThrows(OciException.class, () -> service.addUserToGroup(u.getId(), g.getId()));

        service.deleteUser(u.getId(), null, id -> { });
        assertThrows(OciException.class, () -> service.getMembership(m.getId()));
    }

    @Test
    void policyRequiresStatements() {
        OciException e = assertThrows(OciException.class,
                () -> service.createPolicy(null, "p", "d", List.of(), null, null, null));
        assertEquals(400, e.getHttpStatus());

        StoredPolicy p = service.createPolicy(null, "p", "d",
                List.of("Allow group admins to manage all-resources in tenancy"), null, null, null);
        assertEquals(1, service.listPolicies(null).size());
        service.deletePolicy(p.getId(), null);
        assertTrue(service.listPolicies(null).isEmpty());
    }

    @Test
    void referenceDataShapes() {
        assertEquals(3, service.availabilityDomains(null).size());
        assertEquals("IAD", service.regionKey());
        assertTrue(service.regions().contains(Map.of("key", "IAD", "name", "us-ashburn-1")));
        assertEquals(Boolean.TRUE, service.regionSubscriptions().get(0).getIsHomeRegion());
        assertEquals(TENANCY, service.tenancy(TENANCY).get("id"));
        assertThrows(OciException.class, () -> service.tenancy("ocid1.tenancy.oc1..other"));
    }

    @Test
    void notFoundUsesNotAuthorizedOrNotFoundCode() {
        OciException e = assertThrows(OciException.class,
                () -> service.getUser("ocid1.user.oc1..missing"));
        assertEquals("NotAuthorizedOrNotFound", e.getCode());
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void missingRequiredFieldIs400() {
        OciException e = assertThrows(OciException.class,
                () -> service.createUser(null, "desc", null, null, null));
        assertEquals("MissingParameter", e.getCode());
        assertEquals(400, e.getHttpStatus());
    }

    @Test
    void createWithoutTags() {
        StoredCompartment c = service.createCompartment(null, "tagless", "d",
                Map.of("team", "dev"), null);
        assertEquals("dev", c.getFreeformTags().get("team"));
    }

    @Test
    void regionKeyUsesTheSdkRegionCode() {
        lenient().when(config.defaultRegion()).thenReturn("sa-saopaulo-1");
        assertEquals("GRU", service.regionKey());
        assertEquals("GRU", service.tenancy(TENANCY).get("homeRegionKey"));
    }

    @Test
    void requestTenancyScopesRootDefaultsAndTenancyLookup() {
        IdentityService scoped = new IdentityService(new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), config, workRequests,
                signedAs(OTHER_TENANCY));

        assertEquals(OTHER_TENANCY, scoped.getCompartment(OTHER_TENANCY).getId());
        assertEquals(OTHER_TENANCY,
                scoped.createCompartment(null, "dev", "d", null, null).getCompartmentId());
        assertEquals(OTHER_TENANCY,
                scoped.createUser("alice", "d", null, null, null).getCompartmentId());
        assertEquals(OTHER_TENANCY, scoped.tenancy(OTHER_TENANCY).get("id"));
        assertThrows(OciException.class, () -> scoped.tenancy(TENANCY));
    }

    @Test
    void legacyDefaultTenancyRecordsAreAdoptedBySignedTenancy() {
        TenancyAwareStorageBackend<StoredCompartment> compartments = tenancyAware(OTHER_TENANCY);
        TenancyAwareStorageBackend<StoredUser> users = tenancyAware(OTHER_TENANCY);
        TenancyAwareStorageBackend<StoredPolicy> policies = tenancyAware(OTHER_TENANCY);

        StoredCompartment legacy = new StoredCompartment();
        legacy.setId("ocid1.compartment.oc1..legacy");
        legacy.setCompartmentId(TENANCY);
        legacy.setName("legacy");
        legacy.setTimeCreated("2026-01-01T00:00:00Z");
        compartments.putForTenancy(OTHER_TENANCY, legacy.getId(), legacy);
        StoredCompartment own = new StoredCompartment();
        own.setId("ocid1.compartment.oc1..own");
        own.setCompartmentId(TENANCY);
        own.setName("own");
        own.setTimeCreated("2026-01-01T00:00:00Z");
        compartments.putForTenancy(TENANCY, own.getId(), own);
        StoredUser user = new StoredUser();
        user.setId("ocid1.user.oc1..legacy");
        user.setCompartmentId(TENANCY);
        users.putForTenancy(OTHER_TENANCY, user.getId(), user);
        StoredPolicy policy = new StoredPolicy();
        policy.setId("ocid1.policy.oc1..legacy");
        policy.setCompartmentId(TENANCY);
        policy.setTimeCreated("2026-01-01T00:00:00Z");
        policies.putForTenancy(OTHER_TENANCY, policy.getId(), policy);

        IdentityService scoped = new IdentityService(compartments, users,
                tenancyAware(OTHER_TENANCY), tenancyAware(OTHER_TENANCY), policies,
                tenancyAware(OTHER_TENANCY), config, workRequests, signedAs(OTHER_TENANCY));
        scoped.adoptLegacyRootRecords();
        scoped.adoptLegacyRootRecords();

        assertEquals(List.of(legacy.getId()), scoped.listCompartments(null, false).stream()
                .map(StoredCompartment::getId).toList());
        assertEquals(List.of(legacy.getId()), scoped.listCompartments(null, true).stream()
                .map(StoredCompartment::getId).toList());
        assertEquals(OTHER_TENANCY, scoped.getUser(user.getId()).getCompartmentId());
        assertEquals(List.of(policy.getId()), scoped.listPolicies(null).stream()
                .map(StoredPolicy::getId).toList());
        assertEquals(TENANCY, compartments.getForTenancy(TENANCY, own.getId())
                .orElseThrow().getCompartmentId());
    }

    private static OciContext signedAs(String tenancy) {
        return signedAs(tenancy, "us-ashburn-1");
    }

    private static OciContext signedAs(String tenancy, String region) {
        OciContext context = mock(OciContext.class);
        lenient().when(context.tenancyId()).thenReturn(tenancy);
        lenient().when(context.realm()).thenReturn("oc1");
        lenient().when(context.region()).thenReturn(region);
        return context;
    }

    @Test
    void onlyTheHomeRegionAndSubscribedRegionsOfItsRealmAreSubscribed() {
        assertTrue(service.isSubscribed("us-ashburn-1"));
        assertFalse(service.isSubscribed("us-phoenix-1"));

        service.createRegionSubscription("PHX");

        assertTrue(service.isSubscribed("us-phoenix-1"));
        assertFalse(service.isSubscribed("uk-gov-london-1"));
        assertFalse(service.isSubscribed("not-a-region"));
    }

    // Reads without a request context fall back to readsAs, standing in for the signed tenancy.
    private static <V> TenancyAwareStorageBackend<V> tenancyAware(String readsAs) {
        return new TenancyAwareStorageBackend<>(new InMemoryStorage<>(), null, readsAs);
    }

    @Test
    void listCompartmentsFiltersAndSorts() {
        StoredCompartment b = service.createCompartment(null, "beta", "d", null, null);
        StoredCompartment a = service.createCompartment(null, "alpha", "d", null, null);
        service.deleteCompartment(b.getId(), null);

        assertEquals(List.of(a.getId()), ids(service.listCompartments(
                null, false, "alpha", null, null, null, null)));
        assertEquals(List.of(b.getId()), ids(service.listCompartments(
                null, false, null, "deleted", null, null, null)));
        assertEquals(List.of(a.getId(), b.getId()), ids(service.listCompartments(
                null, false, null, null, "NAME", null, "ANY")));
        assertEquals(List.of(b.getId(), a.getId()), ids(service.listCompartments(
                null, false, null, null, "NAME", "DESC", "ACCESSIBLE")));

        OciException e = assertThrows(OciException.class, () -> service.listCompartments(
                null, false, null, null, "SIZE", null, null));
        assertEquals("InvalidParameter", e.getCode());
    }

    @Test
    void listCompartmentsAppliesSortOrderWithoutSortBy() {
        StoredCompartment older = service.createCompartment(null, "older", "d", null, null);
        StoredCompartment newer = service.createCompartment(null, "newer", "d", null, null);
        older.setTimeCreated("2026-01-01T00:00:00Z");
        newer.setTimeCreated("2026-01-02T00:00:00Z");

        assertEquals(List.of(older.getId(), newer.getId()), ids(service.listCompartments(
                null, false, null, null, null, null, null)));
        assertEquals(List.of(newer.getId(), older.getId()), ids(service.listCompartments(
                null, false, null, null, null, "DESC", null)));
    }

    @Test
    void moveCompartmentReparentsAndRecordsWorkRequest() {
        StoredCompartment src = service.createCompartment(null, "src", "d", null, null);
        StoredCompartment dst = service.createCompartment(null, "dst", "d", null, null);

        String wr = service.moveCompartment(src.getId(), dst.getId(), src.getEtag());

        assertEquals(dst.getId(), service.getCompartment(src.getId()).getCompartmentId());
        assertEquals("SUCCEEDED", workRequests.get("identity", wr).getStatus());
    }

    @Test
    void moveCompartmentRejectsCyclesRootAndNameClashes() {
        StoredCompartment parent = service.createCompartment(null, "parent", "d", null, null);
        StoredCompartment child = service.createCompartment(parent.getId(), "child", "d", null, null);
        service.createCompartment(null, "child", "d", null, null);

        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.moveCompartment(parent.getId(), child.getId(), null)).getCode());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.moveCompartment(TENANCY, parent.getId(), null)).getCode());
        assertEquals(409, assertThrows(OciException.class,
                () -> service.moveCompartment(child.getId(), TENANCY, null)).getHttpStatus());
        assertEquals("RelatedResourceNotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.moveCompartment(child.getId(), "ocid1.compartment.oc1..none", null))
                .getCode());
    }

    @Test
    void recoverCompartmentRestoresDeletedOnly() {
        StoredCompartment c = service.createCompartment(null, "gone", "d", null, null);
        assertEquals("Conflict", assertThrows(OciException.class,
                () -> service.recoverCompartment(c.getId(), null)).getCode());

        service.deleteCompartment(c.getId(), null);
        StoredCompartment recovered = service.recoverCompartment(c.getId(), null);

        assertEquals("ACTIVE", recovered.getLifecycleState());
        assertEquals("ACTIVE", service.getCompartment(c.getId()).getLifecycleState());
    }

    @Test
    void recoverCompartmentKeepsTheSuffixedName() {
        StoredCompartment c = service.createCompartment(null, "reused", "d", null, null);
        service.deleteCompartment(c.getId(), null);
        String deletedName = service.getCompartment(c.getId()).getName();
        service.createCompartment(null, "reused", "d", null, null);

        StoredCompartment recovered = service.recoverCompartment(c.getId(), null);

        assertEquals("ACTIVE", recovered.getLifecycleState());
        assertEquals(deletedName, recovered.getName());
    }

    @Test
    void deletingADeletedCompartmentKeepsItsName() {
        StoredCompartment c = service.createCompartment(null, "twice", "d", null, null);
        service.deleteCompartment(c.getId(), null);
        String deletedName = service.getCompartment(c.getId()).getName();

        StoredWorkRequest retry = workRequests.get(service.deleteCompartment(c.getId(), null));

        assertEquals("SUCCEEDED", retry.getStatus());
        assertEquals(deletedName, service.getCompartment(c.getId()).getName());
        assertEquals("DELETED", service.getCompartment(c.getId()).getLifecycleState());
    }

    @Test
    void recoverCompartmentRespectsTheCountLimit() {
        String first = service.createCompartment(null, "c0", "d", null, null).getId();
        for (int i = 1; i < IdentityService.MAX_COMPARTMENTS; i++) {
            service.createCompartment(null, "c" + i, "d", null, null);
        }
        service.deleteCompartment(first, null);
        service.createCompartment(null, "replacement", "d", null, null);

        OciException e = assertThrows(OciException.class, () -> service.recoverCompartment(first, null));

        assertEquals("LimitExceeded", e.getCode());
        assertEquals("DELETED", service.getCompartment(first).getLifecycleState());
    }

    @Test
    void recoverCompartmentRespectsTheDepthLimit() {
        StoredCompartment a = service.createCompartment(null, "a", "d", null, null);
        StoredCompartment child = service.createCompartment(a.getId(), "child", "d", null, null);
        service.deleteCompartment(child.getId(), null);
        String parent = null;
        for (int level = 1; level < IdentityService.MAX_DEPTH; level++) {
            parent = service.createCompartment(parent, "level" + level, "d", null, null).getId();
        }
        service.moveCompartment(a.getId(), parent, null);

        OciException e = assertThrows(OciException.class,
                () -> service.recoverCompartment(child.getId(), null));

        assertEquals("InvalidParameter", e.getCode());
        assertEquals("DELETED", service.getCompartment(child.getId()).getLifecycleState());
    }

    @Test
    void regionsAreScopedToTheRealm() {
        List<Map<String, String>> regions = service.regions();
        assertTrue(regions.contains(Map.of("key", "GRU", "name", "sa-saopaulo-1")));
        assertFalse(regions.stream().anyMatch(r -> r.get("name").equals("uk-gov-london-1")));
    }

    @Test
    void regionsAlwaysListTheHomeRegion() {
        assertEquals(1, service.regions().stream()
                .filter(r -> r.get("name").equals("us-ashburn-1")).count());
    }

    @Test
    void regionsListAHomeRegionOutsideTheTableFirst() {
        lenient().when(config.defaultRegion()).thenReturn("xx-floci-1");

        List<Map<String, String>> regions = service.regions();
        assertEquals("xx-floci-1", regions.getFirst().get("name"));
        assertEquals(service.regionKey(), regions.getFirst().get("key"));
    }

    @Test
    void regionSubscriptionLifecycle() {
        StoredRegionSubscription phx = service.createRegionSubscription("phx");

        assertEquals("PHX", phx.getRegionKey());
        assertEquals("us-phoenix-1", phx.getRegionName());
        assertEquals(Boolean.FALSE, phx.getIsHomeRegion());
        assertEquals(List.of("IAD", "PHX"), service.regionSubscriptions().stream()
                .map(StoredRegionSubscription::getRegionKey).toList());

        assertEquals(409, assertThrows(OciException.class,
                () -> service.createRegionSubscription("PHX")).getHttpStatus());
        assertEquals(409, assertThrows(OciException.class,
                () -> service.createRegionSubscription("IAD")).getHttpStatus());
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.createRegionSubscription("LTN")).getCode());
    }

    @Test
    void concurrentRegionSubscriptionsConflictExactlyOnce() throws Exception {
        int callers = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<StoredRegionSubscription>> calls = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(callers)) {
            for (int i = 0; i < callers; i++) {
                calls.add(executor.submit(() -> {
                    start.await();
                    return service.createRegionSubscription("PHX");
                }));
            }
            start.countDown();
        }

        int succeeded = 0;
        for (Future<StoredRegionSubscription> call : calls) {
            try {
                call.get();
                succeeded++;
            } catch (ExecutionException e) {
                assertEquals(409, assertInstanceOf(OciException.class, e.getCause()).getHttpStatus());
            }
        }
        assertEquals(1, succeeded);
    }

    @Test
    void availabilityDomainNamesFollowTheRealFormat() {
        assertEquals(List.of("Floc:US-ASHBURN-AD-1", "Floc:US-ASHBURN-AD-2", "Floc:US-ASHBURN-AD-3"),
                adNames(service));
        assertEquals("Floc:PHX-AD-1", adNames(identityIn(TENANCY, "us-phoenix-1")).getFirst());
        assertEquals("Floc:US-CHICAGO-1-AD-1", adNames(identityIn(TENANCY, "us-chicago-1")).getFirst());

        String other = adNames(identityIn(OTHER_TENANCY, "us-ashburn-1")).getFirst();
        assertTrue(other.matches("[A-Za-z]{4}:US-ASHBURN-AD-1"), other);
        assertNotEquals("Floc", other.substring(0, 4));
        assertEquals(other, adNames(identityIn(OTHER_TENANCY, "us-ashburn-1")).getFirst());

        IdentityService phoenix = identityIn(TENANCY, "us-phoenix-1");
        assertEquals("FAULT-DOMAIN-1", phoenix.faultDomains(TENANCY, "Floc:PHX-AD-2").getFirst().get("name"));
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> phoenix.faultDomains(TENANCY, "Floc:US-PHOENIX-1-AD-1")).getCode());
    }

    @Test
    void anAvailabilityDomainNamesItsRegionWithinTheCallersRealmAndSubscriptions() {
        assertEquals(Optional.of("us-ashburn-1"), service.availabilityDomainRegion("Floc:US-ASHBURN-AD-2"));
        assertEquals(Optional.empty(), service.availabilityDomainRegion("Floc:PHX-AD-1"));
        service.createRegionSubscription("PHX");
        service.createRegionSubscription("ORD");

        assertEquals(Optional.of("us-phoenix-1"), service.availabilityDomainRegion("Floc:PHX-AD-1"));
        assertEquals(Optional.of("us-phoenix-1"), service.availabilityDomainRegion("floc:phx-ad-3"));
        assertEquals(Optional.of("us-ashburn-1"), service.availabilityDomainRegion("Floc:US-ASHBURN-AD-2"));
        assertEquals(Optional.of("us-chicago-1"), service.availabilityDomainRegion("Floc:US-CHICAGO-1-AD-1"));
        assertEquals(Optional.empty(), service.availabilityDomainRegion("Floc:US-PHOENIX-1-AD-1"));
        assertEquals(Optional.empty(), service.availabilityDomainRegion("Floc:PHX-AD-4"));
        assertEquals(Optional.empty(), service.availabilityDomainRegion("Xxxx:PHX-AD-1"));
        assertEquals(Optional.empty(), service.availabilityDomainRegion("Floc:UK-GOV-LONDON-1-AD-1"));
        assertEquals(Optional.empty(), service.availabilityDomainRegion(null));

        String other = adNames(identityIn(OTHER_TENANCY, "us-ashburn-1")).getFirst();
        assertEquals(Optional.empty(), service.availabilityDomainRegion(other));
    }

    @Test
    void anAvailabilityDomainOfAHomeRegionOutsideTheTableNamesThatRegion() {
        lenient().when(config.defaultRegion()).thenReturn("xx-floci-1");

        assertEquals(Optional.of("xx-floci-1"), service.availabilityDomainRegion("Floc:XX-FLOCI-1-AD-2"));
        assertEquals(Optional.empty(), service.availabilityDomainRegion("Floc:XX-FLOCI-2-AD-2"));
    }

    private IdentityService identityIn(String tenancy, String region) {
        return new IdentityService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), config,
                workRequests, signedAs(tenancy, region));
    }

    private static List<String> adNames(IdentityService identity) {
        return identity.availabilityDomains(null).stream().map(ad -> (String) ad.get("name")).toList();
    }

    @Test
    void faultDomainsBelongToAnAvailabilityDomain() {
        String ad = (String) service.availabilityDomains(null).get(1).get("name");

        List<Map<String, Object>> fds = service.faultDomains(TENANCY, ad);

        assertEquals(3, fds.size());
        assertEquals("FAULT-DOMAIN-1", fds.get(0).get("name"));
        assertEquals(ad, fds.get(0).get("availabilityDomain"));
        assertEquals(TENANCY, fds.get(0).get("compartmentId"));
        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.faultDomains(TENANCY, "nope:AD-9")).getCode());
        assertEquals("MissingParameter", assertThrows(OciException.class,
                () -> service.faultDomains(TENANCY, null)).getCode());
    }

    @Test
    void listUsers_ordersByInstantNotText() {
        InMemoryStorage<String, StoredUser> users = new InMemoryStorage<>();
        IdentityService seeded = new IdentityService(new InMemoryStorage<>(), users,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), config, workRequests);
        users.put("later", user("later", "2026-01-01T00:00:00.001Z"));
        users.put("earlier", user("earlier", "2026-01-01T00:00:00Z"));
        assertEquals(List.of("earlier", "later"), seeded.listUsers().stream().map(StoredUser::getId).toList());
    }

    private static StoredUser user(String id, String timeCreated) {
        StoredUser user = new StoredUser();
        user.setId(id);
        user.setTimeCreated(timeCreated);
        return user;
    }

    private static List<String> ids(List<StoredCompartment> compartments) {
        return compartments.stream().map(StoredCompartment::getId).toList();
    }
}
