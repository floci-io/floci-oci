package io.floci.oci.services.identity;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.RegionRestriction;
import io.floci.oci.core.common.Regions;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.tenancy.StoredTenancy;
import io.floci.oci.core.tenancy.TenancyNames;
import io.floci.oci.core.tenancy.TenancyRegistry;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.model.StoredCompartment;
import io.floci.oci.services.identity.model.StoredGroup;
import io.floci.oci.services.identity.model.StoredPolicy;
import io.floci.oci.services.identity.model.StoredRegionSubscription;
import io.floci.oci.services.identity.model.StoredUser;
import io.floci.oci.services.identity.model.StoredUserGroupMembership;
import io.floci.oci.services.identity.policy.PolicyStatementParser;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@ApplicationScoped
public class IdentityService {

    private static final Logger LOG = Logger.getLogger(IdentityService.class);
    private static final String ADMINISTRATORS_GROUP = "Administrators";
    private static final String DEFAULT_ADMIN_POLICY = "Tenant_Admin_Policy";
    private static final int AVAILABILITY_DOMAINS = 3;
    private static final int FAULT_DOMAINS_PER_AD = 3;
    private static final Set<String> ACCESS_LEVELS = Set.of("ANY", "ACCESSIBLE");
    private static final Set<String> COMPARTMENT_SORT_FIELDS = Set.of("TIMECREATED", "NAME");
    private static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");
    private static final Set<String> COMPARTMENT_STATES =
            Set.of("CREATING", "ACTIVE", "INACTIVE", "DELETING", "DELETED");

    private static final String DEFAULT_AD_PREFIX = "Floc";
    private static final String AD_PREFIX_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    /** The original regions keep historical AD names (oci-go-sdk examples: PHX-AD-1, US-ASHBURN-AD-1). */
    private static final Map<String, String> LEGACY_AD_REGION_PARTS =
            Map.of("us-phoenix-1", "PHX", "us-ashburn-1", "US-ASHBURN");
    /** "Maximum nested compartment hierarchy levels: 6" (Working_with_Compartments.htm). */
    static final int MAX_DEPTH = 6;
    /** "Compartments in a tenancy: 1000" (the IAM table of Oracle's service limits). */
    static final int MAX_COMPARTMENTS = 1000;
    static final int COMPARTMENT_LOCK_STRIPES = 64;

    private final StorageBackend<String, StoredCompartment> compartments;
    private final StorageBackend<String, StoredUser> users;
    private final StorageBackend<String, StoredGroup> groups;
    private final StorageBackend<String, StoredUserGroupMembership> memberships;
    private final StorageBackend<String, StoredPolicy> policies;
    private final StorageBackend<String, StoredRegionSubscription> regionSubscriptions;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final TenancyRegistry tenancies;
    private final Iterable<CompartmentUsage> compartmentUsages;
    private final Iterable<RegionRestriction> regionRestrictions;
    private final IdentityEvents events;
    /**
     * Compartment locks, striped. A service creating a resource in a compartment, or moving one
     * into it, holds the read side from its ACTIVE check to its write; deletion holds the write
     * side from its emptiness scan to the state change, so neither can slip between the other's
     * steps. A compartment always maps to the same stripe, and the fixed count keeps request-supplied
     * IDs, including ones that do not exist, from growing the set.
     */
    private final ReentrantReadWriteLock[] compartmentLocks = Stream.generate(ReentrantReadWriteLock::new)
            .limit(COMPARTMENT_LOCK_STRIPES).toArray(ReentrantReadWriteLock[]::new);

    @Inject
    public IdentityService(StorageFactory storageFactory, EmulatorConfig config,
                           ServiceRegistry serviceRegistry, WorkRequestService workRequests,
                           OciContext ociContext, TenancyRegistry tenancies,
                           Instance<CompartmentUsage> compartmentUsages,
                           Instance<RegionRestriction> regionRestrictions, Instance<OciEvents> events) {
        this.config = config;
        this.compartmentUsages = compartmentUsages;
        this.regionRestrictions = regionRestrictions;
        this.events = new IdentityEvents(OciEvents.of(events));
        this.ociContext = ociContext;
        this.tenancies = tenancies;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.compartments = storageFactory.createGlobal("identity", "identity-compartments.json",
                new TypeReference<Map<String, StoredCompartment>>() {});
        this.users = storageFactory.createGlobal("identity", "identity-users.json",
                new TypeReference<Map<String, StoredUser>>() {});
        this.groups = storageFactory.createGlobal("identity", "identity-groups.json",
                new TypeReference<Map<String, StoredGroup>>() {});
        this.memberships = storageFactory.createGlobal("identity", "identity-memberships.json",
                new TypeReference<Map<String, StoredUserGroupMembership>>() {});
        this.policies = storageFactory.createGlobal("identity", "identity-policies.json",
                new TypeReference<Map<String, StoredPolicy>>() {});
        this.regionSubscriptions = storageFactory.createGlobal("identity",
                "identity-region-subscriptions.json",
                new TypeReference<Map<String, StoredRegionSubscription>>() {});
    }

    IdentityService(StorageBackend<String, StoredCompartment> compartments,
                    StorageBackend<String, StoredUser> users,
                    StorageBackend<String, StoredGroup> groups,
                    StorageBackend<String, StoredUserGroupMembership> memberships,
                    StorageBackend<String, StoredPolicy> policies,
                    StorageBackend<String, StoredRegionSubscription> regionSubscriptions,
                    EmulatorConfig config,
                    WorkRequestService workRequests) {
        this(compartments, users, groups, memberships, policies, regionSubscriptions, config,
                workRequests, OciContext.fromConfig(config));
    }

