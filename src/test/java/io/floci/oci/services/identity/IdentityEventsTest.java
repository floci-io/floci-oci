package io.floci.oci.services.identity;

import io.floci.core.storage.InMemoryStorage;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.identity.model.StoredGroup;
import io.floci.oci.services.identity.model.StoredUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

class IdentityEventsTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..identityevents";

    private final List<OciEvents.Event> events = new ArrayList<>();
    private OciContext context;
    private IdentityService identity;
    private StoredUser user;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        lenient().when(config.defaultTenancyId()).thenReturn(TENANCY);
        lenient().when(config.defaultRealm()).thenReturn("oc1");
        lenient().when(config.defaultRegion()).thenReturn("us-ashburn-1");
        context = OciContext.fromConfig(config);
        identity = new IdentityService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), config,
                new WorkRequestService(new InMemoryStorage<>(), config), context, List.of(), events::add);
        user = identity.createUser("alice", "Alice", null, Map.of("env", "dev"), null);
    }

    @Test
    void usersGroupsAndPoliciesEmitTheirEvents() {
        identity.updateUser(user.getId(), "Alice B", null, null, null, null);
        StoredGroup group = identity.createGroup("ops", "Operators", null, null);
        identity.updateGroup(group.getId(), "Operations", null, null, null);
        String policy = identity.createPolicy(null, "ops", "Operators",
                List.of("Allow group ops to manage all-resources in tenancy"), null, null, null).getId();
        identity.updatePolicy(policy, "Operations", null, null, null, null, null);
        identity.deletePolicy(policy, null);
        identity.deleteGroup(group.getId(), null);
        identity.deleteUser(user.getId(), null, id -> assertFalse(emitted().contains("DeleteUser"),
                "the event follows the removal of the credentials"));

        assertEquals(List.of("CreateUser", "UpdateUser", "CreateGroup", "UpdateGroup", "CreatePolicy", "UpdatePolicy",
                "DeletePolicy", "DeleteGroup", "DeleteUser"), emitted());
        assertEquals(new OciEvents.Event("com.oraclecloud.identityControlPlane.CreateUser", "identityControlPlane",
                TENANCY, "alice", user.getId(), null, Map.of("env", "dev"), null, null), events.getFirst());
    }

    @Test
    void aMembershipNamesItsGroupAndCarriesBothIds() {
        StoredGroup group = identity.createGroup("ops", "Operators", null, null);
        events.clear();
        String membership = identity.addUserToGroup(user.getId(), group.getId()).getId();
        assertThrows(OciException.class, () -> identity.addUserToGroup(user.getId(), group.getId()));
        identity.removeUserFromGroup(membership);

        assertEquals(List.of("AddUserToGroup", "RemoveUserFromGroup"), emitted());
        assertEquals("ops", events.getFirst().resourceName());
        assertEquals(membership, events.getFirst().resourceId());
        assertEquals(Map.of("userId", user.getId(), "groupId", group.getId()), events.getFirst().additionalDetails());
    }

    @Test
    void aCredentialNamesItsUserAndNeverCarriesTheSecret() {
        ApiKeyService apiKeys = new ApiKeyService(new InMemoryStorage<>(), identity, context);
        AuthTokenService authTokens = new AuthTokenService(new InMemoryStorage<>(), identity, context);
        CustomerSecretKeyService secretKeys = new CustomerSecretKeyService(new InMemoryStorage<>(), identity);
        events.clear();
        String fingerprint = apiKeys.upload(user.getId(), ApiKeyServiceTest.pem("a")).getFingerprint();
        apiKeys.delete(user.getId(), fingerprint, null);
        String token = authTokens.create(user.getId(), "ci").token().getId();
        authTokens.update(user.getId(), token, "cd", null);
        authTokens.delete(user.getId(), token, null);
        String key = secretKeys.create(user.getId(), "s3").key().getId();
        secretKeys.update(user.getId(), key, "s3b", null);
        secretKeys.delete(user.getId(), key, null);

        assertEquals(List.of("UploadApiKey", "DeleteApiKey", "CreateAuthToken", "UpdateAuthToken", "DeleteAuthToken",
                "CreateCustomerSecretKey", "UpdateCustomerSecretKey", "DeleteCustomerSecretKey"), emitted());
        for (OciEvents.Event event : events) {
            assertEquals("alice", event.resourceName());
            assertEquals(Map.of("userId", user.getId()), event.additionalDetails());
        }
        assertEquals(token, events.get(2).resourceId());
        assertEquals(key, events.get(5).resourceId());
    }

    private List<String> emitted() {
        return events.stream().map(event -> event.eventType().replace("com.oraclecloud.identityControlPlane.", ""))
                .toList();
    }
}
