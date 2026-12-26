package io.floci.oci.services.identity;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.auth.AccessKeyResolver.ResolvedAccessKey;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.model.StoredCustomerSecretKey;
import io.floci.oci.services.identity.model.StoredUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class CustomerSecretKeyServiceTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..test";

    private IdentityService identity;
    private CustomerSecretKeyService keys;
    private StoredUser user;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        identity = new IdentityService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), config, new WorkRequestService(new InMemoryStorage<>(), config));
        keys = new CustomerSecretKeyService(new TenancyAwareStorageBackend<>(new InMemoryStorage<>(), () -> TENANCY),
                identity);
        user = identity.createUser("alice", "Alice", null, null, null);
    }

    @Test
    void createStoresTheSecretItReturns() {
        CustomerSecretKeyService.CreatedKey created = keys.create(user.getId(), "s3");

        assertEquals(40, created.key().getId().length());
        assertEquals(33, Base64.getDecoder().decode(created.secret()).length);
        assertEquals(created.secret(), created.key().getSecret());
    }

    @Test
    void resolveKeepsTheWholeNameOfATenancyWithAColon() {
        keys = new CustomerSecretKeyService(new TenancyAwareStorageBackend<>(new InMemoryStorage<>(), () -> "team:a"),
                identity);
        CustomerSecretKeyService.CreatedKey created = keys.create(user.getId(), "s3");

        assertEquals("team:a", keys.resolve(created.key().getId()).orElseThrow().caller().tenancyId());
    }

    @Test
    void resolveReturnsTheOwnerAndTheSecret() {
        CustomerSecretKeyService.CreatedKey created = keys.create(user.getId(), "s3");

        ResolvedAccessKey resolved = keys.resolve(created.key().getId()).orElseThrow();

        assertEquals(TENANCY, resolved.caller().tenancyId());
        assertEquals(user.getId(), resolved.caller().userId());
        assertFalse(resolved.caller().verified());
        assertEquals(created.secret(), resolved.secret());
        assertTrue(resolved.hasSecret());
        assertFalse(resolved.toString().contains(created.secret()));
        assertEquals(Optional.empty(), keys.resolve("nobody"));
    }

    @Test
    void aKeyStoredWithoutItsSecretIsLegacy() {
        CustomerSecretKeyService.CreatedKey created = keys.create(user.getId(), "s3");
        keys.create(user.getId(), "current");
        assertEquals(0, keys.legacyKeyCount());

        StoredCustomerSecretKey legacy = created.key();
        legacy.setSecret(null);
        keys.store(legacy);

        assertEquals(1, keys.legacyKeyCount());
        assertFalse(keys.resolve(legacy.getId()).orElseThrow().hasSecret());
    }

    @Test
    void theSecretSurvivesAnUpdate() {
        CustomerSecretKeyService.CreatedKey created = keys.create(user.getId(), "s3");

        keys.update(user.getId(), created.key().getId(), "renamed", null);

        assertEquals(created.secret(), keys.resolve(created.key().getId()).orElseThrow().secret());
    }
}
