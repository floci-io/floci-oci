package io.floci.oci.services.organizations;

import com.fasterxml.jackson.core.type.TypeReference;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.OrganizationMembershipListener;
import io.floci.oci.core.common.Regions;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.StorageBackend;
import io.floci.oci.core.storage.StorageFactory;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.tenancy.StoredTenancy;
import io.floci.oci.core.tenancy.TenancyRegistry;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.IdentityService;
import io.floci.oci.services.organizations.model.StoredLink;
import io.floci.oci.services.organizations.model.StoredOrganization;
import io.floci.oci.services.organizations.model.StoredOrganizationTenancy;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * OCI Organizations (Tenant Manager control plane): child tenancies, the organization a parent
 * tenancy forms with them, and the parent-child links. Every record lives in the parent
 * tenancy's partition, the way floci-aws keeps Organizations under the management account. A
 * child tenancy is only a registered tenancy OCID: requests signed with it land in its own empty
 * partitions, which is the isolation.
 */
@ApplicationScoped
public class OrganizationsService {

    private static final Logger LOG = Logger.getLogger(OrganizationsService.class);

    static final String WR_SERVICE = "organizations";
    static final String CORE_FEATURE = "CORE";
    static final String DEFAULT_GOVERNANCE_STATUS = "OPTED_IN";
    private static final Set<String> GOVERNANCE_STATUSES = Set.of("OPTED_IN", "OPTED_OUT");
    static final Set<String> SORT_ORDERS = Set.of("ASC", "DESC");
    static final Set<String> LINK_LIFECYCLE_STATES =
            Set.of("CREATING", "ACTIVE", "INACTIVE", "UPDATING", "FAILED", "TERMINATED");
    private static final Pattern POLICY_NAME = Pattern.compile("[A-Za-z_]+");

    private final StorageBackend<String, StoredOrganization> organizations;
    private final StorageBackend<String, StoredOrganizationTenancy> organizationTenancies;
    private final StorageBackend<String, StoredLink> links;
    private final TenancyRegistry tenancies;
    private final IdentityService identity;
    private final WorkRequestService workRequests;
    private final OciContext ociContext;
    private final EmulatorConfig config;
    private final ServiceRegistry serviceRegistry;
    private final Iterable<OrganizationMembershipListener> membershipListeners;

    @Inject
    public OrganizationsService(StorageFactory storageFactory, TenancyRegistry tenancies,
                                IdentityService identity, WorkRequestService workRequests,
                                OciContext ociContext, EmulatorConfig config,
                                ServiceRegistry serviceRegistry,
                                Instance<OrganizationMembershipListener> membershipListeners) {
        this.organizations = storageFactory.createGlobal("organizations", "organizations.json",
                new TypeReference<Map<String, StoredOrganization>>() {});
        this.organizationTenancies = storageFactory.createGlobal("organizations",
                "organizations-tenancies.json",
                new TypeReference<Map<String, StoredOrganizationTenancy>>() {});
        this.links = storageFactory.createGlobal("organizations", "organizations-links.json",
                new TypeReference<Map<String, StoredLink>>() {});
        this.tenancies = tenancies;
        this.identity = identity;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.membershipListeners = membershipListeners;
    }

