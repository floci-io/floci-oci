package io.floci.oci.services.artifacts;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageException;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.artifacts.model.StoredContainerRepository;
import io.floci.oci.services.artifacts.model.StoredDeletedImage;
import io.floci.oci.services.objectstorage.ObjectStorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Image reads and deletes against a small in-process stand-in for the {@code registry:2} sidecar. */
class ArtifactsRegistryReadTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..artifactsread";
    private static final String COMPARTMENT = "ocid1.compartment.oc1..artifactsread";
    private static final String BACKEND = "/v2/iad/testns/app";
    private static final String IMAGE_MANIFEST = "application/vnd.oci.image.manifest.v1+json";
    private static final String IMAGE_INDEX = "application/vnd.oci.image.index.v1+json";

    private record Stored(String mediaType, String body) {
    }

    private final Map<String, String> tags = new LinkedHashMap<>();
    private final Map<String, Stored> manifests = new LinkedHashMap<>();
    private final List<String> puts = new ArrayList<>();
    private final List<String> reads = new ArrayList<>();
    private volatile int deleteStatus = 202;
    private volatile int putStatus = 201;
    private volatile boolean losePutReply;

    private final List<OciEvents.Event> events = new ArrayList<>();
    private final FailingSaves repositories = new FailingSaves();
    private HttpServer server;
    private ArtifactsService service;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v2/", this::handle);
        server.start();

        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.services().artifacts().mock()).thenReturn(false);
        ObjectStorageService objectStorage = mock(ObjectStorageService.class);
        lenient().when(objectStorage.namespaceOf(anyString())).thenReturn("testns");
        ArtifactsRegistryManager registry = mock(ArtifactsRegistryManager.class);
        when(registry.isStarted()).thenReturn(true);
        when(registry.endpoint()).thenReturn("127.0.0.1:" + server.getAddress().getPort());
        when(registry.httpClient()).thenReturn(HttpClient.newHttpClient());
        service = new ArtifactsService(repositories, new InMemoryStorage<>(), config, objectStorage, registry, null,
                events::add);
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if (path.equals(BACKEND + "/tags/list")) {
            String list = String.join(",", tags.keySet().stream().map(t -> "\"" + t + "\"").toList());
            reply(exchange, 200, null, null, "{\"name\":\"iad/testns/app\",\"tags\":[" + list + "]}");
            return;
        }
        String prefix = BACKEND + "/manifests/";
        if (!path.startsWith(prefix)) {
            reply(exchange, 404, null, null, "{}");
            return;
        }
        String reference = path.substring(prefix.length());
        if ("PUT".equals(method)) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String type = exchange.getRequestHeaders().getFirst("Content-Type");
            if (putStatus / 100 != 2) {
                reply(exchange, putStatus, null, null, "{}");
                return;
            }
            String pushed = manifests.entrySet().stream()
                    .filter(e -> e.getValue().body().equals(body) && e.getValue().mediaType().equals(type))
                    .map(Map.Entry::getKey).findFirst().orElseThrow();
            puts.add(reference);
            tags.put(reference, pushed);
            if (losePutReply) {
                exchange.close();
                return;
            }
            reply(exchange, 201, null, pushed, "");
            return;
        }
        String digest = tags.getOrDefault(reference, reference);
        if ("GET".equals(method) || "HEAD".equals(method)) {
            reads.add(digest);
        }
        if ("DELETE".equals(method)) {
            if (deleteStatus / 100 == 2) {
                manifests.remove(digest);
                tags.values().removeIf(digest::equals);
            }
            reply(exchange, deleteStatus, null, null, "");
            return;
        }
        Stored stored = manifests.get(digest);
        if (stored == null) {
            reply(exchange, 404, null, null, "{}");
            return;
        }
        reply(exchange, 200, stored.mediaType(), digest, stored.body());
    }

    private static void reply(HttpExchange exchange, int status, String type, String digest, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (type != null) {
            exchange.getResponseHeaders().add("Content-Type", type);
        }
        if (digest != null) {
            exchange.getResponseHeaders().add("Docker-Content-Digest", digest);
        }
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private static String imageManifest(long... layerSizes) {
        List<String> layers = new ArrayList<>();
        for (int i = 0; i < layerSizes.length; i++) {
            layers.add("{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar+gzip\",\"size\":" + layerSizes[i]
                    + ",\"digest\":\"sha256:layer" + layerSizes[i] + "x" + i + "\"}");
        }
        return "{\"schemaVersion\":2,\"mediaType\":\"" + IMAGE_MANIFEST + "\",\"layers\":["
                + String.join(",", layers) + "]}";
    }

    private StoredContainerRepository repository() {
        return service.createRepository(Map.of("compartmentId", COMPARTMENT, "displayName", "app"));
    }

    private void push(StoredContainerRepository r, String tag, String digest, Stored manifest) {
        manifests.put(digest, manifest);
        if (tag != null) {
            tags.put(tag, digest);
        }
        service.recordPush(r.getId(), digest, tag == null ? digest : tag);
    }

    @Test
    void repositoriesAndImagesEmitTheirEvents() {
        service.updateConfiguration(Map.of("isRepositoryCreatedOnFirstPush", true));
        StoredContainerRepository r = repository();
        service.updateRepository(r.getId(), Map.of("isPublic", true), null);
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(10)));
        push(r, null, "sha256:two", new Stored(IMAGE_MANIFEST, imageManifest(20)));
        service.recordManifestRead(service.getRepository(r.getId()), "sha256:one", "v1");
        String image = (String) image(r, "sha256:one").get("id");
        service.removeVersion(image, "v1", null);
        service.deleteImage(image, null);
        service.deleteImage(image, null);
        service.restoreImage(image, "v2", null);
        service.changeCompartment(r.getId(), "other", null);
        service.deleteRepository(r.getId(), null);

        assertEquals(List.of("updatecontainerconfiguration ", "createcontainerrepository app",
                "updatecontainerrepository app", "uploaddockerimage app:v1",
                "uploaddockerimage app:unknown@sha256:two", "readdockerrepositorymanifest app:v1",
                "removecontainerversion app:v1", "deletecontainerimage app:v1@sha256:one",
                "restorecontainerimage app:v2", "changecontainerrepositorycompartment app",
                "deletecontainerrepository app"),
                events.stream().map(event -> event.eventType().replace("com.oraclecloud.artifacts.", "") + " "
                        + event.resourceName()).toList());
        assertEquals(new OciEvents.Event("com.oraclecloud.artifacts.updatecontainerconfiguration", "OCIRegistry",
                TENANCY, "", "", null, null, null, Map.of("isRepositoryCreatedOnFirstPush", "true")), events.get(0));
        assertEquals(new OciEvents.Event("com.oraclecloud.artifacts.uploaddockerimage", "OCIRegistry", COMPARTMENT,
                "app:v1", image, null, null, null, Map.of("path", "testns/app", "digest", "sha256:one")),
                events.get(3));
        assertEquals("other", events.get(9).compartmentId());
    }

    @Test
    void retaggedImageStaysListedUntagged() {
        StoredContainerRepository r = repository();
        push(r, "latest", "sha256:old", new Stored(IMAGE_MANIFEST, imageManifest(10)));
        push(r, "latest", "sha256:new", new Stored(IMAGE_MANIFEST, imageManifest(20)));

        List<Map<String, Object>> images = service.images(service.getRepository(r.getId()));
        assertEquals(List.of("sha256:new", "sha256:old"), images.stream().map(i -> i.get("digest")).toList());
        assertEquals("app:latest", images.get(0).get("displayName"));
        assertEquals("app:unknown@sha256:old", images.get(1).get("displayName"));
        assertEquals("sha256:old", service.getImage((String) images.get(1).get("id")).get("digest"));
    }

    @Test
    void imageIndexCountsItsPlatformLayersAndHidesItsPlatformManifests() {
        StoredContainerRepository r = repository();
        push(r, null, "sha256:amd64", new Stored(IMAGE_MANIFEST, imageManifest(100, 5)));
        push(r, null, "sha256:arm64", new Stored(IMAGE_MANIFEST, imageManifest(90)));
        String index = "{\"schemaVersion\":2,\"mediaType\":\"" + IMAGE_INDEX + "\",\"manifests\":["
                + "{\"mediaType\":\"" + IMAGE_MANIFEST + "\",\"digest\":\"sha256:amd64\",\"size\":1},"
                + "{\"mediaType\":\"" + IMAGE_MANIFEST + "\",\"digest\":\"sha256:arm64\",\"size\":1}]}";
        push(r, "v1", "sha256:index", new Stored(IMAGE_INDEX, index));

        List<Map<String, Object>> images = service.images(service.getRepository(r.getId()));
        assertEquals(1, images.size());
        assertEquals("sha256:index", images.get(0).get("digest"));
        assertEquals(3, ((List<?>) images.get(0).get("layers")).size());
        assertEquals(195L, ((Number) images.get(0).get("layersSizeInBytes")).longValue());
        assertEquals(195L, service.stats(service.getRepository(r.getId())).layersSizeInBytes());
        assertFalse(images.get(0).containsKey("childDigests"));

        service.deleteImage((String) images.get(0).get("id"), null);
        assertEquals(3, manifests.size());
        assertEquals("DELETED", service.images(service.getRepository(r.getId())).get(0).get("lifecycleState"));

        service.deleteRepository(r.getId(), null);
        assertTrue(manifests.isEmpty());
    }

    private static String index(String... platformDigests) {
        List<String> entries = new ArrayList<>();
        for (String digest : platformDigests) {
            entries.add("{\"mediaType\":\"" + IMAGE_MANIFEST + "\",\"digest\":\"" + digest + "\",\"size\":1}");
        }
        return "{\"schemaVersion\":2,\"mediaType\":\"" + IMAGE_INDEX + "\",\"manifests\":["
                + String.join(",", entries) + "]}";
    }

    @Test
    void deletingTheRepositoryRemovesTheManifestsOfDeletedAndSharedImages() {
        StoredContainerRepository r = repository();
        push(r, null, "sha256:amd64", new Stored(IMAGE_MANIFEST, imageManifest(100)));
        push(r, null, "sha256:arm64-old", new Stored(IMAGE_MANIFEST, imageManifest(90)));
        push(r, null, "sha256:arm64-new", new Stored(IMAGE_MANIFEST, imageManifest(91)));
        push(r, "v1", "sha256:index1", new Stored(IMAGE_INDEX, index("sha256:amd64", "sha256:arm64-old")));
        push(r, "v2", "sha256:index2", new Stored(IMAGE_INDEX, index("sha256:amd64", "sha256:arm64-new")));
        service.deleteImage(image(r, "sha256:index1").get("id").toString(), null);

        service.deleteRepository(r.getId(), null);
        assertTrue(manifests.isEmpty());
        assertTrue(service.findByName("app").isEmpty());
    }

    private Map<String, Object> image(StoredContainerRepository r, String digest) {
        return service.images(service.getRepository(r.getId())).stream()
                .filter(i -> digest.equals(i.get("digest"))).findFirst().orElseThrow();
    }

    private List<Map<String, Object>> list(String lifecycleState) {
        return service.listImages(COMPARTMENT, false, null, null, null, null, null, null, null, lifecycleState);
    }

    @SuppressWarnings("unchecked")
    private static List<String> versions(Map<String, Object> image) {
        return ((List<Map<String, Object>>) image.get("versions")).stream()
                .map(v -> (String) v.get("version")).toList();
    }

    @Test
    void removeOneOfTwoVersionsKeepsTheOther() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        push(r, "v2", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        Map<String, Object> before = image(r, "sha256:one");
        assertEquals(List.of("v1", "v2"), versions(before));

        Map<String, Object> after = service.removeVersion((String) before.get("id"), "v2", null);
        assertEquals(List.of("v1"), versions(after));
        assertEquals("app:v1", after.get("displayName"));
        assertEquals("AVAILABLE", after.get("lifecycleState"));
        assertNotEquals(service.imageEtag(before), service.imageEtag(after));
        assertEquals(service.imageEtag(after),
                service.imageEtag(service.getImage((String) before.get("id"))));
        assertTrue(tags.containsKey("v2"));
        assertTrue(ArtifactsService.isHidden(service.getRepository(r.getId()), "v2"));
        assertFalse(ArtifactsService.isHidden(service.getRepository(r.getId()), "v1"));
    }

    @Test
    void removingTheLastVersionNamesTheImageAfterIt() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");

        Map<String, Object> after = service.removeVersion(id, "v1", null);
        assertEquals(List.of(), versions(after));
        assertEquals("app:v1@sha256:one", after.get("displayName"));
        assertEquals("AVAILABLE", after.get("lifecycleState"));
        assertEquals(1, list(null).size());
        assertEquals(1, service.listImages(COMPARTMENT, false, null, null, null, null, null, null, false, null).size());
    }

    @Test
    void removingAVersionTheImageDoesNotHaveIsNotFound() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");

        OciException e = assertThrows(OciException.class, () -> service.removeVersion(id, "nope", null));
        assertEquals("NotAuthorizedOrNotFound", e.getCode());
        assertEquals(404, e.getHttpStatus());
    }

    @Test
    void ifMatchMismatchIsNoEtagMatch() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        Map<String, Object> image = image(r, "sha256:one");
        String id = (String) image.get("id");

        assertEquals(412, assertThrows(OciException.class, () -> service.removeVersion(id, "v1", "stale"))
                .getHttpStatus());
        assertEquals("NoEtagMatch", assertThrows(OciException.class, () -> service.deleteImage(id, "stale"))
                .getCode());
        service.deleteImage(id, service.imageEtag(image));
        assertEquals(412, assertThrows(OciException.class, () -> service.restoreImage(id, null,
                service.imageEtag(image))).getHttpStatus());
    }

    @Test
    void deleteIsSoftAndOnlyListedByState() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(7)));
        push(r, "v2", "sha256:two", new Stored(IMAGE_MANIFEST, imageManifest(9)));
        String id = (String) image(r, "sha256:one").get("id");

        service.deleteImage(id, null);
        Map<String, Object> deleted = service.getImage(id);
        assertEquals("DELETED", deleted.get("lifecycleState"));
        assertEquals(List.of(), versions(deleted));
        assertEquals("app:v1@sha256:one", deleted.get("displayName"));
        assertEquals(List.of("sha256:two"), list(null).stream().map(i -> i.get("digest")).toList());
        assertEquals(List.of("sha256:one"), list("DELETED").stream().map(i -> i.get("digest")).toList());
        assertEquals(List.of("sha256:two"), list("AVAILABLE").stream().map(i -> i.get("digest")).toList());
        assertTrue(manifests.containsKey("sha256:one"));
        assertTrue(ArtifactsService.isHidden(service.getRepository(r.getId()), "sha256:one"));
        assertEquals(1, service.stats(service.getRepository(r.getId())).imageCount());
        assertEquals(9L, service.stats(service.getRepository(r.getId())).layersSizeInBytes());
    }

    @Test
    void restoreBringsBackTheTagsTheDeleteHid() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        push(r, "v2", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.removeVersion(id, "v2", null);
        service.deleteImage(id, null);

        Map<String, Object> restored = service.restoreImage(id, null, null);
        assertEquals("AVAILABLE", restored.get("lifecycleState"));
        assertEquals(List.of("v1"), versions(restored));
        assertEquals(1, list(null).size());
        assertTrue(puts.isEmpty());
        assertFalse(ArtifactsService.isHidden(service.getRepository(r.getId()), "sha256:one"));
    }

    @Test
    void restoreWithAVersionTagsTheManifestAgain() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.deleteImage(id, null);

        Map<String, Object> restored = service.restoreImage(id, "v3", null);
        assertEquals(List.of("v3"), puts);
        assertEquals("AVAILABLE", restored.get("lifecycleState"));
        assertEquals(List.of("v1", "v3"), versions(restored));
    }

    @Test
    void restoreWithAVersionInAnImmutableRepositoryIsConflict() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.deleteImage(id, null);
        service.updateRepository(r.getId(), Map.of("isImmutable", true), null);

        assertEquals("Conflict", assertThrows(OciException.class,
                () -> service.restoreImage(id, "v3", null)).getCode());
        assertTrue(puts.isEmpty());
        assertEquals(List.of("v1"), versions(service.restoreImage(id, null, null)));
    }

    @Test
    void restoreWithAnInvalidVersionIsInvalidParameter() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.deleteImage(id, null);

        assertEquals("InvalidParameter", assertThrows(OciException.class,
                () -> service.restoreImage(id, "-bad", null)).getCode());
        assertTrue(puts.isEmpty());
    }

    /** An in-memory store whose saves fail once {@code allowedSaves} more have succeeded. */
    private static final class FailingSaves extends InMemoryStorage<String, StoredContainerRepository> {

        private int allowedSaves = Integer.MAX_VALUE;

        @Override
        public synchronized void put(String key, StoredContainerRepository value) {
            if (allowedSaves == 0) {
                throw new StorageException("Simulated failed save of " + key);
            }
            allowedSaves--;
            super.put(key, value);
        }
    }

    @Test
    void deleteThatCannotBeSaved_keepsTheImageVisible() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");

        repositories.allowedSaves = 0;
        assertThrows(StorageException.class, () -> service.deleteImage(id, null));

        StoredContainerRepository stored = service.getRepository(r.getId());
        assertEquals("AVAILABLE", service.getImage(id).get("lifecycleState"));
        assertEquals(List.of("v1"), versions(service.getImage(id)));
        assertEquals(Map.of(), stored.getHiddenTags());
        assertEquals(Map.of(), stored.getDeletedImages());
    }

    @Test
    void removeVersionThatCannotBeSaved_keepsTheTag() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");

        repositories.allowedSaves = 0;
        assertThrows(StorageException.class, () -> service.removeVersion(id, "v1", null));

        assertEquals(List.of("v1"), versions(service.getImage(id)));
        assertEquals(Map.of(), service.getRepository(r.getId()).getLastVersions());
    }

    @Test
    void restoreThatCannotBeSaved_leavesTheImageDeletedAndCanBeRetried() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.deleteImage(id, null);

        repositories.allowedSaves = 0;
        assertThrows(StorageException.class, () -> service.restoreImage(id, "v3", null));
        assertTrue(puts.isEmpty(), "nothing is tagged when the store takes no save");

        repositories.allowedSaves = 1;
        assertThrows(StorageException.class, () -> service.restoreImage(id, "v3", null));
        assertEquals(List.of("v3"), puts);
        assertEquals("DELETED", service.getImage(id).get("lifecycleState"));
        assertEquals(List.of(), versions(service.getImage(id)));
        assertTrue(service.hides(service.getRepository(r.getId()), "v3"));
        assertTrue(service.hiddenTagNames(service.getRepository(r.getId())).contains("v3"));

        repositories.allowedSaves = Integer.MAX_VALUE;
        assertEquals(List.of("v1", "v3"), versions(service.restoreImage(id, "v3", null)));
        assertEquals(Map.of(), service.getRepository(r.getId()).getRestoringTags());
        assertFalse(service.hides(service.getRepository(r.getId()), "v3"));
    }

    @Test
    void restoreWhoseTagReplyIsLost_keepsTheDeletedImageHidden() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.deleteImage(id, null);

        losePutReply = true;
        assertThrows(OciException.class, () -> service.restoreImage(id, "v3", null));

        assertEquals("sha256:one", tags.get("v3"), "the registry took the tag");
        assertEquals("DELETED", service.getImage(id).get("lifecycleState"));
        assertTrue(list(null).isEmpty());
        assertTrue(service.hides(service.getRepository(r.getId()), "v3"));

        push(r, "v3", "sha256:two", new Stored(IMAGE_MANIFEST, imageManifest(2)));
        assertFalse(service.hides(service.getRepository(r.getId()), "v3"));
        assertEquals(List.of("v3"), versions(image(r, "sha256:two")));
    }

    @Test
    void failedRestoresOfTwoImagesUnderOneVersion_keepBothHidden() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        push(r, "v2", "sha256:two", new Stored(IMAGE_MANIFEST, imageManifest(2)));
        String one = (String) image(r, "sha256:one").get("id");
        String two = (String) image(r, "sha256:two").get("id");
        service.deleteImage(one, null);
        service.deleteImage(two, null);

        repositories.allowedSaves = 1;
        assertThrows(StorageException.class, () -> service.restoreImage(one, "v3", null));
        repositories.allowedSaves = Integer.MAX_VALUE;
        putStatus = 500;
        assertThrows(OciException.class, () -> service.restoreImage(two, "v3", null));

        assertEquals("sha256:one", tags.get("v3"));
        assertTrue(service.hides(service.getRepository(r.getId()), "v3"));
        assertTrue(list(null).isEmpty());

        putStatus = 201;
        assertEquals(List.of("v2", "v3"), versions(service.restoreImage(two, "v3", null)));
        assertFalse(service.hides(service.getRepository(r.getId()), "v3"));
        assertEquals("DELETED", service.getImage(one).get("lifecycleState"));
    }

    @Test
    void restoreWhoseTagFails_keepsTheVersionOnItsImage() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        push(r, "v3", "sha256:two", new Stored(IMAGE_MANIFEST, imageManifest(2)));
        String id = (String) image(r, "sha256:one").get("id");
        service.deleteImage(id, null);

        putStatus = 500;
        repositories.allowedSaves = 1;
        assertThrows(OciException.class, () -> service.restoreImage(id, "v3", null));

        assertFalse(service.hides(service.getRepository(r.getId()), "v3"));
        assertEquals(Set.of("v1"), service.hiddenTagNames(service.getRepository(r.getId())));

        assertEquals(List.of("v3"), versions(image(r, "sha256:two")));
        assertEquals("DELETED", service.getImage(id).get("lifecycleState"));
    }

    @Test
    void pushAndUpdateThatCannotBeSaved_keepTheStoredRepository() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String etag = service.getRepository(r.getId()).getEtag();

        repositories.allowedSaves = 0;
        assertThrows(StorageException.class, () -> service.recordPush(r.getId(), "sha256:two", "v2"));
        assertThrows(StorageException.class,
                () -> service.updateRepository(r.getId(), Map.of("isPublic", true), null));
        assertThrows(StorageException.class,
                () -> service.changeCompartment(r.getId(), "ocid1.compartment.oc1..other", null));

        StoredContainerRepository stored = service.getRepository(r.getId());
        assertEquals(List.of("sha256:one"), stored.getPushedDigests());
        assertFalse(stored.isPublicRepository());
        assertEquals(COMPARTMENT, stored.getCompartmentId());
        assertEquals(etag, stored.getEtag());
    }

    @Test
    void anEtagFromAnEarlierDeletionDoesNotMatchALaterOne() throws InterruptedException {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.deleteImage(id, null);
        String firstDeletion = service.imageEtag(service.getImage(id));
        service.restoreImage(id, null, null);
        service.removeVersion(id, "v1", null);
        Thread.sleep(2);
        service.deleteImage(id, null);

        assertNotEquals(firstDeletion, service.imageEtag(service.getImage(id)));
        assertEquals("NoEtagMatch", assertThrows(OciException.class,
                () -> service.restoreImage(id, null, firstDeletion)).getCode());
        assertEquals("AVAILABLE", service.restoreImage(id, null, service.imageEtag(service.getImage(id)))
                .get("lifecycleState"));
    }

    @Test
    void anUntaggedImageKeepsItsLastVersionWhenTheTagMovesToAnotherImage() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.removeVersion(id, "v1", null);
        push(r, "v1", "sha256:two", new Stored(IMAGE_MANIFEST, imageManifest(2)));

        assertEquals("app:v1@sha256:one", service.getImage(id).get("displayName"));
        assertEquals("app:v1", image(r, "sha256:two").get("displayName"));
    }

    @Test
    void listingsLeftWithoutDeletedImagesDoNotReadTheirManifests() {
        StoredContainerRepository r = repository();
        push(r, null, "sha256:amd64", new Stored(IMAGE_MANIFEST, imageManifest(100)));
        push(r, "v1", "sha256:index", new Stored(IMAGE_INDEX, index("sha256:amd64")));
        push(r, "v2", "sha256:two", new Stored(IMAGE_MANIFEST, imageManifest(9)));
        service.deleteImage(image(r, "sha256:index").get("id").toString(), null);
        reads.clear();

        assertEquals(List.of("sha256:two"), list(null).stream().map(i -> i.get("digest")).toList());
        assertEquals(1, service.stats(service.getRepository(r.getId())).imageCount());
        assertFalse(reads.contains("sha256:index"), reads.toString());
        assertFalse(reads.contains("sha256:amd64"), reads.toString());
        assertEquals(List.of("sha256:index"), list("DELETED").stream().map(i -> i.get("digest")).toList());
    }

    @Test
    void aDeletedImageIsGoneOnceTheRestoreWindowHasPassed() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.deleteImage(id, null);
        StoredContainerRepository stored = service.getRepository(r.getId());
        StoredDeletedImage tombstone = stored.getDeletedImages().get("sha256:one");
        Map<String, StoredDeletedImage> deleted = new LinkedHashMap<>();
        deleted.put("sha256:one", new StoredDeletedImage(
                Instant.now().minus(ArtifactsService.RESTORE_WINDOW).minusSeconds(1).toString(),
                tombstone.getVersions(), tombstone.getLastVersion(), tombstone.getChildDigests()));
        stored.setDeletedImages(deleted);
        repositories.put(stored.getId(), stored);

        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class, () -> service.getImage(id)).getCode());
        assertEquals("NotAuthorizedOrNotFound", assertThrows(OciException.class,
                () -> service.restoreImage(id, null, null)).getCode());
        assertTrue(list("DELETED").isEmpty());
        assertTrue(ArtifactsService.isHidden(service.getRepository(r.getId()), "sha256:one"));

        service.deleteRepository(r.getId(), null);
        assertTrue(manifests.isEmpty());
    }

    @Test
    void restoringAnAvailableImageIsIncorrectState() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");

        OciException e = assertThrows(OciException.class, () -> service.restoreImage(id, null, null));
        assertEquals("IncorrectState", e.getCode());
        assertEquals(409, e.getHttpStatus());
    }

    @Test
    void pushingAgainClearsTheHiddenTagAndTheTombstone() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        push(r, "v2", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.removeVersion(id, "v2", null);

        service.recordPush(r.getId(), "sha256:one", "v2");
        assertEquals(List.of("v1", "v2"), versions(service.getImage(id)));

        service.deleteImage(id, null);
        service.recordPush(r.getId(), "sha256:one", "v1");
        Map<String, Object> image = service.getImage(id);
        assertEquals("AVAILABLE", image.get("lifecycleState"));
        assertEquals(List.of("v1", "v2"), versions(image));
        assertTrue(service.getRepository(r.getId()).getHiddenTags().isEmpty());
    }

    @Test
    void pushingADeletedImageAgainLeavesTagsRemovedBeforeTheDeleteHidden() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        push(r, "v2", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        push(r, "v3", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        service.removeVersion(id, "v3", null);
        service.deleteImage(id, null);

        service.recordPush(r.getId(), "sha256:one", "v1");
        assertEquals(List.of("v1", "v2"), versions(service.getImage(id)));
        assertTrue(ArtifactsService.isHidden(service.getRepository(r.getId()), "v3"));
    }

    @Test
    void removeVersionAndRestoreAnswerWithoutReadingTheRegistryAgain() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        push(r, "v2", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        reads.clear();
        service.getImage(id);
        int lookup = reads.size();

        reads.clear();
        Map<String, Object> removed = service.removeVersion(id, "v2", null);
        assertEquals(lookup, reads.size());
        assertEquals(withoutLayers(service.getImage(id)), withoutLayers(removed));

        service.deleteImage(id, null);
        reads.clear();
        service.getImage(id);
        lookup = reads.size();
        reads.clear();
        Map<String, Object> restored = service.restoreImage(id, "v9", null);
        assertEquals(lookup + 1, reads.size(), "one read of the manifest to tag it as v9");
        assertEquals(List.of("v1", "v9"), versions(restored));
        assertEquals(withoutLayers(service.getImage(id)), withoutLayers(restored));
        assertEquals(service.imageEtag(service.getImage(id)), service.imageEtag(restored));
    }

    /** Layer times are the time of the read, so two reads of one image differ only there. */
    private static Map<String, Object> withoutLayers(Map<String, Object> image) {
        Map<String, Object> copy = new LinkedHashMap<>(image);
        copy.remove("layers");
        return copy;
    }

    @Test
    void removingTheLastVersionAnswersAsAReadWould() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");

        Map<String, Object> removed = service.removeVersion(id, "v1", null);
        assertEquals(withoutLayers(service.getImage(id)), withoutLayers(removed));
        assertNull(removed.get("version"));
    }

    @Test
    void anIndexReferringToADeletedImageIsRefusedAndTheImageStaysRestorable() {
        StoredContainerRepository r = repository();
        push(r, "amd64", "sha256:amd64", new Stored(IMAGE_MANIFEST, imageManifest(100)));
        String id = (String) image(r, "sha256:amd64").get("id");
        service.deleteImage(id, null);
        String index = "{\"schemaVersion\":2,\"mediaType\":\"" + IMAGE_INDEX + "\",\"manifests\":["
                + "{\"mediaType\":\"" + IMAGE_MANIFEST + "\",\"digest\":\"sha256:amd64\",\"size\":1}]}";

        assertEquals(Optional.of("sha256:amd64"), ArtifactsService.deletedReference(
                service.getRepository(r.getId()), JsonMapper.builder().build()
                        .readTree(index)));

        push(r, "v1", "sha256:index", new Stored(IMAGE_INDEX, index));
        assertEquals("DELETED", service.getImage(id).get("lifecycleState"));
        assertEquals("AVAILABLE", service.restoreImage(id, null, null).get("lifecycleState"));
    }

    @Test
    void aDeletedIndexKeepsItsPlatformManifestsFromRegistryDeletes() {
        StoredContainerRepository r = repository();
        push(r, null, "sha256:amd64", new Stored(IMAGE_MANIFEST, imageManifest(100)));
        String index = "{\"schemaVersion\":2,\"mediaType\":\"" + IMAGE_INDEX + "\",\"manifests\":["
                + "{\"mediaType\":\"" + IMAGE_MANIFEST + "\",\"digest\":\"sha256:amd64\",\"size\":1}]}";
        push(r, "v1", "sha256:index", new Stored(IMAGE_INDEX, index));
        StoredContainerRepository before = service.getRepository(r.getId());
        assertFalse(ArtifactsService.isRetainedForRestore(before, "sha256:amd64"));

        service.deleteImage((String) image(r, "sha256:index").get("id"), null);
        StoredContainerRepository after = service.getRepository(r.getId());
        assertTrue(ArtifactsService.isRetainedForRestore(after, "sha256:index"));
        assertTrue(ArtifactsService.isRetainedForRestore(after, "sha256:amd64"));
        assertTrue(ArtifactsService.isRetainedForRestore(after, "v1"));
    }

    @Test
    void imageActionsWaitForAManifestWriteInProgress() throws Exception {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        String id = (String) image(r, "sha256:one").get("id");
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Object> write = pool.submit(() -> service.manifestWrite(r.getId(), current -> {
                writing.countDown();
                release.await();
                return null;
            }));
            writing.await();
            Future<?> delete = pool.submit(() -> service.deleteImage(id, null));
            assertThrows(TimeoutException.class,
                    () -> delete.get(200, TimeUnit.MILLISECONDS));
            release.countDown();
            write.get(5, TimeUnit.SECONDS);
            delete.get(5, TimeUnit.SECONDS);
            assertEquals("DELETED", service.getImage(id).get("lifecycleState"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aPushReplacesTheDigestListInsteadOfChangingTheOneReadersHold() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        List<String> held = service.getRepository(r.getId()).getPushedDigests();

        push(r, "v2", "sha256:two", new Stored(IMAGE_MANIFEST, imageManifest(2)));
        assertEquals(List.of("sha256:one"), held);
        assertEquals(List.of("sha256:one", "sha256:two"), service.getRepository(r.getId()).getPushedDigests());
    }

    @Test
    void failedRegistryDeleteIsAnErrorAndKeepsTheRepository() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        deleteStatus = 500;

        OciException e = assertThrows(OciException.class, () -> service.deleteRepository(r.getId(), null));
        assertEquals("ExternalServerInvalidResponse", e.getCode());
        assertEquals(503, e.getHttpStatus());
        assertEquals("app", service.getRepository(r.getId()).getDisplayName());

        deleteStatus = 202;
        service.deleteRepository(r.getId(), null);
        assertTrue(service.findByName("app").isEmpty());
    }

    @Test
    void unreachableRegistryIsAnError() {
        StoredContainerRepository r = repository();
        push(r, "v1", "sha256:one", new Stored(IMAGE_MANIFEST, imageManifest(1)));
        server.stop(0);

        OciException e = assertThrows(OciException.class, () -> service.images(service.getRepository(r.getId())));
        assertEquals("ExternalServerUnreachable", e.getCode());
    }

    @Test
    void pushIntoARepositoryDeletedMeanwhileDoesNotBringItBack() {
        StoredContainerRepository r = repository();
        service.deleteRepository(r.getId(), null);

        service.recordPush(r.getId(), "sha256:late", "v1");
        assertTrue(service.findByName("app").isEmpty());
    }
}
