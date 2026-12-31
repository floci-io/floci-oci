package io.floci.oci.services.identity;

import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.config.EmulatorConfig.SignatureVerificationMode;
import io.floci.oci.core.auth.AccessKeyResolver;
import io.floci.oci.core.auth.AuthContext;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.services.identity.model.StoredCustomerSecretKey;
import io.floci.oci.services.identity.model.StoredUser;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Identity Customer Secret Keys ({@code /20160918/users/{userId}/customerSecretKeys}), the
 * credentials of the Amazon S3 Compatibility API. Kept beside, not inside, {@link IdentityService}
 * and in the same tenancy-wide store family, since users are global resources. The secret is stored
 * whatever {@code floci-oci.auth.signature-verification} says, so turning verification on later does
 * not strand the keys created before.
 */
@ApplicationScoped
public class CustomerSecretKeyService implements AccessKeyResolver {

    private static final Logger LOG = Logger.getLogger(CustomerSecretKeyService.class);

    private final StorageBackend<String, StoredCustomerSecretKey> keys;
    private final IdentityService identity;
    private final SignatureVerificationMode verification;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public CustomerSecretKeyService(StorageFactory storageFactory, IdentityService identity, EmulatorConfig config) {
        this.identity = identity;
        this.verification = config.auth().signatureVerification();
        this.keys = storageFactory.createGlobal("identity", "identity-customer-secret-keys.json",
                new TypeReference<Map<String, StoredCustomerSecretKey>>() {});
    }

    CustomerSecretKeyService(StorageBackend<String, StoredCustomerSecretKey> keys, IdentityService identity) {
        this.keys = keys;
        this.identity = identity;
        this.verification = SignatureVerificationMode.OFF;
    }

    /** Names the keys SigV4 verification cannot check, so a strict emulator's 403s are not a surprise. */
    void onStart(@Observes StartupEvent ev) {
        if (verification == SignatureVerificationMode.OFF) {
            return;
        }
        long legacy = legacyKeyCount();
        if (legacy > 0) {
            LOG.warnv("{0} Customer Secret Key(s) were stored without their secret and cannot sign S3 "
                    + "Compatibility API requests under signature verification; create new keys", legacy);
        }
    }

    /** Active keys stored before secrets were kept: strict mode refuses them, known-keys lets them through. */
    long legacyKeyCount() {
        return TenancyAwareStorageBackend.entriesByPartition(keys).values().stream()
                .flatMap(partition -> partition.values().stream())
                .filter(key -> "ACTIVE".equals(key.getLifecycleState()))
                .filter(key -> key.getSecret() == null || key.getSecret().isEmpty())
                .count();
    }

    public record CreatedKey(StoredCustomerSecretKey key, String secret) {
    }

    public synchronized CreatedKey create(String userId, String displayName) {
        StoredUser user = identity.getUser(userId);
        if (displayName == null || displayName.isBlank()) {
            throw OciException.missingParameter("displayName is required");
        }
        byte[] accessKey = new byte[20];
        byte[] secret = new byte[33];
        random.nextBytes(accessKey);
        random.nextBytes(secret);
        StoredCustomerSecretKey key = new StoredCustomerSecretKey();
        key.setId(HexFormat.of().formatHex(accessKey));
        key.setUserId(userId);
        key.setDisplayName(displayName);
        key.setTimeCreated(Instant.now().toString());
        key.setLifecycleState("ACTIVE");
        key.setEtag(Etags.newEtag());
        String encodedSecret = Base64.getEncoder().encodeToString(secret);
        key.setSecret(encodedSecret);
        keys.put(key.getId(), key);
        identity.events().credential("CreateCustomerSecretKey", user, key.getId());
        return new CreatedKey(key, encodedSecret);
    }

    public List<StoredCustomerSecretKey> list(String userId) {
        identity.getUser(userId);
        return keys.scan(k -> true).stream()
                .filter(k -> userId.equals(k.getUserId()))
                .sorted(Timestamps.byTime(StoredCustomerSecretKey::getTimeCreated))
                .toList();
    }

    public synchronized StoredCustomerSecretKey update(String userId, String keyId, String displayName,
                                                       String ifMatch) {
        StoredUser user = identity.getUser(userId);
        StoredCustomerSecretKey key = get(userId, keyId);
        Etags.checkIfMatch(ifMatch, key.getEtag());
        if (displayName != null && !displayName.isBlank()) {
            key.setDisplayName(displayName);
        }
        key.setEtag(Etags.newEtag());
        keys.put(keyId, key);
        identity.events().credential("UpdateCustomerSecretKey", user, keyId);
        return key;
    }

    public synchronized void delete(String userId, String keyId, String ifMatch) {
        StoredUser user = identity.getUser(userId);
        StoredCustomerSecretKey key = get(userId, keyId);
        Etags.checkIfMatch(ifMatch, key.getEtag());
        keys.delete(keyId);
        identity.events().credential("DeleteCustomerSecretKey", user, keyId);
    }

    /** Removes every key of a deleted user, so its access keys stop resolving. */
    public synchronized void deleteAllOf(String userId) {
        keys.scan(k -> true).stream()
                .filter(k -> userId.equals(k.getUserId()))
                .forEach(k -> keys.delete(k.getId()));
    }

    private StoredCustomerSecretKey get(String userId, String keyId) {
        identity.getUser(userId);
        return keys.get(keyId)
                .filter(k -> userId.equals(k.getUserId()))
                .orElseThrow(() -> OciException.notAuthorizedOrNotFound(
                        "Authorization failed or requested resource not found: customer secret key " + keyId));
    }

    /** Looks the access key up in every tenancy: an S3 request names no tenancy until this answers. */
    @Override
    public Optional<ResolvedAccessKey> resolve(String accessKey) {
        for (Map.Entry<String, Map<String, StoredCustomerSecretKey>> partition
                : TenancyAwareStorageBackend.entriesByPartition(keys).entrySet()) {
            StoredCustomerSecretKey key = partition.getValue().get(accessKey);
            if (key != null && "ACTIVE".equals(key.getLifecycleState())) {
                AuthContext caller = AuthContext.unknown(partition.getKey(), key.getUserId());
                return Optional.of(new ResolvedAccessKey(caller, key.getSecret()));
            }
        }
        return Optional.empty();
    }

    /** Writes {@code key} back as given; tests use it to stand in for a key stored before secrets were kept. */
    void store(StoredCustomerSecretKey key) {
        keys.put(key.getId(), key);
    }
}
