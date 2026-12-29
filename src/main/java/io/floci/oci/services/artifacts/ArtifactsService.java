package io.floci.oci.services.artifacts;

import io.floci.core.dns.EmulatorNamesResolver;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.ContainerImageResolver;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.Regions;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.services.artifacts.model.StoredContainerRepository;
import io.floci.oci.services.artifacts.model.StoredDeletedImage;
import io.floci.oci.services.objectstorage.ObjectStorageService;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * OCI Container Registry (OCIR): the Artifacts management plane ({@code /20160918/container/...},
 * oci-go-sdk/artifacts) over repositories floci-oci stores, and images read live from the shared
 * {@code registry:2} sidecar the {@code /v2/} data plane pushes into.
 *
 * <p>The sidecar is shared by every tenancy and region; a repository {@code project/app} of
 * namespace {@code ns} in {@code us-ashburn-1} lives at {@code iad/ns/project/app} inside it.
 * Every container interaction sits behind {@code !mock()}; in mock mode repositories and the
 * container configuration still work and image lists are empty.
 */
@ApplicationScoped
public class ArtifactsService implements Resettable, CompartmentUsage, ContainerImageResolver {

    private static final Logger LOG = Logger.getLogger(ArtifactsService.class);

    /** Docker Distribution's repository name grammar: lowercase components joined by '/'. */
    private static final Pattern REPOSITORY_NAME =
            Pattern.compile("^[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*(?:/[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*)*$");
    private static final String MANIFEST_ACCEPT = String.join(", ",
            "application/vnd.oci.image.index.v1+json",
            "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.docker.distribution.manifest.list.v2+json",
            "application/vnd.docker.distribution.manifest.v2+json");
    /** Docker Distribution's tag grammar, which a restored version must follow. */
    private static final Pattern TAG = Pattern.compile("^[\\w][\\w.-]{0,127}$");
    private static final String DELETED = "DELETED";
    /**
     * How long a deleted image can be restored: "for up to 48 hours after you deleted it. After that
     * time, the image is permanently removed" (Container Registry, Deleting an Image).
     */
    static final Duration RESTORE_WINDOW = Duration.ofHours(48);
    private static final String CONFIGURATION_KEY = "configuration";
    private static final long GIGABYTE = 1024L * 1024L * 1024L;
    private static final String OCIR_DOMAIN = EmulatorNamesResolver.DEFAULT_SUFFIX;

    private final StorageBackend<String, StoredContainerRepository> repositories;
    private final StorageBackend<String, Map<String, Object>> configurations;
    private final EmulatorConfig config;
    private final OciContext ociContext;
    private final ServiceRegistry serviceRegistry;
    private final ArtifactsRegistryManager registry;
    private final DockerHostResolver dockerHostResolver;
    private final ObjectStorageService objectStorage;
    private final RegistryEvents events;
    private final ObjectMapper mapper = CoreJackson.jsonMapper();

