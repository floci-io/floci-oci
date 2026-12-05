package sdktestgo

import (
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/pem"
	"fmt"
	"os"
	"sync"
	"testing"
	"time"

	"github.com/oracle/oci-go-sdk/v65/common"
	"github.com/stretchr/testify/require"
)

// placeholderFingerprint signs every request when the emulator verifies nothing.
const placeholderFingerprint = "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"

var (
	keyOnce sync.Once
	keyPEM  string
	keyErr  error
)

func getEndpoint() string {
	return envOr("FLOCI_OCI_ENDPOINT", "http://localhost:4599")
}

// tenancy is the storage partition every test writes into, and also the root compartment.
func tenancy() string {
	return envOr("FLOCI_OCI_TENANCY", "ocid1.tenancy.oc1..flocilocalgocompattenancy000000000000000000000000000000")
}

func envOr(name, fallback string) string {
	if value := os.Getenv(name); value != "" {
		return value
	}
	return fallback
}

// strictKeyFile is the suite's private key file in the strict leg (make compat-docker-strict), or
// "" when the emulator verifies nothing. The emulator lists its public half in trusted-public-keys,
// so every client signs with it and verifies in strict mode, whatever tenancy it names.
func strictKeyFile() string {
	return os.Getenv("FLOCI_OCI_KEY_FILE")
}

// suiteKey returns the PEM private key every client signs with, read or generated once per run:
// the strict leg's key file, or else a throwaway key, since the SDK signs every request and the
// key must parse even though the emulator never verifies the signature.
func suiteKey(t *testing.T) string {
	keyOnce.Do(func() {
		if file := strictKeyFile(); file != "" {
			data, err := os.ReadFile(file)
			keyPEM, keyErr = string(data), err
			return
		}
		keyPEM, keyErr = newKeyPEM()
	})
	require.NoError(t, keyErr)
	return keyPEM
}

// newKeyPEM generates a 2048-bit RSA key and returns it as a PKCS#1 PEM.
func newKeyPEM() (string, error) {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		return "", err
	}
	return string(pem.EncodeToMemory(&pem.Block{
		Type:  "RSA PRIVATE KEY",
		Bytes: x509.MarshalPKCS1PrivateKey(key),
	})), nil
}

func suiteFingerprint() string {
	if strictKeyFile() != "" {
		return os.Getenv("FLOCI_OCI_KEY_FINGERPRINT")
	}
	return placeholderFingerprint
}

func configProvider(t *testing.T) common.ConfigurationProvider {
	return common.NewRawConfigurationProvider(tenancy(), "ocid1.user.oc1..gocompatuser", "us-ashburn-1",
		suiteFingerprint(), suiteKey(t), nil)
}

// noRetry is for a request whose 404 is expected or harmless: a read after a delete, or a
// cleanup delete. The SDK's default policy treats 404 NotAuthorizedOrNotFound after a delete as
// eventual consistency and retries it for about four minutes (common/eventual_consistency.go).
func noRetry() common.RequestMetadata {
	policy := common.NoRetryPolicy()
	return common.RequestMetadata{RetryPolicy: &policy}
}

func unique(prefix string) string {
	return fmt.Sprintf("%s-%d", prefix, time.Now().UnixNano())
}

// requireServiceError asserts err is an OCI service error with the given status and code.
func requireServiceError(t *testing.T, err error, status int, code string) {
	t.Helper()
	require.Error(t, err)
	serviceErr, ok := common.IsServiceError(err)
	require.Truef(t, ok, "expected an OCI service error, got %v", err)
	require.Equal(t, status, serviceErr.GetHTTPStatusCode())
	require.Equal(t, code, serviceErr.GetCode())
	require.NotEmpty(t, serviceErr.GetOpcRequestID(), "every error carries opc-request-id")
}
