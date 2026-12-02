package io.floci.oci.compat;

import com.oracle.bmc.Region;
import com.oracle.bmc.identity.IdentityClient;
import com.oracle.bmc.identity.model.ApiKey;
import com.oracle.bmc.identity.model.CreateApiKeyDetails;
import com.oracle.bmc.identity.model.CreateUserDetails;
import com.oracle.bmc.identity.model.User;
import com.oracle.bmc.identity.requests.CreateUserRequest;
import com.oracle.bmc.identity.requests.DeleteApiKeyRequest;
import com.oracle.bmc.identity.requests.DeleteUserRequest;
import com.oracle.bmc.identity.requests.GetUserRequest;
import com.oracle.bmc.identity.requests.UploadApiKeyRequest;
import com.oracle.bmc.model.BmcException;
import com.oracle.bmc.objectstorage.ObjectStorageClient;
import com.oracle.bmc.objectstorage.model.CreateBucketDetails;
import com.oracle.bmc.objectstorage.requests.CreateBucketRequest;
import com.oracle.bmc.objectstorage.requests.DeleteBucketRequest;
import com.oracle.bmc.objectstorage.requests.DeleteObjectRequest;
import com.oracle.bmc.objectstorage.requests.GetNamespaceRequest;
import com.oracle.bmc.objectstorage.requests.GetObjectRequest;
import com.oracle.bmc.objectstorage.requests.PutObjectRequest;
import com.oracle.bmc.objectstorage.responses.GetObjectResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.Base64;

import static io.floci.oci.compat.EmulatorFixture.ENDPOINT;
import static io.floci.oci.compat.EmulatorFixture.TENANCY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs only in the strict leg ({@code make compat-docker-strict}), against an emulator with
 * {@code signature-verification=strict} and {@code require-signature=true}: an API key uploaded through
 * Identity signs oci-java-sdk requests that verify, including a PutObject whose body the SDK leaves out
 * of the signature, and the same keyId signed with another key is 401 NotAuthenticated.
 */
class StrictSignatureCompatibilityTest {

    private static IdentityClient bootstrap;
    private static KeyPair uploaded;
    private static String userId;
    private static String fingerprint;

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(EmulatorFixture.KEY_FILE != null, "only the strict leg sets FLOCI_OCI_KEY_FILE");
        bootstrap = EmulatorFixture.identity();
        User user = bootstrap.createUser(CreateUserRequest.builder()
                .createUserDetails(CreateUserDetails.builder()
                        .compartmentId(TENANCY)
                        .name("java-strict-" + System.nanoTime())
                        .description("strict signature compat")
                        .build())
                .build()).getUser();
        userId = user.getId();
        uploaded = EmulatorFixture.newKeyPair();
        ApiKey key = bootstrap.uploadApiKey(UploadApiKeyRequest.builder()
                .userId(userId)
                .createApiKeyDetails(CreateApiKeyDetails.builder().key(publicPem(uploaded)).build())
                .build()).getApiKey();
        fingerprint = key.getFingerprint();
    }

    @AfterAll
    static void tearDown() {
        if (bootstrap == null) {
            return;
        }
        bootstrap.deleteApiKey(DeleteApiKeyRequest.builder().userId(userId).fingerprint(fingerprint).build());
        bootstrap.deleteUser(DeleteUserRequest.builder().userId(userId).build());
        bootstrap.close();
    }

    private static String publicPem(KeyPair pair) {
        StringWriter writer = new StringWriter();
        writer.write("-----BEGIN PUBLIC KEY-----\n");
        writer.write(Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(pair.getPublic().getEncoded()));
        writer.write("\n-----END PUBLIC KEY-----\n");
        return writer.toString();
    }

    private static IdentityClient identitySignedWith(KeyPair pair) {
        IdentityClient client = IdentityClient.builder().region(Region.US_ASHBURN_1)
                .build(EmulatorFixture.authFor(TENANCY, userId, fingerprint, EmulatorFixture.toPem(pair)));
        client.setEndpoint(ENDPOINT);
        return client;
    }

    @Test
    void anUploadedApiKeySignsIdentityRequests() {
        try (IdentityClient client = identitySignedWith(uploaded)) {
            User self = client.getUser(GetUserRequest.builder().userId(userId).build()).getUser();
            assertThat(self.getId()).isEqualTo(userId);
        }
    }

    @Test
    void anUploadedApiKeySignsObjectStorageIncludingAnUnsignedBodyPut() throws Exception {
        ObjectStorageClient client = ObjectStorageClient.builder().region(Region.US_ASHBURN_1)
                .build(EmulatorFixture.authFor(TENANCY, userId, fingerprint, EmulatorFixture.toPem(uploaded)));
        client.setEndpoint(ENDPOINT);
        try (client) {
            String namespace = client.getNamespace(GetNamespaceRequest.builder().build()).getValue();
            String bucket = "java-strict-" + System.nanoTime();
            client.createBucket(CreateBucketRequest.builder().namespaceName(namespace)
                    .createBucketDetails(CreateBucketDetails.builder().name(bucket).compartmentId(TENANCY).build())
                    .build());
            byte[] body = "signed without its body".getBytes(StandardCharsets.UTF_8);
            client.putObject(PutObjectRequest.builder().namespaceName(namespace).bucketName(bucket)
                    .objectName("strict.txt").contentLength((long) body.length)
                    .putObjectBody(new ByteArrayInputStream(body)).build());

            GetObjectResponse got = client.getObject(GetObjectRequest.builder()
                    .namespaceName(namespace).bucketName(bucket).objectName("strict.txt").build());
            try (InputStream in = got.getInputStream()) {
                assertThat(in.readAllBytes()).isEqualTo(body);
            }
            client.deleteObject(DeleteObjectRequest.builder()
                    .namespaceName(namespace).bucketName(bucket).objectName("strict.txt").build());
            client.deleteBucket(DeleteBucketRequest.builder().namespaceName(namespace).bucketName(bucket).build());
        }
    }

    @Test
    void theUploadedKeyIdSignedWithAnotherKeyIsNotAuthenticated() throws Exception {
        try (IdentityClient client = identitySignedWith(EmulatorFixture.newKeyPair())) {
            assertThatThrownBy(() -> client.getUser(GetUserRequest.builder().userId(userId).build()))
                    .isInstanceOfSatisfying(BmcException.class, e -> {
                        assertThat(e.getStatusCode()).isEqualTo(401);
                        assertThat(e.getServiceCode()).isEqualTo("NotAuthenticated");
                    });
        }
    }
}
