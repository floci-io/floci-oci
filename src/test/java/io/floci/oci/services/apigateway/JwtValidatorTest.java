package io.floci.oci.services.apigateway;

import io.floci.oci.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class JwtValidatorTest {

    private static final KeyPair KEYS = TestJwts.rsa();
    private static final KeyPair OTHER = TestJwts.rsa();
    private static final JwtValidator.Rules RULES = new JwtValidator.Rules(List.of(TestJwts.ISSUER),
            List.of(TestJwts.AUDIENCE), List.of(), 0);

    private static List<JwtValidator.VerificationKey> jwks() throws GeneralSecurityException {
        return List.of(JwtValidator.fromJwk(TestJwts.jwk(KEYS, "k1")));
    }

    private static void validate(String token, JwtValidator.Rules rules) throws Exception {
        JwtValidator.Jwt jwt = JwtValidator.decode(token);
        JwtValidator.verifySignature(jwt, jwks());
        JwtValidator.verifyClaims(jwt, rules, Instant.now());
    }

    private static String reason(String token, JwtValidator.Rules rules) {
        return assertThrows(JwtValidator.InvalidToken.class, () -> validate(token, rules)).getMessage();
    }

    @Test
    void aTokenSignedByTheJsonWebKeyIsValid() throws Exception {
        validate(TestJwts.sign(KEYS, "k1", TestJwts.claims()), RULES);
    }

    @Test
    void aPemKeyVerifiesTheSameToken() throws Exception {
        JwtValidator.Jwt jwt = JwtValidator.decode(TestJwts.sign(KEYS, "pem", TestJwts.claims()));
        JwtValidator.verifySignature(jwt, List.of(JwtValidator.fromPem("pem", TestJwts.pem(KEYS))));
        String oneLine = TestJwts.pem(KEYS).replace("\n", "");
        JwtValidator.verifySignature(jwt, List.of(JwtValidator.fromPem("pem", oneLine)));
    }

    @Test
    void theSignatureMustComeFromAKeyWithTheTokensKid() {
        assertEquals("the signature does not verify", reason(TestJwts.sign(OTHER, "k1", TestJwts.claims()), RULES));
        assertTrue(reason(TestJwts.sign(KEYS, "k2", TestJwts.claims()), RULES).startsWith("no public key matches"));
        String token = TestJwts.sign(KEYS, "k1", TestJwts.claims());
        String tampered = token.substring(0, token.lastIndexOf('.') - 2) + "xx" + token.substring(token.lastIndexOf('.'));
        assertThrows(JwtValidator.InvalidToken.class, () -> validate(tampered, RULES));
    }

    @Test
    void aTokenWithoutKidIsTriedAgainstEveryKey() throws Exception {
        validate(TestJwts.sign(KEYS, null, TestJwts.claims()), RULES);
    }

    @Test
    void aKeyThatCannotCheckTheSignatureDoesNotHideTheSigner() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(4096);
        KeyPair large = generator.generateKeyPair();
        List<JwtValidator.VerificationKey> keys = List.of(JwtValidator.fromJwk(TestJwts.jwk(large, "big")),
                JwtValidator.fromJwk(TestJwts.jwk(KEYS, "k1")));

        JwtValidator.verifySignature(JwtValidator.decode(TestJwts.sign(KEYS, null, TestJwts.claims())), keys);
    }

    @Test
    void onlyRsaAlgorithmsAreAccepted() throws Exception {
        assertEquals("unsupported alg none", reason(TestJwts.unsigned("none", TestJwts.claims()), RULES));
        assertEquals("unsupported alg HS256", reason(TestJwts.unsigned("HS256", TestJwts.claims()), RULES));
        JwtValidator.Jwt rs512 = JwtValidator.decode(TestJwts.sign(KEYS.getPrivate(), "RS512", "k1",
                TestJwts.claims()));
        assertThrows(JwtValidator.InvalidToken.class, () -> JwtValidator.verifySignature(rs512, jwks()),
                "the key declares alg RS256");
        JwtValidator.verifySignature(rs512, List.of(JwtValidator.fromPem("k1", TestJwts.pem(KEYS))));
    }

    @Test
    void expiryAndNotBeforeHonourTheClockSkew() throws Exception {
        Map<String, Object> expired = TestJwts.claims();
        expired.put("exp", Instant.now().getEpochSecond() - 30);
        String token = TestJwts.sign(KEYS, "k1", expired);
        assertEquals("the token has expired", reason(token, RULES));
        validate(token, new JwtValidator.Rules(RULES.issuers(), RULES.audiences(), List.of(), 120));

        Map<String, Object> early = TestJwts.claims();
        early.put("nbf", Instant.now().getEpochSecond() + 60);
        assertEquals("the token is not valid yet", reason(TestJwts.sign(KEYS, "k1", early), RULES));

        Map<String, Object> noExpiry = TestJwts.claims();
        noExpiry.remove("exp");
        assertEquals("the token has no exp claim", reason(TestJwts.sign(KEYS, "k1", noExpiry), RULES));
    }

    @Test
    void issuerAndAudienceMustBeAllowed() throws Exception {
        Map<String, Object> claims = TestJwts.claims();
        claims.put("iss", "https://evil.example");
        assertEquals("the token's issuer is not allowed", reason(TestJwts.sign(KEYS, "k1", claims), RULES));

        claims = TestJwts.claims();
        claims.put("aud", "someone-else");
        assertEquals("the token's audience is not allowed", reason(TestJwts.sign(KEYS, "k1", claims), RULES));

        claims.put("aud", List.of("someone-else", TestJwts.AUDIENCE));
        validate(TestJwts.sign(KEYS, "k1", claims), RULES);

        claims.put("aud", "anyone");
        validate(TestJwts.sign(KEYS, "k1", claims), new JwtValidator.Rules(List.of(), List.of(), List.of(), 0));
    }

    @Test
    void verifyClaimsCheckPresenceAndValues() throws Exception {
        JwtValidator.Rules rules = new JwtValidator.Rules(RULES.issuers(), RULES.audiences(), List.of(
                Map.of("key", "tenant", "values", List.of("acme", "globex"), "isRequired", true),
                Map.of("key", "role", "values", List.of("admin"), "isRequired", false)), 0);

        Map<String, Object> claims = TestJwts.claims();
        assertEquals("the token has no tenant claim", reason(TestJwts.sign(KEYS, "k1", claims), rules));
        claims.put("tenant", "initech");
        assertTrue(reason(TestJwts.sign(KEYS, "k1", claims), rules).contains("tenant claim has a value"));
        claims.put("tenant", "acme");
        validate(TestJwts.sign(KEYS, "k1", claims), rules);
        claims.put("role", "viewer");
        assertTrue(reason(TestJwts.sign(KEYS, "k1", claims), rules).contains("role claim"));
    }

    @Test
    void scopesComeFromAnArrayOrASpaceSeparatedString() {
        assertEquals(Set.of("read:hello", "list:hello"), JwtValidator.scopes("read:hello list:hello"));
        assertEquals(Set.of("read:hello", "list:hello"), JwtValidator.scopes(List.of("read:hello", "list:hello")));
        assertEquals(Set.of(), JwtValidator.scopes(null));
    }

    @Test
    void theAuthTableKeepsStringsAndWritesOtherValuesAsJson() {
        assertEquals(Map.of("sub", "jdoe", "exp", "42", "groups", "[\"a\",\"b\"]"),
                JwtValidator.authTable(Map.of("sub", "jdoe", "exp", 42, "groups", List.of("a", "b"))));
    }

    @Test
    void malformedTokensAndKeysAreRejected() {
        assertThrows(JwtValidator.InvalidToken.class, () -> JwtValidator.decode("not-a-jwt"));
        assertThrows(JwtValidator.InvalidToken.class, () -> JwtValidator.decode("a.b.c"));
        assertThrows(JwtValidator.InvalidToken.class, () -> JwtValidator.decode("bnVsbA.e30.AA"),
                "a JSON null header");
        assertThrows(JwtValidator.InvalidToken.class, () -> JwtValidator.decode("e30.bnVsbA.AA"),
                "a JSON null payload");
        assertThrows(GeneralSecurityException.class, () -> JwtValidator.fromJwk(Map.of("kty", "EC", "kid", "x")));
        assertThrows(GeneralSecurityException.class, () -> JwtValidator.fromPem("x", "-----BEGIN PUBLIC KEY-----%%%"));
    }

    @Test
    void aJwksDocumentKeepsItsRsaSigningKeys() throws Exception {
        Map<String, Object> signing = TestJwts.jwk(KEYS, "k1");
        Map<String, Object> encryption = TestJwts.jwk(OTHER, "k2");
        encryption.put("use", "enc");
        byte[] document = JacksonConfig.jsonMapper().writeValueAsBytes(
                Map.of("keys", List.of(signing, encryption, Map.of("kty", "EC", "kid", "k3"))));

        List<JwtValidator.VerificationKey> keys = JwtValidator.fromJwks(document);
        assertEquals(List.of("k1"), keys.stream().map(JwtValidator.VerificationKey::kid).toList());
    }
}