    OrganizationsService(StorageBackend<String, StoredOrganization> organizations,
                         StorageBackend<String, StoredOrganizationTenancy> organizationTenancies,
                         StorageBackend<String, StoredLink> links,
                         TenancyRegistry tenancies, IdentityService identity,
                         WorkRequestService workRequests, OciContext ociContext) {
        this.organizations = organizations;
        this.organizationTenancies = organizationTenancies;
        this.links = links;
        this.tenancies = tenancies;
        this.identity = identity;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.config = null;
        this.serviceRegistry = null;
        this.membershipListeners = List.of();
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("organizations")
                .enabled(config.services().organizations().enabled())
                .storageKey("organizations")
                .resourceClasses(OrganizationsController.class, InvitationsController.class, DomainsController.class,
                        SubscriptionsController.class, OrdersController.class)
                .global(true)
                .build());
    }

    // ── Child tenancies ────────────────────────────────────────────────────────

    /**
     * Creates a child tenancy of the caller and returns the work request id. The child is
     * registered with its own home region, joins the caller's organization (created on the
     * first child), and is linked to the parent for CORE plus every requested feature.
     */
    public synchronized String createChildTenancy(String compartmentId, String tenancyName,
                                                  String homeRegion, String adminEmail,
                                                  String policyName, String governanceStatus,
                                                  String subscriptionId, List<String> features) {
        requireNonBlank(compartmentId, "compartmentId");
        requireNonBlank(tenancyName, "tenancyName");
        requireNonBlank(homeRegion, "homeRegion");
        requireNonBlank(adminEmail, "adminEmail");
        String parentId = ociContext.tenancyId();
        if (!compartmentId.equals(parentId) || !ownerPartition().equals(parentId)) {
            throw OciException.notAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: tenancy " + compartmentId);
        }
        String region = resolveSubscribedRegion(homeRegion);
        if (policyName != null && !POLICY_NAME.matcher(policyName).matches()) {
            throw OciException.invalidParameter("policyName must contain only letters and underscores");
        }
        String status = governanceStatus != null ? governanceStatus : DEFAULT_GOVERNANCE_STATUS;
        if (!GOVERNANCE_STATUSES.contains(status)) {
            throw OciException.invalidParameter("Invalid governanceStatus: " + governanceStatus);
        }

        StoredTenancy parent = tenancies.get(parentId);
        StoredTenancy child = tenancies.registerChild(parentId, tenancyName, region);
        identity.bootstrapAdministrator(child.getId(), ociContext.realmOf(region), adminEmail, policyName);
        joinAsChild(parent, child, status, subscriptionId, features);
        LOG.infov("createChildTenancy {0} ({1}) in {2}", tenancyName, child.getId(), region);
        return workRequests.succeeded(WR_SERVICE, "CREATE_CHILD_TENANCY", parentId,
                List.of(WorkRequestService.resource("tenancy", "CREATED", child.getId(), null)));
    }

    /**
     * Makes {@code recipientId} a child of {@code senderId} in the organization the sender owns,
     * as accepting an invitation does. The checks and the join run under one lock, so a
     * concurrent child creation or acceptance cannot see the organization half-built. The
     * recipient must be outside any organization, and the sender must not have become a child
     * since it sent the invitation.
     */
    synchronized void admitInvitedChild(String senderId, String recipientId, List<String> features) {
        if (belongsToAnOrganization(recipientId)) {
            throw OciException.conflict("Tenancy " + recipientId + " already belongs to an organization");
        }
        if (parentOf(senderId).isPresent()) {
            throw OciException.conflict("Tenancy " + senderId + " is a child tenancy and cannot admit children");
        }
        StoredTenancy parent = tenancies.get(senderId);
        StoredTenancy child = tenancies.attachToParent(recipientId, senderId);
        joinAsChild(parent, child, DEFAULT_GOVERNANCE_STATUS, null, features);
    }

    /**
     * Adds {@code child} to the organization {@code parent} owns (created on its first child),
     * with a CORE link plus one link per feature. The caller has already made {@code child} a
     * child of {@code parent} in the tenancy registry.
     */
    private void joinAsChild(StoredTenancy parent, StoredTenancy child, String governanceStatus,
                     String subscriptionId, List<String> features) {
        String parentId = parent.getId();
        StoredOrganization organization = organizationOf(parent, subscriptionId);
        String now = Instant.now().toString();
        if (findMembership(parentId, organization.getId(), parentId).isEmpty()) {
            saveMembership(parentId, membership(organization.getId(), parent, "PARENT", governanceStatus, now));
        }
        saveMembership(parentId, membership(organization.getId(), child, "CHILD", governanceStatus, now));

        Set<String> linkFeatures = new LinkedHashSet<>();
        linkFeatures.add(CORE_FEATURE);
        if (features != null) {
            linkFeatures.addAll(features);
        }
        for (String feature : linkFeatures) {
            StoredLink link = new StoredLink();
            link.setId(Ocids.generateGlobal("link", ociContext.realmOf(child.getHomeRegion())));
            link.setParentTenancyId(parentId);
            link.setChildTenancyId(child.getId());
            link.setTimeCreated(now);
            link.setLifecycleState("ACTIVE");
            link.setFeature(feature);
            link.setEtag(Etags.newEtag());
            TenancyAwareStorageBackend.putIn(links, parentId, link.getId(), link);
        }
        notifyMembershipsChanged(parentId);
    }

    private void notifyMembershipsChanged(String parentId) {
        for (OrganizationMembershipListener listener : membershipListeners) {
            listener.membershipsChanged(parentId);
        }
    }

    /** Whether {@code tenancyId} is a child of another tenancy or owns an organization. */
    boolean belongsToAnOrganization(String tenancyId) {
        boolean isChild = tenancies.find(tenancyId).map(StoredTenancy::getParentTenancyId).isPresent();
        return isChild || !TenancyAwareStorageBackend.scanTenancy(organizations, tenancyId).isEmpty();
    }

    /** The parent of {@code tenancyId}, if it is a child tenancy. */
    public Optional<String> parentOf(String tenancyId) {
        return tenancies.find(tenancyId).map(StoredTenancy::getParentTenancyId);
    }

    /** Whether the caller is a child tenancy, which cannot act as a parent. */
    boolean callerIsAChild() {
        return !ownerPartition().equals(ociContext.tenancyId());
    }

    // ── Organizations ──────────────────────────────────────────────────────────

    /** The organization the caller belongs to, as parent or child: at most one. */
    public List<StoredOrganization> listOrganizations(String compartmentId) {
        requireNonBlank(compartmentId, "compartmentId");
        if (!compartmentId.equals(ociContext.tenancyId())) {
            throw OciException.notAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: tenancy " + compartmentId);
        }
        return TenancyAwareStorageBackend.scanTenancy(organizations, ownerPartition());
    }

    public StoredOrganization getOrganization(String organizationId) {
        return TenancyAwareStorageBackend.getIn(organizations, ownerPartition(), organizationId)
                .orElseThrow(() -> notFound("organization", organizationId));
    }

    /** Only the parent tenancy can change its organization. Returns the work request id. */
    public synchronized String updateOrganization(String organizationId, String defaultUcmSubscriptionId,
                                                  String ifMatch) {
        String parentId = ociContext.tenancyId();
        StoredOrganization organization = TenancyAwareStorageBackend.getIn(organizations, parentId, organizationId)
                .orElseThrow(() -> notFound("organization", organizationId));
        requireNonBlank(defaultUcmSubscriptionId, "defaultUcmSubscriptionId");
        Etags.checkIfMatch(ifMatch, organization.getEtag());
        organization.setDefaultUcmSubscriptionId(defaultUcmSubscriptionId);
        organization.setTimeUpdated(Instant.now().toString());
        organization.setEtag(Etags.newEtag());
        TenancyAwareStorageBackend.putIn(organizations, parentId, organization.getId(), organization);
        return workRequests.succeeded(WR_SERVICE, "ASSIGN_DEFAULT_SUBSCRIPTION", parentId,
                List.of(WorkRequestService.resource("organization", "UPDATED", organizationId, null)));
    }

    public List<StoredOrganizationTenancy> listOrganizationTenancies(String organizationId) {
        StoredOrganization organization = getOrganization(organizationId);
        return TenancyAwareStorageBackend.scanTenancy(organizationTenancies, ownerPartition()).stream()
                .filter(t -> organization.getId().equals(t.getOrganizationId()))
                .sorted(Timestamps.byTime(StoredOrganizationTenancy::getTimeJoined))
                .toList();
    }

    public StoredOrganizationTenancy getOrganizationTenancy(String organizationId, String tenancyId) {
        getOrganization(organizationId);
        return findMembership(ownerPartition(), organizationId, tenancyId)
                .orElseThrow(() -> notFound("organization tenancy", tenancyId));
    }

    /**
     * Terminates a child tenancy of the caller's organization and its active links. The child
     * stays registered so {@link #restoreOrganizationTenancy} can bring it back. Returns the
     * work request id.
     */
    public synchronized String deleteOrganizationTenancy(String tenancyId, String ifMatch) {
        String parentId = ociContext.tenancyId();
        StoredOrganizationTenancy membership = childMembership(parentId, tenancyId);
        Etags.checkIfMatch(ifMatch, membership.getEtag());
        requireState(membership.getLifecycleState(), "ACTIVE", "tenancy " + tenancyId, "terminated");
        String now = Instant.now().toString();
        membership.setLifecycleState("DELETED");
        membership.setTimeLeft(now);
        membership.setEtag(Etags.newEtag());
        saveMembership(parentId, membership);
        for (StoredLink link : linksOfChild(parentId, tenancyId)) {
            if ("ACTIVE".equals(link.getLifecycleState())) {
                link.setTerminatedWithTenancy(true);
                terminate(parentId, link, now);
            }
        }
        notifyMembershipsChanged(parentId);
        LOG.infov("deleteOrganizationTenancy {0}", tenancyId);
        return workRequests.succeeded(WR_SERVICE, "TERMINATE_ORGANIZATION_TENANCY", parentId,
                List.of(WorkRequestService.resource("tenancy", "DELETED", tenancyId, null)));
    }

    /**
     * Brings a terminated child tenancy back, with the links its termination ended. Links
     * terminated on their own beforehand stay terminated. Returns the work request id.
     */
    public synchronized String restoreOrganizationTenancy(String tenancyId, String ifMatch) {
        String parentId = ociContext.tenancyId();
        StoredOrganizationTenancy membership = childMembership(parentId, tenancyId);
        Etags.checkIfMatch(ifMatch, membership.getEtag());
        requireState(membership.getLifecycleState(), "DELETED", "tenancy " + tenancyId, "restored");
        String now = Instant.now().toString();
        membership.setLifecycleState("ACTIVE");
        membership.setTimeLeft(null);
        membership.setEtag(Etags.newEtag());
        saveMembership(parentId, membership);
        for (StoredLink link : linksOfChild(parentId, tenancyId)) {
            if ("TERMINATED".equals(link.getLifecycleState()) && Boolean.TRUE.equals(link.getTerminatedWithTenancy())) {
                link.setLifecycleState("ACTIVE");
                link.setTerminatedWithTenancy(null);
                link.setTimeTerminated(null);
                link.setTimeUpdated(now);
                link.setEtag(Etags.newEtag());
                TenancyAwareStorageBackend.putIn(links, parentId, link.getId(), link);
            }
        }
        notifyMembershipsChanged(parentId);
        LOG.infov("restoreOrganizationTenancy {0}", tenancyId);
        return workRequests.succeeded(WR_SERVICE, "RESTORE_TENANCY", parentId,
                List.of(WorkRequestService.resource("tenancy", "UPDATED", tenancyId, null)));
    }

    /**
     * Opts a member of an organization in to ({@code OPTED_IN}) or out of ({@code OPTED_OUT})
     * the parent's governance rules. The parent or the member itself may call it. Returns the
     * work request id.
     */
    public synchronized String setGovernance(String organizationId, String tenancyId, boolean optIn,
                                             String ifMatch) {
        String partition = ownerPartition();
        String caller = ociContext.tenancyId();
        if (!caller.equals(partition) && !caller.equals(tenancyId)) {
            throw notFound("tenancy", tenancyId);
        }
        TenancyAwareStorageBackend.getIn(organizations, partition, organizationId)
                .orElseThrow(() -> notFound("organization", organizationId));
        StoredOrganizationTenancy membership = findMembership(partition, organizationId, tenancyId)
                .orElseThrow(() -> notFound("tenancy", tenancyId));
        Etags.checkIfMatch(ifMatch, membership.getEtag());
        if (!"CHILD".equals(membership.getRole())) {
            throw OciException.invalidParameter("Tenancy " + tenancyId + " is not a child tenancy of the organization");
        }
        requireState(membership.getLifecycleState(), "ACTIVE", "tenancy " + tenancyId,
                optIn ? "opted in to governance" : "opted out of governance");
        String target = optIn ? "OPTED_IN" : "OPTED_OUT";
        if (target.equals(membership.getGovernanceStatus())) {
            throw OciException.conflict("The tenancy " + tenancyId + " is already " + target);
        }
        membership.setGovernanceStatus(target);
        membership.setEtag(Etags.newEtag());
        saveMembership(partition, membership);
        notifyMembershipsChanged(partition);
        LOG.infov("setGovernance {0} {1}", tenancyId, target);
        return workRequests.succeeded(WR_SERVICE, optIn ? "SELF_OPT_IN" : "SELF_OPT_OUT", partition,
                List.of(WorkRequestService.resource("tenancy", "UPDATED", tenancyId, null)));
    }

    /** The default subscription of the organization {@code parentId} owns, if it owns one. */
    public Optional<String> defaultSubscriptionOf(String parentId) {
        return TenancyAwareStorageBackend.scanTenancy(organizations, parentId).stream()
                .findFirst()
                .map(StoredOrganization::getDefaultUcmSubscriptionId);
    }

    /** The ACTIVE child members of the organization {@code parentId} owns. */
    public List<StoredOrganizationTenancy> activeChildren(String parentId) {
        return TenancyAwareStorageBackend.scanTenancy(organizationTenancies, parentId).stream()
                .filter(m -> "CHILD".equals(m.getRole()) && "ACTIVE".equals(m.getLifecycleState()))
                .toList();
    }

    /**
     * Approves (or withdraws approval for) moving a child tenancy to another organization:
     * sets {@code isApprovedForTransfer}. Only the parent may call it; {@code compartmentId}
     * is the parent tenancy. Synchronous: returns the updated membership.
     */
    public synchronized StoredOrganizationTenancy setApprovedForTransfer(String compartmentId, String tenancyId,
                                                                         boolean approve, String ifMatch) {
        requireNonBlank(compartmentId, "compartmentId");
        String parentId = ociContext.tenancyId();
        if (!compartmentId.equals(parentId)) {
            throw notFound("tenancy", compartmentId);
        }
        StoredOrganizationTenancy membership = childMembership(parentId, tenancyId);
        Etags.checkIfMatch(ifMatch, membership.getEtag());
        requireState(membership.getLifecycleState(), "ACTIVE", "tenancy " + tenancyId,
                approve ? "approved for transfer" : "unapproved for transfer");
        if (approve == Boolean.TRUE.equals(membership.getIsApprovedForTransfer())) {
            throw OciException.conflict("The tenancy " + tenancyId + " is already "
                    + (approve ? "approved" : "not approved") + " for transfer");
        }
        membership.setIsApprovedForTransfer(approve);
        membership.setEtag(Etags.newEtag());
        saveMembership(parentId, membership);
        LOG.infov("setApprovedForTransfer {0} {1}", tenancyId, approve);
        return membership;
    }

    // ── Links ──────────────────────────────────────────────────────────────────

    /**
     * The link features the caller can use: {@code CORE}, which every link has, plus each feature
     * on an ACTIVE link of the caller's organization, in that order.
     */
    public List<Map<String, Object>> listLinkFeatures(String compartmentId) {
        requireNonBlank(compartmentId, "compartmentId");
        if (!compartmentId.equals(ociContext.tenancyId())) {
            throw notFound("tenancy", compartmentId);
        }
        Set<String> features = new LinkedHashSet<>();
        features.add(CORE_FEATURE);
        TenancyAwareStorageBackend.scanTenancy(links, ownerPartition()).stream()
                .filter(l -> "ACTIVE".equals(l.getLifecycleState()))
                .map(StoredLink::getFeature)
                .sorted()
                .forEach(features::add);
        return features.stream().map(OrganizationsService::linkFeature).toList();
    }

    private static Map<String, Object> linkFeature(String feature) {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("feature", feature);
        wire.put("displayName", feature);
        wire.put("description", CORE_FEATURE.equals(feature)
                ? "The parent-child relationship every link carries"
                : "Link feature " + feature);
        return wire;
    }

    public List<StoredLink> listLinks(String parentTenancyId, String childTenancyId, String feature,
                                      String lifecycleState, String sortOrder) {
        if (sortOrder != null && !SORT_ORDERS.contains(sortOrder)) {
            throw OciException.invalidParameter("Invalid sortOrder: " + sortOrder);
        }
        if (lifecycleState != null && !LINK_LIFECYCLE_STATES.contains(lifecycleState)) {
            throw OciException.invalidParameter("Invalid lifecycleState: " + lifecycleState);
        }
        Comparator<StoredLink> order = Timestamps.byTime(StoredLink::getTimeCreated)
                .thenComparing(StoredLink::getId);
        if ("DESC".equals(sortOrder)) {
            order = order.reversed();
        }
        return TenancyAwareStorageBackend.scanTenancy(links, ownerPartition()).stream()
                .filter(l -> parentTenancyId == null || parentTenancyId.equals(l.getParentTenancyId()))
                .filter(l -> childTenancyId == null || childTenancyId.equals(l.getChildTenancyId()))
                .filter(l -> feature == null || feature.equals(l.getFeature()))
                .filter(l -> lifecycleState == null || lifecycleState.equals(l.getLifecycleState()))
                .sorted(order)
                .toList();
    }

    public StoredLink getLink(String linkId) {
        return TenancyAwareStorageBackend.getIn(links, ownerPartition(), linkId).orElseThrow(() -> notFound("link", linkId));
    }

    /** Only the parent tenancy can terminate a link. Returns the work request id. */
    public synchronized String deleteLink(String linkId, String ifMatch) {
        String parentId = ociContext.tenancyId();
        StoredLink link = TenancyAwareStorageBackend.getIn(links, parentId, linkId)
                .orElseThrow(() -> notFound("link", linkId));
        Etags.checkIfMatch(ifMatch, link.getEtag());
        requireState(link.getLifecycleState(), "ACTIVE", "link " + linkId, "terminated");
        terminate(parentId, link, Instant.now().toString());
        LOG.infov("deleteLink {0}", linkId);
        return workRequests.succeeded(WR_SERVICE, "TERMINATE_LINK", parentId,
                List.of(WorkRequestService.resource("link", "DELETED", linkId, null)));
    }

    public String tenancyName(String tenancyId) {
        return tenancies.find(tenancyId).map(StoredTenancy::getName).orElse(null);
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /**
     * The partition holding the caller's organization: its own when it is a parent (or in no
     * organization), its parent's when it is a child.
     */
    private String ownerPartition() {
        String caller = ociContext.tenancyId();
        return tenancies.find(caller)
                .map(StoredTenancy::getParentTenancyId)
                .orElse(caller);
    }

    /**
     * {@code homeRegion} as a region name or key, which must be one the parent is subscribed
     * to (its home region included).
     */
    private String resolveSubscribedRegion(String homeRegion) {
        String name = Regions.byName(homeRegion)
                .or(() -> Regions.all().stream().filter(r -> r.key().equalsIgnoreCase(homeRegion)).findFirst())
                .map(Regions.Region::name)
                .orElse(homeRegion);
        if (!identity.isSubscribed(name)) {
            throw OciException.invalidParameter(
                    "homeRegion " + homeRegion + " is not a region the parent tenancy is subscribed to");
        }
        return name;
    }

    private StoredOrganization organizationOf(StoredTenancy parent, String subscriptionId) {
        List<StoredOrganization> existing = TenancyAwareStorageBackend.scanTenancy(organizations, parent.getId());
        if (!existing.isEmpty()) {
            return existing.getFirst();
        }
        String realm = ociContext.realmOf(parent.getHomeRegion());
        StoredOrganization organization = new StoredOrganization();
        organization.setId(Ocids.generateGlobal("organization", realm));
        organization.setCompartmentId(parent.getId());
        organization.setDefaultUcmSubscriptionId(subscriptionId != null ? subscriptionId
                : SubscriptionsService.ownSubscriptionId(parent.getId(), parent.getHomeRegion(), realm));
        organization.setLifecycleState("ACTIVE");
        organization.setTimeCreated(Instant.now().toString());
        organization.setDisplayName(parent.getName());
        organization.setParentName(parent.getName());
        organization.setEtag(Etags.newEtag());
        TenancyAwareStorageBackend.putIn(organizations, parent.getId(), organization.getId(), organization);
        return organization;
    }

    private static StoredOrganizationTenancy membership(String organizationId, StoredTenancy tenancy,
                                                        String role, String governanceStatus, String now) {
        StoredOrganizationTenancy membership = new StoredOrganizationTenancy();
        membership.setOrganizationId(organizationId);
        membership.setTenancyId(tenancy.getId());
        membership.setName(tenancy.getName());
        membership.setRole(role);
        membership.setGovernanceStatus(governanceStatus);
        membership.setLifecycleState("ACTIVE");
        membership.setTimeJoined(now);
        membership.setIsApprovedForTransfer(false);
        membership.setEtag(Etags.newEtag());
        return membership;
    }

    private Optional<StoredOrganizationTenancy> findMembership(String partition, String organizationId,
                                                               String tenancyId) {
        return TenancyAwareStorageBackend.getIn(organizationTenancies, partition, membershipKey(organizationId, tenancyId));
    }

    private void saveMembership(String partition, StoredOrganizationTenancy membership) {
        TenancyAwareStorageBackend.putIn(organizationTenancies, partition,
                membershipKey(membership.getOrganizationId(), membership.getTenancyId()), membership);
    }

    private static String membershipKey(String organizationId, String tenancyId) {
        return organizationId + ":" + tenancyId;
    }

    /**
     * The membership of {@code tenancyId} in the organization {@code parentId} owns. A caller
     * that owns no organization, or a tenancy outside it, is not found; the parent itself
     * cannot be terminated or restored through its organization.
     */
    private StoredOrganizationTenancy childMembership(String parentId, String tenancyId) {
        StoredOrganization organization = TenancyAwareStorageBackend.scanTenancy(organizations, parentId).stream()
                .findFirst()
                .orElseThrow(() -> notFound("tenancy", tenancyId));
        StoredOrganizationTenancy membership = findMembership(parentId, organization.getId(), tenancyId)
                .orElseThrow(() -> notFound("tenancy", tenancyId));
        if (!"CHILD".equals(membership.getRole())) {
            throw OciException.invalidParameter("Tenancy " + tenancyId + " is not a child tenancy of the organization");
        }
        return membership;
    }

    private List<StoredLink> linksOfChild(String parentId, String childTenancyId) {
        return TenancyAwareStorageBackend.scanTenancy(links, parentId).stream()
                .filter(l -> childTenancyId.equals(l.getChildTenancyId()))
                .toList();
    }

    private void terminate(String parentId, StoredLink link, String now) {
        link.setLifecycleState("TERMINATED");
        link.setTimeTerminated(now);
        link.setTimeUpdated(now);
        link.setEtag(Etags.newEtag());
        TenancyAwareStorageBackend.putIn(links, parentId, link.getId(), link);
    }

    private static void requireState(String actual, String expected, String resource, String action) {
        if (!expected.equals(actual)) {
            throw OciException.conflict("The " + resource + " is " + actual + " and cannot be " + action);
        }
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: " + name);
        }
    }

    private static OciException notFound(String type, String id) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: " + type + " " + id);
    }
}