    IdentityService(StorageBackend<String, StoredCompartment> compartments,
                    StorageBackend<String, StoredUser> users,
                    StorageBackend<String, StoredGroup> groups,
                    StorageBackend<String, StoredUserGroupMembership> memberships,
                    StorageBackend<String, StoredPolicy> policies,
                    StorageBackend<String, StoredRegionSubscription> regionSubscriptions,
                    EmulatorConfig config,
                    WorkRequestService workRequests,
                    OciContext ociContext) {
        this(compartments, users, groups, memberships, policies, regionSubscriptions, config,
                workRequests, ociContext, List.of());
    }

    IdentityService(StorageBackend<String, StoredCompartment> compartments,
                    StorageBackend<String, StoredUser> users,
                    StorageBackend<String, StoredGroup> groups,
                    StorageBackend<String, StoredUserGroupMembership> memberships,
                    StorageBackend<String, StoredPolicy> policies,
                    StorageBackend<String, StoredRegionSubscription> regionSubscriptions,
                    EmulatorConfig config,
                    WorkRequestService workRequests,
                    OciContext ociContext,
                    Iterable<CompartmentUsage> compartmentUsages) {
        this(compartments, users, groups, memberships, policies, regionSubscriptions, config,
                workRequests, ociContext, compartmentUsages, OciEvents.NONE);
    }

    IdentityService(StorageBackend<String, StoredCompartment> compartments,
                    StorageBackend<String, StoredUser> users,
                    StorageBackend<String, StoredGroup> groups,
                    StorageBackend<String, StoredUserGroupMembership> memberships,
                    StorageBackend<String, StoredPolicy> policies,
                    StorageBackend<String, StoredRegionSubscription> regionSubscriptions,
                    EmulatorConfig config,
                    WorkRequestService workRequests,
                    OciContext ociContext,
                    Iterable<CompartmentUsage> compartmentUsages,
                    OciEvents events) {
        this.events = new IdentityEvents(events);
        this.compartmentUsages = compartmentUsages;
        this.regionRestrictions = List.of();
        this.ociContext = ociContext;
        this.tenancies = new TenancyRegistry(new InMemoryStorage<>(), config, ociContext);
        this.compartments = compartments;
        this.users = users;
        this.groups = groups;
        this.memberships = memberships;
        this.policies = policies;
        this.regionSubscriptions = regionSubscriptions;
        this.config = config;
        this.serviceRegistry = null;
        this.workRequests = workRequests;
    }

