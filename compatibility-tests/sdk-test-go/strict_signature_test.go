package sdktestgo

import (
	"bytes"
	"context"
	"crypto/x509"
	"encoding/pem"
	"io"
	"testing"

	"github.com/oracle/oci-go-sdk/v65/common"
	"github.com/oracle/oci-go-sdk/v65/identity"
	"github.com/oracle/oci-go-sdk/v65/objectstorage"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// These tests run only in the strict leg (make compat-docker-strict), against an emulator with
// signature-verification=strict and require-signature=true: an API key uploaded through Identity
// signs oci-go-sdk requests that verify, including a PutObject the SDK signs without its body
// (objectstorage_client.go swaps in excludeBodySigningPredicate, so only date, (request-target)
// and host), and the same keyId signed with another key is 401 NotAuthenticated.

type uploadedKey struct {
	userID      string
	fingerprint string
	privatePEM  string
}

// uploadKey creates a user, uploads the public half of a new key as its API key, and removes each
// when the test ends, including when a later step fails.
func uploadKey(t *testing.T) uploadedKey {
	if strictKeyFile() == "" {
		t.Skip("only the strict leg sets FLOCI_OCI_KEY_FILE")
	}
	bootstrap := identityClient(t)
	ctx := context.Background()
	user, err := bootstrap.CreateUser(ctx, identity.CreateUserRequest{
		CreateUserDetails: identity.CreateUserDetails{
			CompartmentId: common.String(tenancy()),
			Name:          common.String(unique("go-strict")),
			Description:   common.String("strict signature compat"),
		},
	})
	require.NoError(t, err)
	// Cleanups run last-registered first: the API key goes before its user.
	t.Cleanup(func() {
		_, _ = bootstrap.DeleteUser(ctx, identity.DeleteUserRequest{UserId: user.Id, RequestMetadata: noRetry()})
	})
	privatePEM, err := newKeyPEM()
	require.NoError(t, err)
	apiKey, err := bootstrap.UploadApiKey(ctx, identity.UploadApiKeyRequest{
		UserId:              user.Id,
		CreateApiKeyDetails: identity.CreateApiKeyDetails{Key: common.String(publicPEM(t, privatePEM))},
	})
	require.NoError(t, err)
	t.Cleanup(func() {
		_, _ = bootstrap.DeleteApiKey(ctx, identity.DeleteApiKeyRequest{
			UserId: user.Id, Fingerprint: apiKey.Fingerprint, RequestMetadata: noRetry()})
	})
	return uploadedKey{userID: *user.Id, fingerprint: *apiKey.Fingerprint, privatePEM: privatePEM}
}

func publicPEM(t *testing.T, privatePEM string) string {
	block, _ := pem.Decode([]byte(privatePEM))
	require.NotNil(t, block)
	key, err := x509.ParsePKCS1PrivateKey(block.Bytes)
	require.NoError(t, err)
	der, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
	require.NoError(t, err)
	return string(pem.EncodeToMemory(&pem.Block{Type: "PUBLIC KEY", Bytes: der}))
}

// signedWith signs as the uploaded key's user and fingerprint with privatePEM.
func (k uploadedKey) signedWith(privatePEM string) common.ConfigurationProvider {
	return common.NewRawConfigurationProvider(tenancy(), k.userID, "us-ashburn-1", k.fingerprint, privatePEM, nil)
}

func (k uploadedKey) identity(t *testing.T, privatePEM string) identity.IdentityClient {
	client, err := identity.NewIdentityClientWithConfigurationProvider(k.signedWith(privatePEM))
	require.NoError(t, err)
	client.Host = getEndpoint()
	return client
}

func TestStrictUploadedApiKeySignsIdentityRequests(t *testing.T) {
	key := uploadKey(t)
	self, err := key.identity(t, key.privatePEM).GetUser(context.Background(),
		identity.GetUserRequest{UserId: common.String(key.userID)})
	require.NoError(t, err)
	assert.Equal(t, key.userID, *self.Id)
}

func TestStrictUploadedApiKeySignsObjectStorageIncludingAnUnsignedBodyPut(t *testing.T) {
	key := uploadKey(t)
	client, err := objectstorage.NewObjectStorageClientWithConfigurationProvider(key.signedWith(key.privatePEM))
	require.NoError(t, err)
	client.Host = getEndpoint()
	ctx := context.Background()
	namespace := namespaceOf(t, client)
	bucket := tempBucket(t, client, namespace)
	body := []byte("signed without its body")

	_, err = client.PutObject(ctx, objectstorage.PutObjectRequest{
		NamespaceName: common.String(namespace),
		BucketName:    common.String(bucket),
		ObjectName:    common.String("strict.txt"),
		ContentLength: common.Int64(int64(len(body))),
		PutObjectBody: io.NopCloser(bytes.NewReader(body)),
	})
	require.NoError(t, err)

	_, content := getObjectBytes(t, client, namespace, bucket, "strict.txt")
	assert.Equal(t, body, content)
}

func TestStrictUploadedKeyIdSignedWithAnotherKeyIsNotAuthenticated(t *testing.T) {
	key := uploadKey(t)
	other, err := newKeyPEM()
	require.NoError(t, err)
	_, err = key.identity(t, other).GetUser(context.Background(),
		identity.GetUserRequest{UserId: common.String(key.userID), RequestMetadata: noRetry()})
	requireServiceError(t, err, 401, "NotAuthenticated")
}