    @Inject
    public ArtifactsService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                            OciContext ociContext, ArtifactsRegistryManager registry,
                            ObjectStorageService objectStorage, DockerHostResolver dockerHostResolver,
                            Instance<OciEvents> events) {
        this.events = new RegistryEvents(OciEvents.of(events));
        this.config = config;
        this.ociContext = ociContext;
        this.dockerHostResolver = dockerHostResolver;
        this.serviceRegistry = serviceRegistry;
        this.registry = registry;
        this.objectStorage = objectStorage;
        this.repositories = storageFactory.create("artifacts", "artifacts-repositories.json",
                new TypeReference<Map<String, StoredContainerRepository>>() {});
        this.configurations = storageFactory.create("artifacts", "artifacts-configuration.json",
                new TypeReference<Map<String, Map<String, Object>>>() {});
    }

    ArtifactsService(StorageBackend<String, StoredContainerRepository> repositories,
                     StorageBackend<String, Map<String, Object>> configurations, EmulatorConfig config,
                     ObjectStorageService objectStorage) {
        this(repositories, configurations, config, objectStorage, null, null, OciEvents.NONE);
    }

    ArtifactsService(StorageBackend<String, StoredContainerRepository> repositories,
                     StorageBackend<String, Map<String, Object>> configurations, EmulatorConfig config,
                     ObjectStorageService objectStorage, ArtifactsRegistryManager registry,
                     DockerHostResolver dockerHostResolver) {
        this(repositories, configurations, config, objectStorage, registry, dockerHostResolver, OciEvents.NONE);
    }

    ArtifactsService(StorageBackend<String, StoredContainerRepository> repositories,
                     StorageBackend<String, Map<String, Object>> configurations, EmulatorConfig config,
                     ObjectStorageService objectStorage, ArtifactsRegistryManager registry,
                     DockerHostResolver dockerHostResolver, OciEvents events) {
        this.events = new RegistryEvents(events);
        this.dockerHostResolver = dockerHostResolver;
        this.repositories = repositories;
        this.configurations = configurations;
        this.config = config;
        this.ociContext = OciContext.fromConfig(config);
        this.serviceRegistry = null;
        this.registry = registry;
        this.objectStorage = objectStorage;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("artifacts")
                .enabled(config.services().artifacts().enabled())
                .storageKey("artifacts")
                .resourceClasses(ArtifactsController.class, OcirRegistryResource.class)
                .build());
    }

    /** Stops the registry container; its volume, and so every pushed image, is kept for the next start. */
    @PreDestroy
    void shutdown() {
        if (!mock()) {
            registry.stop();
        }
    }

    /** {@code POST /_floci/state/reset} also removes the registry container and its volume. */
    @Override
    public void clear() {
        repositories.clear();
        configurations.clear();
        if (!mock()) {
            registry.reset();
        }
    }

    boolean mock() {
        return config.services().artifacts().mock();
    }

    // ── Repositories ───────────────────────────────────────────────────────────

    public synchronized StoredContainerRepository createRepository(Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        String compartmentId = requireString(b, "compartmentId");
        String displayName = requireString(b, "displayName");
        return create(compartmentId, displayName, bool(b, "isPublic"), bool(b, "isImmutable"), readme(b),
                stringMap(b.get("freeformTags")), definedTags(b.get("definedTags")));
    }

    private StoredContainerRepository create(String compartmentId, String displayName, boolean isPublic,
                                             boolean immutable, Map<String, Object> readme,
                                             Map<String, String> freeformTags,
                                             Map<String, Map<String, Object>> definedTags) {
        if (!REPOSITORY_NAME.matcher(displayName).matches()) {
            throw OciException.invalidParameter("Invalid repository name " + displayName
                    + ": use lowercase letters, digits, '.', '_', '-' and '/' separators");
        }
        if (findByName(displayName).isPresent()) {
            throw new OciException("NotAuthorizedOrResourceAlreadyExists",
                    "A repository named " + displayName + " already exists in this region", 409);
        }
        StoredContainerRepository r = new StoredContainerRepository();
        r.setId(Ocids.generate("containerrepo", ociContext.realm(), ociContext.regionCode()));
        r.setCompartmentId(compartmentId);
        r.setDisplayName(displayName);
        r.setNamespace(namespace());
        r.setCreatedBy(ociContext.userIdOrTenancy());
        r.setPublicRepository(isPublic);
        r.setImmutable(immutable);
        r.setReadme(readme);
        r.setLifecycleState("AVAILABLE");
        r.setTimeCreated(Instant.now().toString());
        r.setEtag(Etags.newEtag());
        r.setFreeformTags(freeformTags);
        r.setDefinedTags(definedTags);
        repositories.put(r.getId(), r);
        LOG.infov("createContainerRepository {0} ({1})", displayName, r.getId());
        events.repository("createcontainerrepository", r);
        return r;
    }

    public StoredContainerRepository getRepository(String repositoryId) {
        return repositories.get(repositoryId)
                .orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: repository " + repositoryId));
    }

    public Optional<StoredContainerRepository> findByName(String displayName) {
        return repositories.scan(k -> true).stream()
                .filter(r -> displayName.equals(r.getDisplayName()))
                .findFirst();
    }

    public List<StoredContainerRepository> listRepositories(String compartmentId, boolean inSubtree,
                                                            String repositoryId, String displayName,
                                                            Boolean isPublic, String lifecycleState,
                                                            String sortBy, String sortOrder) {
        boolean wholeTenancy = inSubtree && compartmentId.equals(ociContext.tenancyId());
        Comparator<StoredContainerRepository> order = "DISPLAYNAME".equals(sortBy)
                ? Comparator.comparing(StoredContainerRepository::getDisplayName)
                : Timestamps.byTime(StoredContainerRepository::getTimeCreated);
        boolean descending = sortOrder == null ? !"DISPLAYNAME".equals(sortBy) : "DESC".equals(sortOrder);
        if (descending) {
            order = order.reversed();
        }
        return repositories.scan(k -> true).stream()
                .filter(r -> wholeTenancy || compartmentId.equals(r.getCompartmentId()))
                .filter(r -> repositoryId == null || repositoryId.equals(r.getId()))
                .filter(r -> displayName == null || displayName.equals(r.getDisplayName()))
                .filter(r -> isPublic == null || isPublic == r.isPublicRepository())
                .filter(r -> lifecycleState == null || lifecycleState.equals(r.getLifecycleState()))
                .sorted(order)
                .toList();
    }

    public synchronized StoredContainerRepository updateRepository(String repositoryId, Map<String, Object> body,
                                                                   String ifMatch) {
        StoredContainerRepository current = getRepository(repositoryId);
        Etags.checkIfMatch(ifMatch, current.getEtag());
        // Changed on a copy: a save that fails keeps the stored repository as it was.
        StoredContainerRepository r = new StoredContainerRepository(current);
        Map<String, Object> b = body == null ? Map.of() : body;
        if (b.get("isPublic") instanceof Boolean isPublic) {
            r.setPublicRepository(isPublic);
        }
        if (b.get("isImmutable") instanceof Boolean immutable) {
            r.setImmutable(immutable);
        }
        if (b.get("readme") instanceof Map<?, ?>) {
            r.setReadme(readme(b));
        }
        if (b.get("freeformTags") instanceof Map<?, ?> tags) {
            r.setFreeformTags(stringMap(tags));
        }
        if (b.get("definedTags") instanceof Map<?, ?> tags) {
            r.setDefinedTags(definedTags(tags));
        }
        r.setEtag(Etags.newEtag());
        repositories.put(repositoryId, r);
        events.repository("updatecontainerrepository", r);
        return r;
    }

    /** The stored record goes only after every image is gone from the registry: a failed delete keeps it. */
    public synchronized void deleteRepository(String repositoryId, String ifMatch) {
        StoredContainerRepository r = getRepository(repositoryId);
        Etags.checkIfMatch(ifMatch, r.getEtag());
        for (ImageEntry image : imageEntries(r, Scope.EVERYTHING)) {
            deleteImageManifests(r, image);
        }
        repositories.delete(repositoryId);
        events.repository("deletecontainerrepository", r);
    }

    public synchronized StoredContainerRepository changeCompartment(String repositoryId, String compartmentId,
                                                                    String ifMatch) {
        StoredContainerRepository current = getRepository(repositoryId);
        Etags.checkIfMatch(ifMatch, current.getEtag());
        // Changed on a copy: a save that fails keeps the stored repository as it was.
        StoredContainerRepository r = new StoredContainerRepository(current);
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter("compartmentId is required");
        }
        r.setCompartmentId(compartmentId);
        r.setEtag(Etags.newEtag());
        repositories.put(repositoryId, r);
        events.repository("changecontainerrepositorycompartment", r);
        return r;
    }

    /**
     * Called by the data plane after a manifest push to {@code reference}, a tag or a digest. The
     * repository is read again here, under the lock, because the push ran outside it: a repository
     * deleted meanwhile stays deleted. A pushed tag is visible again and a pushed digest is no longer
     * deleted, with the tags its deletion hid that still point at it, as a restore would bring back.
     */
    synchronized void recordPush(String repositoryId, String digest, String reference) {
        Optional<StoredContainerRepository> current = repositories.get(repositoryId);
        if (current.isEmpty()) {
            LOG.infov("Repository {0} was deleted while a manifest was being pushed; not recording {1}",
                    repositoryId, digest);
            return;
        }
        // Copy on write throughout: image reads walk these collections outside this lock, and a save that
        // fails keeps the stored repository as it was.
        StoredContainerRepository r = new StoredContainerRepository(current.get());
        if (digest != null && !r.getPushedDigests().contains(digest)) {
            List<String> pushed = new ArrayList<>(r.getPushedDigests());
            pushed.add(digest);
            r.setPushedDigests(pushed);
        }
        Map<String, String> hidden = new LinkedHashMap<>(r.getHiddenTags());
        if (reference != null && isTag(reference)) {
            hidden.remove(reference);
        }
        if (digest != null && r.getDeletedImages().containsKey(digest)) {
            Map<String, StoredDeletedImage> deleted = new LinkedHashMap<>(r.getDeletedImages());
            StoredDeletedImage tombstone = deleted.remove(digest);
            tombstone.getVersions().forEach(tag -> hidden.remove(tag, digest));
            r.setDeletedImages(deleted);
        }
        if (!hidden.equals(r.getHiddenTags())) {
            r.setHiddenTags(hidden);
        }
        if (reference != null) {
            forgetRestoring(r, reference);
        }
        r.setTimeLastPushed(Instant.now().toString());
        repositories.put(r.getId(), r);
        if (digest != null) {
            events.image("uploaddockerimage", r, imageName(r, reference, digest), imageId(r, digest), digest);
        }
    }

    /** Called by the data plane after it served the manifest at {@code reference}, a tag or a digest. */
    void recordManifestRead(StoredContainerRepository r, String digest, String reference) {
        if (digest != null) {
            events.image("readdockerrepositorymanifest", r, imageName(r, reference, digest), imageId(r, digest),
                    digest);
        }
    }

    /** {@code repo:tag}, or {@code repo:unknown@digest} as ContainerImage.displayName names an untagged image. */
    private static String imageName(StoredContainerRepository r, String reference, String digest) {
        return r.getDisplayName() + ":" + (reference != null && isTag(reference)
                ? reference : lastKnownVersion(r, null, digest) + "@" + digest);
    }

    /**
     * Whether the data plane must answer {@code reference} as unknown: what {@link #isHidden} says, or a tag
     * a restore that was not saved left on its deleted image.
     */
    boolean hides(StoredContainerRepository r, String reference) {
        return hides(r, reference, backendRepository(r));
    }

    private boolean hides(StoredContainerRepository r, String reference, String backendName) {
        return isHidden(r, reference) || tagsLeftByRestore(r, Set.of(reference), backendName).contains(reference);
    }

    /** Every tag the data plane leaves out of a tag list. */
    Set<String> hiddenTagNames(StoredContainerRepository r) {
        Set<String> names = new HashSet<>(r.getHiddenTags().keySet());
        names.addAll(tagsLeftByRestore(r, r.getRestoringTags().keySet(), backendRepository(r)));
        return names;
    }

    /** Those of {@code tags} that an unsaved restore put on its deleted image: the registry knows which. */
    private Set<String> tagsLeftByRestore(StoredContainerRepository r, Set<String> tags, String backendName) {
        Set<String> left = new HashSet<>();
        for (String tag : tags) {
            List<String> digests = r.getRestoringTags().get(tag);
            if (digests == null || mock() || registry == null) {
                continue;
            }
            if (!registry.isStarted()) {
                registry.ensureReady();
            }
            HttpResponse<byte[]> manifest = registryCall("GET", "/v2/" + backendName + "/manifests/" + tag,
                    MANIFEST_ACCEPT);
            if (manifest.statusCode() == 404) {
                continue;
            }
            requireSuccess(manifest, "read manifest " + backendName + ":" + tag);
            if (manifest.headers().firstValue("Docker-Content-Digest").filter(digests::contains).isPresent()) {
                left.add(tag);
            }
        }
        return left;
    }

    private static void forgetRestoring(StoredContainerRepository r, String tag) {
        if (r.getRestoringTags().containsKey(tag)) {
            Map<String, List<String>> restoring = new LinkedHashMap<>(r.getRestoringTags());
            restoring.remove(tag);
            r.setRestoringTags(restoring);
        }
    }

    /** Whether {@code reference} is hidden by what is stored: a removed tag or a deleted image's digest. */
    static boolean isHidden(StoredContainerRepository r, String reference) {
        return isTag(reference) ? r.getHiddenTags().containsKey(reference)
                : r.getDeletedImages().containsKey(reference);
    }

    /**
     * Whether a data-plane manifest DELETE must answer {@code reference} as unknown: what reads hide,
     * and the platform manifests of a deleted image index, which RestoreContainerImage needs.
     */
    static boolean isRetainedForRestore(StoredContainerRepository r, String reference) {
        return isHidden(r, reference) || r.getDeletedImages().values().stream()
                .anyMatch(tombstone -> tombstone.getChildDigests().contains(reference));
    }

    /**
     * The first manifest an image index (or manifest list) refers to that is a deleted image's: a pull
     * of that platform would find no manifest, so the registry refuses the index as it refuses one
     * whose manifest is missing.
     */
    static Optional<String> deletedReference(StoredContainerRepository r, JsonNode manifest) {
        for (JsonNode child : manifest.path("manifests")) {
            String digest = child.path("digest").asString(null);
            if (digest != null && r.getDeletedImages().containsKey(digest)) {
                return Optional.of(digest);
            }
        }
        return Optional.empty();
    }

    /**
     * Runs a data-plane manifest write, a PUT with its {@link #recordPush} or a DELETE, under the lock
     * the image actions take, so neither sees the other halfway: a delete cannot find a pushed manifest
     * whose push is then recorded over it. {@code write} gets the repository as it stands now, absent
     * when it was deleted meanwhile.
     */
    synchronized <T> T manifestWrite(String repositoryId, ManifestWrite<T> write) throws Exception {
        return write.apply(repositories.get(repositoryId));
    }

    @FunctionalInterface
    interface ManifestWrite<T> {
        T apply(Optional<StoredContainerRepository> current) throws Exception;
    }

    /** A manifest reference is a digest when it carries an algorithm prefix, which a tag cannot. */
    private static boolean isTag(String reference) {
        return reference.indexOf(':') < 0;
    }

    /**
     * The repository a push lands in. When the repository does not exist and the tenancy's
     * container configuration has {@code isRepositoryCreatedOnFirstPush}, a private repository is
     * created in the root compartment (Registry/Tasks/registrycreatingarepository.htm).
     */
    synchronized Optional<StoredContainerRepository> repositoryForPush(String name) {
        Optional<StoredContainerRepository> existing = findByName(name);
        if (existing.isPresent() || !Boolean.TRUE.equals(configuration().get("isRepositoryCreatedOnFirstPush"))) {
            return existing;
        }
        return Optional.of(create(ociContext.tenancyId(), name, false, false, null, new LinkedHashMap<>(),
                new LinkedHashMap<>()));
    }

    // ── Container configuration ────────────────────────────────────────────────

    public Map<String, Object> configuration() {
        Map<String, Object> wire = new LinkedHashMap<>();
        Map<String, Object> stored = configurations.get(CONFIGURATION_KEY).orElse(Map.of());
        wire.put("isRepositoryCreatedOnFirstPush",
                Boolean.TRUE.equals(stored.get("isRepositoryCreatedOnFirstPush")));
        wire.put("namespace", namespace());
        return wire;
    }

    public synchronized Map<String, Object> updateConfiguration(Map<String, Object> body) {
        Map<String, Object> stored = new LinkedHashMap<>(configurations.get(CONFIGURATION_KEY).orElse(Map.of()));
        if (body != null && body.get("isRepositoryCreatedOnFirstPush") instanceof Boolean createOnPush) {
            stored.put("isRepositoryCreatedOnFirstPush", createOnPush);
        }
        stored.put("namespace", namespace());
        configurations.put(CONFIGURATION_KEY, stored);
        Map<String, Object> updated = configuration();
        events.configurationUpdated(ociContext.tenancyId(), updated.get("isRepositoryCreatedOnFirstPush"));
        return updated;
    }

    // ── Images, read from the registry ─────────────────────────────────────────

    public List<Map<String, Object>> listImages(String compartmentId, boolean inSubtree, String repositoryId,
                                                String repositoryName, String displayName, String imageId,
                                                String version, String imageDigest, Boolean isVersioned,
                                                String lifecycleState) {
        List<Map<String, Object>> images = new ArrayList<>();
        for (StoredContainerRepository r : listRepositories(compartmentId, inSubtree, repositoryId, null, null,
                null, "DISPLAYNAME", "ASC")) {
            if (repositoryName != null && !repositoryName.equals(r.getDisplayName())) {
                continue;
            }
            images.addAll(images(r, DELETED.equals(lifecycleState) ? Scope.RESTORABLE : Scope.AVAILABLE));
        }
        return images.stream()
                .filter(i -> displayName == null || displayName.equals(i.get("displayName")))
                .filter(i -> imageId == null || imageId.equals(i.get("id")))
                .filter(i -> imageDigest == null || imageDigest.equals(i.get("digest")))
                .filter(i -> version == null || versionNames(i).contains(version))
                .filter(i -> isVersioned == null || isVersioned == !versionNames(i).isEmpty())
                .filter(i -> lifecycleState == null ? !DELETED.equals(i.get("lifecycleState"))
                        : lifecycleState.equals(i.get("lifecycleState")))
                .toList();
    }

    /** An image in any state, DELETED included. */
    public Map<String, Object> getImage(String imageId) {
        return locate(imageId).image().wire();
    }

    /**
     * The image's etag, derived from what RemoveContainerVersion, DeleteContainerImage and
     * RestoreContainerImage change, so it moves exactly when they do. A DELETED image's etag also
     * carries the time of that deletion, so a token from an earlier deletion of the same digest does
     * not match a later one.
     */
    public String imageEtag(Map<String, Object> image) {
        String digest = (String) image.get("digest");
        String timeDeleted = Optional.ofNullable((String) image.get("repositoryId"))
                .flatMap(repositories::get)
                .map(r -> r.getDeletedImages().get(digest))
                .map(StoredDeletedImage::getTimeDeleted)
                .orElse("");
        String state = digest + "|" + image.get("lifecycleState") + "|" + timeDeleted + "|"
                + String.join(",", versionNames(image));
        return HexFormat.of().formatHex(sha256(state), 0, 16);
    }

    /**
     * Soft delete: the image becomes DELETED and its tags are hidden, but its manifest stays in the
     * registry so RestoreContainerImage can bring it back. Disk is reclaimed when the repository is
     * deleted. Deleting a DELETED image again changes nothing.
     */
    public synchronized void deleteImage(String imageId, String ifMatch) {
        Located found = locate(imageId);
        Map<String, Object> wire = found.image().wire();
        Etags.checkIfMatch(ifMatch, imageEtag(wire));
        if (DELETED.equals(wire.get("lifecycleState"))) {
            return;
        }
        String digest = found.image().digest();
        List<String> versions = versionNames(wire);
        String lastVersion = (String) wire.get("version");
        if (lastVersion == null) {
            lastVersion = found.repository().getLastVersions().get(digest);
        }
        StoredDeletedImage tombstone = new StoredDeletedImage(Instant.now().toString(), versions, lastVersion,
                found.image().childDigests());
        update(found.repository().getId(), r -> {
            Map<String, String> hidden = new LinkedHashMap<>(r.getHiddenTags());
            for (String version : versions) {
                hidden.remove(version);
                hidden.put(version, digest);
            }
            r.setHiddenTags(hidden);
            Map<String, StoredDeletedImage> deleted = new LinkedHashMap<>(r.getDeletedImages());
            deleted.put(digest, tombstone);
            r.setDeletedImages(deleted);
        });
        LOG.infov("deleteContainerImage {0} ({1}), versions {2} hidden", imageId, digest, versions);
        events.image("deletecontainerimage", found.repository(), (String) wire.get("displayName"), imageId, digest);
    }

    /**
     * Untags one version of an image. The registry cannot delete a tag, so the tag is hidden from
     * both planes until it is pushed again. A version the image does not have is 404.
     */
    public synchronized Map<String, Object> removeVersion(String imageId, String version, String ifMatch) {
        if (version == null || version.isBlank()) {
            throw OciException.missingParameter("version is required");
        }
        Located found = locate(imageId);
        Etags.checkIfMatch(ifMatch, imageEtag(found.image().wire()));
        if (!versionNames(found.image().wire()).contains(version)) {
            throw OciException.notAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: version " + version + " of image "
                            + imageId);
        }
        String digest = found.image().digest();
        StoredContainerRepository updated = update(found.repository().getId(), r -> {
            Map<String, String> hidden = new LinkedHashMap<>(r.getHiddenTags());
            hidden.remove(version);
            hidden.put(version, digest);
            r.setHiddenTags(hidden);
            Map<String, String> lastVersions = new LinkedHashMap<>(r.getLastVersions());
            lastVersions.put(digest, version);
            r.setLastVersions(lastVersions);
        });
        LOG.infov("removeContainerVersion {0} from {1}", version, imageId);
        events.image("removecontainerversion", updated, imageName(updated, version, digest), imageId, digest);
        List<String> remaining = new ArrayList<>(versionNames(found.image().wire()));
        remaining.remove(version);
        return withVersions(updated, found.image(), remaining);
    }

    /**
     * Undeletes a DELETED image (anything else is {@code 409 IncorrectState}): the tags the delete
     * hid come back when they still point at it, and {@code version}, when given, is tagged onto it
     * in the registry. An immutable repository takes no new tag, as on a push, so a restore there
     * with {@code version} is {@code 409 Conflict}.
     *
     * <p>{@code version} is recorded as being restored before it is tagged, so a restore that then fails, at
     * the registry or when it is saved, leaves the image DELETED with no visible tag on it and every other
     * image with the tags it had, and the same restore can be tried again.
     */
    public synchronized Map<String, Object> restoreImage(String imageId, String version, String ifMatch) {
        Located found = locate(imageId);
        Etags.checkIfMatch(ifMatch, imageEtag(found.image().wire()));
        if (!DELETED.equals(found.image().wire().get("lifecycleState"))) {
            throw OciException.incorrectState("Image " + imageId + " is "
                    + found.image().wire().get("lifecycleState") + "; only a DELETED image can be restored");
        }
        if (version != null && !TAG.matcher(version).matches()) {
            throw OciException.invalidParameter("Invalid version " + version
                    + ": use up to 128 letters, digits, '_', '.' and '-', not starting with '.' or '-'");
        }
        if (version != null && found.repository().isImmutable()) {
            throw OciException.conflict("Repository " + found.repository().getDisplayName()
                    + " is immutable; restore the image without a version");
        }
        String digest = found.image().digest();
        if (version != null) {
            StoredContainerRepository restoring = update(found.repository().getId(), r -> {
                Map<String, List<String>> tags = new LinkedHashMap<>(r.getRestoringTags());
                // An earlier failed restore may have left the tag on its own image: that one stays hidden too.
                Set<String> digests = new LinkedHashSet<>(tags.getOrDefault(version, List.of()));
                digests.add(digest);
                tags.put(version, List.copyOf(digests));
                r.setRestoringTags(tags);
            });
            tagManifest(restoring, digest, version);
        }
        Set<String> restoredVersions = new TreeSet<>();
        StoredContainerRepository updated = update(found.repository().getId(), r -> {
            StoredDeletedImage tombstone = r.getDeletedImages().get(digest);
            Map<String, String> hidden = new LinkedHashMap<>(r.getHiddenTags());
            if (tombstone != null) {
                for (String tag : tombstone.getVersions()) {
                    if (hidden.remove(tag, digest)) {
                        restoredVersions.add(tag);
                    }
                }
            }
            if (version != null) {
                hidden.remove(version);
                forgetRestoring(r, version);
                restoredVersions.add(version);
            }
            r.setHiddenTags(hidden);
            Map<String, StoredDeletedImage> deleted = new LinkedHashMap<>(r.getDeletedImages());
            deleted.remove(digest);
            r.setDeletedImages(deleted);
        });
        LOG.infov("restoreContainerImage {0} ({1})", imageId, digest);
        Map<String, Object> restored = withVersions(updated, found.image(), List.copyOf(restoredVersions));
        events.image("restorecontainerimage", updated, (String) restored.get("displayName"), imageId, digest);
        return restored;
    }

    /**
     * {@code image} as an action left it, built from what the action read and changed rather than
     * read from the registry again: the change is already stored, and a failed read now would report
     * it as not made. {@code versions} are the tags now visible on it, in the registry's lexical order.
     */
    private static Map<String, Object> withVersions(StoredContainerRepository r, ImageEntry image,
                                                    List<String> versions) {
        Map<String, Object> wire = new LinkedHashMap<>(image.wire());
        Map<String, Map<String, Object>> known = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> before = (List<Map<String, Object>>) image.wire().get("versions");
        before.forEach(v -> known.put((String) v.get("version"), v));
        List<Map<String, Object>> after = new ArrayList<>();
        for (String tag : versions) {
            after.add(known.containsKey(tag) ? known.get(tag) : versionEntry(r, tag));
        }
        wire.put("versions", after);
        String digest = image.digest();
        StoredDeletedImage tombstone = r.getDeletedImages().get(digest);
        wire.put("lifecycleState", tombstone == null ? "AVAILABLE" : DELETED);
        if (versions.isEmpty()) {
            wire.put("version", null);
            wire.put("displayName", r.getDisplayName() + ":" + lastKnownVersion(r, tombstone, digest) + "@" + digest);
        } else {
            wire.put("version", versions.get(0));
            wire.put("displayName", r.getDisplayName() + ":" + versions.get(0));
        }
        return wire;
    }

    private static Map<String, Object> versionEntry(StoredContainerRepository r, String tag) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("createdBy", r.getCreatedBy());
        v.put("timeCreated", Objects.requireNonNullElse(r.getTimeLastPushed(), r.getTimeCreated()));
        v.put("version", tag);
        return v;
    }

    /** Points tag {@code version} at manifest {@code digest} by putting the manifest again under the tag. */
    private void tagManifest(StoredContainerRepository r, String digest, String version) {
        if (mock() || registry == null) {
            return;
        }
        String base = "/v2/" + backendRepository(r) + "/manifests/";
        HttpResponse<byte[]> manifest = registryCall("GET", base + digest, MANIFEST_ACCEPT, null, null);
        requireSuccess(manifest, "read manifest " + digest + " of " + r.getDisplayName());
        String contentType = manifest.headers().firstValue("Content-Type")
                .orElseThrow(() -> invalidResponse("The registry returned manifest " + digest
                        + " without a Content-Type", null));
        HttpResponse<byte[]> put = registryCall("PUT", base + version, null, contentType, manifest.body());
        requireSuccess(put, "tag manifest " + digest + " of " + r.getDisplayName() + " as " + version);
    }

    private record Located(StoredContainerRepository repository, ImageEntry image) {
    }

    private Located locate(String imageId) {
        for (StoredContainerRepository r : repositories.scan(k -> true)) {
            for (ImageEntry image : imageEntries(r, Scope.RESTORABLE)) {
                if (imageId.equals(image.wire().get("id"))) {
                    return new Located(r, image);
                }
            }
        }
        throw OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: image " + imageId);
    }

    private StoredContainerRepository update(String repositoryId, Consumer<StoredContainerRepository> change) {
        // Changed on a copy: a save that fails keeps the stored repository as it was.
        StoredContainerRepository r = new StoredContainerRepository(getRepository(repositoryId));
        change.accept(r);
        repositories.put(repositoryId, r);
        return r;
    }

    /**
     * Deletes an image's manifest, and the platform manifests of an image index with it, then forgets
     * their digests. Used when the whole repository goes, so a platform manifest two indexes share is
     * simply deleted twice (the second is a 404). A registry failure is raised, so nothing is reported
     * deleted that still exists.
     */
    private void deleteImageManifests(StoredContainerRepository r, ImageEntry image) {
        String digest = image.digest();
        deleteManifest(r, digest);
        for (String child : image.childDigests()) {
            deleteManifest(r, child);
        }
        repositories.get(r.getId()).ifPresent(current -> {
            StoredContainerRepository stored = new StoredContainerRepository(current);
            List<String> pushed = new ArrayList<>(stored.getPushedDigests());
            pushed.remove(digest);
            pushed.removeAll(image.childDigests());
            stored.setPushedDigests(pushed);
            repositories.put(stored.getId(), stored);
        });
    }

    /**
     * One entry per distinct manifest digest in the repository, with the tags that point at it as
     * versions. Digests reached through tags and digests recorded at push time both count, so an image
     * whose tag moved to a newer push is still listed, untagged. The platform manifests of an image
     * index are part of that index, not images of their own. Empty in mock mode, and while the
     * registry has not been started for a repository that has never had a push.
     */
    /** Every image of the repository that still exists, DELETED ones within the restore window included. */
    List<Map<String, Object>> images(StoredContainerRepository r) {
        return images(r, Scope.RESTORABLE);
    }

    private List<Map<String, Object>> images(StoredContainerRepository r, Scope scope) {
        return imageEntries(r, scope).stream().map(ImageEntry::wire).toList();
    }

    /**
     * Which images a read takes in. A DELETED image can be restored for {@link #RESTORE_WINDOW} and is
     * then permanently removed: it is no longer an image, though its manifest stays in the registry
     * until the repository is deleted.
     */
    private enum Scope {
        /** Images that are not DELETED; DELETED manifests are not even read. */
        AVAILABLE,
        /** DELETED images too, while they can still be restored. */
        RESTORABLE,
        /** Every manifest the repository still holds, for deleting the repository. */
        EVERYTHING
    }

    /** An image's wire shape, with the platform manifest digests an index deletes along with it. */
    private record ImageEntry(String digest, Map<String, Object> wire, List<String> childDigests) {
    }

    /**
     * The repository's images read from the registry, as far as {@code scope} reaches. The manifests
     * of DELETED images it leaves out, and of their platform manifests, are not read at all, so a
     * listing does not pay for the repository's deletion history.
     */
    private List<ImageEntry> imageEntries(StoredContainerRepository r, Scope scope) {
        if (mock() || registry == null) {
            return List.of();
        }
        Map<String, String> hidden = r.getHiddenTags();
        Map<String, StoredDeletedImage> deleted = r.getDeletedImages();
        Set<String> knownDigests = new LinkedHashSet<>(r.getPushedDigests());
        knownDigests.addAll(hidden.values());
        knownDigests.addAll(deleted.keySet());
        Instant restorableSince = Instant.now().minus(RESTORE_WINDOW);
        for (Map.Entry<String, StoredDeletedImage> tombstone : deleted.entrySet()) {
            boolean leftOut = switch (scope) {
                case AVAILABLE -> true;
                case RESTORABLE -> !restorable(tombstone.getValue(), restorableSince);
                case EVERYTHING -> false;
            };
            if (leftOut) {
                knownDigests.remove(tombstone.getKey());
                tombstone.getValue().getChildDigests().forEach(knownDigests::remove);
            }
        }
        if (!registry.isStarted()) {
            if (knownDigests.isEmpty()) {
                return List.of();
            }
            registry.ensureReady();
        }
        String backendName = backendRepository(r);
        Map<String, Map<String, Object>> byDigest = new LinkedHashMap<>();
        Map<String, Manifest> manifests = new LinkedHashMap<>();
        for (String tag : tags(backendName)) {
            if (hidden.containsKey(tag)) {
                continue;
            }
            Optional<Manifest> manifest = manifest(backendName, tag);
            if (manifest.isEmpty() || r.getRestoringTags().getOrDefault(tag, List.of())
                    .contains(manifest.get().digest())) {
                continue;
            }
            manifests.putIfAbsent(manifest.get().digest(), manifest.get());
            Map<String, Object> image = byDigest.computeIfAbsent(manifest.get().digest(), d -> newImage(r, manifest.get()));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> versions = (List<Map<String, Object>>) image.get("versions");
            versions.add(versionEntry(r, tag));
            if (image.get("version") == null) {
                image.put("version", tag);
                image.put("displayName", r.getDisplayName() + ":" + tag);
            }
        }
        for (String digest : knownDigests) {
            if (byDigest.containsKey(digest)) {
                continue;
            }
            manifest(backendName, digest).ifPresent(manifest -> {
                manifests.put(manifest.digest(), manifest);
                byDigest.put(manifest.digest(), newImage(r, manifest));
            });
        }
        for (Manifest manifest : manifests.values()) {
            manifest.childDigests().stream().filter(child -> !deleted.containsKey(child)).forEach(byDigest::remove);
        }
        List<ImageEntry> entries = new ArrayList<>();
        byDigest.forEach((digest, wire) -> {
            StoredDeletedImage tombstone = deleted.get(digest);
            if (tombstone != null) {
                wire.put("lifecycleState", DELETED);
            }
            if (wire.get("version") == null) {
                wire.put("displayName", r.getDisplayName() + ":" + lastKnownVersion(r, tombstone, digest)
                        + "@" + digest);
            }
            entries.add(new ImageEntry(digest, wire, manifests.get(digest).childDigests()));
        });
        return entries;
    }

    private static boolean restorable(StoredDeletedImage tombstone, Instant restorableSince) {
        return tombstone.getTimeDeleted() == null
                || !Instant.parse(tombstone.getTimeDeleted()).isBefore(restorableSince);
    }

    /**
     * The version an untagged image's displayName carries: the one it had when deleted, else the tag
     * last removed from it, else {@code unknown} (ContainerImage.displayName in oci-go-sdk/artifacts).
     */
    private static String lastKnownVersion(StoredContainerRepository r, StoredDeletedImage tombstone,
                                           String digest) {
        if (tombstone != null && tombstone.getLastVersion() != null) {
            return tombstone.getLastVersion();
        }
        return Objects.requireNonNullElse(r.getLastVersions().get(digest), "unknown");
    }

    private Map<String, Object> newImage(StoredContainerRepository r, Manifest manifest) {
        Map<String, Object> image = new LinkedHashMap<>();
        image.put("compartmentId", r.getCompartmentId());
        image.put("createdBy", r.getCreatedBy());
        image.put("digest", manifest.digest());
        image.put("displayName", null);
        image.put("id", imageId(r, manifest.digest()));
        image.put("layers", manifest.layers());
        image.put("layersSizeInBytes", manifest.layersSize());
        image.put("lifecycleState", "AVAILABLE");
        image.put("manifestSizeInBytes", manifest.size());
        image.put("pullCount", 0);
        image.put("repositoryId", r.getId());
        image.put("repositoryName", r.getDisplayName());
        image.put("timeCreated", Objects.requireNonNullElse(r.getTimeLastPushed(), r.getTimeCreated()));
        image.put("versions", new ArrayList<Map<String, Object>>());
        image.put("version", null);
        image.put("freeformTags", Map.of());
        image.put("definedTags", Map.of());
        image.put("systemTags", Map.of());
        return image;
    }

    /**
     * Repository totals for the wire: image count and layer sizes of the images that are not DELETED,
     * all zero before anything was pushed.
     */
    public RepositoryStats stats(StoredContainerRepository r) {
        List<Map<String, Object>> images = images(r, Scope.AVAILABLE);
        long layers = 0;
        long bytes = 0;
        for (Map<String, Object> image : images) {
            layers += ((List<?>) image.get("layers")).size();
            bytes += ((Number) image.get("layersSizeInBytes")).longValue();
        }
        return new RepositoryStats(images.size(), layers, bytes, (bytes + GIGABYTE - 1) / GIGABYTE);
    }

    public record RepositoryStats(int imageCount, long layerCount, long layersSizeInBytes, long billableSizeInGBs) {
    }

    /**
     * A manifest as the registry stores it. For an image index (or Docker manifest list) the layers
     * and their size are those of its platform manifests, whose digests are {@code childDigests}.
     */
    private record Manifest(String digest, long size, List<Map<String, Object>> layers, long layersSize,
                            List<String> childDigests) {
    }

    /** Tags of a repository; a repository the registry has never seen (404) has none. */
    private List<String> tags(String backendName) {
        HttpResponse<byte[]> response = registryCall("GET", "/v2/" + backendName + "/tags/list", null);
        if (response.statusCode() == 404) {
            return List.of();
        }
        requireSuccess(response, "list the tags of " + backendName);
        List<String> tags = new ArrayList<>();
        try {
            mapper.readTree(response.body()).path("tags").forEach(t -> tags.add(t.asString()));
        } catch (JacksonException e) {
            throw invalidResponse("The registry returned an unreadable tag list for " + backendName, e);
        }
        return tags;
    }

    /** A manifest by tag or digest; one that no longer exists (404) is empty. */
    private Optional<Manifest> manifest(String backendName, String reference) {
        return manifest(backendName, reference, true);
    }

    private Optional<Manifest> manifest(String backendName, String reference, boolean followIndex) {
        HttpResponse<byte[]> response = registryCall("GET", "/v2/" + backendName + "/manifests/" + reference,
                MANIFEST_ACCEPT);
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        requireSuccess(response, "read manifest " + backendName + ":" + reference);
        String digest = response.headers().firstValue("Docker-Content-Digest").orElse(null);
        if (digest == null) {
            throw invalidResponse("The registry returned manifest " + backendName + ":" + reference
                    + " without a Docker-Content-Digest header", null);
        }
        JsonNode root;
        try {
            root = mapper.readTree(response.body());
        } catch (JacksonException e) {
            throw invalidResponse("The registry returned an unreadable manifest " + backendName + ":" + reference, e);
        }
        List<Map<String, Object>> layers = new ArrayList<>();
        List<String> children = new ArrayList<>();
        long total = 0;
        for (JsonNode layer : root.path("layers")) {
            Map<String, Object> l = new LinkedHashMap<>();
            long size = layer.path("size").asLong();
            l.put("digest", layer.path("digest").asString());
            l.put("sizeInBytes", size);
            l.put("timeCreated", Instant.now().toString());
            layers.add(l);
            total += size;
        }
        if (followIndex) {
            for (JsonNode child : root.path("manifests")) {
                String childDigest = child.path("digest").asString(null);
                if (childDigest == null) {
                    continue;
                }
                children.add(childDigest);
                Optional<Manifest> platform = manifest(backendName, childDigest, false);
                if (platform.isPresent()) {
                    layers.addAll(platform.get().layers());
                    total += platform.get().layersSize();
                }
            }
        }
        return Optional.of(new Manifest(digest, response.body().length, layers, total, children));
    }

    /** Deletes one manifest. Already gone (404) is success; any other failure is raised. */
    private void deleteManifest(StoredContainerRepository r, String digest) {
        if (mock() || registry == null || digest == null) {
            return;
        }
        if (!registry.isStarted()) {
            registry.ensureReady();
        }
        HttpResponse<byte[]> response = registryCall("DELETE",
                "/v2/" + backendRepository(r) + "/manifests/" + digest, null);
        if (response.statusCode() != 404) {
            requireSuccess(response, "delete manifest " + digest + " of " + r.getDisplayName());
        }
    }

    /** A call to the registry sidecar; a connection failure is {@code 503 ExternalServerUnreachable}. */
    private HttpResponse<byte[]> registryCall(String method, String path, String accept) {
        return registryCall(method, path, accept, null, null);
    }

    private HttpResponse<byte[]> registryCall(String method, String path, String accept, String contentType,
                                              byte[] body) {
        try {
            return send(method, path, accept, contentType, body);
        } catch (IOException e) {
            throw new OciException("ExternalServerUnreachable",
                    "The OCIR registry could not be reached: " + e.getMessage(), 503);
        }
    }

    private static void requireSuccess(HttpResponse<byte[]> response, String action) {
        if (response.statusCode() / 100 != 2) {
            throw invalidResponse("The OCIR registry could not " + action + ": HTTP " + response.statusCode(), null);
        }
    }

    private static OciException invalidResponse(String message, Exception cause) {
        if (cause != null) {
            LOG.warnv(cause, "{0}", message);
        }
        return new OciException("ExternalServerInvalidResponse", message, 503);
    }

    private HttpResponse<byte[]> send(String method, String path, String accept, String contentType, byte[] body)
            throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://" + registry.endpoint() + path))
                .timeout(Duration.ofSeconds(30))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        if (accept != null) {
            request.header("Accept", accept);
        }
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        try {
            return registry.httpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    // ── Data plane support ─────────────────────────────────────────────────────

    /** {@code <regionCode>/<namespace>/<repository>}: the repository's path inside the shared registry. */
    String backendRepository(StoredContainerRepository r) {
        return backendRepository(r.getNamespace(), r.getDisplayName());
    }

    String backendRepository(String namespace, String repositoryName) {
        return ociContext.regionCode().toLowerCase(Locale.ROOT) + "/" + namespace + "/" + repositoryName;
    }

    /**
     * The tenancy whose namespace is {@code namespace}, from the repositories and container
     * configurations stored across every tenancy. Namespaces are derived one way from the tenancy,
     * so a tenancy is known to the data plane once it has used the management plane.
     */
    Optional<String> tenancyOfNamespace(String namespace) {
        if (namespace.equals(objectStorage.namespaceOf(config.defaultTenancyId()))) {
            return Optional.of(config.defaultTenancyId());
        }
        for (Map.Entry<String, Map<String, StoredContainerRepository>> partition
                : TenancyAwareStorageBackend.entriesByPartition(repositories).entrySet()) {
            String tenancy = TenancyAwareStorageBackend.tenancyOf(partition.getKey());
            if (namespace.equals(objectStorage.namespaceOf(tenancy))) {
                return Optional.of(tenancy);
            }
        }
        for (String partition : TenancyAwareStorageBackend.entriesByPartition(configurations).keySet()) {
            String tenancy = TenancyAwareStorageBackend.tenancyOf(partition);
            if (namespace.equals(objectStorage.namespaceOf(tenancy))) {
                return Optional.of(tenancy);
            }
        }
        return Optional.empty();
    }

    /**
     * An image in this emulator's OCIR ({@code iad.ocir.localhost.floci.io/<namespace>/<repo>:<tag>}) as
     * the Docker daemon can pull it: {@code localhost:<published port>/<region code>/<namespace>/<repo>},
     * the path the data plane stores it under. The registry's port is published on the daemon's own host,
     * so {@code localhost} works for a remote daemon too, and it is the one name Docker reaches over plain
     * HTTP. Anything else comes back unchanged: an image outside OCIR, a namespace no tenancy here owns
     * (an image cached from real OCIR), or Artifacts disabled or in mock mode.
     */
    @Override
    public String pullable(String image) {
        if (image == null || !config.services().artifacts().enabled() || mock()) {
            return image;
        }
        int slash = image.indexOf('/');
        if (slash <= 0) {
            return image;
        }
        Optional<String> region = OcirHosts.regionOf(image.substring(0, slash));
        String path = image.substring(slash + 1);
        int namespaceEnd = path.indexOf('/');
        if (region.isEmpty() || namespaceEnd <= 0
                || tenancyOfNamespace(path.substring(0, namespaceEnd)).isEmpty()) {
            return image;
        }
        String tenancy = tenancyOfNamespace(path.substring(0, namespaceEnd)).get();
        requireVisible(image, tenancy, region.get(), path.substring(namespaceEnd + 1));
        registry.ensureReady();
        String pullable = "localhost:" + registry.hostPort() + "/"
                + Regions.code(region.get()).toLowerCase(Locale.ROOT) + "/" + path;
        LOG.debugv("OCIR image {0} is pulled as {1}", image, pullable);
        return pullable;
    }

    /**
     * Refuses an image whose repository hides the reference (a removed tag, or a deleted image's
     * digest or tags), the same rule the registry endpoint applies, so a workload pulling straight
     * from the sidecar fails as a pull through OCIR would. {@code repositoryAndReference} is the part
     * after the namespace: {@code repo[:tag]} or {@code repo@digest}, with {@code latest} as the
     * default tag. An unknown repository is left to the pull itself.
     */
    private void requireVisible(String image, String tenancy, String region, String repositoryAndReference) {
        String repositoryName;
        String reference;
        int at = repositoryAndReference.indexOf('@');
        int colon = repositoryAndReference.lastIndexOf(':');
        if (at >= 0) {
            repositoryName = repositoryAndReference.substring(0, at);
            reference = repositoryAndReference.substring(at + 1);
        } else if (colon > repositoryAndReference.lastIndexOf('/')) {
            repositoryName = repositoryAndReference.substring(0, colon);
            reference = repositoryAndReference.substring(colon + 1);
        } else {
            repositoryName = repositoryAndReference;
            reference = "latest";
        }
        String partition = TenancyAwareStorageBackend.regionalPartition(tenancy, region);
        Optional<StoredContainerRepository> repository = TenancyAwareStorageBackend
                .entriesByPartition(repositories, partition).getOrDefault(partition, Map.of()).values().stream()
                .filter(r -> repositoryName.equals(r.getDisplayName()))
                .findFirst();
        if (repository.isPresent() && hides(repository.get(), reference, Regions.code(region).toLowerCase(Locale.ROOT)
                + "/" + repository.get().getNamespace() + "/" + repositoryName)) {
            throw new ImageUnavailableException("Image " + image + " cannot be pulled: manifest unknown, "
                    + reference + " was removed from " + repositoryName);
        }
    }

    /**
     * The local OCIR as a registry mirror for one region. The hosts are the names an image reference
     * may give this emulator's OCIR in that region ({@code iad.ocir.localhost.floci.io},
     * {@code us-ashburn-1.ocir.localhost.floci.io}, {@code ocir.us-ashburn-1.oci.localhost.floci.io}),
     * each with and without floci-oci's port, also under the configured hostname. They all mirror to
     * floci-oci's own registry endpoint over plain HTTP, not to the registry sidecar, so a removed
     * tag or a deleted image is refused there as for any other client. The registry is started, not
     * waited for: the runtime retries a pull, and a cluster create should not wait on a registry
     * nobody may use. Empty when Artifacts is disabled or in mock mode.
     */
    @Override
    public Optional<RegistryMirror> registryMirror(String region) {
        if (region == null || !config.services().artifacts().enabled() || mock()) {
            return Optional.empty();
        }
        registry.ensureStarted();
        String code = Regions.code(region).toLowerCase(Locale.ROOT);
        List<String> domains = new ArrayList<>();
        domains.add(OCIR_DOMAIN);
        config.hostname().filter(h -> !h.isBlank() && !h.equalsIgnoreCase(OCIR_DOMAIN)).ifPresent(domains::add);
        List<String> hosts = new ArrayList<>();
        for (String domain : domains) {
            for (String host : List.of(code + ".ocir." + domain, region + ".ocir." + domain,
                    "ocir." + region + ".oci." + domain)) {
                hosts.add(host);
                hosts.add(host + ":" + config.port());
            }
        }
        return Optional.of(new RegistryMirror(hosts, "http://" + dockerHostResolver.resolve() + ":" + config.port()));
    }

    ArtifactsRegistryManager registry() {
        return registry;
    }

    /**
     * A stable image OCID derived from the repository and the manifest digest, so it survives
     * restarts without a stored record and Terraform state keeps pointing at the same image.
     */
    String imageId(StoredContainerRepository r, String digest) {
        byte[] hash = sha256(r.getId() + "@" + digest);
        return "ocid1.containerimage." + ociContext.realm() + "." + ociContext.regionCode().toLowerCase(Locale.ROOT)
                + "." + "0." + HexFormat.of().formatHex(hash, 0, 30);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    private String namespace() {
        return objectStorage.namespaceOf(ociContext.tenancyId());
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private static List<String> versionNames(Map<String, Object> image) {
        return ((List<Map<String, Object>>) image.get("versions")).stream()
                .map(v -> (String) v.get("version")).toList();
    }

    private static Map<String, Object> readme(Map<String, Object> b) {
        if (!(b.get("readme") instanceof Map<?, ?> raw)) {
            return null;
        }
        Object content = raw.get("content");
        Object format = raw.get("format");
        if (!(content instanceof String) || !(format instanceof String f)) {
            throw OciException.invalidParameter("readme needs content and format");
        }
        if (!"TEXT_MARKDOWN".equals(f) && !"TEXT_PLAIN".equals(f)) {
            throw OciException.invalidParameter("readme format must be TEXT_MARKDOWN or TEXT_PLAIN");
        }
        Map<String, Object> readme = new LinkedHashMap<>();
        readme.put("content", content);
        readme.put("format", f);
        return readme;
    }

    private static String requireString(Map<String, Object> b, String key) {
        String value = str(b, key);
        if (value == null) {
            throw OciException.missingParameter(key + " is required");
        }
        return value;
    }

    static String str(Map<String, Object> b, String key) {
        return b != null && b.get(key) instanceof String s && !s.isBlank() ? s : null;
    }

    private static boolean bool(Map<String, Object> b, String key) {
        return b.get(key) instanceof Boolean value && value;
    }

    private static Map<String, String> stringMap(Object value) {
        Map<String, String> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((k, v) -> result.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> definedTags(Object value) {
        return value instanceof Map<?, ?> map
                ? new LinkedHashMap<>((Map<String, Map<String, Object>>) map) : new LinkedHashMap<>();
    }

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return CompartmentUsage.live(repositories, tenancyId, compartmentId,
                StoredContainerRepository::getCompartmentId, StoredContainerRepository::getLifecycleState,
                r -> "container repository " + r.getId()).toList();
    }
}