    /** For the credential services beside this one, whose events name the user. */
    IdentityEvents events() {
        return events;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("identity")
                .enabled(config.services().identity().enabled())
                .storageKey("identity")
                .resourceClasses(IdentityController.class, CustomerSecretKeyController.class, ApiKeyController.class,
                        AuthTokenController.class)
                .global(true)
                .build());
        adoptLegacyRootRecords();
    }

    /**
     * Before identity followed the signed tenancy, a request signed as another tenancy stored
     * its records in that tenancy's partition with the default tenancy as their root. OCI
     * never parents a record in another tenancy, so those references are rewritten to the
     * partition's own tenancy.
     */
    void adoptLegacyRootRecords() {
        adoptLegacyRoot("compartments", compartments,
                StoredCompartment::getCompartmentId, StoredCompartment::setCompartmentId);
        adoptLegacyRoot("users", users, StoredUser::getCompartmentId, StoredUser::setCompartmentId);
        adoptLegacyRoot("groups", groups,
                StoredGroup::getCompartmentId, StoredGroup::setCompartmentId);
        adoptLegacyRoot("memberships", memberships, StoredUserGroupMembership::getCompartmentId,
                StoredUserGroupMembership::setCompartmentId);
        adoptLegacyRoot("policies", policies,
                StoredPolicy::getCompartmentId, StoredPolicy::setCompartmentId);
    }

    private <V> void adoptLegacyRoot(String kind, StorageBackend<String, V> store,
                                     Function<V, String> getCompartmentId,
                                     BiConsumer<V, String> setCompartmentId) {
        String defaultTenancyId = config.defaultTenancyId();
        int adopted = 0;
        for (Map.Entry<String, Map<String, V>> partition
                : TenancyAwareStorageBackend.entriesByPartition(store).entrySet()) {
            String tenancy = partition.getKey();
            if (tenancy.equals(defaultTenancyId)) {
                continue;
            }
            for (Map.Entry<String, V> record : partition.getValue().entrySet()) {
                if (defaultTenancyId.equals(getCompartmentId.apply(record.getValue()))) {
                    setCompartmentId.accept(record.getValue(), tenancy);
                    TenancyAwareStorageBackend.putIn(store, tenancy, record.getKey(), record.getValue());
                    adopted++;
                }
            }
        }
        if (adopted > 0) {
            // Flush now: storage reloads from disk during startup and would drop the rewrite.
            store.flush();
            LOG.infov("Adopted {0} legacy identity {1} into their signed tenancy", adopted, kind);
        }
    }

    // ── Compartments ───────────────────────────────────────────────────────────
    // Compartment writes are synchronized: each checks the tree (cycles, unique names, parent
    // state) before it writes, and concurrent writes must not interleave between the two.

    public synchronized StoredCompartment createCompartment(String parentId, String name, String description,
                                               Map<String, String> freeformTags,
                                               Map<String, Map<String, Object>> definedTags) {
        requireNonBlank(name, "name");
        requireNonBlank(description, "description");
        String parent = parentId != null ? parentId : tenancyId();
        requireUniqueName(parent, name, null);
        requireDepth(levelOf(parent) + 1);
        requireCompartmentCapacity();
        StoredCompartment c = new StoredCompartment();
        c.setId(Ocids.generateGlobal("compartment", ociContext.realm()));
        c.setCompartmentId(parent);
        c.setName(name);
        c.setDescription(description);
        c.setTimeCreated(Instant.now().toString());
        c.setLifecycleState("ACTIVE");
        c.setIsAccessible(true);
        c.setFreeformTags(freeformTags);
        c.setDefinedTags(definedTags);
        c.setEtag(Etags.newEtag());
        compartments.put(c.getId(), c);
        LOG.infof("createCompartment %s (%s)", name, c.getId());
        return c;
    }

    public StoredCompartment getCompartment(String compartmentId) {
        if (compartmentId.equals(tenancyId())) {
            return rootCompartment();
        }
        return compartments.get(compartmentId)
                .orElseThrow(() -> notFound("compartment", compartmentId));
    }

    public List<StoredCompartment> listCompartments(String parentId, boolean subtree) {
        return listCompartments(parentId, subtree, null, null, null, null, null);
    }

    public List<StoredCompartment> listCompartments(String parentId, boolean subtree, String name,
                                                    String lifecycleState, String sortBy,
                                                    String sortOrder, String accessLevel) {
        String parent = parentId != null ? parentId : tenancyId();
        requireOneOf(accessLevel, "accessLevel", ACCESS_LEVELS);
        requireOneOf(sortBy, "sortBy", COMPARTMENT_SORT_FIELDS);
        requireOneOf(sortOrder, "sortOrder", SORT_ORDERS);
        String state = lifecycleState != null ? lifecycleState.toUpperCase(Locale.ROOT) : null;
        requireOneOf(state, "lifecycleState", COMPARTMENT_STATES);
        if (subtree && !parent.equals(tenancyId())) {
            throw OciException.invalidParameter(
                    "compartmentIdInSubtree can only be true when compartmentId is the tenancy.");
        }
        return compartments.scan(k -> true).stream()
                .filter(c -> subtree ? isInSubtree(c, parent) : parent.equals(c.getCompartmentId()))
                .filter(c -> name == null || name.equals(c.getName()))
                .filter(c -> state == null || state.equals(c.getLifecycleState()))
                .sorted(compartmentOrder(sortBy, sortOrder))
                .toList();
    }

    public synchronized StoredCompartment updateCompartment(String compartmentId, String name, String description,
                                               Map<String, String> freeformTags,
                                               Map<String, Map<String, Object>> definedTags,
                                               String ifMatch) {
        StoredCompartment c = getCompartment(compartmentId);
        Etags.checkIfMatch(ifMatch, c.getEtag());
        if (name != null) {
            c.setName(name);
        }
        if (description != null) {
            c.setDescription(description);
        }
        if (freeformTags != null) {
            c.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            c.setDefinedTags(definedTags);
        }
        c.setEtag(Etags.newEtag());
        compartments.put(c.getId(), c);
        return c;
    }

    /**
     * Deletion is async on real OCI: a work request either deletes the compartment or fails and
     * leaves it ACTIVE. It "must be empty of all resources", in every region: child
     * compartments, policies, and anything another service holds there. A deleted compartment
     * gets a random suffix on its name, which recovery keeps. Deleting it again changes nothing,
     * so a retried delete does not stack suffixes.
     */
    public String deleteCompartment(String compartmentId, String ifMatch) {
        // Taken before the monitor, the same order as a service that holds a compartment's read
        // lock and then calls into Identity.
        Lock deletion = compartmentLock(compartmentId).writeLock();
        deletion.lock();
        try {
            return deleteCompartmentLocked(compartmentId, ifMatch);
        } finally {
            deletion.unlock();
        }
    }

    /** The read side of a compartment's lock, held while a resource is created in or moved into it. */
    public Lock compartmentUseLock(String compartmentId) {
        return compartmentLock(compartmentId).readLock();
    }

    private ReentrantReadWriteLock compartmentLock(String compartmentId) {
        return compartmentLocks[Math.floorMod(compartmentId.hashCode(), COMPARTMENT_LOCK_STRIPES)];
    }

    private synchronized String deleteCompartmentLocked(String compartmentId, String ifMatch) {
        StoredCompartment c = compartments.get(compartmentId)
                .orElseThrow(() -> notFound("compartment", compartmentId));
        Etags.checkIfMatch(ifMatch, c.getEtag());
        String uri = "/20160918/compartments/" + compartmentId;
        if ("DELETED".equals(c.getLifecycleState())) {
            return workRequests.succeeded("identity", "DELETE_COMPARTMENT", c.getCompartmentId(),
                    List.of(WorkRequestService.resource("COMPARTMENT", "DELETED", compartmentId, uri)));
        }
        List<String> remaining = contentsOf(compartmentId);
        if (!remaining.isEmpty()) {
            String held = String.join(", ", remaining.subList(0, Math.min(remaining.size(), 10)))
                    + (remaining.size() > 10 ? " and " + (remaining.size() - 10) + " more" : "");
            return workRequests.failed("identity", "DELETE_COMPARTMENT", c.getCompartmentId(),
                    List.of(WorkRequestService.resource("COMPARTMENT", "RELATED", compartmentId, uri)),
                    List.of(new StoredWorkRequest.ErrorEntry("Conflict",
                            "The compartment must be empty before you can delete it. It still holds: "
                                    + held + ".")));
        }
        c.setName(c.getName() + "." + deletedNameSuffix());
        c.setLifecycleState("DELETED");
        c.setEtag(Etags.newEtag());
        compartments.put(c.getId(), c);
        return workRequests.succeeded("identity", "DELETE_COMPARTMENT", c.getCompartmentId(),
                List.of(WorkRequestService.resource("COMPARTMENT", "DELETED", compartmentId, uri)));
    }

    /** What still lives in a compartment: Identity's own children and policies, then every service's. */
    private List<String> contentsOf(String compartmentId) {
        List<String> contents = new ArrayList<>();
        compartments.scan(k -> true).stream()
                .filter(child -> compartmentId.equals(child.getCompartmentId())
                        && !"DELETED".equals(child.getLifecycleState()))
                .forEach(child -> contents.add("compartment " + child.getId()));
        policies.scan(k -> true).stream()
                .filter(policy -> compartmentId.equals(policy.getCompartmentId())
                        && !"DELETED".equals(policy.getLifecycleState()))
                .forEach(policy -> contents.add("policy " + policy.getId()));
        for (CompartmentUsage usage : compartmentUsages) {
            contents.addAll(usage.resourcesIn(tenancyId(), compartmentId));
        }
        return contents;
    }

    /** Eight random letters and digits, the shape OCI appends to a deleted compartment's name. */
    private static String deletedNameSuffix() {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder suffix = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            suffix.append(alphabet.charAt(ThreadLocalRandom.current().nextInt(alphabet.length())));
        }
        return suffix.toString();
    }

    public synchronized String moveCompartment(String compartmentId, String targetCompartmentId,
                                               String ifMatch) {
        requireNonBlank(targetCompartmentId, "targetCompartmentId");
        if (compartmentId.equals(tenancyId())) {
            throw OciException.invalidParameter("The root compartment cannot be moved.");
        }
        StoredCompartment c = compartments.get(compartmentId)
                .orElseThrow(() -> notFound("compartment", compartmentId));
        Etags.checkIfMatch(ifMatch, c.getEtag());
        requireActive(c);
        StoredCompartment target = relatedCompartment(targetCompartmentId);
        requireActive(target);
        if (targetCompartmentId.equals(compartmentId) || isInSubtree(target, compartmentId)) {
            throw OciException.invalidParameter(
                    "A compartment cannot be moved into itself or one of its descendants.");
        }
        requireUniqueName(targetCompartmentId, c.getName(), compartmentId);
        requireDepth(levelOf(targetCompartmentId) + 1 + heightBelow(compartmentId));
        c.setCompartmentId(targetCompartmentId);
        c.setEtag(Etags.newEtag());
        compartments.put(c.getId(), c);
        LOG.infov("moveCompartment {0} -> {1}", compartmentId, targetCompartmentId);
        return workRequests.succeeded("identity", "MOVE_COMPARTMENT", targetCompartmentId,
                List.of(WorkRequestService.resource("COMPARTMENT", "UPDATED", compartmentId,
                        "/20160918/compartments/" + compartmentId)));
    }

    public synchronized StoredCompartment recoverCompartment(String compartmentId, String ifMatch) {
        StoredCompartment c = compartments.get(compartmentId)
                .orElseThrow(() -> notFound("compartment", compartmentId));
        Etags.checkIfMatch(ifMatch, c.getEtag());
        if (!"DELETED".equals(c.getLifecycleState())) {
            throw OciException.conflict("Compartment " + compartmentId + " is "
                    + c.getLifecycleState() + ", only DELETED compartments can be recovered.");
        }
        requireActive(getCompartment(c.getCompartmentId()));
        requireUniqueName(c.getCompartmentId(), c.getName(), compartmentId);
        requireDepth(levelOf(c.getCompartmentId()) + 1);
        requireCompartmentCapacity();
        c.setLifecycleState("ACTIVE");
        c.setEtag(Etags.newEtag());
        compartments.put(c.getId(), c);
        LOG.infov("recoverCompartment {0}", compartmentId);
        return c;
    }

    // ── Users ──────────────────────────────────────────────────────────────────

    public StoredUser createUser(String name, String description, String email,
                                 Map<String, String> freeformTags,
                                 Map<String, Map<String, Object>> definedTags) {
        requireNonBlank(name, "name");
        requireNonBlank(description, "description");
        boolean duplicate = users.scan(k -> true).stream()
                .anyMatch(u -> name.equals(u.getName()) && "ACTIVE".equals(u.getLifecycleState()));
        if (duplicate) {
            throw OciException.conflict("User " + name + " already exists.");
        }
        StoredUser u = new StoredUser();
        u.setId(Ocids.generateGlobal("user", ociContext.realm()));
        u.setCompartmentId(tenancyId());
        u.setName(name);
        u.setDescription(description);
        u.setEmail(email);
        u.setEmailVerified(false);
        u.setTimeCreated(Instant.now().toString());
        u.setLifecycleState("ACTIVE");
        u.setIsMfaActivated(false);
        u.setFreeformTags(freeformTags);
        u.setDefinedTags(definedTags);
        u.setEtag(Etags.newEtag());
        users.put(u.getId(), u);
        LOG.infof("createUser %s (%s)", name, u.getId());
        events.user("CreateUser", u);
        return u;
    }

    public StoredUser getUser(String userId) {
        return users.get(userId).orElseThrow(() -> notFound("user", userId));
    }

    public List<StoredUser> listUsers() {
        return users.scan(k -> true).stream()
                .sorted(Timestamps.byTime(StoredUser::getTimeCreated))
                .toList();
    }

    public StoredUser updateUser(String userId, String description, String email,
                                 Map<String, String> freeformTags,
                                 Map<String, Map<String, Object>> definedTags,
                                 String ifMatch) {
        StoredUser u = getUser(userId);
        Etags.checkIfMatch(ifMatch, u.getEtag());
        if (description != null) {
            u.setDescription(description);
        }
        if (email != null) {
            u.setEmail(email);
        }
        if (freeformTags != null) {
            u.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            u.setDefinedTags(definedTags);
        }
        u.setEtag(Etags.newEtag());
        users.put(u.getId(), u);
        events.user("UpdateUser", u);
        return u;
    }

    /** Deletes the user, its memberships and, through {@code deleteCredentials}, what other services keep for it. */
    public void deleteUser(String userId, String ifMatch, Consumer<String> deleteCredentials) {
        StoredUser u = getUser(userId);
        Etags.checkIfMatch(ifMatch, u.getEtag());
        memberships.scan(k -> true).stream()
                .filter(m -> userId.equals(m.getUserId()))
                .forEach(m -> memberships.delete(m.getId()));
        users.delete(userId);
        deleteCredentials.accept(userId);
        events.user("DeleteUser", u);
    }

    // ── Groups ─────────────────────────────────────────────────────────────────

    public StoredGroup createGroup(String name, String description,
                                   Map<String, String> freeformTags,
                                   Map<String, Map<String, Object>> definedTags) {
        requireNonBlank(name, "name");
        requireNonBlank(description, "description");
        boolean duplicate = groups.scan(k -> true).stream()
                .anyMatch(g -> name.equals(g.getName()) && "ACTIVE".equals(g.getLifecycleState()));
        if (duplicate) {
            throw OciException.conflict("Group " + name + " already exists.");
        }
        StoredGroup g = new StoredGroup();
        g.setId(Ocids.generateGlobal("group", ociContext.realm()));
        g.setCompartmentId(tenancyId());
        g.setName(name);
        g.setDescription(description);
        g.setTimeCreated(Instant.now().toString());
        g.setLifecycleState("ACTIVE");
        g.setFreeformTags(freeformTags);
        g.setDefinedTags(definedTags);
        g.setEtag(Etags.newEtag());
        groups.put(g.getId(), g);
        events.group("CreateGroup", g);
        return g;
    }

    public StoredGroup getGroup(String groupId) {
        return groups.get(groupId).orElseThrow(() -> notFound("group", groupId));
    }

    public List<StoredGroup> listGroups() {
        return groups.scan(k -> true).stream()
                .sorted(Timestamps.byTime(StoredGroup::getTimeCreated))
                .toList();
    }

    public StoredGroup updateGroup(String groupId, String description,
                                   Map<String, String> freeformTags,
                                   Map<String, Map<String, Object>> definedTags,
                                   String ifMatch) {
        StoredGroup g = getGroup(groupId);
        Etags.checkIfMatch(ifMatch, g.getEtag());
        if (description != null) {
            g.setDescription(description);
        }
        if (freeformTags != null) {
            g.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            g.setDefinedTags(definedTags);
        }
        g.setEtag(Etags.newEtag());
        groups.put(g.getId(), g);
        events.group("UpdateGroup", g);
        return g;
    }

    public void deleteGroup(String groupId, String ifMatch) {
        StoredGroup g = getGroup(groupId);
        Etags.checkIfMatch(ifMatch, g.getEtag());
        memberships.scan(k -> true).stream()
                .filter(m -> groupId.equals(m.getGroupId()))
                .forEach(m -> memberships.delete(m.getId()));
        groups.delete(groupId);
        events.group("DeleteGroup", g);
    }

    // ── User group memberships ─────────────────────────────────────────────────

    public StoredUserGroupMembership addUserToGroup(String userId, String groupId) {
        getUser(userId);
        StoredGroup group = getGroup(groupId);
        boolean duplicate = memberships.scan(k -> true).stream()
                .anyMatch(m -> userId.equals(m.getUserId()) && groupId.equals(m.getGroupId()));
        if (duplicate) {
            throw OciException.conflict("User " + userId + " is already in group " + groupId);
        }
        StoredUserGroupMembership m = new StoredUserGroupMembership();
        m.setId(Ocids.generateGlobal("groupmembership", ociContext.realm()));
        m.setCompartmentId(tenancyId());
        m.setUserId(userId);
        m.setGroupId(groupId);
        m.setTimeCreated(Instant.now().toString());
        m.setLifecycleState("ACTIVE");
        m.setEtag(Etags.newEtag());
        memberships.put(m.getId(), m);
        events.membership("AddUserToGroup", group, m);
        return m;
    }

    public StoredUserGroupMembership getMembership(String membershipId) {
        return memberships.get(membershipId)
                .orElseThrow(() -> notFound("userGroupMembership", membershipId));
    }

    public List<StoredUserGroupMembership> listMemberships(String userId, String groupId) {
        return memberships.scan(k -> true).stream()
                .filter(m -> userId == null || userId.equals(m.getUserId()))
                .filter(m -> groupId == null || groupId.equals(m.getGroupId()))
                .sorted(Timestamps.byTime(StoredUserGroupMembership::getTimeCreated))
                .toList();
    }

    public void removeUserFromGroup(String membershipId) {
        StoredUserGroupMembership membership = getMembership(membershipId);
        memberships.delete(membershipId);
        groups.get(membership.getGroupId())
                .ifPresent(group -> events.membership("RemoveUserFromGroup", group, membership));
    }

    /**
     * Seeds a new child tenancy's IAM, as {@code CreateChildTenancy} does: an
     * {@code Administrators} group, an administrator user named after {@code adminEmail} in it,
     * and a policy named {@code policyName} that lets the group manage everything in the
     * tenancy. Writes into the child's partition, whatever tenancy the request is signed with.
     */
    public void bootstrapAdministrator(String childTenancyId, String realm, String adminEmail,
                                       String policyName) {
        String now = Instant.now().toString();
        StoredGroup group = new StoredGroup();
        group.setId(Ocids.generateGlobal("group", realm));
        group.setCompartmentId(childTenancyId);
        group.setName(ADMINISTRATORS_GROUP);
        group.setDescription("Administrators of the tenancy");
        group.setTimeCreated(now);
        group.setLifecycleState("ACTIVE");
        group.setEtag(Etags.newEtag());
        TenancyAwareStorageBackend.putIn(groups, childTenancyId, group.getId(), group);

        StoredUser user = new StoredUser();
        user.setId(Ocids.generateGlobal("user", realm));
        user.setCompartmentId(childTenancyId);
        user.setName(adminEmail);
        user.setDescription("Tenancy administrator");
        user.setEmail(adminEmail);
        user.setEmailVerified(false);
        user.setTimeCreated(now);
        user.setLifecycleState("ACTIVE");
        user.setIsMfaActivated(false);
        user.setEtag(Etags.newEtag());
        TenancyAwareStorageBackend.putIn(users, childTenancyId, user.getId(), user);

        StoredUserGroupMembership membership = new StoredUserGroupMembership();
        membership.setId(Ocids.generateGlobal("groupmembership", realm));
        membership.setCompartmentId(childTenancyId);
        membership.setUserId(user.getId());
        membership.setGroupId(group.getId());
        membership.setTimeCreated(now);
        membership.setLifecycleState("ACTIVE");
        membership.setEtag(Etags.newEtag());
        TenancyAwareStorageBackend.putIn(memberships, childTenancyId, membership.getId(), membership);

        StoredPolicy policy = new StoredPolicy();
        policy.setId(Ocids.generateGlobal("policy", realm));
        policy.setCompartmentId(childTenancyId);
        policy.setName(policyName != null ? policyName : DEFAULT_ADMIN_POLICY);
        policy.setDescription("Lets the Administrators group manage all resources in the tenancy");
        policy.setStatements(List.of("ALLOW GROUP " + ADMINISTRATORS_GROUP + " to manage all-resources IN TENANCY"));
        policy.setTimeCreated(now);
        policy.setLifecycleState("ACTIVE");
        policy.setEtag(Etags.newEtag());
        TenancyAwareStorageBackend.putIn(policies, childTenancyId, policy.getId(), policy);
        LOG.infov("Bootstrapped administrator {0} in tenancy {1}", adminEmail, childTenancyId);
    }

    // ── Policies ───────────────────────────────────────────────────────────────

    public StoredPolicy createPolicy(String compartmentId, String name, String description,
                                     List<String> statements, String versionDate,
                                     Map<String, String> freeformTags,
                                     Map<String, Map<String, Object>> definedTags) {
        requireNonBlank(name, "name");
        requireNonBlank(description, "description");
        if (statements == null || statements.isEmpty()) {
            throw OciException.invalidParameter("statements must contain at least one statement");
        }
        PolicyStatementParser.validate(statements);
        String compartment = compartmentId != null ? compartmentId : tenancyId();
        boolean duplicate = policies.scan(k -> true).stream()
                .anyMatch(p -> name.equals(p.getName()) && "ACTIVE".equals(p.getLifecycleState()));
        if (duplicate) {
            throw OciException.conflict("Policy " + name + " already exists.");
        }
        StoredPolicy p = new StoredPolicy();
        p.setId(Ocids.generateGlobal("policy", ociContext.realm()));
        p.setCompartmentId(compartment);
        p.setName(name);
        p.setDescription(description);
        p.setStatements(List.copyOf(statements));
        p.setVersionDate(versionDate);
        p.setTimeCreated(Instant.now().toString());
        p.setLifecycleState("ACTIVE");
        p.setFreeformTags(freeformTags);
        p.setDefinedTags(definedTags);
        p.setEtag(Etags.newEtag());
        policies.put(p.getId(), p);
        events.policy("CreatePolicy", p);
        return p;
    }

    public StoredPolicy getPolicy(String policyId) {
        return policies.get(policyId).orElseThrow(() -> notFound("policy", policyId));
    }

    public List<StoredPolicy> listPolicies(String compartmentId) {
        String compartment = compartmentId != null ? compartmentId : tenancyId();
        return policies.scan(k -> true).stream()
                .filter(p -> compartment.equals(p.getCompartmentId()))
                .sorted(Timestamps.byTime(StoredPolicy::getTimeCreated))
                .toList();
    }

    /** Every ACTIVE policy of the tenancy, whatever compartment it is attached to. */
    public List<StoredPolicy> activePolicies() {
        return policies.scan(k -> true).stream()
                .filter(p -> "ACTIVE".equals(p.getLifecycleState()))
                .toList();
    }

    public StoredPolicy updatePolicy(String policyId, String description, List<String> statements,
                                     String versionDate,
                                     Map<String, String> freeformTags,
                                     Map<String, Map<String, Object>> definedTags,
                                     String ifMatch) {
        StoredPolicy p = getPolicy(policyId);
        Etags.checkIfMatch(ifMatch, p.getEtag());
        if (statements != null) {
            PolicyStatementParser.validate(statements);
        }
        if (description != null) {
            p.setDescription(description);
        }
        if (statements != null) {
            p.setStatements(List.copyOf(statements));
        }
        if (versionDate != null) {
            p.setVersionDate(versionDate);
        }
        if (freeformTags != null) {
            p.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            p.setDefinedTags(definedTags);
        }
        p.setEtag(Etags.newEtag());
        policies.put(p.getId(), p);
        events.policy("UpdatePolicy", p);
        return p;
    }

    public void deletePolicy(String policyId, String ifMatch) {
        StoredPolicy p = getPolicy(policyId);
        Etags.checkIfMatch(ifMatch, p.getEtag());
        policies.delete(policyId);
        events.policy("DeletePolicy", p);
    }

    // ── Read-only reference data ───────────────────────────────────────────────

    /** The root compartment is the tenancy itself. */
    public StoredCompartment rootCompartment() {
        StoredCompartment root = new StoredCompartment();
        root.setId(tenancyId());
        root.setCompartmentId(tenancyId());
        root.setName("root");
        root.setDescription("Root compartment (tenancy)");
        root.setTimeCreated(Instant.EPOCH.toString());
        root.setLifecycleState("ACTIVE");
        root.setIsAccessible(true);
        root.setEtag("root");
        return root;
    }

    public List<Map<String, Object>> availabilityDomains(String compartmentId) {
        String compartment = compartmentId != null ? compartmentId : tenancyId();
        List<String> names = availabilityDomainNames();
        return IntStream.range(0, names.size())
                .mapToObj(i -> Map.<String, Object>of(
                        "name", names.get(i),
                        "id", "ocid1.availabilitydomain." + ociContext.realm() + "..floci" + (i + 1),
                        "compartmentId", compartment))
                .toList();
    }

    /** Whether {@code name} is one of the caller's availability domains in this region, ignoring case. */
    public boolean isAvailabilityDomain(String name) {
        return name != null && availabilityDomainNames().stream().anyMatch(name::equalsIgnoreCase);
    }

    /**
     * The region of one of the caller's availability domains, ignoring case: one in a region the
     * tenancy is subscribed to (all of them in its realm), since it has none anywhere else. The home
     * region counts even when the region table does not know it. Empty for any other name.
     */
    public Optional<String> availabilityDomainRegion(String name) {
        if (name == null) {
            return Optional.empty();
        }
        return Stream.concat(Stream.of(tenancies.homeRegionOrDefault(tenancyId())),
                        Regions.all().stream().map(Regions.Region::name))
                .distinct()
                .filter(region -> availabilityDomainNames(region).stream().anyMatch(name::equalsIgnoreCase))
                .filter(this::isSubscribed)
                .findFirst();
    }

    public List<Map<String, Object>> faultDomains(String compartmentId, String availabilityDomain) {
        requireNonBlank(compartmentId, "compartmentId");
        requireNonBlank(availabilityDomain, "availabilityDomain");
        int ad = availabilityDomainNames().indexOf(availabilityDomain) + 1;
        if (ad == 0) {
            throw OciException.invalidParameter(
                    "Unknown availability domain: " + availabilityDomain);
        }
        return IntStream.rangeClosed(1, FAULT_DOMAINS_PER_AD)
                .mapToObj(fd -> Map.<String, Object>of(
                        "name", "FAULT-DOMAIN-" + fd,
                        "id", "ocid1.faultdomain." + ociContext.realm() + "..floci" + ad + fd,
                        "compartmentId", compartmentId,
                        "availabilityDomain", availabilityDomain))
                .toList();
    }

    /**
     * Real AD names are {@code <prefix>:<region>-AD-<n>}: a four letter prefix that differs per
     * tenancy (e.g. {@code Uocm}, {@code fHBa}), and a region part that is historical for the
     * two original regions ({@code PHX-AD-1}, {@code US-ASHBURN-AD-1}) and the upper-cased
     * region identifier everywhere else ({@code US-CHICAGO-1-AD-2}).
     */
    private List<String> availabilityDomainNames() {
        return availabilityDomainNames(ociContext.region());
    }

    private List<String> availabilityDomainNames(String region) {
        String regionPart = LEGACY_AD_REGION_PARTS.getOrDefault(region, region.toUpperCase(Locale.ROOT));
        String prefix = availabilityDomainPrefix(tenancyId());
        return IntStream.rangeClosed(1, AVAILABILITY_DOMAINS)
                .mapToObj(i -> prefix + ":" + regionPart + "-AD-" + i)
                .toList();
    }

    /** {@code Floc} for the default tenancy; a stable mixed-case four letters for any other. */
    private String availabilityDomainPrefix(String tenancyId) {
        if (tenancyId.equals(config.defaultTenancyId())) {
            return DEFAULT_AD_PREFIX;
        }
        return TenancyNames.derive(tenancyId, AD_PREFIX_ALPHABET, 4);
    }

    /**
     * Every region in the emulator's realm: an OCI endpoint only serves its own realm. The home
     * region is always listed, even when the region table does not know it.
     */
    public List<Map<String, String>> regions() {
        List<Map<String, String>> regions = new ArrayList<>(Regions.all().stream()
                .filter(r -> r.realm().equals(ociContext.realm()))
                .map(r -> Map.of("key", r.key(), "name", r.name()))
                .toList());
        String homeRegion = homeRegion();
        boolean homeListed = regions.stream()
                .anyMatch(r -> r.get("name").equals(homeRegion));
        if (!homeListed) {
            regions.addFirst(Map.of("key", regionKey(), "name", homeRegion));
        }
        return regions;
    }

    public List<StoredRegionSubscription> regionSubscriptions() {
        List<StoredRegionSubscription> result = new ArrayList<>();
        result.add(new StoredRegionSubscription(regionKey(), homeRegion(), "READY", true));
        regionSubscriptions.scan(k -> true).stream()
                .sorted(Comparator.comparing(StoredRegionSubscription::getRegionName))
                .forEach(result::add);
        return result;
    }

    /**
     * Subscriptions complete immediately: the emulator has no region provisioning to wait on.
     * Synchronized so the duplicate check and the write cannot interleave with a concurrent call.
     */
    public synchronized StoredRegionSubscription createRegionSubscription(String regionKey) {
        requireNonBlank(regionKey, "regionKey");
        Regions.Region region = Regions.all().stream()
                .filter(r -> r.realm().equals(ociContext.realmOf(homeRegion())))
                .filter(r -> r.key().equalsIgnoreCase(regionKey))
                .findFirst()
                .orElseThrow(() -> OciException.invalidParameter("Unknown region key: " + regionKey));
        boolean subscribed = regionSubscriptions().stream()
                .anyMatch(sub -> sub.getRegionKey().equals(region.key()));
        if (subscribed) {
            throw OciException.conflict("The tenancy is already subscribed to " + region.name());
        }
        for (RegionRestriction restriction : regionRestrictions) {
            restriction.denial(tenancyId(), region.name()).ifPresent(reason -> {
                throw OciException.invalidParameter(reason);
            });
        }
        StoredRegionSubscription sub =
                new StoredRegionSubscription(region.key(), region.name(), "READY", false);
        regionSubscriptions.put(region.key(), sub);
        LOG.infov("createRegionSubscription {0}", region.name());
        return sub;
    }

    /**
     * Whether the caller's tenancy is subscribed to {@code regionName}. The home region always
     * is; a region in another realm never is.
     *
     * <p>Called for every request, so it takes no lock and writes nothing.
     */
    public boolean isSubscribed(String regionName) {
        String home = tenancies.homeRegionOrDefault(tenancyId());
        if (regionName.equals(home)) {
            return true;
        }
        return Regions.byName(regionName)
                .filter(region -> region.realm().equals(ociContext.realmOf(home)))
                .flatMap(region -> regionSubscriptions.get(region.key()))
                .isPresent();
    }

    public Map<String, Object> tenancy(String tenancyOcid) {
        if (!tenancyOcid.equals(tenancyId())) {
            throw notFound("tenancy", tenancyOcid);
        }
        StoredTenancy tenancy = tenancies.current();
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("id", tenancy.getId());
        wire.put("name", tenancy.getName());
        if (tenancy.getDescription() != null) {
            wire.put("description", tenancy.getDescription());
        }
        wire.put("homeRegionKey", Regions.key(tenancy.getHomeRegion()));
        if (tenancy.getFreeformTags() != null) {
            wire.put("freeformTags", tenancy.getFreeformTags());
        }
        if (tenancy.getDefinedTags() != null) {
            wire.put("definedTags", tenancy.getDefinedTags());
        }
        return wire;
    }

    /** The calling tenancy's home region key, e.g. us-ashburn-1 → IAD. */
    String regionKey() {
        return Regions.key(homeRegion());
    }

    /** The calling tenancy's home region, pinned when the tenancy was first registered. */
    public String homeRegion() {
        return tenancies.current().getHomeRegion();
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private String tenancyId() {
        return ociContext.tenancyId();
    }

    private void requireUniqueName(String parentId, String name, String excludeId) {
        boolean duplicate = compartments.scan(k -> true).stream()
                .anyMatch(c -> parentId.equals(c.getCompartmentId()) && name.equals(c.getName())
                        && "ACTIVE".equals(c.getLifecycleState()) && !c.getId().equals(excludeId));
        if (duplicate) {
            throw OciException.conflict("Compartment " + name + " already exists in " + parentId);
        }
    }

    /** A compartment named in the request body: OCI reports it missing as a 400, not a 404. */
    private StoredCompartment relatedCompartment(String compartmentId) {
        try {
            return getCompartment(compartmentId);
        } catch (OciException e) {
            if (e.getHttpStatus() == 404) {
                throw OciException.relatedResourceNotAuthorizedOrNotFound(
                        "Compartment " + compartmentId + " not found or not authorized.");
            }
            throw e;
        }
    }

    private static void requireActive(StoredCompartment c) {
        if (!"ACTIVE".equals(c.getLifecycleState())) {
            throw OciException.conflict(
                    "Compartment " + c.getId() + " is " + c.getLifecycleState() + ".");
        }
    }

    private static void requireOneOf(String value, String field, Set<String> allowed) {
        if (value != null && !allowed.contains(value)) {
            throw OciException.invalidParameter(
                    "Invalid " + field + ": " + value + ". Allowed values: " + allowed);
        }
    }

    /**
     * No sortBy keeps creation order, oldest first unless sortOrder is DESC; TIMECREATED defaults
     * to DESC and NAME to ASC.
     */
    private static Comparator<StoredCompartment> compartmentOrder(String sortBy, String sortOrder) {
        if (sortBy == null) {
            Comparator<StoredCompartment> created = Timestamps.byTime(StoredCompartment::getTimeCreated);
            return "DESC".equals(sortOrder) ? created.reversed() : created;
        }
        Comparator<StoredCompartment> order = "NAME".equals(sortBy)
                ? Comparator.comparing(StoredCompartment::getName)
                : Timestamps.byTime(StoredCompartment::getTimeCreated);
        String direction = sortOrder != null ? sortOrder : ("NAME".equals(sortBy) ? "ASC" : "DESC");
        return "DESC".equals(direction) ? order.reversed() : order;
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: " + field);
        }
    }

    /** The tenancy is level 0; a compartment directly under it is level 1. */
    private int levelOf(String compartmentId) {
        int level = 0;
        String current = compartmentId;
        while (current != null && !current.equals(tenancyId()) && level <= MAX_DEPTH) {
            level++;
            current = compartments.get(current).map(StoredCompartment::getCompartmentId).orElse(null);
        }
        return level;
    }

    /** How many levels of non-deleted descendants sit below {@code compartmentId} (0 for a leaf). */
    private int heightBelow(String compartmentId) {
        return compartments.scan(k -> true).stream()
                .filter(child -> compartmentId.equals(child.getCompartmentId())
                        && !"DELETED".equals(child.getLifecycleState()))
                .mapToInt(child -> 1 + heightBelow(child.getId()))
                .max().orElse(0);
    }

    /** OCI nests compartments at most six levels below the tenancy. */
    private static void requireDepth(int level) {
        if (level > MAX_DEPTH) {
            throw OciException.invalidParameter("Compartments can be nested at most " + MAX_DEPTH
                    + " levels below the tenancy; this would place one at level " + level + ".");
        }
    }

    private void requireCompartmentCapacity() {
        long existing = compartments.scan(k -> true).stream()
                .filter(c -> !"DELETED".equals(c.getLifecycleState()))
                .count();
        if (existing >= MAX_COMPARTMENTS) {
            throw OciException.limitExceeded("Maximum number of compartments (" + MAX_COMPARTMENTS
                    + ") reached for this tenancy.");
        }
    }

    private boolean isInSubtree(StoredCompartment c, String rootId) {
        String current = c.getCompartmentId();
        int depth = 0;
        while (current != null && depth++ < 50) {
            if (rootId.equals(current)) {
                return true;
            }
            if (current.equals(tenancyId())) {
                return false;
            }
            current = compartments.get(current)
                    .map(StoredCompartment::getCompartmentId)
                    .orElse(null);
        }
        return false;
    }

    private static OciException notFound(String kind, String id) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: " + kind + " " + id);
    }
}
