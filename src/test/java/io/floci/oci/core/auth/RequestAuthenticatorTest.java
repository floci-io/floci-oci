package io.floci.oci.core.auth;

import io.floci.oci.config.EmulatorConfig.SignatureVerificationMode;
import io.floci.oci.testing.OciRequestSigner;
import io.floci.oci.testing.SecurityTokens;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class RequestAuthenticatorTest {

    private static final Instant NOW = Instant.parse("2026-11-25T10:00:00Z");
    private static final String TENANCY = "ocid1.tenancy.oc1..t";
    private static final String USER = "ocid1.user.oc1..u";
    private static final String HOST = "localhost";
    private static final String TARGET = "/20160918/users";
    private static final KeyPair UPLOADED = OciRequestSigner.newKeyPair();
    private static final KeyPair TRUSTED = OciRequestSigner.newKeyPair();
    private static final KeyPair STRANGER = OciRequestSigner.newKeyPair();
    private static final String UPLOADED_FINGERPRINT = PublicKeys.fingerprint(UPLOADED.getPublic());

    /** Stands in for Identity: only {@link #UPLOADED} is uploaded, for {@link #USER}. */
    private static final PublicKeyResolver IDENTITY = caller -> USER.equals(caller.userId())
            && UPLOADED_FINGERPRINT.equals(caller.fingerprint()) ? Optional.of(UPLOADED.getPublic()) : Optional.empty();

    private static final SecurityTokenAuthority TOKENS = new SecurityTokenAuthority();
    private static final String COMPARTMENT = "ocid1.compartment.oc1..c";
    private static final String FUNCTION = "ocid1.fnfunc.oc1.iad.f";

    private static RequestAuthenticator authenticator(SignatureVerificationMode mode) {
        return new RequestAuthenticator(mode, List.of(TRUSTED.getPublic()), IDENTITY, TOKENS,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static Map<String, Object> resourcePrincipal(KeyPair session, Instant expiry) {
        return SecurityTokens.resourcePrincipalClaims(TENANCY, COMPARTMENT, FUNCTION,
                (RSAPublicKey) session.getPublic(), expiry);
    }

    private static RequestAuthenticator.Authentication authenticate(RequestAuthenticator authenticator,
                                                                    String keyId, KeyPair signedWith) {
        Map<String, String> headers = OciRequestSigner.of(keyId, signedWith.getPrivate())
                .sign("GET", TARGET, HOST, NOW, null, null);
        AuthContext caller = OciSignatureParser.parse(headers.get("authorization")).orElseThrow();
        return authenticator.authenticate(caller, headers.get("authorization"), "GET", TARGET, headers::get);
    }

    private static String keyId(String fingerprint) {
        return TENANCY + "/" + USER + "/" + fingerprint;
    }

    @Test
    void offAcceptsAnySignatureUnverified() {
        RequestAuthenticator.Authentication outcome =
                authenticate(authenticator(SignatureVerificationMode.OFF), keyId(UPLOADED_FINGERPRINT), STRANGER);

        assertFalse(outcome.isRejected());
        assertFalse(outcome.caller().verified());
        assertEquals(PrincipalKind.API_KEY, outcome.caller().kind());
    }

    @Test
    void knownKeysVerifiesAnUploadedKey() {
        RequestAuthenticator.Authentication outcome =
                authenticate(authenticator(SignatureVerificationMode.KNOWN_KEYS), keyId(UPLOADED_FINGERPRINT), UPLOADED);

        assertFalse(outcome.isRejected());
        assertTrue(outcome.caller().verified());
        assertEquals(USER, outcome.caller().userId());
    }

    @Test
    void knownKeysRejectsAnUploadedKeyIdSignedWithAnotherKey() {
        RequestAuthenticator.Authentication outcome =
                authenticate(authenticator(SignatureVerificationMode.KNOWN_KEYS), keyId(UPLOADED_FINGERPRINT), STRANGER);

        assertEquals("the signature does not match the signing key", outcome.rejection());
    }

    @Test
    void knownKeysPassesAnUnknownKeyUnverified() {
        RequestAuthenticator.Authentication outcome =
                authenticate(authenticator(SignatureVerificationMode.KNOWN_KEYS), keyId("aa:bb"), STRANGER);

        assertFalse(outcome.isRejected());
        assertFalse(outcome.caller().verified());
    }

    @Test
    void strictRejectsAnUnknownKey() {
        RequestAuthenticator.Authentication outcome =
                authenticate(authenticator(SignatureVerificationMode.STRICT), keyId("aa:bb"), STRANGER);

        assertEquals("the signing key is not known", outcome.rejection());
    }

    @Test
    void aTrustedKeyVerifiesAnyTenancyAndUserWithItsFingerprint() {
        String keyId = "ocid1.tenancy.oc1..elsewhere/ocid1.user.oc1..anyone/"
                + PublicKeys.fingerprint(TRUSTED.getPublic()).toUpperCase();

        RequestAuthenticator.Authentication outcome =
                authenticate(authenticator(SignatureVerificationMode.STRICT), keyId, TRUSTED);

        assertFalse(outcome.isRejected(), outcome.rejection());
        assertTrue(outcome.caller().verified());
        assertEquals("ocid1.user.oc1..anyone", outcome.caller().userId());
    }

    @Test
    void aSecurityTokenVerifiesAgainstItsJwk() {
        KeyPair session = OciRequestSigner.newKeyPair();
        String token = SecurityTokens.session(TENANCY, USER, (RSAPublicKey) session.getPublic());

        RequestAuthenticator.Authentication matching =
                authenticate(authenticator(SignatureVerificationMode.KNOWN_KEYS), "ST$" + token, session);
        RequestAuthenticator.Authentication mismatched =
                authenticate(authenticator(SignatureVerificationMode.KNOWN_KEYS), "ST$" + token, STRANGER);

        assertTrue(matching.caller().verified());
        assertEquals(PrincipalKind.SECURITY_TOKEN, matching.caller().kind());
        assertEquals("the signature does not match the signing key", mismatched.rejection());
    }

    @Test
    void aSecurityTokenWithoutAUsableJwkIsRejectedOnceVerificationIsOn() {
        String token = SecurityTokens.jwt("{\"sub\":\"" + USER + "\",\"tenant\":\"" + TENANCY + "\"}");

        assertEquals("the security token carries no RSA jwk claim",
                authenticate(authenticator(SignatureVerificationMode.KNOWN_KEYS), "ST$" + token, STRANGER).rejection());
        assertFalse(authenticate(authenticator(SignatureVerificationMode.OFF), "ST$" + token, STRANGER).isRejected());
    }

    @Test
    void strictAcceptsAResourcePrincipalTokenFlociIssuedAsItsResource() {
        KeyPair session = OciRequestSigner.newKeyPair();
        String token = TOKENS.issue(resourcePrincipal(session, NOW.plusSeconds(600)));

        RequestAuthenticator.Authentication outcome =
                authenticate(authenticator(SignatureVerificationMode.STRICT), "ST$" + token, session);

        assertFalse(outcome.isRejected(), outcome.rejection());
        assertTrue(outcome.caller().verified());
        assertEquals(TENANCY, outcome.caller().tenancyId());
        assertEquals(FUNCTION, outcome.caller().userId());
    }

    @Test
    void strictRejectsAResourcePrincipalTokenSignedWithAnotherSessionKey() {
        String token = TOKENS.issue(resourcePrincipal(OciRequestSigner.newKeyPair(), NOW.plusSeconds(600)));

        assertEquals("the signature does not match the signing key",
                authenticate(authenticator(SignatureVerificationMode.STRICT), "ST$" + token, STRANGER).rejection());
    }

    @Test
    void strictRejectsAPrincipalTokenFlociDidNotIssue() {
        KeyPair session = OciRequestSigner.newKeyPair();
        String minted = SecurityTokens.unsigned(resourcePrincipal(session, NOW.plusSeconds(600)));
        String resigned = new SecurityTokenAuthority().issue(resourcePrincipal(session, NOW.plusSeconds(600)));
        Map<String, Object> instanceClaims = new LinkedHashMap<>();
        instanceClaims.put("sub", "ocid1.instance.oc1..i");
        instanceClaims.put("tenant", TENANCY);
        instanceClaims.put("ptype", "instance");
        instanceClaims.put("exp", NOW.plusSeconds(600).getEpochSecond());
        instanceClaims.put("jwk", SecurityTokenAuthority.jwk((RSAPublicKey) session.getPublic()));
        String instance = SecurityTokens.unsigned(instanceClaims);

        RequestAuthenticator strict = authenticator(SignatureVerificationMode.STRICT);
        assertEquals("the security token was not issued by floci-oci",
                authenticate(strict, "ST$" + minted, session).rejection());
        assertEquals("the security token was not issued by floci-oci",
                authenticate(strict, "ST$" + resigned, session).rejection());
        assertEquals("the security token was not issued by floci-oci",
                authenticate(strict, "ST$" + instance, session).rejection());
        assertTrue(authenticate(authenticator(SignatureVerificationMode.KNOWN_KEYS), "ST$" + minted, session)
                .caller().verified(), "known-keys checks a principal token against its jwk only");
    }

    @Test
    void strictRejectsAnExpiredResourcePrincipalToken() {
        KeyPair session = OciRequestSigner.newKeyPair();
        String token = TOKENS.issue(resourcePrincipal(session, NOW));

        assertEquals("the security token has expired",
                authenticate(authenticator(SignatureVerificationMode.STRICT), "ST$" + token, session).rejection());
    }

    @Test
    void strictAcceptsAUserSessionTokenATrustedKeyIssued() {
        KeyPair session = OciRequestSigner.newKeyPair();
        String token = userSession(session, NOW.plusSeconds(600), TRUSTED);

        RequestAuthenticator strict = authenticator(SignatureVerificationMode.STRICT);
        RequestAuthenticator.Authentication outcome = authenticate(strict, "ST$" + token, session);

        assertFalse(outcome.isRejected(), outcome.rejection());
        assertTrue(outcome.caller().verified());
        assertEquals(USER, outcome.caller().userId());
        assertEquals("the signature does not match the signing key",
                authenticate(strict, "ST$" + token, STRANGER).rejection());
    }

    @Test
    void strictRejectsAUserSessionTokenNoTrustedKeyIssued() {
        KeyPair session = OciRequestSigner.newKeyPair();
        String unsigned = SecurityTokens.session(TENANCY, USER, (RSAPublicKey) session.getPublic());
        String selfSigned = userSession(session, NOW.plusSeconds(600), session);
        String uploadedKey = userSession(session, NOW.plusSeconds(600), UPLOADED);

        RequestAuthenticator strict = authenticator(SignatureVerificationMode.STRICT);
        for (String token : List.of(unsigned, selfSigned, uploadedKey)) {
            assertEquals("the security token was not issued by a trusted key",
                    authenticate(strict, "ST$" + token, session).rejection());
            assertTrue(authenticate(authenticator(SignatureVerificationMode.KNOWN_KEYS), "ST$" + token, session)
                    .caller().verified(), "known-keys checks a session token against its jwk only");
            assertFalse(authenticate(authenticator(SignatureVerificationMode.OFF), "ST$" + token, session)
                    .isRejected());
        }
    }

    @Test
    void strictRejectsAnExpiredUserSessionToken() {
        KeyPair session = OciRequestSigner.newKeyPair();

        assertEquals("the security token has expired", authenticate(authenticator(SignatureVerificationMode.STRICT),
                "ST$" + userSession(session, NOW, TRUSTED), session).rejection());
    }

    private static String userSession(KeyPair session, Instant expiry, KeyPair issuer) {
        return SecurityTokens.issuedSession(TENANCY, USER, (RSAPublicKey) session.getPublic(), expiry,
                issuer.getPrivate());
    }

    @Test
    void trustedKeysLoadFromPublicOrPrivatePemFiles() throws Exception {
        Path publicPem = Files.createTempFile("trusted", ".pub");
        Path privatePem = Files.createTempFile("trusted", ".pem");
        Files.writeString(publicPem, OciRequestSigner.pem(TRUSTED.getPublic()), StandardCharsets.UTF_8);
        Files.writeString(privatePem, OciRequestSigner.pem(TRUSTED.getPrivate()), StandardCharsets.UTF_8);

        List<PublicKey> keys = RequestAuthenticator.loadTrustedKeys(
                List.of(publicPem.toString(), privatePem.toString()));

        assertArrayEquals(TRUSTED.getPublic().getEncoded(), keys.get(0).getEncoded());
        assertArrayEquals(TRUSTED.getPublic().getEncoded(), keys.get(1).getEncoded());
    }

    @Test
    void anUnreadableTrustedKeyStopsStartup() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> RequestAuthenticator.loadTrustedKeys(List.of("/no/such/key.pem")));

        assertTrue(e.getMessage().contains("/no/such/key.pem"));
    }
}
